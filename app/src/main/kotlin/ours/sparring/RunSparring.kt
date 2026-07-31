package ours.sparring

import competition_entry.GreedyHeuristicAgent
import kotlinx.coroutines.runBlocking
import ours.RheaAgent
import ours.harness.LeagueResult
import ours.harness.LeagueRunner
import ours.harness.MatchResult
import ours.harness.NamedAgentFactory
import ours.harness.SOFT_TIME_BUDGET_MS
import kotlin.math.max

/*
 * ours.sparring.RunSparring
 *
 * Smoke-test league for the local sparring partners in this package, run through the
 * existing ours.harness (Harness.kt / RunLeague.kt) - no framework files touched.
 *
 * Field: RheaAgent (our search agent, 40ms budget) vs the three ported/authored sparring
 * agents vs the framework's GreedyHeuristicAgent baseline. Only 10 pairs per matchup
 * (20 games) - this is a smoke test to confirm everything compiles, runs, and that the
 * harness's exception counters stay at zero, not a calibration run. Win rates from a run
 * this small - especially on a machine with other concurrent CPU load - are indicative
 * only and should not be used to tune anything.
 */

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
    val nPairsPerMatchup = 10 // smoke test only - not enough games to tune on
    val cores = Runtime.getRuntime().availableProcessors()

    println("Planet Wars sparring smoke league")
    println(
        "master seed = $masterSeed, pairs/matchup = $nPairsPerMatchup " +
            "(=> ${nPairsPerMatchup * 2} games/matchup), cores = $cores"
    )
    println(
        "NOTE: this is a small smoke run, possibly sharing the machine with other work - " +
            "win rates are indicative only, do not tune off of them."
    )
    println()

    val agents = listOf(
        NamedAgentFactory("RheaAgent-40ms") { RheaAgent(timeBudgetMillis = 40) },
        NamedAgentFactory("TitansHeuristic") { TitansHeuristicAgent() },
        NamedAgentFactory("GalacticArmada") { GalacticArmadaAgent() },
        NamedAgentFactory("PassivePuncher") { PassivePuncherAgent() },
        NamedAgentFactory("GreedyHeuristicAgent") { GreedyHeuristicAgent() },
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
    println(
        "Total games: ${league.totalGames}, wall clock: ${"%.1f".format(elapsedS)}s, " +
            "throughput: ${"%.1f".format(league.gamesPerSecond)} games/s"
    )

    val totalExceptions = league.standings.sumOf { it.exceptions }
    println()
    println("Total exceptions across all agents: $totalExceptions" + if (totalExceptions == 0) " (clean run)" else " (!!)")
}
