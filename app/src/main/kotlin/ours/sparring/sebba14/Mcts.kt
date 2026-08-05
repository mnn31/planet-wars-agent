package ours.sparring.sebba14

import games.planetwars.agents.Action
import games.planetwars.core.ForwardModel
import games.planetwars.core.GameParams
import games.planetwars.core.GameState
import games.planetwars.core.Player
import kotlin.math.exp
import kotlin.math.sqrt

/*
 * Local sparring-partner port of Sebba14's `az/search/Mcts.kt` - a real PUCT/UCT MCTS, #9 on the
 * live league by intel.md B.5 (rank 7 for the ChampionAgent config specifically). See
 * Heuristics.kt in this package for source URL / licensing / port-notes header.
 *
 * Port notes (deviations from the original):
 *   - package az.search -> ours.sparring.sebba14; imports az.agents.HeuristicAgent /
 *     az.core.{ActionGen,FeatureSpec,Heuristics,TimeBudget} / az.net.OnnxNet all point at this
 *     package's copies instead (HeuristicAgent.kt, ActionGen.kt, Heuristics.kt, TimeBudget.kt,
 *     NetStub.kt).
 *   - `net: OnnxNet?` stays in the signature for fidelity but, per the port brief, the real
 *     ONNX runtime is never wired in (useNet=false, see ChampionAgent.kt) - NetStub.kt supplies
 *     just enough of the OnnxNet/FeatureSpec type surface for this file to compile unchanged.
 *     priorsFromNet() is consequently dead code here, same as it is in ChampionAgent upstream.
 * Everything else - the PUCT formula, FPU handling, rollout logic - is unchanged.
 */
