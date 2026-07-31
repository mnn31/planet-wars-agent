package ours.harness

import games.planetwars.agents.Action
import games.planetwars.agents.PlanetWarsAgent
import games.planetwars.core.GameParamGenerator
import games.planetwars.core.GameParams
import games.planetwars.core.GameState
import games.planetwars.core.GameStateFactory
import games.planetwars.core.Player
import games.planetwars.runners.GameRunner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.math.sqrt

/*
 * ours.harness.Harness
 *
 * A local evaluation harness for Planet Wars agents, built entirely on top of the
 * public PlanetWarsAgent interface plus the existing GameRunner / GameParamGenerator /
 * GameStateFactory infrastructure. No framework files are modified.
 *
 * Design:
 *   - A "match" between two named agent factories plays nPairs game-pairs.
 *   - Each pair draws one random GameParams + one generated map (both seeded from a
 *     derived per-pair seed, so a pair is fully reproducible from the master seed).
 *   - The SAME map/params are used for both games in a pair, with sides swapped, to
 *     cancel out first-player / map-position advantage.
 *   - Game-pairs are dispatched across the coroutine Default dispatcher (a fixed pool
 *     sized to available CPU cores), so a whole match runs in parallel across cores.
 *   - Every agent call is wrapped so a thrown exception counts as "do nothing" rather
 *     than crashing the match, and per-move wall-clock time is recorded for p50/p99
 *     reporting. No hard timeout is enforced in this version.
 */

typealias AgentFactory = () -> PlanetWarsAgent

data class NamedAgentFactory(val name: String, val factory: AgentFactory)

/** Soft budget (ms) used only for reporting how many moves ran "slow" - not enforced. */
const val SOFT_TIME_BUDGET_MS: Double = 40.0

/**
 * Wraps a PlanetWarsAgent so that:
 *  - any exception thrown by getAction/prepareToPlayAs/processGameOver is swallowed and
 *    treated as a do-nothing action (the match keeps going instead of crashing)
 *  - per-move wall-clock time is recorded (nanoseconds)
 *
 * One instance is used per (agent, single game) - i.e. never shared across games/threads -
 * so the internal mutable list needs no synchronization.
 */
class InstrumentedAgent(private val inner: PlanetWarsAgent) : PlanetWarsAgent {
    val actionTimesNanos: MutableList<Long> = ArrayList()
    var exceptionCount: Int = 0
        private set

    override fun getAction(gameState: GameState): Action {
        val start = System.nanoTime()
        val action = try {
            inner.getAction(gameState)
        } catch (t: Throwable) {
            exceptionCount++
            Action.doNothing()
        }
        actionTimesNanos.add(System.nanoTime() - start)
        return action
    }

    override fun getAgentType(): String = safeAgentType()

    override fun prepareToPlayAs(player: Player, params: GameParams, opponent: String?): String {
        return try {
            inner.prepareToPlayAs(player, params, opponent)
        } catch (t: Throwable) {
            exceptionCount++
            safeAgentType()
        }
    }

    override fun processGameOver(finalState: GameState) {
        try {
            inner.processGameOver(finalState)
        } catch (t: Throwable) {
            exceptionCount++
        }
    }

    private fun safeAgentType(): String = try {
        inner.getAgentType()
    } catch (t: Throwable) {
        "Unknown"
    }
}

/** Outcome of a single game within a pair (one of the two swapped games). */
data class GameOutcome(
    val pairIndex: Int,
    val swapIndex: Int, // 0 = A as Player1, 1 = B as Player1
    val winner: Player, // Player1 / Player2 / Neutral(draw), per ForwardModel.getLeader()
    val agentAWasPlayer1: Boolean,
    val agentATimesNanos: List<Long>,
    val agentBTimesNanos: List<Long>,
    val agentAExceptions: Int,
    val agentBExceptions: Int,
    val ticks: Int,
)

