package ours.server

import games.planetwars.agents.Action
import games.planetwars.agents.PlanetWarsAgent
import games.planetwars.core.GameParams
import games.planetwars.core.GameState
import games.planetwars.core.Player
import ours.RheaAgent
import java.util.concurrent.atomic.AtomicInteger

/**
 * Session-level time management: "qualifier-safe, league-greedy".
 *
 * The same container image serves two regimes with a 5x difference in the per-move timeout
 * (intel.md A.9 vs A.3):
 *
 *  - **Admission / qualifier.** `runners/EvaluateAgent.kt` runs ONE evaluation against a freshly
 *    built container with `timeout = 40L` ms per move and `GameParams(numPlanets = 20,
 *    maxTicks = 1000)`, `gamesPerPair = 3` against two baselines = **exactly 12 games**, then the
 *    container is torn down. A timeout there is a wasted tick on the one run that decides whether
 *    we are admitted at all.
 *  - **League.** `GameRunnerCoRoutines` runs at 200 ms per move with `GameParamGenerator`
 *    parameters, which always leave `maxTicks` at its 2000 default. Containers are long-lived and
 *    reused across pairings; playing those at a 35 ms budget throws away 80% of the thinking time
 *    the league is willing to pay for (EXPERIMENTS.md section 6.3: 5x the budget is worth
 *    +15 points, significant).
 *
 * This wrapper picks the budget per game, using two independent signals:
 *
 *  1. **`params.maxTicks`** — the qualifier's 1000 versus the league's 2000. This is an exact
 *     discriminator: `GameParamGenerator.randomParams` never touches `maxTicks`, and
 *     `EvaluateAgent` always sets it to 1000. Any game whose `maxTicks` is below
 *     [qualMaxTicksBelow] is treated as a qualifier game and played at the safe budget.
 *  2. **A process-lifetime game counter.** The first [rampAfterGames] games this JVM ever plays
 *     are played at the safe budget regardless. That covers the case where signal 1 is wrong,
 *     and it also happens to cover the coldest part of the process's life.
 *
 * The counter is deliberately **process-global, not per-websocket-session**. One agent object is
 * created per websocket session and a league *pairing* is one session of 20 games (intel.md
 * A.11), so a per-session counter would re-serve the first 12 games of every single pairing at
 * the qualifier budget - i.e. 60% of all league games. The qualifier container only ever plays
 * 12 games in its whole life, so a process-global counter separates the two regimes exactly.
 *
 * Everything is env-var overridable so the same image can be re-tuned without a rebuild:
 * `AGENT_BUDGET_MS`, `AGENT_LEAGUE_BUDGET_MS`, `AGENT_RAMP_AFTER_GAMES`, `AGENT_QUAL_MAX_TICKS`.
 *
 * This is pure time management: the agent is an anytime search that reads a deadline and stops,
 * so raising the deadline in a regime that allows it uses budget we are entitled to and nothing
 * else. No wire protocol, no game rule and no opponent's resources are touched.
 */
class TwoPhaseRheaAgent(
    private val inner: RheaAgent,
    private val qualifierBudgetMs: Long,
    private val leagueBudgetMs: Long,
    private val rampAfterGames: Int,
    private val qualMaxTicksBelow: Int,
    private val verbose: Boolean = true,
) : PlanetWarsAgent {

    companion object {
        /** games started by this JVM, across every websocket session it serves */
        private val gamesInProcess = AtomicInteger(0)

        /** test hook: forget the process history so a simulated session starts clean */
        fun resetProcessCounter() = gamesInProcess.set(0)

        fun processGameCount(): Int = gamesInProcess.get()
    }

    /** budget chosen for the game currently being played; exposed for tests and logging */
    @Volatile
    var currentBudgetMs: Long = qualifierBudgetMs
        private set

    /** 1-based index of the current game within this JVM */
    @Volatile
    var currentGameIndex: Int = 0
        private set

    override fun prepareToPlayAs(player: Player, params: GameParams, opponent: String?): String {
        val gameIdx = gamesInProcess.incrementAndGet()
        currentGameIndex = gameIdx
        val qualifierParams = params.maxTicks < qualMaxTicksBelow
        val inRampWindow = gameIdx <= rampAfterGames
        val budget = if (qualifierParams || inRampWindow) qualifierBudgetMs else leagueBudgetMs
        val changed = budget != currentBudgetMs
        currentBudgetMs = budget
        inner.setTimeBudgetMillis(budget)
        if (verbose && (changed || gameIdx == 1)) {
            val why = when {
                qualifierParams -> "qualifier params (maxTicks=${params.maxTicks})"
                inRampWindow -> "ramp window (game $gameIdx of $rampAfterGames)"
                else -> "league regime"
            }
            println("[two-phase] game #$gameIdx budget=${budget}ms  ($why)")
        }
        return inner.prepareToPlayAs(player, params, opponent)
    }

    override fun getAction(gameState: GameState): Action = inner.getAction(gameState)

    override fun getAgentType(): String = inner.getAgentType()

    override fun processGameOver(finalState: GameState) = inner.processGameOver(finalState)
}
