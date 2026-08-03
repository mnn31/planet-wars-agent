package ours.harness

import games.planetwars.agents.Action
import games.planetwars.agents.PlanetWarsAgent
import games.planetwars.core.ForwardModel
import games.planetwars.core.GameParamGenerator
import games.planetwars.core.GameParams
import games.planetwars.core.GameState
import games.planetwars.core.GameStateFactory
import games.planetwars.core.Player

/*
 * ours.harness.Forensics - per-game outcome recording with replayable provenance.
 *
 * The existing MatchRunner only ever returns aggregate win/loss counts, so a losing game is
 * invisible: we know the rate, never the shape. This adds a traced game loop that is
 * *behaviourally identical* to games.planetwars.runners.GameRunner.runGame() (same order of
 * calls, same deepCopy of the state handed to each agent, same terminal condition, same
 * ForwardModel) but additionally records, for every game:
 *
 *   - the full provenance needed to replay it: master seed, pair index, swap index, and every
 *     field of GameParams that the generator randomises;
 *   - a coarse trajectory (planets / garrison ships / owned growth / ships in flight for both
 *     sides, sampled every `sampleEvery` ticks), which is what makes a loss classifiable:
 *     an early-expansion deficit and a late collapse produce completely different curves;
 *   - per-agent action statistics: launches, do-nothings, ILLEGAL actions (the reference model
 *     silently discards them), launches split by target ownership (neutral / enemy / own =
 *     reinforcement), ships committed, and the number of ticks on which the agent had a free
 *     transporter available and still did nothing.
 *
 * Nothing in games/ is touched; this is a parallel runner living entirely in ours/.
 */

/** One sample of the trajectory of a game. */
class TrajSample(
    val tick: Int,
    val planets1: Int,
    val planets2: Int,
    val ships1: Double,
    val ships2: Double,
    val growth1: Double,
    val growth2: Double,
    val transit1: Double,
    val transit2: Double,
)

/** Per-agent behaviour counters accumulated over one game. */
class ActionStats {
    var moves = 0
    var doNothing = 0
    var illegal = 0
    var launches = 0
    var toNeutral = 0
    var toEnemy = 0
    var toOwn = 0
    var shipsLaunched = 0.0
    /** ticks on which at least one owned planet had a free transporter and >0 ships */
    var freeSourceTicks = 0
    /** ticks on which a free source existed but the agent played do-nothing or an illegal move */
    var idleWithSource = 0
    /** ticks on which NO owned planet had a free transporter (full transporter-slot lockout) */
    var lockedOutTicks = 0
    var firstLaunchTick = -1

    // ---- fleet outcomes: the direct measurement of exploit E1 ----------------
    /** fleets that reached a planet this player did not own at launch time */
    var offensiveArrivals = 0
    /** ...of which left the planet in this player's hands */
    var offensiveArrivalsWon = 0
    var shipsArrivedOffensive = 0.0
    var shipsArrivedOffensiveLost = 0.0
}