class Mcts(
    private val me: Player,
    private val params: GameParams,
    private val cPuct: Double = 1.4,
    private val maxDepth: Int = 6,
    private val rolloutTicks: Int = 80,
    private val maxCandidates: Int = 20,
    private val net: OnnxNet? = null,
    private val useNetValue: Boolean = false,
    private val evalWeights: Heuristics.EvalWeights = Heuristics.EvalWeights.DEFAULT,
    private val fpuReduction: Double = Double.NaN,
    private val ensureGreedy: Boolean = false,
) {
    private val opp = me.opponent()
    private val rollMe = HeuristicAgent().also { it.prepareToPlayAs(me, params) }
    private val rollOpp = HeuristicAgent().also { it.prepareToPlayAs(opp, params) }
    private val useNet = net != null
    private val useFpu = !fpuReduction.isNaN()

    class Result(val best: Action, val policy: List<Pair<Action, Double>>, val rootValue: Double, val sims: Int)

    private fun isTerminal(s: GameState): Boolean =
        s.gameTick > params.maxTicks ||
            s.planets.none { it.owner == Player.Player1 } ||
            s.planets.none { it.owner == Player.Player2 }

    private inner class Node(val state: GameState) {
        val actions: List<Action> =
            if (isTerminal(state)) emptyList() else ActionGen.candidates(state, me, params, maxCandidates, ensureGreedy)
        val n = IntArray(actions.size)
        val w = DoubleArray(actions.size)
        val children = arrayOfNulls<Node>(actions.size)
        var totalN = 0
        val priors: DoubleArray
        val netValue: Double   // valid only when useNet

        init {
            if (actions.isEmpty()) {
                priors = DoubleArray(0)
                netValue = if (useNet) Heuristics.evaluateNormalized(state, me, params, evalWeights) else 0.0
            } else if (useNet) {
                val out = net!!.infer(state, me, params)
                netValue = out.value.toDouble()
                priors = priorsFromNet(out, actions)
            } else {
                priors = DoubleArray(actions.size) { 1.0 / actions.size }
                netValue = 0.0
            }
        }
    }

    private fun priorsFromNet(out: OnnxNet.Output, actions: List<Action>): DoubleArray {
        val raw = DoubleArray(actions.size)
        for (i in actions.indices) {
            val a = actions[i]
            val sIdx = if (a == Action.DO_NOTHING) FeatureSpec.MAX_PLANETS else a.sourcePlanetId
            val sLog = out.srcLogits.getOrElse(sIdx) { -1e9f }.toDouble()
            val tLog = if (a == Action.DO_NOTHING || a.destinationPlanetId < 0) 0.0
                       else out.tgtLogits.getOrElse(a.destinationPlanetId) { -1e9f }.toDouble()
            raw[i] = sLog + tLog
        }
        val mx = raw.max()
        var sum = 0.0
        for (i in raw.indices) { raw[i] = exp(raw[i] - mx); sum += raw[i] }
        for (i in raw.indices) raw[i] /= sum
        return raw
    }

    private fun rolloutValue(state: GameState): Double {
        if (isTerminal(state)) return Heuristics.evaluateNormalized(state, me, params, evalWeights)
        val sim = state.deepCopy()
        val fm = ForwardModel(sim, params)
        var t = 0
        while (t < rolloutTicks && !fm.isTerminal()) {
            fm.step(mapOf(me to rollMe.getAction(fm.state), opp to rollOpp.getAction(fm.state)))
            t++
        }
        return Heuristics.evaluateNormalized(fm.state, me, params, evalWeights)
    }

    private fun leafValue(node: Node): Double = if (useNet && useNetValue) node.netValue else rolloutValue(node.state)

    private fun simulate(node: Node, depth: Int): Double {
        if (node.actions.isEmpty()) return leafValue(node)
        if (depth >= maxDepth) return leafValue(node)

        var idx: Int
        if (useFpu) {
            idx = -1
            var bestU = Double.NEGATIVE_INFINITY
            val sqrtN = sqrt(node.totalN.toDouble() + 1.0)
            val parentQ = if (node.totalN > 0) node.w.sum() / node.totalN else 0.0
            for (i in node.actions.indices) {
                val q = if (node.n[i] == 0) parentQ - fpuReduction else node.w[i] / node.n[i]
                val u = q + cPuct * node.priors[i] * sqrtN / (1.0 + node.n[i])
                if (u > bestU) { bestU = u; idx = i }
            }
        } else {
            idx = node.actions.indices.firstOrNull { node.n[it] == 0 } ?: -1
            if (idx < 0) {
                var bestU = Double.NEGATIVE_INFINITY
                val sqrtN = sqrt(node.totalN.toDouble() + 1.0)
                for (i in node.actions.indices) {
                    val q = node.w[i] / node.n[i]
                    val u = q + cPuct * node.priors[i] * sqrtN / (1.0 + node.n[i])
                    if (u > bestU) { bestU = u; idx = i }
                }
            }
        }

        val value: Double
        if (node.children[idx] == null) {
            val sim = node.state.deepCopy()
            val fm = ForwardModel(sim, params)
            val oppA = rollOpp.getAction(node.state)
            fm.step(mapOf(me to node.actions[idx], opp to oppA))
            val child = Node(sim)
            node.children[idx] = child
            value = leafValue(child)
        } else {
            value = simulate(node.children[idx]!!, depth + 1)
        }
        node.n[idx]++
        node.w[idx] += value
        node.totalN++
        return value
    }

    /**
     * DEVIATION FROM UPSTREAM: added [fixedSims] (default 0 = disabled, original clock-only
     * behaviour). When > 0, search stops after exactly that many simulations regardless of the
     * clock - the same "reproducible, CPU-load-immune budget" trick as [ours.RheaAgent.fixedRollouts],
     * needed so this agent can be given a fixed, documented, deterministic simulation budget in
     * the tournament roster (Mcts.kt upstream only exposes a wall-clock TimeBudget).
     */
    fun search(root: GameState, budget: TimeBudget, fixedSims: Int = 0): Result {
        val rootNode = Node(root)
        if (rootNode.actions.isEmpty()) return Result(Action.DO_NOTHING, emptyList(), 0.0, 0)
        if (rootNode.actions.size == 1) return Result(rootNode.actions[0], listOf(rootNode.actions[0] to 1.0), 0.0, 0)

        var sims = 0
        if (fixedSims > 0) {
            while (sims < fixedSims) { simulate(rootNode, 0); sims++ }
        } else {
            while (!budget.expired(3.0)) { simulate(rootNode, 0); sims++ }
        }

        val bestIdx = rootNode.n.indices.maxByOrNull { rootNode.n[it] } ?: 0
        val denom = rootNode.totalN.coerceAtLeast(1).toDouble()
        val policy = rootNode.actions.indices.map { rootNode.actions[it] to (rootNode.n[it] / denom) }
        val rootValue = if (rootNode.totalN > 0) rootNode.w.sum() / rootNode.totalN else 0.0
        return Result(rootNode.actions[bestIdx], policy, rootValue, sims)
    }
}