/** SplitMix64-style deterministic seed derivation: same (masterSeed, index) always -> same seed. */
fun deriveSeed(masterSeed: Long, index: Int): Long {
    var z = masterSeed + index.toLong() * 0x9E3779B97F4A7C15uL.toLong() // golden-ratio increment
    z = (z xor (z ushr 30)) * 0xBF58476D1CE4E5B9uL.toLong()
    z = (z xor (z ushr 27)) * 0x94D049BB133111EBuL.toLong()
    return z xor (z ushr 31)
}

object Wilson {
    /**
     * 95% (or given z) Wilson score interval for a (possibly fractional, e.g. wins + 0.5*draws)
     * number of successes out of n trials.
     */
    fun interval(successes: Double, n: Int, z: Double = 1.959963985): Pair<Double, Double> {
        if (n <= 0) return 0.0 to 0.0
        val phat = (successes / n).coerceIn(0.0, 1.0)
        val z2 = z * z
        val denom = 1.0 + z2 / n
        val center = phat + z2 / (2.0 * n)
        val margin = z * sqrt(phat * (1 - phat) / n + z2 / (4.0 * n * n))
        val low = ((center - margin) / denom).coerceIn(0.0, 1.0)
        val high = ((center + margin) / denom).coerceIn(0.0, 1.0)
        return low to high
    }
}

private fun percentileMs(sortedNanos: List<Long>, p: Double): Double {
    if (sortedNanos.isEmpty()) return 0.0
    val idx = ((p / 100.0) * (sortedNanos.size - 1)).toInt().coerceIn(0, sortedNanos.size - 1)
    return sortedNanos[idx] / 1_000_000.0
}

/** Aggregated result of a full match (many game-pairs) between two named agents. */
class MatchResult(
    val nameA: String,
    val nameB: String,
) {
    var winsA: Int = 0
    var winsB: Int = 0
    var draws: Int = 0
    val actionTimesA: MutableList<Long> = ArrayList()
    val actionTimesB: MutableList<Long> = ArrayList()
    var exceptionsA: Int = 0
    var exceptionsB: Int = 0
    var softOverrunsA: Int = 0
    var softOverrunsB: Int = 0
    var wallClockMs: Long = 0

    val nGames: Int get() = winsA + winsB + draws
    val winRateA: Double get() = if (nGames == 0) 0.0 else (winsA + 0.5 * draws) / nGames
    val winRateB: Double get() = if (nGames == 0) 0.0 else (winsB + 0.5 * draws) / nGames
    val ciA: Pair<Double, Double> get() = Wilson.interval(winsA + 0.5 * draws, nGames)
    val ciB: Pair<Double, Double> get() = Wilson.interval(winsB + 0.5 * draws, nGames)
    val gamesPerSecond: Double get() = if (wallClockMs <= 0) nGames.toDouble() else nGames * 1000.0 / wallClockMs

    fun p50A() = percentileMs(actionTimesA.sorted(), 50.0)
    fun p99A() = percentileMs(actionTimesA.sorted(), 99.0)
    fun p50B() = percentileMs(actionTimesB.sorted(), 50.0)
    fun p99B() = percentileMs(actionTimesB.sorted(), 99.0)

    fun absorb(o: GameOutcome) {
        val aTimes: List<Long>
        val bTimes: List<Long>
        val aExc: Int
        val bExc: Int
        val aWon: Boolean
        val bWon: Boolean
        if (o.agentAWasPlayer1) {
            aTimes = o.agentATimesNanos; bTimes = o.agentBTimesNanos
            aExc = o.agentAExceptions; bExc = o.agentBExceptions
            aWon = o.winner == Player.Player1
            bWon = o.winner == Player.Player2
        } else {
            aTimes = o.agentATimesNanos; bTimes = o.agentBTimesNanos
            aExc = o.agentAExceptions; bExc = o.agentBExceptions
            aWon = o.winner == Player.Player2
            bWon = o.winner == Player.Player1
        }
        when {
            o.winner == Player.Neutral -> draws++
            aWon -> winsA++
            bWon -> winsB++
        }
        actionTimesA.addAll(aTimes)
        actionTimesB.addAll(bTimes)
        exceptionsA += aExc
        exceptionsB += bExc
        softOverrunsA += aTimes.count { it / 1_000_000.0 > SOFT_TIME_BUDGET_MS }
        softOverrunsB += bTimes.count { it / 1_000_000.0 > SOFT_TIME_BUDGET_MS }
    }
}

