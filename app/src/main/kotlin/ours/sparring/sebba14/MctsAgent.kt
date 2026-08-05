package ours.sparring.sebba14

import games.planetwars.agents.Action
import games.planetwars.agents.PlanetWarsPlayer
import games.planetwars.core.GameParams
import games.planetwars.core.GameState
import games.planetwars.core.GameStateFactory
import games.planetwars.core.Player

/*
 * Local sparring-partner port of Sebba14's `az/agents/MctsAgent.kt` (see Heuristics.kt in this
 * package for source URL / licensing / port-notes header).
 *
 * Port notes (deviations from the original):
 *   - `useNet`/`preloadedNet` kept in the signature for fidelity but always resolve to no net
 *     (NetStub.kt's OnnxNet.fromResource() always returns null) - see ChampionAgent.kt and
 *     NetStub.kt for why (the port brief says useNet=false, skip the real ONNX runtime).
 *   - added [fixedSims]: when > 0, every search (including the untimed warm-up searches in
 *     prepareToPlayAs) runs exactly that many simulations instead of racing the clock, so the
 *     tournament can give this agent the same "reproducible, CPU-load-immune" treatment as
 *     RheaAgent's fixedRollouts. Defaults to 0 (disabled = original clock-only behaviour).
 * Structure and defaults otherwise unchanged.
 */
open class MctsAgent(
    private val budgetMs: Long = 28,
    private val cPuct: Double = 1.4,
    private val maxDepth: Int = 6,
    private val rolloutTicks: Int = 80,
    private val maxCandidates: Int = 20,
    private val useNet: Boolean = false,
    private val preloadedNet: OnnxNet? = null,
    private val evalPreset: String = "base",
    private val fpuReduction: Double = Double.NaN,
    private val ensureGreedy: Boolean = false,
    private val firstMoveBudgetMs: Long = -1,
    private val fixedSims: Int = 0,
) : PlanetWarsPlayer() {

    private var mcts: Mcts? = null
    private var net: OnnxNet? = preloadedNet
    private var movesPlayed = 0
    private val evalWeights: Heuristics.EvalWeights = Heuristics.EVAL_PRESETS[evalPreset] ?: Heuristics.EvalWeights.DEFAULT

    override fun getAgentType(): String = if (net != null) "AZ-NetMCTS (sebba14 port)" else "AZ-MCTS (sebba14 port)"

    override fun prepareToPlayAs(player: Player, params: GameParams, opponent: String?): String {
        super.prepareToPlayAs(player, params, opponent)
        if (net == null && useNet) net = OnnxNet.fromResource()
        mcts = Mcts(player, params, cPuct, maxDepth, rolloutTicks, maxCandidates, net, evalWeights = evalWeights, fpuReduction = fpuReduction, ensureGreedy = ensureGreedy)
        movesPlayed = 0
        // Heavier warmup (search path JIT) - prepareToPlayAs is not under the per-move timeout.
        try { repeat(8) { mcts!!.search(GameStateFactory(params).createGame(), TimeBudget(budgetMs), fixedSims) } } catch (_: Exception) {}
        return getAgentType()
    }

    override fun getAction(gameState: GameState): Action {
        val m = mcts ?: Mcts(player, params, cPuct, maxDepth, rolloutTicks, maxCandidates, net, evalWeights = evalWeights, fpuReduction = fpuReduction, ensureGreedy = ensureGreedy).also { mcts = it }
        // First move of the game runs on a tighter budget to leave headroom for the cold-start spike.
        val b = if (movesPlayed == 0 && firstMoveBudgetMs >= 0) firstMoveBudgetMs else budgetMs
        movesPlayed++
        return m.search(gameState, TimeBudget(b), fixedSims).best
    }
}
