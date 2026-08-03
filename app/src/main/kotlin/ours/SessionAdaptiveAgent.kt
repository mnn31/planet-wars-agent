package ours

import games.planetwars.agents.Action
import games.planetwars.agents.PlanetWarsAgent
import games.planetwars.core.GameParams
import games.planetwars.core.GameState
import games.planetwars.core.Player

/**
 * Cross-game opponent fingerprinting and response, over a league **pairing**.
 *
 * intel.md A.11 and §5 of the intel summary: one agent object is created per websocket session
 * and reused for every game of the 20-game pairing, and nobody in the public field uses that.
 * Every experiment in EXPERIMENTS.md before this session built a fresh agent per game, so no
 * measurement in this notebook could even see the channel.
 *
 * ### What is fingerprinted
 *
 * Only things visible in the `GameState` we are handed every tick anyway, diffed against the
 * previous tick to recover the opponent's *actions* (a transporter appearing on a planet that
 * had none is a launch, and its `destinationIndex` and `nShips` are in the state):
 *
 * | signal | meaning |
 * |---|---|
 * | `oppLaunches` | how often they act at all |
 * | `oppReinforcements` | launches aimed at a planet they already own |
 * | `counterDefences` | reinforcements of a planet we *currently have a fleet flying at* |
 * | `myAttacks` | our own launches at planets they own |
 * | `oppAggression` | their launches aimed at planets we own |
 * | `oppFirstLaunchTick` | how fast they open |
 *
 * ### What is adapted, and why it is exactly this
 *
 * The response ratio `counterDefences / myAttacks` measures the one thing our search is
 * structurally blind to. Incineroar runs `oppModel = "none"`, so every rollout assumes the
 * defender is asleep for 202 ticks, and its cheapest attack decode sizes a fleet at exactly
 * `defence-at-arrival + 1`. Against a passive opponent that is optimal - every surplus ship is
 * waste. Against a reactive one it is a disaster: two ships shipped into the target after we
 * commit destroy the whole fleet. No setting of any search parameter can discover this, because
 * the search's own model of the world says it cannot happen.
 *
 * So the adaptation is: **watch whether this particular opponent answers our attacks, and set
 * [RheaAgent.setAttackMargin] / [RheaAgent.setReinforceMargin] accordingly, between games.**
 * That is strictly better than shipping a fixed margin, because a fixed margin pays the
 * efficiency cost against the (many) passive opponents in the league as well.
 *
 * Nothing is adapted before [adaptFromGame] games have been observed, and the counters are
 * cumulative over the pairing so later games decide on more evidence. `processGameOver` is
 * never used: `GameRunnerCoRoutines` does not call it (intel.md A.11).
 */
