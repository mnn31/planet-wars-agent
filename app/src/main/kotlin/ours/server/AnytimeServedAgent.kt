package ours.server

import games.planetwars.agents.PlanetWarsAgent
import ours.RheaAgent

/*
 * ours.server.AnytimeServedAgent - the served agent with the session-6 anytime clock switched on.
 *
 * This exists so that the anytime work can be verified through a REAL websocket session
 * (`ours.server.ServerBench session <games> <ticks> <planets> true`) without editing
 * `ours/server/ServerMain.kt`, which is outside this session's file boundary. It is a test
 * fixture, not a deployment path: `ServerMain` still serves `LeagueRheaAgent` and is untouched.
 *
 * The configuration is deliberately IDENTICAL to `buildLeagueAgent()` except for
 * `anytime = true` / `anytimeCapFraction`, so a difference in the measured move-time
 * distribution is attributable to the clock change and to nothing else.
 */
private fun envLong(name: String, dflt: Long): Long = System.getenv(name)?.toLongOrNull() ?: dflt
private fun envInt(name: String, dflt: Int): Int = System.getenv(name)?.toIntOrNull() ?: dflt
private fun envDouble(name: String, dflt: Double): Double = System.getenv(name)?.toDoubleOrNull() ?: dflt

fun buildAnytimeLeagueAgent(): PlanetWarsAgent {
    val qual = envLong("AGENT_BUDGET_MS", 35L)
    val league = envLong("AGENT_LEAGUE_BUDGET_MS", 150L)
    return TwoPhaseRheaAgent(
        inner = RheaAgent(
            timeBudgetMillis = qual,
            horizon = 42,
            reinforce = true,
            oppModel = "none",
            useOpponentModel = false,
            warmup = true,
            firstMoveFraction = 0.6,
            sizeFloor = true,
            discount = 0.93,
            evalSquash = 1000.0,
            projectDefence = true,
            anytime = true,
            anytimeCapFraction = envDouble("AGENT_ANYTIME_CAP", 0.95),
        ),
        qualifierBudgetMs = qual,
        leagueBudgetMs = league,
        rampAfterGames = envInt("AGENT_RAMP_AFTER_GAMES", 12),
        qualMaxTicksBelow = envInt("AGENT_QUAL_MAX_TICKS", 2000),
    )
}

/** Zero-arg wrapper, required by [QuietGameAgentServer]'s reflective instantiation. */
class AnytimeLeagueAgent : PlanetWarsAgent by buildAnytimeLeagueAgent()