/** Everything recorded about one played game. */
class GameRecord(
    val label: String,
    val opponent: String,
    val masterSeed: Long,
    val pairIndex: Int,
    val swapIndex: Int,
    val aWasPlayer1: Boolean,
    val params: GameParams,
    val winner: Player,
    val aWon: Boolean,
    val ticks: Int,
    val finalShipsA: Double,
    val finalShipsB: Double,
    val finalPlanetsA: Int,
    val finalPlanetsB: Int,
    val statsA: ActionStats,
    val statsB: ActionStats,
    val traj: List<TrajSample>,
) {
    /** trajectory from A's point of view, i.e. seat-normalised */
    fun aPlanets(s: TrajSample) = if (aWasPlayer1) s.planets1 else s.planets2
    fun bPlanets(s: TrajSample) = if (aWasPlayer1) s.planets2 else s.planets1
    fun aShips(s: TrajSample) = if (aWasPlayer1) s.ships1 else s.ships2
    fun bShips(s: TrajSample) = if (aWasPlayer1) s.ships2 else s.ships1
    fun aGrowth(s: TrajSample) = if (aWasPlayer1) s.growth1 else s.growth2
    fun bGrowth(s: TrajSample) = if (aWasPlayer1) s.growth2 else s.growth1

    /** One tab-separated line; `traj` is a compact `tick:pA:pB:sA:sB:gA:gB` list. */
    fun toLine(): String {
        val t = traj.joinToString(";") { s ->
            "%d:%d:%d:%.0f:%.0f:%.3f:%.3f".format(
                s.tick, aPlanets(s), bPlanets(s), aShips(s), bShips(s), aGrowth(s), bGrowth(s)
            )
        }
        return listOf(
            label, opponent, masterSeed.toString(), pairIndex.toString(), swapIndex.toString(),
            if (aWasPlayer1) "P1" else "P2",
            params.numPlanets.toString(),
            "%.4f".format(params.transporterSpeed),
            "%.4f".format(params.initialNeutralRatio),
            params.maxTicks.toString(),
            winner.toString(), if (aWon) "1" else "0", ticks.toString(),
            "%.1f".format(finalShipsA), "%.1f".format(finalShipsB),
            finalPlanetsA.toString(), finalPlanetsB.toString(),
            statsA.moves.toString(), statsA.doNothing.toString(), statsA.illegal.toString(),
            statsA.launches.toString(), statsA.toNeutral.toString(), statsA.toEnemy.toString(),
            statsA.toOwn.toString(), "%.0f".format(statsA.shipsLaunched),
            statsA.freeSourceTicks.toString(), statsA.idleWithSource.toString(),
            statsA.lockedOutTicks.toString(), statsA.firstLaunchTick.toString(),
            statsA.offensiveArrivals.toString(), statsA.offensiveArrivalsWon.toString(),
            "%.0f".format(statsA.shipsArrivedOffensive), "%.0f".format(statsA.shipsArrivedOffensiveLost),
            statsB.moves.toString(), statsB.doNothing.toString(), statsB.illegal.toString(),
            statsB.launches.toString(), statsB.toNeutral.toString(), statsB.toEnemy.toString(),
            statsB.toOwn.toString(), "%.0f".format(statsB.shipsLaunched),
            statsB.freeSourceTicks.toString(), statsB.idleWithSource.toString(),
            statsB.lockedOutTicks.toString(), statsB.firstLaunchTick.toString(),
            statsB.offensiveArrivals.toString(), statsB.offensiveArrivalsWon.toString(),
            "%.0f".format(statsB.shipsArrivedOffensive), "%.0f".format(statsB.shipsArrivedOffensiveLost),
            t,
        ).joinToString("\t")
    }

    companion object {
        val HEADER: String = listOf(
            "label", "opponent", "masterSeed", "pair", "swap", "seat",
            "numPlanets", "transporterSpeed", "neutralRatio", "maxTicks",
            "winner", "aWon", "ticks", "finalShipsA", "finalShipsB", "finalPlanetsA", "finalPlanetsB",
            "aMoves", "aDoNothing", "aIllegal", "aLaunches", "aToNeutral", "aToEnemy", "aToOwn",
            "aShipsLaunched", "aFreeSourceTicks", "aIdleWithSource", "aLockedOutTicks", "aFirstLaunch",
            "aOffArrivals", "aOffArrivalsWon", "aOffShips", "aOffShipsLost",
            "bMoves", "bDoNothing", "bIllegal", "bLaunches", "bToNeutral", "bToEnemy", "bToOwn",
            "bShipsLaunched", "bFreeSourceTicks", "bIdleWithSource", "bLockedOutTicks", "bFirstLaunch",
            "bOffArrivals", "bOffArrivalsWon", "bOffShips", "bOffShipsLost",
            "traj",
        ).joinToString("\t")
    }
}

object ForensicRunner {

    /**
     * Reproduces the map/params of a given (masterSeed, pairIndex) exactly as MatchRunner does,
     * so a record can be replayed from its provenance fields alone.
     */
    fun mapFor(masterSeed: Long, pairIndex: Int, baseGameParams: GameParams?): Pair<GameParams, GameState> {
        val seed = deriveSeed(masterSeed, pairIndex)
        val params = (baseGameParams ?: GameParamGenerator.randomParams(seed)).copy(newMapEachRun = false)
        return params to GameStateFactory(params, seed).createGame()
    }

    private fun statsFor(state: GameState, who: Player, action: Action, st: ActionStats) {
        st.moves++
        var free = false
        for (p in state.planets) {
            if (p.owner == who && p.transporter == null && p.nShips > 0.0) { free = true; break }
        }
        if (free) st.freeSourceTicks++ else st.lockedOutTicks++

        if (action == Action.DO_NOTHING || action.sourcePlanetId < 0) {
            st.doNothing++
            if (free) st.idleWithSource++
            return
        }
        val src = state.planets.getOrNull(action.sourcePlanetId)
        val dst = state.planets.getOrNull(action.destinationPlanetId)
        if (src == null || dst == null ||
            src.transporter != null || src.owner != who || src.nShips < action.numShips
        ) {
            st.illegal++
            if (free) st.idleWithSource++
            return
        }
        st.launches++
        st.shipsLaunched += action.numShips
        if (st.firstLaunchTick < 0) st.firstLaunchTick = state.gameTick
        when (dst.owner) {
            Player.Neutral -> st.toNeutral++
            who -> st.toOwn++
            else -> st.toEnemy++
        }
    }

    private fun sample(model: ForwardModel): TrajSample {
        var p1 = 0; var p2 = 0
        var s1 = 0.0; var s2 = 0.0
        var g1 = 0.0; var g2 = 0.0
        var t1 = 0.0; var t2 = 0.0
        for (p in model.state.planets) {
            when (p.owner) {
                Player.Player1 -> { p1++; s1 += p.nShips; g1 += p.growthRate }
                Player.Player2 -> { p2++; s2 += p.nShips; g2 += p.growthRate }
                else -> {}
            }
            val t = p.transporter
            if (t != null) {
                if (t.owner == Player.Player1) t1 += t.nShips else if (t.owner == Player.Player2) t2 += t.nShips
            }
        }
        return TrajSample(model.state.gameTick, p1, p2, s1, s2, g1, g2, t1, t2)
    }

