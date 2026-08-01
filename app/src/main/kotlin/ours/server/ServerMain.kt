package ours.server

import games.planetwars.agents.PlanetWarsAgent
import ours.RheaAgent

/**
 * League-safe time budget for the served [RheaAgent], in milliseconds.
 *
 * Defaults to 35ms, comfortably under the 40ms qualifier gate (intel.md A.9);
 * raise it (e.g. towards ~150-190ms, see A.4's P1/P2 asymmetry note) once we're
 * admitted and want to spend closer to the league's 200ms budget. Configured via
 * the AGENT_BUDGET_MS environment variable so the same image can be re-tuned
 * without a rebuild.
 */
private fun leagueSafeBudgetMs(): Long =
    System.getenv("AGENT_BUDGET_MS")?.toLongOrNull() ?: 35L

/**
 * Zero-arg wrapper around [RheaAgent] so it can be instantiated by reflection
 * (`agentClass.createInstance()`) inside [QuietGameAgentServer], which requires
 * a class with no required constructor arguments. It delegates every
 * [PlanetWarsAgent] method straight through to a real RheaAgent instance.
 *
 * The instance is built by [RheaAgent.torracat], which is the verified competition
 * configuration - see EXPERIMENTS.md. RheaAgent's own constructor defaults still
 * reproduce the previous agent (Litten) so the experiments stay reproducible, so the
 * choice of configuration has to be made explicitly here.
 */
class LeagueRheaAgent : PlanetWarsAgent by RheaAgent.torracat(timeBudgetMillis = leagueSafeBudgetMs())

/**
 * Competition entry point: serves [RheaAgent] (via [LeagueRheaAgent]) over the
 * websocket JSON-RMI protocol using our quiet server, on port 8080 - matching
 * the `EXPOSE 8080` the evaluator requires (intel.md A.9 "Gotchas").
 */
fun main() {
    val port = System.getenv("PORT")?.toIntOrNull() ?: 8080
    println("Budget: AGENT_BUDGET_MS=${leagueSafeBudgetMs()}ms")
    val server = QuietGameAgentServer(port = port, agentClass = LeagueRheaAgent::class)
    server.start(wait = true)
}
