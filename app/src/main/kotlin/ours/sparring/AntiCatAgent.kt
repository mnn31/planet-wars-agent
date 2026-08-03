package ours.sparring

import games.planetwars.agents.Action
import games.planetwars.agents.PlanetWarsAgent
import games.planetwars.agents.PlanetWarsPlayer
import games.planetwars.core.GameParams
import games.planetwars.core.GameState
import games.planetwars.core.Player
import ours.FastSim

/*
 * ours.sparring.AntiCatAgent - a deliberate counter-agent to OUR OWN agent (Incineroar).
 *
 * This is the local stand-in for what anti-1's author is assumed to have done (intel.md B.1):
 * watch a rival's league games, work out what its plans silently assume, and build something
 * that makes those assumptions false. It is allowed to know exactly which agent it is playing;
 * that is the entire point. Every exploit below is read straight out of ours/RheaAgent.kt.
 *
 * The four assumptions it attacks:
 *
 * E1. "The defender will not react."  Incineroar runs `oppModel = "none"` - every rollout
 *     simulates the opponent doing NOTHING for horizon+tail = 202 ticks. Its cheapest and
 *     therefore most-selected attack decode is FRACS = -1.0, "just enough", which sizes a
 *     fleet at exactly `defence-at-arrival + 1` with zero allowance for reinforcement. Adding
 *     two ships to the target after the fleet is committed destroys the entire fleet for a
 *     trivial cost. AntiCat computes the deficit exactly - it shares FastSim's arrival table
 *     with the agent it is countering - and reinforces, but ONLY when the reinforcement costs
 *     fewer ships than the attack it kills. That favourability test is the whole trick: a
 *     blanket defender just bleeds out, which is why PassivePuncher loses 100-0.
 *
 * E2. "The target cannot be reinforced."  Symmetrically, AntiCat sizes its own attacks at
 *     defence + margin + an allowance for the largest single reinforcement the defender could
 *     still land before arrival, so Incineroar's own `reinforce` gene cannot save the planet
 *     cheaply.
 *
 * E3. "A planet whose transporter is out can still answer."  One transporter per planet
 *     (ForwardModel.applyActions) means a planet that has just launched cannot launch again
 *     until arrival: it cannot save itself, and if it emptied itself it is nearly free.
 *
 * E4. "Every capture is worth making."  The winner is decided by total garrison ships
 *     (ForwardModel.getLeader), so a capture costing more ships than the planet will produce
 *     before maxTicks is a losing trade that still looks like progress. Incineroar's
 *     evaluation, whose growth term is `growthFactor x ticksLeftAfterHorizon` (~1798 x
 *     growthRate at tick 0, against a ship worth 1), is by construction very willing to pay.
 *
 * Two strengths of exploiter are available:
 *   - [base] == null: a standalone heuristic. Cheap, but it is a one-ply agent fighting a
 *     2400-rollout search, so it measures the exploits only in isolation.
 *   - [base] != null: a HYBRID. A full-strength RHEA search proposes the move and AntiCat
 *     overrides/upgrades it. That is the realistic threat model - a peer-strength search PLUS
 *     knowledge of our agent - and it is the configuration the patches are gated against.
 */