    /**
     * Behaviourally identical to GameRunner.runGame() on a fixed map, with instrumentation.
     * Returns (finalModel, statsP1, statsP2, trajectory).
     */
    fun playTraced(
        params: GameParams,
        map: GameState,
        p1: PlanetWarsAgent,
        p2: PlanetWarsAgent,
        sampleEvery: Int,
    ): Quad {
        val model = ForwardModel(map.deepCopy(), params)
        p1.prepareToPlayAs(Player.Player1, params)
        p2.prepareToPlayAs(Player.Player2, params)
        val st1 = ActionStats()
        val st2 = ActionStats()
        val traj = ArrayList<TrajSample>()
        traj.add(sample(model))
        val n = map.planets.size
        val inFlightOwner = arrayOfNulls<Player>(n)
        val inFlightDest = IntArray(n) { -1 }
        val inFlightShips = DoubleArray(n)
        val inFlightWasOurs = BooleanArray(n)
        while (!model.isTerminal()) {
            val view = model.state.deepCopy()
            val a1 = try { p1.getAction(view) } catch (t: Throwable) { Action.doNothing() }
            val view2 = model.state.deepCopy()
            val a2 = try { p2.getAction(view2) } catch (t: Throwable) { Action.doNothing() }
            statsFor(model.state, Player.Player1, a1, st1)
            statsFor(model.state, Player.Player2, a2, st2)
            // snapshot every transporter before the step, plus whether its destination already
            // belonged to its owner (a reinforcement) or not (an offensive fleet)
            for (i in 0 until n) {
                val t = model.state.planets[i].transporter
                if (t == null) { inFlightDest[i] = -1; inFlightOwner[i] = null } else {
                    inFlightOwner[i] = t.owner
                    inFlightDest[i] = t.destinationIndex
                    inFlightShips[i] = t.nShips
                    inFlightWasOurs[i] = model.state.planets[t.destinationIndex].owner == t.owner
                }
            }
            model.step(mapOf(Player.Player1 to a1, Player.Player2 to a2))
            // a transporter that has gone away since the snapshot has landed
            for (i in 0 until n) {
                val d = inFlightDest[i]
                if (d < 0 || model.state.planets[i].transporter != null) continue
                if (inFlightWasOurs[i]) continue                 // reinforcement, not an attack
                val owner = inFlightOwner[i] ?: continue
                val st = if (owner == Player.Player1) st1 else st2
                st.offensiveArrivals++
                st.shipsArrivedOffensive += inFlightShips[i]
                if (model.state.planets[d].owner == owner) st.offensiveArrivalsWon++
                else st.shipsArrivedOffensiveLost += inFlightShips[i]
            }
            if (model.state.gameTick % sampleEvery == 0) traj.add(sample(model))
        }
        traj.add(sample(model))
        return Quad(model, st1, st2, traj)
    }

    class Quad(
        val model: ForwardModel,
        val st1: ActionStats,
        val st2: ActionStats,
        val traj: List<TrajSample>,
    )

    /** One mirrored pair, fully recorded. */
    fun playPairTraced(
        label: String,
        opponent: String,
        pairIndex: Int,
        factoryA: AgentFactory,
        factoryB: AgentFactory,
        masterSeed: Long,
        baseGameParams: GameParams?,
        sampleEvery: Int = 25,
    ): List<GameRecord> {
        val (params, map) = mapFor(masterSeed, pairIndex, baseGameParams)
        val out = ArrayList<GameRecord>(2)
        for (swap in 0..1) {
            val aIsP1 = swap == 0
            val agA = factoryA()
            val agB = factoryB()
            val q = if (aIsP1) playTraced(params, map, agA, agB, sampleEvery)
            else playTraced(params, map, agB, agA, sampleEvery)
            val winner = q.model.getLeader()
            val aWon = if (aIsP1) winner == Player.Player1 else winner == Player.Player2
            val sA = if (aIsP1) q.st1 else q.st2
            val sB = if (aIsP1) q.st2 else q.st1
            val shipsA = q.model.getShips(if (aIsP1) Player.Player1 else Player.Player2)
            val shipsB = q.model.getShips(if (aIsP1) Player.Player2 else Player.Player1)
            val last = q.traj.last()
            out.add(
                GameRecord(
                    label = label, opponent = opponent, masterSeed = masterSeed,
                    pairIndex = pairIndex, swapIndex = swap, aWasPlayer1 = aIsP1,
                    params = params, winner = winner, aWon = aWon,
                    ticks = q.model.state.gameTick,
                    finalShipsA = shipsA, finalShipsB = shipsB,
                    finalPlanetsA = if (aIsP1) last.planets1 else last.planets2,
                    finalPlanetsB = if (aIsP1) last.planets2 else last.planets1,
                    statsA = sA, statsB = sB, traj = q.traj,
                )
            )
        }
        return out
    }
}