object MatchRunner {

    /**
     * Plays a single game between p1Inner (as Player1) and p2Inner (as Player2) on the given
     * pre-generated map/params. Returns the winner (per ForwardModel.getLeader(), i.e. total
     * ships at terminal state - matches GameRunner's own convention), the number of ticks
     * played, and the two instrumented agent wrappers (for extracting timing/exception data).
     */
    private fun playSingleGame(
        params: GameParams,
        map: GameState,
        p1Inner: PlanetWarsAgent,
        p2Inner: PlanetWarsAgent,
    ): Triple<Player, Int, Pair<InstrumentedAgent, InstrumentedAgent>> {
        val agent1 = InstrumentedAgent(p1Inner)
        val agent2 = InstrumentedAgent(p2Inner)
        val runner = GameRunner(agent1, agent2, params)
        // params.newMapEachRun is forced false by the caller, so this sticks; runGame() calls
        // newGame() first, which (since newMapEachRun == false) will NOT regenerate the map.
        runner.gameState = map
        val finalModel = runner.runGame()
        return Triple(finalModel.getLeader(), finalModel.state.gameTick, agent1 to agent2)
    }

    /** Plays one game-pair (2 games, same map/params, sides swapped). Runs synchronously - callers parallelize across pairs. */
    fun playPair(
        pairIndex: Int,
        factoryA: AgentFactory,
        factoryB: AgentFactory,
        masterSeed: Long,
        baseGameParams: GameParams?,
    ): List<GameOutcome> {
        val seed = deriveSeed(masterSeed, pairIndex)
        val params = (baseGameParams ?: GameParamGenerator.randomParams(seed)).copy(newMapEachRun = false)
        val map = GameStateFactory(params, seed).createGame()

        // Game 1: A as Player1, B as Player2
        val (winner1, ticks1, agents1) = playSingleGame(params, map, factoryA(), factoryB())
        val outcome1 = GameOutcome(
            pairIndex = pairIndex, swapIndex = 0, winner = winner1, agentAWasPlayer1 = true,
            agentATimesNanos = agents1.first.actionTimesNanos, agentBTimesNanos = agents1.second.actionTimesNanos,
            agentAExceptions = agents1.first.exceptionCount, agentBExceptions = agents1.second.exceptionCount,
            ticks = ticks1,
        )

        // Game 2: B as Player1, A as Player2 (identical map/params)
        val (winner2, ticks2, agents2) = playSingleGame(params, map, factoryB(), factoryA())
        val outcome2 = GameOutcome(
            pairIndex = pairIndex, swapIndex = 1, winner = winner2, agentAWasPlayer1 = false,
            agentATimesNanos = agents2.second.actionTimesNanos, agentBTimesNanos = agents2.first.actionTimesNanos,
            agentAExceptions = agents2.second.exceptionCount, agentBExceptions = agents2.first.exceptionCount,
            ticks = ticks2,
        )

        return listOf(outcome1, outcome2)
    }

