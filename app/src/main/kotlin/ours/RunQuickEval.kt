package ours

import competition_entry.GreedyHeuristicAgent
import games.planetwars.agents.PlanetWarsAgent
import games.planetwars.agents.evo.SimpleEvoAgent
import games.planetwars.agents.random.CarefulRandomAgent
import games.planetwars.core.ForwardModel
import games.planetwars.core.GameParamGenerator
import games.planetwars.core.GameParams
import games.planetwars.core.GameStateFactory
import games.planetwars.core.Player
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Head to head evaluation of [RheaAgent] against the shipped baselines.
 *
 * Games are played in pairs on the same map with the sides swapped, using
 * randomised GameParamGenerator parameters. Runs in parallel across cores.
 *
 * usage: runQuickEval [nGamesPerMatchup] [timeBudgetMillis] [maxTicks] [which] [threads]
 *   which: both | greedy | evo | qualifier | trace | sweep | bench
 *
 * e.g. ./gradlew runQuickEval -Pargs="100 40 2000 both"
 */

/**
 * The agent the qualifier gate scores: whatever `AGENT_IMPL` makes ServerMain serve.
 *
 * Deliberately NOT `ours.server.buildLeagueAgent()` itself. On the RHEA path that wrapper reads
 * its budget from `AGENT_BUDGET_MS`, which would silently discard this task's `budget` argument
 * and change what the existing `40 40 1000 qualifier` invocation has always measured. So the
 * RHEA branch reproduces the previous expression exactly, and only the Heracross branch is new.
 * Heracross ignores `budget` because it is compute-flat - there is no budget to give it.
 */
private fun qualifierSubject(budget: Long): PlanetWarsAgent =
    if ((System.getenv("AGENT_IMPL")?.lowercase() ?: "heracross") == "rhea") {
        RheaAgent(timeBudgetMillis = budget)
    } else {
        ours.sparring.heracross.MegaEvolutionAgent(
            ours.sparring.heracross.MegaEvolutionAgent.MegaForm.HERACROSS
        )
    }

private fun playGame(
    a1: PlanetWarsAgent,
    a2: PlanetWarsAgent,
    params: GameParams,
    mapSeed: Long,
): Player {
    val state = GameStateFactory(params, seed = mapSeed).createGame()
    val fm = ForwardModel(state.deepCopy(), params)
    a1.prepareToPlayAs(Player.Player1, params)
    a2.prepareToPlayAs(Player.Player2, params)
    while (!fm.isTerminal()) {
        val actions = mapOf(
            Player.Player1 to a1.getAction(fm.state.deepCopy()),
            Player.Player2 to a2.getAction(fm.state.deepCopy()),
        )
        fm.step(actions)
    }
    return fm.getLeader()
}

class MatchResult {
    val wins = AtomicInteger()
    val losses = AtomicInteger()
    val draws = AtomicInteger()

    // tracked per side: maps are point symmetric so these should be close to equal.
    // A large gap is a red flag for a player-indexing bug in the agent.
    val winsAsP1 = AtomicInteger()
    val gamesAsP1 = AtomicInteger()
    val winsAsP2 = AtomicInteger()
    val gamesAsP2 = AtomicInteger()

    fun record(r: Int, asPlayer1: Boolean) {
        when {
            r == 1 -> wins.incrementAndGet()
            r == -1 -> losses.incrementAndGet()
            else -> draws.incrementAndGet()
        }
        if (asPlayer1) {
            gamesAsP1.incrementAndGet(); if (r == 1) winsAsP1.incrementAndGet()
        } else {
            gamesAsP2.incrementAndGet(); if (r == 1) winsAsP2.incrementAndGet()
        }
    }

    fun total() = wins.get() + losses.get() + draws.get()
    fun winRate() = wins.get().toDouble() / total().coerceAtLeast(1)
    override fun toString(): String {
        val p1 = 100.0 * winsAsP1.get() / gamesAsP1.get().coerceAtLeast(1)
        val p2 = 100.0 * winsAsP2.get() / gamesAsP2.get().coerceAtLeast(1)
        return "W=${wins.get()} L=${losses.get()} D=${draws.get()}  winRate=${"%.1f".format(100.0 * winRate())}%" +
                "  (asP1 ${"%.0f".format(p1)}% / asP2 ${"%.0f".format(p2)}%)"
    }
}

