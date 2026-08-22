package ours.server

import games.planetwars.agents.PlanetWarsAgent
import ours.RheaAgent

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
 * Builds the competition agent with its session-level time management attached.
 *
 * **beldum** is on HERE and nowhere else: the flag defaults to false in [RheaAgent] and in
 * [RheaAgent.wolfesIncineroar], so every experiment, test and sparring path still compiles and
 * runs the gen000 champion, and this one call site is what the league actually plays. The two
 * guard fractions are the values the external gate ran: 79.2% / 85.8% over the champion at
 * fixed=1200 on two machines, 85.0% [77.5, 90.3] at fixed=4800.
 *
 * **guardReturn** (metang) is on HERE and nowhere else, on exactly the same terms: it defaults to
 * false in [RheaAgent] and in [RheaAgent.wolfesIncineroar], and it is inert unless `beldum` is on,
 * which it only is at this call site. It re-prices a BUSY enemy planet in the two guard threat
 * scans at the tick its transporter provably returns, instead of dropping it from the scan
 * entirely. Internal cells vs the beldum champion: screen 73.8% [63.2, 82.1] n=80 (seed 99601),
 * null control 52.5% ns on the same maps, hold@2400 67.5% [56.6, 76.8] n=80 (seed 99602).
 *
 * Time management is deliberately untouched — beldum is the same search with different gene
 * decodes and guardReturn only changes what those decodes price, so the qualifier/league split
 * below is the one onix shipped.
 */
fun buildLeagueAgent(): PlanetWarsAgent = TwoPhaseRheaAgent(
    inner = RheaAgent.wolfesIncineroar(
        timeBudgetMillis = qualifierBudgetMs(),
        threads = searchThreads(),
        epochs = searchEpochs(),
        beldum = true,
        homeGuard = 0.5,
        contestGuard = 0.5,
        guardReturn = true,
    ),
    qualifierBudgetMs = qualifierBudgetMs(),
    leagueBudgetMs = leagueBudgetMs(),
    rampAfterGames = rampAfterGames(),
    qualMaxTicksBelow = qualMaxTicks(),
)

/**
 * Zero-arg wrapper so the agent can be instantiated by reflection
 * (`agentClass.createInstance()`) inside [QuietGameAgentServer], which requires a class with no
 * required constructor arguments. It delegates every [PlanetWarsAgent] method straight through.
 *
 * The instance is [RheaAgent.wolfesIncineroar] - the verified competition configuration, see
 * EXPERIMENTS.md - wrapped in [TwoPhaseRheaAgent] for the qualifier/league budget split.
 * RheaAgent's own constructor defaults still reproduce the original agent (Litten) so the
 * experiments stay reproducible, so the choice of configuration is made explicitly here.
 */
class LeagueRheaAgent : PlanetWarsAgent by buildLeagueAgent()

/**
 * Competition entry point: serves [RheaAgent] (via [LeagueRheaAgent]) over the
 * websocket JSON-RMI protocol using our quiet server, on port 8080 - matching
 * the `EXPOSE 8080` the evaluator requires (intel.md A.9 "Gotchas").
 */
fun main() {
    val port = System.getenv("PORT")?.toIntOrNull() ?: 8080
    println(
        "Budget: qualifier=${qualifierBudgetMs()}ms league=${leagueBudgetMs()}ms " +
            "rampAfterGames=${rampAfterGames()} qualMaxTicksBelow=${qualMaxTicks()} " +
            "threads=${searchThreads()} epochs=${searchEpochs()}"
    )
    val server = QuietGameAgentServer(port = port, agentClass = LeagueRheaAgent::class)
    server.start(wait = true)
}
