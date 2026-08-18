package ours.sparring

import games.planetwars.agents.Action
import games.planetwars.agents.PlanetWarsPlayer
import games.planetwars.core.GameParams
import games.planetwars.core.GameState
import games.planetwars.core.Player
import ours.FastSim
import kotlin.math.max

/*
 * ours.sparring.AntiReplicaAgent
 *
 * A RECONSTRUCTION of the competition rival "anti-1" (Team Anti, University of Pretoria -
 * winner of IEEE WCCI 2026 Planet Wars, rank 4 on the live CoG 2026 board). THIS IS NOT THEIR
 * CODE. Their repository is private; the only public artefact is their slide deck, which
 * describes the architecture in prose but ships no source, no weights and no thresholds. What
 * follows is our best-faith rebuild from that description, written from scratch against this
 * repo's own FastSim. Treat every number in it as OUR guess, not as intel: a loss to this agent
 * says something about the described ARCHITECTURE, not about the real anti-1.
 *
 * FOR LOCAL TESTING ONLY - a calibration opponent, never submitted to the league.
 *
 * ---------------------------------------------------------------------------------------
 * SPECIFIED by the slides (quoted), and how each line is realised here
 * ---------------------------------------------------------------------------------------
 *   "Generates candidate fleet dispatches, each constrained by a per-planet survival
 *    calculation, ranks them with a multi-factor heuristic, then validates the top candidates
 *    through forward simulation within a fixed 45ms budget."
 *      -> [generateCandidates] enumerates one-fleet dispatches; [computeThreats] is the
 *         per-planet survival calculation that caps what each source may send; [rank] is the
 *         multi-factor heuristic; [getAction]'s second half forward-simulates the top
 *         [topCandidates] and picks by simulated score, not by heuristic score.
 *
 *   "Simulation horizon is extended dynamically, with the top candidates receiving deeper
 *    rollouts if the time budget allows."
 *      -> the elimination-round loop in [getAction]: every surviving candidate is rolled to the
 *         SAME depth in a round, the bottom half is dropped, the rest are continued from their
 *         saved snapshot. So depth grows only for candidates that are still contenders.
 *
 *   "Detects incoming enemy fleets and reinforces at-risk planets, abandoning those that
 *    cannot be defended."
 *      -> [computeThreats] nets inbound fleets per planet. A planet that can hold reserves
 *         exactly the ships it needs; a planet that cannot hold is marked `doomed`, its reserve
 *         drops to zero (abandonment) and it becomes a reinforcement TARGET whose deficit any
 *         other planet may try to cover.
 *
 *   "Targets neutral planets weighted by growth rate, proximity, and strategic position."
 *      -> the three positive terms of [rank]: growth x ticks-we-would-hold-it, a travel-time
 *         penalty, and a static per-map centrality score [position].
 *
 *   "a careful agent at the beginning of a game, building a lead, sacrificing where necessary
 *    or causing maximum damage with doomed troops, and once it has established a lead it
 *    aggressively attacks."
 *      -> [aggressive] is a pure lead test (no clock, no tick threshold - at tick 0 the lead
 *         ratio is ~1.0, so "careful at the beginning" falls out of the same rule). Cautious
 *         discounts enemy targets and favours defence; aggressive discounts neutrals instead.
 *         "Maximum damage with doomed troops" is the `doomed` branch of [generateCandidates]:
 *         an abandoned planet is allowed to throw its whole garrison at a target it cannot
 *         actually capture, because killing defenders is still worth more than dying at home.
 *
 *   Stated limitation: their forward model assumes STATIC opponent moves.
 *      -> reproduced exactly. Rollouts pass a do-nothing action for the opponent on every tick
 *         ([FastSim.stepAs] with a negative source). No opponent model of any kind is present,
 *         deliberately - adding one would make this a different agent from the one described.
 *
 * ---------------------------------------------------------------------------------------
 * NOT specified - our filling-in, all exposed as constructor defaults so they are visible
 * ---------------------------------------------------------------------------------------
 *   - THE BUDGET UNIT. The slides say 45ms. A wall clock makes every result on a shared
 *     machine a function of what else is running, so - exactly as [ours.sparring.sebba14
 *     .Sebba14ChampionAgent] (`fixedSims`) and [ours.sparring.planetwarriorv2
 *     .PlanetWarriorV2Agent] (`fixedEvals`) already do - the budget here is a COUNT:
 *     [fixedEvals] forward-simulated ticks per move. 1200 ticks at [baseRolloutTicks] = 30 is
 *     ~40 candidate rollouts a move, which is the order of magnitude 45ms of forward
 *     simulation buys. It is NOT the same unit as sebba/warrior's 1200 (theirs is ~80-150
 *     ticks per unit), so do not read "both at 1200" as "equal compute".
 *   - The rollout structure itself. "Forward simulation" does not say what either side does
 *     after the dispatch tick; we play the dispatch and then let the position run with both
 *     sides idle, which is the standard one-ply-plus-playout reading and is consistent with
 *     their static-opponent admission.
 *   - Leaf evaluation. Not described at all. We use [FastSim.evaluate] with growth weighted by
 *     the ticks actually left in the game, i.e. a planet is worth the ships it will still
 *     produce - the same convention ours/RheaAgent.kt uses for `gwEff`.
 *   - [topCandidates], [baseRolloutTicks], [extendRolloutTicks], [maxRolloutTicks], every `w*`
 *     heuristic weight, both phase biases, [leadThreshold], the attack/defence margins.
 *   - "Strategic position" is read as map centrality ([position]): a planet whose mean distance
 *     to every other planet is small is a better base than one in a corner. Their slides do not
 *     define the term.
 *   - The survival calculation nets ALL inbound fleets at the LAST arrival tick rather than
 *     resolving them in order. That is the cheap conservative reading; this repo's exact
 *     projection (ours/sparring/necrozma/NecrozmaAgent.kt `project`) is deliberately NOT used,
 *     because a "per-planet survival calculation" in a slide is not an exact projection and
 *     giving the replica machinery the original does not claim would flatter it.
 *
 * These parameters are NOT tuned. They were picked once for plausible scale and left alone, so
 * that this agent stays a reconstruction rather than drifting into a locally-optimised opponent
 * that happens to share a name with anti-1.
 */
