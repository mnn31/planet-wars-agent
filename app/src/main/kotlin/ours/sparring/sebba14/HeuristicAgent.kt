package ours.sparring.sebba14

import games.planetwars.agents.Action
import games.planetwars.agents.PlanetWarsPlayer
import games.planetwars.core.GameState

/*
 * Local sparring-partner port of Sebba14's `az/agents/HeuristicAgent.kt` (see Heuristics.kt in
 * this package for source URL / licensing / port-notes header). Copied verbatim - this is the
 * deterministic self-model MCTS rolls both sides out against inside the tree (intel.md B.5's
 * "models the opponent as a deterministic self-model" weakness lives here).
 */
class HeuristicAgent(
    private val captureBuffer: Double = 2.0,
    private val growthWeight: Double = 80.0,
    private val enemyDenyWeight: Double = 1.5,
    private val distanceWeight: Double = 0.6,
    private val minSourceShips: Double = 2.0,
) : PlanetWarsPlayer() {

    override fun getAgentType(): String = "AZ-Heuristic (sebba14 port)"

    override fun getAction(gameState: GameState): Action =
        Heuristics.greedyAction(
            gameState, player, params,
            captureBuffer = captureBuffer, growthWeight = growthWeight,
            enemyDenyWeight = enemyDenyWeight, distanceWeight = distanceWeight,
            minSourceShips = minSourceShips,
        )
}