class SessionAdaptiveAgent(
    private val inner: PlanetWarsAgent,
    private val rhea: RheaAgent,
    /** first game of the session at which the fingerprint is allowed to change anything */
    val adaptFromGame: Int = 4,
    /** counterDefences / myAttacks above which the opponent is classed as reactive */
    val reactiveThreshold: Double = 0.20,
    /** margin applied to our attacks once an opponent is classed as reactive */
    val reactiveAttackMargin: Double = 4.0,
    /** margin applied to our reinforcements once an opponent is classed as aggressive */
    val aggressiveReinforceMargin: Double = 2.0,
    /** fraction of opponent launches aimed at our planets above which they count as aggressive */
    val aggressiveThreshold: Double = 0.45,
    val verbose: Boolean = false,
) : PlanetWarsAgent {

    // ---- session-cumulative fingerprint ------------------------------------
    private var gamesPlayed = 0
    private var oppLaunches = 0
    private var oppReinforcements = 0
    private var oppAggressiveLaunches = 0
    private var counterDefences = 0
    private var myAttacks = 0
    private var oppFirstLaunchSum = 0
    private var oppFirstLaunchGames = 0

    // ---- per-game scratch ---------------------------------------------------
    private var me: Player = Player.Neutral
    private var prev: GameState? = null
    private var firstLaunchThisGame = -1

    /** destinations we currently have fleets flying at, refreshed each tick */
    private var myTargets = HashSet<Int>()

    /** exposed for the experiment driver */
    var lastAttackMargin: Double = 0.0
        private set

    fun responseRatio(): Double = if (myAttacks == 0) 0.0 else counterDefences.toDouble() / myAttacks
    fun aggressionRatio(): Double = if (oppLaunches == 0) 0.0 else oppAggressiveLaunches.toDouble() / oppLaunches
    fun fingerprint(): String =
        "games=$gamesPlayed oppLaunches=$oppLaunches respRatio=%.2f aggRatio=%.2f openTick=%s".format(
            responseRatio(), aggressionRatio(),
            if (oppFirstLaunchGames == 0) "-" else (oppFirstLaunchSum / oppFirstLaunchGames).toString()
        )

    override fun getAgentType(): String = inner.getAgentType()

    override fun prepareToPlayAs(player: Player, params: GameParams, opponent: String?): String {
        gamesPlayed++
        me = player
        prev = null
        firstLaunchThisGame = -1
        applyFingerprint()
        return inner.prepareToPlayAs(player, params, opponent)
    }

    /** Set the search's margins from everything observed so far in this pairing. */
    private fun applyFingerprint() {
        if (gamesPlayed <= adaptFromGame || myAttacks < 10) {
            rhea.setAttackMargin(0.0)
            rhea.setReinforceMargin(0.0)
            lastAttackMargin = 0.0
            return
        }
        val reactive = responseRatio() >= reactiveThreshold
        val aggressive = aggressionRatio() >= aggressiveThreshold
        val atk = if (reactive) reactiveAttackMargin else 0.0
        val def = if (aggressive) aggressiveReinforceMargin else 0.0
        rhea.setAttackMargin(atk)
        rhea.setReinforceMargin(def)
        lastAttackMargin = atk
        if (verbose) println("[adapt] game #$gamesPlayed ${fingerprint()} -> attackMargin=$atk reinforceMargin=$def")
    }

    override fun getAction(gameState: GameState): Action {
        observe(gameState)
        prev = gameState
        return inner.getAction(gameState)
    }

    /**
     * Recover both sides' launches by diffing this tick's transporters against last tick's.
     * A planet that had no transporter and now has one launched this tick; the transporter
     * carries its own destination and size.
     */
    private fun observe(gs: GameState) {
        val p = prev ?: return
        val opp = if (me == Player.Player1) Player.Player2 else Player.Player1
        val n = gs.planets.size
        if (p.planets.size != n) return

        // Our fleets that were already in flight when the opponent chose this tick's move -
        // taken from the PREVIOUS state, because that is the position they were reacting to.
        myTargets.clear()
        for (i in 0 until n) {
            val t = p.planets[i].transporter ?: continue
            if (t.owner == me) myTargets.add(t.destinationIndex)
        }

        for (i in 0 until n) {
            val now = gs.planets[i].transporter ?: continue
            if (p.planets[i].transporter != null) continue      // not a new launch
            val d = now.destinationIndex
            if (d < 0 || d >= n) continue
            val destOwnerBefore = p.planets[d].owner
            if (now.owner == opp) {
                oppLaunches++
                if (firstLaunchThisGame < 0) {
                    firstLaunchThisGame = gs.gameTick
                    oppFirstLaunchSum += gs.gameTick
                    oppFirstLaunchGames++
                }
                when (destOwnerBefore) {
                    opp -> {
                        oppReinforcements++
                        // reinforcing a planet we are already flying at = a direct answer to us
                        if (myTargets.contains(d)) counterDefences++
                    }
                    me -> oppAggressiveLaunches++
                    else -> {}
                }
            } else if (now.owner == me) {
                if (destOwnerBefore == opp) myAttacks++
            }
        }
    }

    override fun processGameOver(finalState: GameState) = inner.processGameOver(finalState)
}