class AntiReplicaAgent(
    /**
     * Forward-simulated ticks a move may spend, summed over every candidate rollout. Count, not
     * clock - see the file header. One "eval" is one [FastSim.step].
     */
    val fixedEvals: Int = 1200,
    /** how many heuristically-ranked candidates get forward-simulated at all */
    val topCandidates: Int = 12,
    /** depth of the first (all-candidates) rollout round */
    val baseRolloutTicks: Int = 30,
    /** extra depth granted to the survivors of each elimination round */
    val extendRolloutTicks: Int = 30,
    /** hard cap on rollout depth, so a two-horse race cannot eat the whole budget on one line */
    val maxRolloutTicks: Int = 300,
    /** ships sent beyond the projected defence, so an attack that lands is an attack that takes */
    val attackMargin: Double = 1.0,
    /** ships held back beyond the projected assault, same idea from the defender's side */
    val defenceMargin: Double = 1.0,
    /** an unthreatened planet still keeps this many ships, so it is never taken by a stray 1-ship fleet */
    val minGarrison: Double = 1.0,
    /** value of one ship-per-tick of growth we would own for the rest of the game */
    val wGrowth: Double = 1.0,
    /** extra credit for growth taken OFF the opponent, on top of the growth we gain */
    val wDenial: Double = 1.0,
    /** penalty per ship committed - the efficiency term */
    val wCost: Double = 1.0,
    /** penalty per tick in flight - ships in transit defend nothing and can be pre-empted */
    val wDistance: Double = 0.5,
    /** weight on static map centrality; ~40 against a 30-150 point growth payoff is a tiebreaker */
    val wPosition: Double = 40.0,
    /** holding a planet is worth more than its growth alone: we also keep its garrison and deny a base */
    val defencePriority: Double = 1.5,
    /** while behind or level, enemy planets are discounted - build the lead off neutrals first */
    val cautiousEnemyBias: Double = 0.6,
    /** once ahead, neutrals are discounted instead, which is what turns the agent aggressive */
    val aggressiveNeutralBias: Double = 0.8,
    /** strength ratio at which "building a lead" becomes "attacking with it" */
    val leadThreshold: Double = 1.15,
    /** leaf eval: flat bonus per planet owned, on top of ships and growth */
    val leafPlanetWeight: Double = 5.0,
    /** leaf eval: credit for ships still in flight at the leaf (FastSim drops ones that cannot land) */
    val leafTransitWeight: Double = 1.0,
) : PlanetWarsPlayer() {

    override fun getAgentType(): String =
        "AntiReplica[$fixedEvals] (reconstruction of anti-1 from published slides - NOT their code)"

    override fun prepareToPlayAs(player: Player, params: GameParams, opponent: String?): String {
        super.prepareToPlayAs(player, params, opponent)
        sim = null   // new game, possibly a new map: force the per-map precomputation to rerun
        return getAgentType()
    }

    // ---- per-map scratch, rebuilt only when the map changes -------------------------------

    private var sim: FastSim? = null
    private var root: FastSim.Snapshot? = null

    /** static map centrality in [0, 1]: 1 = closest on average to every other planet */
    private var position = DoubleArray(0)

    // per-move threat picture (see computeThreats)
    private var enemyInc = DoubleArray(0)
    private var myInc = DoubleArray(0)
    private var threatEta = IntArray(0)
    private var reserve = DoubleArray(0)
    private var deficit = DoubleArray(0)
    private var doomed = BooleanArray(0)

    // candidate pool: one entry per (source, target) dispatch that survived the survival filter
    private var cSrc = IntArray(0)
    private var cDst = IntArray(0)
    private var cNum = DoubleArray(0)
    private var cRank = DoubleArray(0)
    private var cSim = DoubleArray(0)

    /** one saved rollout position per simulated candidate, so a rollout can be RESUMED deeper */
    private var cSnap: Array<FastSim.Snapshot> = emptyArray()

    private fun ensureSim(gs: GameState): FastSim {
        val cur = sim
        if (cur != null && cur.n == gs.planets.size && sameMap(cur, gs)) return cur
        val fresh = FastSim(gs, params)
        val n = fresh.n
        sim = fresh
        root = fresh.newSnapshot()
        enemyInc = DoubleArray(n); myInc = DoubleArray(n); threatEta = IntArray(n)
        reserve = DoubleArray(n); deficit = DoubleArray(n); doomed = BooleanArray(n)
        // n*n dispatches plus the do-nothing candidate, which is always in the pool so that
        // "hold everything this tick" can win the forward-simulation comparison outright.
        val cap = n * n + 1
        cSrc = IntArray(cap); cDst = IntArray(cap); cNum = DoubleArray(cap)
        cRank = DoubleArray(cap); cSim = DoubleArray(cap)
        cSnap = Array(topCandidates + 1) { fresh.newSnapshot() }
        computePosition(fresh)
        return fresh
    }

    private fun sameMap(s: FastSim, gs: GameState): Boolean {
        for (i in 0 until s.n) {
            val p = gs.planets[i]
            if (s.posX[i] != p.position.x || s.posY[i] != p.position.y || s.radius[i] != p.radius) return false
        }
        return true
    }

    /**
     * "Strategic position", read as centrality. A planet with a low mean distance to the rest of
     * the map projects force in more directions and is harder to cut off, so it is worth more
     * than its growth rate alone says. Purely static, so it is computed once per map.
     */
    private fun computePosition(s: FastSim) {
        val n = s.n
        position = DoubleArray(n)
        if (n < 2) return
        var lo = Double.MAX_VALUE
        var hi = -Double.MAX_VALUE
        for (j in 0 until n) {
            var sum = 0.0
            for (k in 0 until n) sum += s.dist[j * n + k]
            val mean = sum / (n - 1)
            position[j] = mean
            if (mean < lo) lo = mean
            if (mean > hi) hi = mean
        }
        val span = hi - lo
        for (j in 0 until n) position[j] = if (span <= 0.0) 0.5 else 1.0 - (position[j] - lo) / span
    }

    // ---- the move ------------------------------------------------------------------------

    override fun getAction(gameState: GameState): Action {
        val s = ensureSim(gameState)
        s.loadState(gameState)
        val rt = root!!
        s.save(rt)

        val me = FastSim.playerCode(player)
        val opp = 3 - me
        val n = s.n

        computeThreats(s, me, opp, n)
        val aggressive = hasLead(s, me, opp)
        val nc = generateCandidates(s, me, opp, n, aggressive)
        if (nc == 0) return Action.doNothing()

        // ---- validation: forward-simulate the best-ranked candidates -----------------------
        // The heuristic decides WHAT is worth simulating; the simulation decides what is played.
        val k = minOf(topCandidates, nc)
        selectTop(nc, k)

        var budget = fixedEvals
        val live = ArrayList<Int>(k + 1)

        // Slot 0 is the pinned do-nothing candidate, so it rides along in the same rounds as the
        // dispatches, at the same depth, and is compared on exactly the same footing. Candidate c
        // owns snapshot slot c, because this loop fills them in order and never skips.
        var depth = baseRolloutTicks
        for (c in 0 until k) {
            if (budget < baseRolloutTicks) break
            s.restore(rt)
            s.stepAs(me, cSrc[c], cDst[c], cNum[c], -1, -1, 0.0)  // opponent static - see header
            budget -= 1 + advance(s, baseRolloutTicks - 1)
            s.save(cSnap[c])
            cSim[c] = leafEval(s, me)
            live.add(c)
        }
        // If not even one base rollout fitted, fall back to the heuristic's own pick: an agent
        // that stalls because it ran out of budget is worse than one that trusts its ranking, and
        // the ranking is the same object the search was going to start from.
        if (live.isEmpty()) return actionOf(if (nc > 1) 1 else 0)

        live.sortByDescending { cSim[it] }

        // ---- adaptive depth: survivors get rolled deeper, losers are already out -------------
        while (live.size > 1 && depth < maxRolloutTicks) {
            val keep = max(2, live.size / 2)
            while (live.size > keep) live.removeAt(live.size - 1)
            val ext = minOf(extendRolloutTicks, maxRolloutTicks - depth)
            if (budget < ext * live.size) break
            for (c in live) {
                s.restore(cSnap[c])
                budget -= advance(s, ext)
                s.save(cSnap[c])
                cSim[c] = leafEval(s, me)
            }
            depth += ext
            // Scores from different depths are not comparable (the growth term alone moves with
            // depth), so the ranking is only ever re-read after every survivor has been extended.
            live.sortByDescending { cSim[it] }
        }

        return actionOf(live[0])
    }

    private fun actionOf(c: Int): Action =
        if (cSrc[c] < 0) Action.doNothing() else Action(player, cSrc[c], cDst[c], cNum[c])

    /** Runs the position on with BOTH sides idle. Returns the ticks actually simulated. */
    private fun advance(s: FastSim, ticks: Int): Int {
        var spent = 0
        while (spent < ticks && !s.isTerminal()) {
            s.step(-1, -1, 0.0, -1, -1, 0.0)
            spent++
        }
        return spent
    }

    /**
     * Growth is worth the ships it will still produce before the game ends, which is why the
     * growth weight is the tick count left rather than a constant: a 0.1-growth planet taken at
     * tick 100 is worth ~190 ships, the same planet taken at tick 1900 is worth ~10.
     */
    private fun leafEval(s: FastSim, me: Int): Double {
        val ticksLeft = (params.maxTicks - s.tick).coerceAtLeast(0).toDouble()
        return s.evaluate(me, ticksLeft, leafPlanetWeight, leafTransitWeight)
    }

    // ---- threat response / the per-planet survival calculation ----------------------------

    /**
     * Net every fleet in flight onto its destination and decide, for each planet we own, how many
     * ships are not free to leave.
     *
     * Fleets are netted at the LAST inbound arrival tick rather than resolved in arrival order -
     * a deliberately cheap reading of "survival calculation" (see the file header). It is
     * conservative for the defender in the common case, which is the right way to be wrong here:
     * over-reserving costs tempo, under-reserving costs the planet.
     */
    private fun computeThreats(s: FastSim, me: Int, opp: Int, n: Int) {
        java.util.Arrays.fill(enemyInc, 0.0)
        java.util.Arrays.fill(myInc, 0.0)
        java.util.Arrays.fill(threatEta, 0)
        java.util.Arrays.fill(deficit, 0.0)
        java.util.Arrays.fill(doomed, false)

        for (i in 0 until n) {
            val d = s.tDest[i]
            if (d < 0) continue
            if (s.tOwner[i] == opp) {
                enemyInc[d] += s.tShips[i]
                if (s.tRemain[i] > threatEta[d]) threatEta[d] = s.tRemain[i]
            } else if (s.tOwner[i] == me) {
                myInc[d] += s.tShips[i]
            }
        }

        for (j in 0 until n) {
            if (s.owner[j] != me) { reserve[j] = 0.0; continue }
            if (enemyInc[j] <= 0.0) { reserve[j] = minGarrison; continue }
            // ships that must still be sitting here when the wave lands
            val needHome = enemyInc[j] - s.growth[j] * threatEta[j] - myInc[j] + defenceMargin
            if (needHome > s.ships[j]) {
                // cannot be held from its own garrison: abandon it. Reserving nothing is what
                // makes the "sacrifice / maximum damage with doomed troops" candidates legal.
                reserve[j] = 0.0
                deficit[j] = needHome - s.ships[j]
                doomed[j] = true
            } else {
                reserve[j] = max(minGarrison, needHome)
            }
        }
    }

    /**
     * Lead test. Strength is garrison + in-flight ships plus the ships our growth will still
     * produce, i.e. the same currency the leaf evaluation uses, so "ahead" means ahead on the
     * quantity the search is actually maximising.
     */
    private fun hasLead(s: FastSim, me: Int, opp: Int): Boolean {
        val ticksLeft = (params.maxTicks - s.tick).coerceAtLeast(0).toDouble()
        val mine = s.totalShips(me) + s.growthOwned(me) * ticksLeft
        val theirs = s.totalShips(opp) + s.growthOwned(opp) * ticksLeft
        if (theirs <= 0.0) return true
        return mine >= leadThreshold * theirs
    }

    // ---- candidate generation + ranking ----------------------------------------------------

    /** Fills the candidate arrays and returns how many there are. Index 0 is always do-nothing. */
    private fun generateCandidates(s: FastSim, me: Int, opp: Int, n: Int, aggressive: Boolean): Int {
        var nc = 0
        cSrc[nc] = -1; cDst[nc] = -1; cNum[nc] = 0.0; cRank[nc] = 0.0; nc++

        for (i in 0 until n) {
            if (s.owner[i] != me || s.tDest[i] >= 0) continue
            val avail = s.ships[i] - reserve[i]
            if (avail < 1.0) continue
            for (j in 0 until n) {
                if (j == i) continue
                if (!s.landsInTime(i, j)) continue      // a fleet that cannot land is ships thrown away
                val eta = s.arriveTicks[i * n + j]
                val owner = s.owner[j]

                val num: Double
                if (owner == me) {
                    // reinforcement, and only for a planet that is actually about to fall - this
                    // agent has no notion of shuffling ships around for position.
                    if (!doomed[j] || deficit[j] <= 0.0) continue
                    if (eta > threatEta[j]) continue     // would arrive after the planet is gone
                    val need = deficit[j] + defenceMargin
                    if (need > avail) continue
                    num = need
                } else {
                    // Projected defence at the moment we land. Neutrals do not grow; enemy planets
                    // do. Fleets already committed by either side are netted in, which is what
                    // stops the agent piling a second fleet onto a planet it has already taken.
                    val grown = if (owner == FastSim.NEUTRAL) 0.0 else s.growth[j] * eta
                    val def = s.ships[j] + grown + enemyInc[j] - myInc[j]
                    val need = max(def + 1.0 + attackMargin, 1.0)
                    num = when {
                        need <= avail -> need
                        // Doomed source: these ships are lost anyway. Send the lot even though it
                        // cannot capture - killing defenders is strictly better than dying at home.
                        doomed[i] -> avail
                        else -> continue
                    }
                }
                if (num < 1.0 || num > s.ships[i]) continue

                cSrc[nc] = i; cDst[nc] = j; cNum[nc] = num
                cRank[nc] = rank(s, me, opp, i, j, eta, num, aggressive)
                nc++
            }
        }
        return nc
    }

    /**
     * The multi-factor heuristic. Its only job is to decide which dispatches deserve a rollout,
     * so it is deliberately coarse: growth payoff over the time we would hold the planet, denial
     * of that same growth when the planet is theirs, minus what the fleet costs and how long it
     * spends in transit, plus static position. The phase bias is where "careful, then aggressive"
     * lives - it scales the payoff only, so it cannot flip the sign of a bad candidate.
     */
    private fun rank(
        s: FastSim, me: Int, opp: Int, src: Int, dst: Int, eta: Int, num: Double, aggressive: Boolean
    ): Double {
        val hold = (params.maxTicks - (s.tick + eta)).coerceAtLeast(0).toDouble()
        val owner = s.owner[dst]
        var payoff = wGrowth * s.growth[dst] * hold
        if (owner == opp) payoff += wDenial * s.growth[dst] * hold
        val bias = when {
            owner == me -> defencePriority * (if (aggressive) 0.8 else 1.2)
            owner == opp -> if (aggressive) 1.0 else cautiousEnemyBias
            else -> if (aggressive) aggressiveNeutralBias else 1.0
        }
        return payoff * bias + wPosition * position[dst] - wCost * num - wDistance * eta
    }

    /**
     * Partial selection sort of the best dispatches by [cRank] into slots 1..k-1. O(k*nc) with
     * k ~ 12 beats sorting the whole n^2 pool, and unlike a full sort it allocates nothing.
     * Slot 0 is skipped on purpose: it holds the do-nothing candidate, which must always reach
     * the forward-simulation stage rather than be ranked out of it.
     */
    private fun selectTop(nc: Int, k: Int) {
        for (a in 1 until k) {
            var best = a
            for (b in a + 1 until nc) if (cRank[b] > cRank[best]) best = b
            if (best != a) {
                var ti = cSrc[a]; cSrc[a] = cSrc[best]; cSrc[best] = ti
                ti = cDst[a]; cDst[a] = cDst[best]; cDst[best] = ti
                var td = cNum[a]; cNum[a] = cNum[best]; cNum[best] = td
                td = cRank[a]; cRank[a] = cRank[best]; cRank[best] = td
            }
        }
    }
}