class AntiCatAgent(
    /** offensive proposal generator; null = use the built-in one-ply heuristic */
    private val base: PlanetWarsAgent? = null,
    /** E1: pre-empt the proposal with a favourable interception when one exists */
    val intercept: Boolean = true,
    /** E1: only reinforce when the ships we spend are fewer than the ships we destroy */
    val favourableOnly: Boolean = true,
    /** E1: ships sent beyond the bare deficit */
    val defenceMargin: Double = 2.0,
    /** E2: ships sent beyond the target's projected defence at arrival */
    val attackMargin: Double = 2.0,
    /** E2: fraction of the defender's best single reinforcement we budget for */
    val reinforceAllowance: Double = 1.0,
    /** E3: additive bonus (in "net ships" units) for a target whose transporter is in flight */
    val lockoutBonus: Double = 8.0,
    /** E4: refuse captures that cannot pay for themselves before maxTicks */
    val paybackGate: Boolean = true,
    /** hybrid only: raise an under-sized proposed attack to the safe size when affordable */
    val upgradeAttacks: Boolean = true,
    /** hybrid only: cancel a proposed attack that cannot be made safe */
    val vetoUnderpowered: Boolean = false,
    /**
     * ROUND 2, E5 — "let them pay for the neutral, then take it".
     *
     * When the opponent has a fleet of X ships inbound to a NEUTRAL planet holding G, that
     * planet becomes theirs at arrival with a garrison of only `X - G`. Their investment was X;
     * ours to take it afterwards is `X - G + growth x delay + 1`, which for the "just enough"
     * fleets Incineroar sends (section 16.2: mean 5.1 ships) is close to nothing. Incineroar
     * cannot see this coming, for the usual reason: its rollouts model us as absent, so a
     * neutral it is about to capture is scored as a permanent gain.
     *
     * This is the exploit that punishes the *expansion* half of its game, where E1 punishes the
     * attacking half.
     */
    val delayedSnipe: Boolean = false,
    /** minimum garrison a planet must hold to be used as an attack source */
    val minSourceShips: Double = 4.0,
    /** ships always left behind on an attacking source */
    val sourceReserve: Double = 1.0,
) : PlanetWarsPlayer() {

    private var sim: FastSim? = null

    /** ships inbound to planet i belonging to the opponent / to us */
    private var incOpp = DoubleArray(0)
    private var incMe = DoubleArray(0)
    /** latest arrival tick among opponent fleets inbound to planet i */
    private var oppEta = IntArray(0)

    // diagnostics, read by the exploit report
    var nIntercepts = 0
        private set
    var nUpgrades = 0
        private set
    var nVetoes = 0
        private set
    var nSnipes = 0
        private set

    override fun getAgentType(): String = if (base == null) "AntiCat" else "AntiCat+RHEA"

    override fun prepareToPlayAs(player: Player, params: GameParams, opponent: String?): String {
        super.prepareToPlayAs(player, params, opponent)
        sim = null
        base?.prepareToPlayAs(player, params, opponent)
        return getAgentType()
    }

    private fun ensureSim(gs: GameState): FastSim {
        val cur = sim
        if (cur != null && cur.n == gs.planets.size && sameMap(cur, gs)) return cur
        val fresh = FastSim(gs, params)
        sim = fresh
        incOpp = DoubleArray(fresh.n)
        incMe = DoubleArray(fresh.n)
        oppEta = IntArray(fresh.n)
        return fresh
    }

    private fun sameMap(s: FastSim, gs: GameState): Boolean {
        for (i in 0 until s.n) {
            val p = gs.planets[i]
            if (s.posX[i] != p.position.x || s.posY[i] != p.position.y || s.radius[i] != p.radius) return false
        }
        return true
    }

    override fun getAction(gameState: GameState): Action {
        val s = ensureSim(gameState)
        s.loadState(gameState)
        val me = FastSim.playerCode(player)
        val opp = 3 - me
        val n = s.n

        java.util.Arrays.fill(incOpp, 0.0)
        java.util.Arrays.fill(incMe, 0.0)
        java.util.Arrays.fill(oppEta, 0)
        for (i in 0 until n) {
            val d = s.tDest[i]
            if (d < 0) continue
            if (s.tOwner[i] == opp) {
                incOpp[d] += s.tShips[i]
                if (s.tRemain[i] > oppEta[d]) oppEta[d] = s.tRemain[i]
            } else if (s.tOwner[i] == me) {
                incMe[d] += s.tShips[i]
            }
        }

        // E1 takes priority over everything: it is the highest-value move on the board when it
        // is available, because it converts 2 ships into a whole enemy fleet.
        if (intercept) {
            val a = defend(s, me, n)
            if (a != null) { nIntercepts++; return a }
        }

        if (delayedSnipe) {
            val a = snipe(s, me, opp, n)
            if (a != null) { nSnipes++; return a }
        }

        val proposal = base?.getAction(gameState) ?: heuristicAttack(s, me, opp, n)
        return sanitise(proposal, s, me, opp, n)
    }

    // ------------------------------------------------------------------ E5

    /**
     * Find a planet the opponent is about to capture and take it off them just after they do.
     * Only fires when the capture is cheaper than what they spent on it, so it is always a
     * favourable trade in the same sense as [defend].
     */
    private fun snipe(s: FastSim, me: Int, opp: Int, n: Int): Action? {
        var bestSrc = -1
        var bestDst = -1
        var bestNum = 0.0
        var bestScore = 0.0
        for (j in 0 until n) {
            if (incOpp[j] <= 0.0) continue
            val t = oppEta[j]
            if (t <= 0) continue
            // what the planet will look like once their fleet lands
            val theirs: Double
            if (s.owner[j] == FastSim.NEUTRAL) {
                if (incOpp[j] <= s.ships[j]) continue        // their fleet bounces, nothing to take
                theirs = incOpp[j] - s.ships[j]
            } else if (s.owner[j] == opp) {
                theirs = s.ships[j] + s.growth[j] * t + incOpp[j]
            } else continue                                   // one of ours: that is defend()'s job
            for (i in 0 until n) {
                if (i == j || s.owner[i] != me || s.tDest[i] >= 0) continue
                if (incOpp[i] > 0.0) continue
                val eta = s.arriveTicks[i * n + j]
                if (eta >= FastSim.NEVER || eta <= t) continue // must land AFTER they commit
                if (s.tick + eta > params.maxTicks) continue
                val need = theirs + s.growth[j] * (eta - t) + 1.0 + attackMargin
                if (need > s.ships[i] - sourceReserve) continue
                // only worth it if we spend less than they just did
                if (need >= incOpp[j]) continue
                val remaining = params.maxTicks - (s.tick + eta)
                val score = (2.0 * s.growth[j] * remaining + incOpp[j] - need) / (eta + 8.0)
                if (score > bestScore) { bestScore = score; bestSrc = i; bestDst = j; bestNum = need }
            }
        }
        if (bestSrc < 0) return null
        return Action(player, bestSrc, bestDst, minOf(bestNum, s.ships[bestSrc]))
    }

    // ------------------------------------------------------------------ E1

    /**
     * Save the most valuable of our threatened planets, but only on a favourable trade.
     * Deliberately NOT a blanket defender: reinforcing into an overwhelming attack is exactly
     * how a reactive agent bleeds out, and leaving a high-growth planet deliberately thin is
     * also the cheapest way to get Incineroar's growth-dominated evaluation to commit a fleet
     * that can then be killed for two ships.
     */
    private fun defend(s: FastSim, me: Int, n: Int): Action? {
        var bestJ = -1
        var bestSrc = -1
        var bestNeed = 0.0
        var bestValue = 0.0
        val remainingAll = params.maxTicks - s.tick

        for (j in 0 until n) {
            if (s.owner[j] != me || incOpp[j] <= 0.0) continue
            val t = oppEta[j]
            val projected = s.ships[j] + s.growth[j] * t + incMe[j] - incOpp[j]
            if (projected >= 0.0) continue                      // survives unaided
            val need = -projected + defenceMargin
            if (favourableOnly && need >= incOpp[j]) continue    // costs more than it kills

            var src = -1
            var srcCost = Double.MAX_VALUE
            for (i in 0 until n) {
                if (i == j || s.owner[i] != me || s.tDest[i] >= 0) continue
                if (s.ships[i] < need + 1.0) continue
                // never strip a planet that is itself under threat
                if (incOpp[i] > 0.0 && s.ships[i] - need < incOpp[i]) continue
                val eta = s.arriveTicks[i * n + j]
                if (eta >= FastSim.NEVER || eta > t) continue
                // prefer the smallest adequate garrison: keeps the big planets free for offence
                if (s.ships[i] < srcCost) { srcCost = s.ships[i]; src = i }
            }
            if (src < 0) continue

            val value = incOpp[j] + s.growth[j] * remainingAll - need
            if (value > bestValue) { bestValue = value; bestJ = j; bestSrc = src; bestNeed = need }
        }
        if (bestJ < 0) return null
        val num = minOf(bestNeed, s.ships[bestSrc])
        if (num <= 0.0) return null
        return Action(player, bestSrc, bestJ, num)
    }

    // ------------------------------------------------------------ E2/E3/E4

    /** Projected garrison of planet [j] at the moment a fleet launched now would land. */
    private fun defenceAtArrival(s: FastSim, me: Int, opp: Int, j: Int, eta: Int): Double {
        val d = if (s.owner[j] == opp) s.ships[j] + s.growth[j] * eta + incOpp[j] - incMe[j]
        else s.ships[j] + incOpp[j] - incMe[j]
        return if (d < 0.0) 0.0 else d
    }

    /** Largest single reinforcement the opponent could still land on [j] within [eta] ticks. */
    private fun bestReinforcement(s: FastSim, opp: Int, j: Int, eta: Int, n: Int): Double {
        var best = 0.0
        for (k in 0 until n) {
            if (k == j || s.owner[k] != opp || s.tDest[k] >= 0) continue
            val t = s.arriveTicks[k * n + j]
            if (t >= FastSim.NEVER || t > eta) continue
            val v = s.ships[k] + s.growth[k] * t - 1.0
            if (v > best) best = v
        }
        return best
    }

    /** Ships needed to take [j] from [i] and hold it against the best available answer. */
    private fun requiredFor(s: FastSim, me: Int, opp: Int, i: Int, j: Int, n: Int): Double {
        val eta = s.arriveTicks[i * n + j]
        val def = defenceAtArrival(s, me, opp, j, eta)
        val allowance =
            if (s.owner[j] == opp && reinforceAllowance > 0.0)
                reinforceAllowance * bestReinforcement(s, opp, j, eta, n)
            else 0.0
        return def + 1.0 + attackMargin + allowance
    }

    /** Net ships this capture is worth over the rest of the game; negative = a losing trade. */
    private fun netValue(s: FastSim, me: Int, opp: Int, i: Int, j: Int, n: Int, need: Double): Double {
        val eta = s.arriveTicks[i * n + j]
        val remaining = params.maxTicks - (s.tick + eta)
        if (remaining <= 0) return -1.0
        val isEnemy = s.owner[j] == opp
        var net = s.growth[j] * remaining - need
        if (isEnemy) net += s.growth[j] * remaining + defenceAtArrival(s, me, opp, j, eta)
        if (s.tDest[j] >= 0) net += lockoutBonus
        return net
    }

    /**
     * Post-process the offensive proposal: raise an under-sized attack to a size the defender
     * cannot answer (E2), and cancel captures that lose ships on net (E4).
     */
    private fun sanitise(a: Action, s: FastSim, me: Int, opp: Int, n: Int): Action {
        if (a == Action.DO_NOTHING || a.sourcePlanetId < 0 || a.destinationPlanetId < 0) return a
        val i = a.sourcePlanetId
        val j = a.destinationPlanetId
        if (i >= n || j >= n) return a
        if (s.owner[i] != me || s.tDest[i] >= 0) return a
        if (s.owner[j] == me) return a                       // our own reinforcement: leave it
        val need = requiredFor(s, me, opp, i, j, n)
        val avail = s.ships[i]
        if (paybackGate && netValue(s, me, opp, i, j, n, minOf(need, avail)) <= 0.0) {
            nVetoes++
            return Action.doNothing()
        }
        if (need > avail) {
            if (vetoUnderpowered) { nVetoes++; return Action.doNothing() }
            return a
        }
        if (upgradeAttacks && a.numShips < need) {
            nUpgrades++
            return Action(player, i, j, need)
        }
        return a
    }

    /** Standalone one-ply offence, used when no [base] is supplied. */
    private fun heuristicAttack(s: FastSim, me: Int, opp: Int, n: Int): Action {
        var bestSrc = -1
        var bestDst = -1
        var bestNum = 0.0
        var bestScore = 0.0
        for (i in 0 until n) {
            if (s.owner[i] != me || s.tDest[i] >= 0) continue
            val avail = s.ships[i] - sourceReserve
            if (avail < minSourceShips) continue
            if (incOpp[i] > 0.0) continue                    // do not strip a planet under attack
            val base = i * n
            for (j in 0 until n) {
                if (j == i || s.owner[j] == me) continue
                if (!s.landsInTime(i, j)) continue
                val need = requiredFor(s, me, opp, i, j, n)
                if (need > avail) continue
                val net = netValue(s, me, opp, i, j, n, need)
                if (paybackGate && net <= 0.0) continue
                val score = net / (s.arriveTicks[base + j] + 8.0)
                if (score > bestScore) { bestScore = score; bestSrc = i; bestDst = j; bestNum = need }
            }
        }
        if (bestSrc < 0) return Action.doNothing()
        val num = minOf(bestNum, s.ships[bestSrc])
        if (num <= 0.0) return Action.doNothing()
        return Action(player, bestSrc, bestDst, num)
    }
}