fun runMatchup(
    name: String,
    nGames: Int,
    nThreads: Int,
    maxTicks: Int,
    makeUs: () -> PlanetWarsAgent,
    makeThem: () -> PlanetWarsAgent,
    fixedParams: GameParams? = null,
): MatchResult {
    val res = MatchResult()
    val pool = Executors.newFixedThreadPool(nThreads)
    val tasks = ArrayList<Callable<Unit>>()
    val nPairs = (nGames + 1) / 2
    val done = AtomicInteger()
    for (pair in 0 until nPairs) {
        val seed = 1_000_003L * pair + 17
        tasks.add(Callable {
            val params = fixedParams
                ?: GameParamGenerator.randomParams(seed).copy(maxTicks = maxTicks, newMapEachRun = false)
            // game A: we are Player1
            val rA = playGame(makeUs(), makeThem(), params, seed)
            res.record(if (rA == Player.Player1) 1 else if (rA == Player.Player2) -1 else 0, true)
            // game B: same map, sides swapped
            val rB = playGame(makeThem(), makeUs(), params, seed)
            res.record(if (rB == Player.Player2) 1 else if (rB == Player.Player1) -1 else 0, false)
            val d = done.incrementAndGet()
            if (d % 10 == 0) println("  [$name] $d/$nPairs pairs done -> $res")
        })
    }
    pool.invokeAll(tasks)
    pool.shutdown()
    return res
}

private fun benchmark(budget: Long) {
    println("--- rollout throughput benchmark ---")
    for (nPlanets in intArrayOf(10, 20, 30)) {
        val params = GameParamGenerator.randomParams(nPlanets.toLong()).copy(numPlanets = nPlanets)
        val state = GameStateFactory(params, seed = 42L).createGame()
        val agent = RheaAgent(timeBudgetMillis = budget)
        // cold start: this is the move that also pays for the FastSim precompute
        agent.prepareToPlayAs(Player.Player1, params)
        val coldStart = System.nanoTime()
        agent.getAction(state.deepCopy())
        val coldMs = (System.nanoTime() - coldStart) / 1e6
        // warm up the JIT
        repeat(30) { agent.getAction(state.deepCopy()) }
        var rollouts = 0L
        var nanos = 0L
        var worst = 0L
        repeat(50) {
            agent.getAction(state.deepCopy())
            rollouts += agent.lastRollouts
            nanos += agent.lastNanos
            if (agent.lastNanos > worst) worst = agent.lastNanos
        }
        val ms = nanos / 1e6
        println(
            ("planets=%2d  rollouts/move=%.0f  rollouts/ms=%.1f  lookahead=%d ticks  " +
                    "worstMove=%.1fms  coldStartMove=%.1fms").format(
                nPlanets, rollouts / 50.0, rollouts / ms,
                agent.horizon * agent.macroTicks + agent.tailTicks, worst / 1e6, coldMs
            )
        )
    }
}