    /**
     * Runs a full match: nPairs game-pairs (2*nPairs games total) between agentA and agentB,
     * dispatched across CPU cores via coroutines, and returns the aggregated MatchResult.
     *
     * If baseGameParams is null (default), each pair draws its own random GameParams via
     * GameParamGenerator (seeded per-pair from masterSeed) - i.e. league-style randomized maps.
     * Pass a fixed GameParams to run every pair on params of a fixed shape (map itself is still
     * randomized per pair, seeded).
     */
    suspend fun runMatch(
        nameA: String,
        factoryA: AgentFactory,
        nameB: String,
        factoryB: AgentFactory,
        nPairs: Int,
        masterSeed: Long,
        baseGameParams: GameParams? = null,
    ): MatchResult = coroutineScope {
        val startWall = System.currentTimeMillis()
        val outcomes = (0 until nPairs).map { pairIdx ->
            async(Dispatchers.Default) {
                playPair(pairIdx, factoryA, factoryB, masterSeed, baseGameParams)
            }
        }.awaitAll().flatten()
        val wallMs = System.currentTimeMillis() - startWall

        val result = MatchResult(nameA, nameB)
        for (o in outcomes) result.absorb(o)
        result.wallClockMs = wallMs
        result
    }
}

/** Standing for one agent, aggregated across every matchup it played in a league. */
class LeagueStanding(val name: String) {
    var wins: Int = 0
    var losses: Int = 0
    var draws: Int = 0
    var gamesPlayed: Int = 0
    val actionTimesNanos: MutableList<Long> = ArrayList()
    var exceptions: Int = 0
    var softOverruns: Int = 0

    val winRate: Double get() = if (gamesPlayed == 0) 0.0 else (wins + 0.5 * draws) / gamesPlayed
    val ci: Pair<Double, Double> get() = Wilson.interval(wins + 0.5 * draws, gamesPlayed)
    fun p50() = percentileMs(actionTimesNanos.sorted(), 50.0)
    fun p99() = percentileMs(actionTimesNanos.sorted(), 99.0)
}

class LeagueResult(
    val matches: List<MatchResult>,
    val standings: List<LeagueStanding>, // sorted by win rate descending
    val totalWallClockMs: Long,
    val totalGames: Int,
) {
    val gamesPerSecond: Double get() = if (totalWallClockMs <= 0) totalGames.toDouble() else totalGames * 1000.0 / totalWallClockMs
}

object LeagueRunner {
    /**
     * All-pairs round robin: every distinct pair of agents plays a match of nPairsPerMatchup
     * game-pairs (each match itself parallelized across cores). Returns per-matchup results
     * plus overall standings sorted by win rate.
     */
    suspend fun runLeague(
        agents: List<NamedAgentFactory>,
        nPairsPerMatchup: Int,
        masterSeed: Long,
        baseGameParams: GameParams? = null,
    ): LeagueResult {
        require(agents.map { it.name }.toSet().size == agents.size) { "Agent names must be unique" }
        val standings = agents.associate { it.name to LeagueStanding(it.name) }
        val matches = ArrayList<MatchResult>()
        val startWall = System.currentTimeMillis()

        for (i in agents.indices) {
            for (j in i + 1 until agents.size) {
                val a = agents[i]
                val b = agents[j]
                // derive a distinct sub-seed per matchup so pairings don't share game seeds
                val matchupSeed = deriveSeed(masterSeed, i * 1000 + j)
                val result = MatchRunner.runMatch(a.name, a.factory, b.name, b.factory, nPairsPerMatchup, matchupSeed, baseGameParams)
                matches.add(result)

                val sa = standings.getValue(a.name)
                sa.wins += result.winsA; sa.losses += result.winsB; sa.draws += result.draws
                sa.gamesPlayed += result.nGames
                sa.actionTimesNanos.addAll(result.actionTimesA)
                sa.exceptions += result.exceptionsA
                sa.softOverruns += result.softOverrunsA

                val sb = standings.getValue(b.name)
                sb.wins += result.winsB; sb.losses += result.winsA; sb.draws += result.draws
                sb.gamesPlayed += result.nGames
                sb.actionTimesNanos.addAll(result.actionTimesB)
                sb.exceptions += result.exceptionsB
                sb.softOverruns += result.softOverrunsB
            }
        }

        val totalWallClockMs = System.currentTimeMillis() - startWall
        val totalGames = matches.sumOf { it.nGames }
        val sorted = standings.values.sortedByDescending { it.winRate }
        return LeagueResult(matches, sorted, totalWallClockMs, totalGames)
    }
}
