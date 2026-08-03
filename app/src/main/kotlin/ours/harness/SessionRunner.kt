package ours.harness

import games.planetwars.agents.Action
import games.planetwars.agents.PlanetWarsAgent
import games.planetwars.core.ForwardModel
import games.planetwars.core.GameParamGenerator
import games.planetwars.core.GameParams
import games.planetwars.core.GameStateFactory
import games.planetwars.core.Player

/*
 * ours.harness.SessionRunner - a league PAIRING, not a set of independent games.
 *
 * intel.md A.11: the league creates ONE agent object per websocket session and reuses it for
 * every game of the 20-game pairing; `processGameOver` and `end` are never called by
 * GameRunnerCoRoutines, and `prepareToPlayAs` is the only per-game hook. Every experiment in
 * EXPERIMENTS.md so far has built a fresh agent per game, so nothing measured there can see
 * cross-game state at all.
 *
 * This runner reproduces the real thing: the two agent objects are constructed once and then
 * play `nGames` games against each other, alternating seats, on maps derived deterministically
 * from the session seed so that two different agents can be compared over the identical
 * sequence of games.
 */
object SessionRunner {

    /** Returns (games won by agentA, games played). Draws count as half a win, rounded down. */
    fun runSession(
        agentA: PlanetWarsAgent,
        agentB: PlanetWarsAgent,
        nGames: Int,
        sessionSeed: Long,
        baseGameParams: GameParams? = null,
    ): Pair<Int, Int> {
        var wins = 0
        for (g in 0 until nGames) {
            val seed = deriveSeed(sessionSeed, g)
            val params = (baseGameParams ?: GameParamGenerator.randomParams(seed)).copy(newMapEachRun = false)
            val map = GameStateFactory(params, seed).createGame()
            val aIsP1 = g % 2 == 0
            val p1 = if (aIsP1) agentA else agentB
            val p2 = if (aIsP1) agentB else agentA
            val model = ForwardModel(map.deepCopy(), params)
            p1.prepareToPlayAs(Player.Player1, params)
            p2.prepareToPlayAs(Player.Player2, params)
            while (!model.isTerminal()) {
                val a1 = try { p1.getAction(model.state.deepCopy()) } catch (t: Throwable) { Action.doNothing() }
                val a2 = try { p2.getAction(model.state.deepCopy()) } catch (t: Throwable) { Action.doNothing() }
                model.step(mapOf(Player.Player1 to a1, Player.Player2 to a2))
            }
            val winner = model.getLeader()
            // processGameOver is deliberately NOT called: GameRunnerCoRoutines never calls it
            // (intel.md A.11), so any adaptation that depended on it would work here and fail
            // in the league. An adaptive agent must get everything from getAction/prepareToPlayAs.
            if (aIsP1 && winner == Player.Player1) wins++
            else if (!aIsP1 && winner == Player.Player2) wins++
        }
        return wins to nGames
    }
}