fun main(args: Array<String>) {
    val nGames = args.getOrNull(0)?.toIntOrNull() ?: 100
    val budget = args.getOrNull(1)?.toLongOrNull() ?: 40L
    val maxTicks = args.getOrNull(2)?.toIntOrNull() ?: 2000
    val which = args.getOrNull(3) ?: "both"
    val nThreads = args.getOrNull(4)?.toIntOrNull()
        ?: (Runtime.getRuntime().availableProcessors() - 1).coerceAtLeast(1)

    println("RheaAgent evaluation: nGames=$nGames budget=${budget}ms maxTicks=$maxTicks threads=$nThreads which=$which")

    if (which == "bench") {
        benchmark(budget)
        return
    }
    benchmark(budget)

    val t0 = System.currentTimeMillis()

    // The league qualifier gate: >=60% averaged over CarefulRandomAgent and
    // GreedyHeuristicAgent at 40ms/move on GameParams(numPlanets=20, maxTicks=1000).
    //
    // This gate evaluates THE AGENT THIS BRANCH ACTUALLY SERVES, not a hardcoded RheaAgent.
    // It used to build `RheaAgent(timeBudgetMillis = budget)` directly, which was correct while
    // RHEA was the only thing ServerMain could serve. Now that `AGENT_IMPL` selects the served
    // agent, a hardcoded RheaAgent here would report a PASS for an agent the submission image
    // does not contain - a gate that cannot fail is not a gate. See ours/server/ServerMain.kt.
    if (which == "qualifier") {
        val qp = GameParams(numPlanets = 20, maxTicks = 1000, newMapEachRun = false)
        val served = { qualifierSubject(budget) }
        println("QUALIFIER subject                 : ${served().getAgentType()}")
        val rc = runMatchup("qual vs CarefulRandom", nGames, nThreads, 1000,
            served, { CarefulRandomAgent() }, fixedParams = qp)
        val rg = runMatchup("qual vs Greedy", nGames, nThreads, 1000,
            served, { GreedyHeuristicAgent() }, fixedParams = qp)
        println("QUALIFIER vs CarefulRandomAgent   : $rc")
        println("QUALIFIER vs GreedyHeuristicAgent : $rg")
        println("QUALIFIER average win rate        : ${"%.1f".format(50.0 * (rc.winRate() + rg.winRate()))}%  (gate is 60%)")
        println("total wall clock: ${(System.currentTimeMillis() - t0) / 1000.0}s")
        return
    }

    // trace a handful of games tick by tick, to see where the game is won or lost
    if (which == "trace") {
        for (pair in 0 until nGames) {
            val seed = 1_000_003L * pair + 17
            val params = GameParamGenerator.randomParams(seed).copy(maxTicks = maxTicks, newMapEachRun = false)
            val state = GameStateFactory(params, seed = seed).createGame()
            val us = RheaAgent(timeBudgetMillis = budget)
            val them = GreedyHeuristicAgent()
            val fm = ForwardModel(state.deepCopy(), params)
            us.prepareToPlayAs(Player.Player1, params)
            them.prepareToPlayAs(Player.Player2, params)
            println("== game $pair: planets=${params.numPlanets} speed=${"%.2f".format(params.transporterSpeed)} neutralRatio=${"%.2f".format(params.initialNeutralRatio)}")
            var launches1 = 0
            while (!fm.isTerminal()) {
                val a1 = us.getAction(fm.state.deepCopy())
                val a2 = them.getAction(fm.state.deepCopy())
                if (a1.sourcePlanetId >= 0) launches1++
                fm.step(mapOf(Player.Player1 to a1, Player.Player2 to a2))
                if (fm.state.gameTick % 100 == 0) {
                    val ps = fm.state.planets
                    val p1 = ps.count { it.owner == Player.Player1 }
                    val p2 = ps.count { it.owner == Player.Player2 }
                    val pn = ps.count { it.owner == Player.Neutral }
                    val t1 = ps.count { it.transporter?.owner == Player.Player1 }
                    val t2 = ps.count { it.transporter?.owner == Player.Player2 }
                    println(
                        "  t=%4d  us: planets=%2d ships=%7.1f inflight=%d | them: planets=%2d ships=%7.1f inflight=%d | neutral=%d | ourLaunchAttempts=%d"
                            .format(fm.state.gameTick, p1, fm.getShips(Player.Player1), t1, p2, fm.getShips(Player.Player2), t2, pn, launches1)
                    )
                }
            }
            println("  RESULT: ${fm.getLeader()}  (us=${"%.1f".format(fm.getShips(Player.Player1))} them=${"%.1f".format(fm.getShips(Player.Player2))})")
        }
        return
    }

    // parameter sweep used while tuning the agent; edit the list and re-run
    if (which == "sweep") {
        val configs: List<Pair<String, () -> PlanetWarsAgent>> = listOf(
            "adaptive gf1.0" to { RheaAgent(budget) },
            "adaptive gf0.5" to { RheaAgent(budget, growthFactor = 0.5) },
            "adaptive gf2.0" to { RheaAgent(budget, growthFactor = 2.0) },
            "gf1.0 disc1.0" to { RheaAgent(budget, discount = 1.0) },
            "gf1.0 cap300" to { RheaAgent(budget, growthWeightCap = 300.0) },
            "gf1.0 puretail" to { RheaAgent(budget, horizon = 1, tailTicks = 200) },
        )
        for ((label, factory) in configs) {
            val r = runMatchup(label, nGames, nThreads, maxTicks, factory, { GreedyHeuristicAgent() })
            println("SWEEP  $label -> $r")
        }
        println("total wall clock: ${(System.currentTimeMillis() - t0) / 1000.0}s")
        return
    }

    if (which == "both" || which == "greedy") {
        val r = runMatchup("vs Greedy", nGames, nThreads, maxTicks,
            { RheaAgent(timeBudgetMillis = budget) }, { GreedyHeuristicAgent() })
        println("RheaAgent vs GreedyHeuristicAgent : $r")
    }
    if (which == "both" || which == "evo") {
        val r = runMatchup("vs SimpleEvo", nGames, nThreads, maxTicks,
            { RheaAgent(timeBudgetMillis = budget) }, { SimpleEvoAgent() })
        println("RheaAgent vs SimpleEvoAgent       : $r")
    }
    println("total wall clock: ${(System.currentTimeMillis() - t0) / 1000.0}s")
}
