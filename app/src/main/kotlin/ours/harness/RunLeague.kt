package ours.harness

import competition_entry.GreedyHeuristicAgent
import games.planetwars.agents.DoNothingAgent
import games.planetwars.agents.evo.SimpleEvoAgent
import games.planetwars.agents.random.BetterRandomAgent
import kotlinx.coroutines.runBlocking
import kotlin.math.max

private fun pct(x: Double): String = "%.1f%%".format(x * 100.0)

private fun printMatchTable(results: List<MatchResult>) {
    val nameWidth = max(20, results.flatMap { listOf(it.nameA, it.nameB) }.maxOf { it.length })
    val header = listOf(
        "Agent A".padEnd(nameWidth), "Agent B".padEnd(nameWidth),
        "W-L-D".padStart(11), "WinRate A".padStart(10), "95% CI".padStart(17),
        "p50/p99 A (ms)".padStart(16), "p50/p99 B (ms)".padStart(16), "games/s".padStart(8),
    )
    println(header.joinToString(" | "))
    println("-".repeat(header.sumOf { it.length + 3 }))
    for (r in results) {
        val (lo, hi) = r.ciA
        val row = listOf(
            r.nameA.padEnd(nameWidth),
            r.nameB.padEnd(nameWidth),
            "${r.winsA}-${r.winsB}-${r.draws}".padStart(11),
            pct(r.winRateA).padStart(10),
            "[${pct(lo)}, ${pct(hi)}]".padStart(17),
            "%.2f/%.2f".format(r.p50A(), r.p99A()).padStart(16),
            "%.2f/%.2f".format(r.p50B(), r.p99B()).padStart(16),
            "%.1f".format(r.gamesPerSecond).padStart(8),
        )
        println(row.joinToString(" | "))
        if (r.exceptionsA > 0 || r.exceptionsB > 0 || r.softOverrunsA > 0 || r.softOverrunsB > 0) {
            println(
                "    [!] exceptions A/B: ${r.exceptionsA}/${r.exceptionsB}   " +
                    "soft-budget(>${SOFT_TIME_BUDGET_MS.toInt()}ms) overruns A/B: ${r.softOverrunsA}/${r.softOverrunsB}"
            )
        }
    }
}

private fun printStandingsTable(league: LeagueResult) {
    val nameWidth = max(20, league.standings.maxOf { it.name.length })
    val header = listOf(
        "#".padStart(3), "Agent".padEnd(nameWidth), "W-L-D".padStart(11),
        "WinRate".padStart(9), "95% CI".padStart(17), "Games".padStart(6),
        "p50/p99 (ms)".padStart(14), "Exc".padStart(5), "SlowMoves".padStart(9),
    )
    println(header.joinToString(" | "))
    println("-".repeat(header.sumOf { it.length + 3 }))
    league.standings.forEachIndexed { i, s ->
        val (lo, hi) = s.ci
        val row = listOf(
            "${i + 1}".padStart(3),
            s.name.padEnd(nameWidth),
            "${s.wins}-${s.losses}-${s.draws}".padStart(11),
            pct(s.winRate).padStart(9),
            "[${pct(lo)}, ${pct(hi)}]".padStart(17),
            "${s.gamesPlayed}".padStart(6),
            "%.2f/%.2f".format(s.p50(), s.p99()).padStart(14),
            "${s.exceptions}".padStart(5),
            "${s.softOverruns}".padStart(9),
        )
        println(row.joinToString(" | "))
    }
}

fun main() = runBlocking {
    val masterSeed = 20260731L // fixed -> fully reproducible run
    val nPairsPerMatchup = 50 // -> 100 games per pairing, played across CPU cores
    val cores = Runtime.getRuntime().availableProcessors()

    println("Planet Wars evaluation harness")
    println("master seed = $masterSeed, pairs/matchup = $nPairsPerMatchup (=> ${nPairsPerMatchup * 2} games/matchup), cores = $cores")
    println()

    val agents = listOf(
        NamedAgentFactory("SimpleEvoAgent") {
            SimpleEvoAgent(
                useShiftBuffer = true,
                nEvals = 15,
                sequenceLength = 60,
                opponentModel = DoNothingAgent(),
                probMutation = 0.8,
            )
        },
        NamedAgentFactory("GreedyHeuristicAgent") { GreedyHeuristicAgent() },
        NamedAgentFactory("BetterRandomAgent") { BetterRandomAgent() },
    )

    val startWall = System.currentTimeMillis()
    val league = LeagueRunner.runLeague(agents, nPairsPerMatchup, masterSeed)
    val elapsedS = (System.currentTimeMillis() - startWall) / 1000.0

    println("=== Pairwise match results ===")
    printMatchTable(league.matches)
    println()
    println("=== League standings (sorted by overall win rate) ===")
    printStandingsTable(league)
    println()
    println("Total games: ${league.totalGames}, wall clock: ${"%.1f".format(elapsedS)}s, throughput: ${"%.1f".format(league.gamesPerSecond)} games/s")
}
