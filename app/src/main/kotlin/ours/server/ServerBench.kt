package ours.server

import games.planetwars.agents.Action
import games.planetwars.agents.PlanetWarsAgent
import games.planetwars.agents.RemoteAgent
import games.planetwars.core.GameParamGenerator
import games.planetwars.core.GameParams
import games.planetwars.core.GameState
import games.planetwars.core.GameStateFactory
import games.planetwars.core.Player
import games.planetwars.runners.waitForAgentType
import kotlin.system.exitProcess

/*
 * ours.server.ServerBench - measurement harness for the SERVING path.
 *
 * Two things this measures that no in-process experiment can:
 *
 *  1. `overhead` - end-to-end websocket round-trip latency per getAction call, using an agent
 *     whose own think time is ~0. Whatever is left is the serialisation + Netty + ktor +
 *     dispatch cost, i.e. the part of the league's 200 ms that sits OUTSIDE our search budget.
 *     Run it before and after a serving-path change to see what the change bought.
 *
 *  2. `session` - drives N complete games through a real websocket against the real served
 *     agent and prints the budget in force for each one, which is the end-to-end verification
 *     that the two-phase time management in [TwoPhaseRheaAgent] actually fires.
 *
 * usage: ./gradlew runServerBench -Pargs="overhead [planets] [moves]"
 *        ./gradlew runServerBench -Pargs="session [games] [ticksPerGame]"
 */

/** Zero-cost agent: isolates protocol overhead from agent think time. */
class NullTimingAgent : PlanetWarsAgent {
    override fun getAction(gameState: GameState): Action = Action.doNothing()
    override fun getAgentType(): String = "NullTimingAgent"
    override fun prepareToPlayAs(player: Player, params: GameParams, opponent: String?): String = getAgentType()
}

private fun percentile(sorted: DoubleArray, q: Double): Double {
    if (sorted.isEmpty()) return 0.0
    val i = ((sorted.size - 1) * q).toInt().coerceIn(0, sorted.size - 1)
    return sorted[i]
}

private fun report(label: String, samples: MutableList<Double>) {
    val a = samples.toDoubleArray()
    a.sort()
    println(
        "%-28s n=%5d  mean=%7.3fms  p50=%7.3fms  p95=%7.3fms  p99=%7.3fms  max=%7.3fms".format(
            label, a.size, a.average(), percentile(a, 0.50), percentile(a, 0.95),
            percentile(a, 0.99), a.max()
        )
    )
}

private fun freePort(): Int = java.net.ServerSocket(0).use { it.localPort }

private fun overhead(planets: Int, moves: Int, legacy: Boolean) {
    val port = freePort()
    val server = QuietGameAgentServer(port = port, agentClass = NullTimingAgent::class, legacyDispatch = legacy)
    Thread { server.start(wait = true) }.apply { isDaemon = true }.start()

    val params = GameParamGenerator.randomParams(11L).copy(numPlanets = planets, newMapEachRun = false)
    val state = GameStateFactory(params, seed = 7L).createGame()

    val remote = RemoteAgent("<unused>", port = port)
    waitForAgentType(remote, maxRetries = 60, initialDelayMs = 200.0)
    remote.prepareToPlayAs(Player.Player1, params)

    // warm the JIT on both sides of the socket before measuring
    repeat(200) { remote.getAction(state) }

    val samples = ArrayList<Double>(moves)
    repeat(moves) {
        val t = System.nanoTime()
        remote.getAction(state)
        samples.add((System.nanoTime() - t) / 1e6)
    }
    report((if (legacy) "legacy  planets=" else "trimmed planets=") + planets, samples)
}

/**
 * Plays [games] games of [ticks] getAction calls each through one websocket session against the
 * real served agent, and prints the agent type (which carries the budget) for each game. This is
 * the acceptance check for the two-phase time management: game 1..rampAfterGames must report the
 * qualifier budget and the rest the league budget.
 */
private fun session(games: Int, ticks: Int, planets: Int, anytime: Boolean = false) {
    val port = freePort()
    val agentClass = if (anytime) AnytimeLeagueAgent::class else LeagueRheaAgent::class
    val server = QuietGameAgentServer(port = port, agentClass = agentClass)
    Thread { server.start(wait = true) }.apply { isDaemon = true }.start()

    val remote = RemoteAgent("<unused>", port = port)
    waitForAgentType(remote, maxRetries = 60, initialDelayMs = 200.0)

    var ok = true
    for (g in 1..games) {
        // alternate between qualifier-shaped and league-shaped params so both signals are
        // exercised: games 1..12 use the qualifier's exact GameParams, the rest the league's
        val params =
            if (g <= 12) GameParams(numPlanets = 20, maxTicks = 1000, newMapEachRun = false)
            else GameParamGenerator.randomParams(g.toLong()).copy(numPlanets = planets, newMapEachRun = false)
        val reported = remote.prepareToPlayAs(if (g % 2 == 1) Player.Player1 else Player.Player2, params)
        val state = GameStateFactory(params, seed = g.toLong()).createGame()
        val samples = ArrayList<Double>(ticks)
        repeat(ticks) {
            val t = System.nanoTime()
            remote.getAction(state)
            samples.add((System.nanoTime() - t) / 1e6)
        }
        val a = samples.toDoubleArray(); a.sort()
        val expectQual = params.maxTicks < 2000 || g <= 12
        val budgetInType = Regex("-(\\d+)ms").find(reported)?.groupValues?.get(1)?.toLongOrNull() ?: -1L
        // Read the expectation from the same source ServerMain serves from, rather than repeating
        // the numbers here. Session 6 lowered the qualifier budget 35 -> 30 ms and this assertion
        // was not updated with it, so the session test failed on a correct agent for two sessions
        // (SUBMISSION.md's checklist requires it to print SESSION TEST PASSED, so a stale literal
        // here blocks a release for no reason).
        val expected = if (expectQual) qualifierBudgetMs() else leagueBudgetMs()
        val verdict = if (budgetInType == expected) "ok" else "MISMATCH(expected ${expected}ms)".also { ok = false }
        println(
            "game %2d  maxTicks=%4d  agentType='%s'  budget=%3dms  moveMs mean=%6.2f p95=%6.2f max=%6.2f  %s"
                .format(g, params.maxTicks, reported, budgetInType, a.average(),
                    percentile(a, 0.95), a.max(), verdict)
        )
    }
    if (!ok) {
        println("SESSION TEST FAILED: at least one game ran at the wrong budget")
        exitProcess(1)
    }
    println("SESSION TEST PASSED: two-phase budgets behaved as specified over $games games")
}

fun main(args: Array<String>) {
    when (val mode = args.getOrNull(0) ?: "overhead") {
        "overhead" -> {
            val moves = args.getOrNull(2)?.toIntOrNull() ?: 2000
            val list = args.getOrNull(1)?.split('/')?.mapNotNull { it.toIntOrNull() } ?: listOf(10, 20, 30)
            println("--- serving path round-trip overhead (NullTimingAgent, $moves moves each) ---")
            for (p in list) { overhead(p, moves, legacy = true); overhead(p, moves, legacy = false) }
        }
        "session" -> session(
            games = args.getOrNull(1)?.toIntOrNull() ?: 30,
            ticks = args.getOrNull(2)?.toIntOrNull() ?: 20,
            planets = args.getOrNull(3)?.toIntOrNull() ?: 20,
            anytime = args.getOrNull(4)?.toBoolean() ?: false,
        )
        else -> error("unknown mode $mode")
    }
    exitProcess(0)
}
