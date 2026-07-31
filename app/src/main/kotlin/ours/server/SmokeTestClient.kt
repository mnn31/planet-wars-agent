package ours.server

import competition_entry.GreedyHeuristicAgent
import games.planetwars.agents.Action
import games.planetwars.agents.PlanetWarsAgent
import games.planetwars.agents.RemoteAgent
import games.planetwars.core.ForwardModel
import games.planetwars.core.GameParams
import games.planetwars.core.GameState
import games.planetwars.core.GameStateFactory
import games.planetwars.core.Player
import games.planetwars.runners.waitForAgentType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * CI smoke test for our Docker image.
 *
 * Connects a [RemoteAgent] to a server that should already be running (e.g. the
 * `ours.server.ServerMain` process started inside our container, port-mapped to
 * the host), plays one short game against a local [GreedyHeuristicAgent], and
 * fails loudly (non-zero exit via an uncaught [IllegalStateException]) unless:
 *   1. the game actually completes (advances at least one tick and reaches a
 *      terminal state), and
 *   2. the remote agent produced at least one *legal* action along the way -
 *      not just DO_NOTHING / timeouts for the entire game, which would mean the
 *      RPC protocol or agent wiring is broken even though the socket connects.
 *
 * This intentionally re-implements a minimal, synchronous version of the timing
 * loop in [games.planetwars.runners.GameRunnerCoRoutines] rather than reusing it
 * directly, so each remote action can be inspected against the game state it was
 * generated for and checked for legality (mirrors the exact legality condition
 * in [ForwardModel.applyActions]).
 *
 * Driven by a `runSmokeTest` Gradle JavaExec task; see app/build.gradle.kts.
 * Args (all optional, env var fallback, then defaults): port, timeoutMs, maxTicks.
 */

private fun isLegalAction(state: GameState, player: Player, action: Action): Boolean {
    if (action == Action.DO_NOTHING) return true
    val planets = state.planets
    if (action.sourcePlanetId !in planets.indices || action.destinationPlanetId !in planets.indices) return false
    val source = planets[action.sourcePlanetId]
    return source.transporter == null && source.owner == player && source.nShips >= action.numShips
}

/** Runs [agent].getAction(state) on a background dispatcher with a hard wall-clock cutoff. */
private fun getActionWithTimeout(agent: PlanetWarsAgent, state: GameState, timeoutMillis: Long): Pair<Action, Boolean> =
    runBlocking {
        val job = SupervisorJob()
        val scope = CoroutineScope(coroutineContext + job)
        try {
            val deferred = scope.async(Dispatchers.Default) { agent.getAction(state) }
            val result = withTimeoutOrNull(timeoutMillis) { deferred.await() }
            if (result != null) result to false else Action.doNothing() to true
        } finally {
            job.cancelChildren()
        }
    }

fun main(args: Array<String>) {
    val port = (args.getOrNull(0) ?: System.getenv("SMOKE_TEST_PORT"))?.toIntOrNull() ?: 8080
    // Generous: CI machines (and a cold JVM inside a just-started container) are slow,
    // and this is a smoke test of protocol correctness, not a timing benchmark.
    val timeoutMillis = (args.getOrNull(1) ?: System.getenv("SMOKE_TEST_TIMEOUT_MS"))?.toLongOrNull() ?: 2000L
    val maxTicks = (args.getOrNull(2) ?: System.getenv("SMOKE_TEST_MAX_TICKS"))?.toIntOrNull() ?: 500

    println("=== Planet Wars Docker smoke test ===")
    println("Connecting to ws://localhost:$port/ws (per-move timeout ${timeoutMillis}ms, maxTicks=$maxTicks)...")

    val remoteAgent = RemoteAgent("<unused - name retrieved from remoteAgent>", port = port)
    val agentType = waitForAgentType(remoteAgent, maxRetries = 30, initialDelayMs = 500.0)
    println("Connected. Remote agent reports type: '$agentType'")

    val greedy = GreedyHeuristicAgent()
    val gameParams = GameParams(numPlanets = 10, maxTicks = maxTicks)

    remoteAgent.prepareToPlayAs(Player.Player1, gameParams)
    greedy.prepareToPlayAs(Player.Player2, gameParams)

    val initialState = GameStateFactory(gameParams).createGame()
    val model = ForwardModel(initialState.deepCopy(), gameParams)

    var remoteAttempted = 0
    var remoteLegal = 0
    var remoteTimeouts = 0

    while (!model.isTerminal()) {
        val stateCopy = model.state.deepCopy()

        val (remoteAction, timedOut) = getActionWithTimeout(remoteAgent, stateCopy, timeoutMillis)
        if (timedOut) remoteTimeouts++
        if (remoteAction != Action.DO_NOTHING) {
            remoteAttempted++
            if (isLegalAction(model.state, Player.Player1, remoteAction)) remoteLegal++
        }

        val greedyAction = greedy.getAction(stateCopy)
        model.step(mapOf(Player.Player1 to remoteAction, Player.Player2 to greedyAction))
    }

    remoteAgent.processGameOver(model.state)

    val ticksPlayed = model.state.gameTick
    println("Game finished: ${model.statusString()}")
    println("Remote agent: attemptedMoves=$remoteAttempted legalMoves=$remoteLegal timeouts=$remoteTimeouts/$ticksPlayed")

    check(ticksPlayed > 0) { "SMOKE TEST FAILED: game did not advance a single tick" }
    check(model.isTerminal()) { "SMOKE TEST FAILED: loop exited without reaching a terminal state" }
    check(remoteAttempted > 0) {
        "SMOKE TEST FAILED: remote agent never attempted a single non-DO_NOTHING action over $ticksPlayed ticks"
    }
    check(remoteLegal > 0) {
        "SMOKE TEST FAILED: remote agent never produced a single legal action over $ticksPlayed ticks"
    }
    check(remoteTimeouts < ticksPlayed) {
        "SMOKE TEST FAILED: remote agent timed out on every single tick ($remoteTimeouts/$ticksPlayed)"
    }

    println("SMOKE TEST PASSED: $ticksPlayed ticks, $remoteLegal/$remoteAttempted legal moves, " +
        "$remoteTimeouts timeouts, agentType='$agentType'")
}
