package ours.server

import games.planetwars.agents.PlanetWarsAgent
import ours.RheaAgent
import ours.sparring.heracross.MegaEvolutionAgent

/**
 * Time-management configuration for the served agent, all env-var overridable so the same
 * image can be re-tuned without a rebuild. See [TwoPhaseRheaAgent] for what the two phases
 * are and how they are told apart.
 *
 *  - `AGENT_BUDGET_MS`         internal budget for qualifier-regime games (default 35, safely
 *                              under the 40 ms admission timeout of intel.md A.9).
 *  - `AGENT_LEAGUE_BUDGET_MS`  internal budget once we are demonstrably in the 200 ms league
 *                              (default 150; with safetyFraction 0.85 that is a 127 ms search
 *                              deadline, plus the ~28 ms of serialisation/transport measured on
 *                              the league host = ~155 ms wall, i.e. 45 ms of headroom under 200).
 *  - `AGENT_RAMP_AFTER_GAMES`  how many games this JVM plays cautiously before ramping
 *                              (default 12 = exactly one qualifier session).
 *  - `AGENT_QUAL_MAX_TICKS`    a game with maxTicks below this is treated as a qualifier game
 *                              (default 2000: the qualifier uses 1000, the league always 2000).
 *  - `AGENT_THREADS` / `AGENT_EPOCHS`  parallel island search, off by default (EXPERIMENTS.md
 *                              section 11 - it did not clear its gate).
 */
private fun envLong(name: String, dflt: Long): Long = System.getenv(name)?.toLongOrNull() ?: dflt
private fun envInt(name: String, dflt: Int): Int = System.getenv(name)?.toIntOrNull() ?: dflt

// 30 rather than 35: session-6 measured the qualifier's very first game touching 40.11ms
// against the 40ms admission timeout (cold JIT + 35ms budget); 30ms leaves real margin and
// the qualifier is saturated at 100% either way.
internal fun qualifierBudgetMs(): Long = envLong("AGENT_BUDGET_MS", 30L)
internal fun leagueBudgetMs(): Long = envLong("AGENT_LEAGUE_BUDGET_MS", 150L)
private fun rampAfterGames(): Int = envInt("AGENT_RAMP_AFTER_GAMES", 12)
private fun qualMaxTicks(): Int = envInt("AGENT_QUAL_MAX_TICKS", 2000)
private fun searchThreads(): Int = envInt("AGENT_THREADS", 1)
private fun searchEpochs(): Int = envInt("AGENT_EPOCHS", 1)

/**
 * Which agent this image serves. `AGENT_IMPL=rhea` restores the previously deployed
 * two-phase RHEA (Wolfe's Incineroar) path unchanged; anything else - including the default
 * on this branch - serves Mega Heracross.
 *
 * The default is `heracross` ON THIS BRANCH ONLY. `main` serves RHEA.
 */
private fun agentImpl(): String = System.getenv("AGENT_IMPL")?.lowercase() ?: "heracross"

/** The previously deployed agent: RHEA behind the qualifier/league budget split. */
private fun buildRheaLeagueAgent(): PlanetWarsAgent = TwoPhaseRheaAgent(
    inner = RheaAgent.wolfesIncineroar(
        timeBudgetMillis = qualifierBudgetMs(),
        threads = searchThreads(),
        epochs = searchEpochs(),
    ),
    qualifierBudgetMs = qualifierBudgetMs(),
    leagueBudgetMs = leagueBudgetMs(),
    rampAfterGames = rampAfterGames(),
    qualMaxTicksBelow = qualMaxTicks(),
)

/**
 * Builds the competition agent.
 *
 * NO TWO-PHASE TIME MANAGEMENT ON THE HERACROSS PATH, deliberately. [TwoPhaseRheaAgent] exists
 * solely to spend a *search* budget: RHEA is an anytime algorithm whose strength scales with the
 * milliseconds it is given, so the served wrapper has to know whether it is in the qualifier's
 * 40 ms admission regime or the league's 200 ms regime and set the search deadline accordingly.
 *
 * Mega Heracross has no such dial. The promoted HERACROSS form sets `learnedImitation = true`,
 * so `MegaEvolutionAgent.getAction` short-circuits into `chooseSafeLearnedAction` before any
 * rollout / RHEA / operation-planner branch is reached; `form.searchBudgetMs = 24` is dead code
 * on that path. The agent is COMPUTE-FLAT: it spends the same fixed work every move and cannot
 * be fed more or starved of it. Measured (labnotes/raw/heracross_bench.txt) at 0.26 / 0.57 /
 * 0.75 ms per warm move at 10 / 20 / 30 planets, worst observed warm move 1.88 ms, worst move
 * seen anywhere in match play ~20 ms (cold JIT on the opening move).
 *
 * Wrapping it in a budget manager would therefore add a phase-detection state machine that no
 * downstream code reads, so both regimes are served by the same object. `AGENT_BUDGET_MS` and
 * `AGENT_LEAGUE_BUDGET_MS` are inert on this path; they are still honoured under
 * `AGENT_IMPL=rhea`.
 */
fun buildLeagueAgent(): PlanetWarsAgent = when (agentImpl()) {
    "rhea" -> buildRheaLeagueAgent()
    else -> MegaEvolutionAgent(MegaEvolutionAgent.MegaForm.HERACROSS)
}

/**
 * Zero-arg wrapper so the agent can be instantiated by reflection
 * (`agentClass.createInstance()`) inside [QuietGameAgentServer], which requires a class with no
 * required constructor arguments. It delegates every [PlanetWarsAgent] method straight through.
 *
 * What it delegates to is chosen by [buildLeagueAgent] from `AGENT_IMPL`: Mega Heracross by
 * default on this branch, or [RheaAgent.wolfesIncineroar] wrapped in [TwoPhaseRheaAgent] under
 * `AGENT_IMPL=rhea`. The class name is kept as-is because [ServerBench] and the release
 * checklist refer to it by name; it is the served-agent handle, not a claim about the
 * implementation behind it.
 */
class LeagueRheaAgent : PlanetWarsAgent by buildLeagueAgent()

/**
 * Competition entry point: serves [RheaAgent] (via [LeagueRheaAgent]) over the
 * websocket JSON-RMI protocol using our quiet server, on port 8080 - matching
 * the `EXPOSE 8080` the evaluator requires (intel.md A.9 "Gotchas").
 */
fun main() {
    val port = System.getenv("PORT")?.toIntOrNull() ?: 8080
    val impl = agentImpl()
    println("AgentImpl: $impl (served type='${buildLeagueAgent().getAgentType()}')")
    if (impl == "rhea") {
        println(
            "Budget: qualifier=${qualifierBudgetMs()}ms league=${leagueBudgetMs()}ms " +
                "rampAfterGames=${rampAfterGames()} qualMaxTicksBelow=${qualMaxTicks()} " +
                "threads=${searchThreads()} epochs=${searchEpochs()}"
        )
    } else {
        println("Budget: none - compute-flat agent, AGENT_BUDGET_MS/AGENT_LEAGUE_BUDGET_MS inert")
    }
    val server = QuietGameAgentServer(port = port, agentClass = LeagueRheaAgent::class)
    server.start(wait = true)
}
