package ours.harness

import competition_entry.GreedyHeuristicAgent
import games.planetwars.agents.DoNothingAgent
import games.planetwars.agents.evo.SimpleEvoAgent
import kotlinx.coroutines.runBlocking
import ours.RheaAgent
import ours.sparring.EgoRoiAgent
import ours.sparring.GalacticArmadaAgent
import ours.sparring.PassivePuncherAgent
import ours.sparring.TitansHeuristicAgent
import ours.sparring.planetwarriorv2.PlanetWarriorV2Agent
import ours.sparring.sebba14.Sebba14ChampionAgent
import kotlin.math.max

/*
 * ours.harness.RunTournament
 *
 * The full local sparring tournament: an all-pairs round robin over our whole RheaAgent line
 * plus every ported/authored sparring agent, run through the existing ours.harness engine
 * (LeagueRunner / MatchRunner in Harness.kt - not modified) and written out as
 * tournament.md / tournament.json / tournament_report.html via ours.harness.Tournament.
 *
 * Fixed-unit-of-search budgets (NOT wall clock) - see "Budget choices" below for why and how
 * these were picked. The point of using a fixed unit of search rather than a wall-clock budget
 * everywhere it's available is exactly the same reasoning as RheaAgent.fixedRollouts already
 * documents: this machine may be shared with other work while the tournament runs, and a
 * clock-based budget would silently turn CPU contention into a phantom skill difference.
 *
 * Roster (12 agents):
 *   - our line: Litten (defaults), Torracat, Incineroar, Incineroar-Z - all RheaAgent configs
 *     (see ours/RheaAgent.kt companion factories), all at fixedRollouts = SEARCH_BUDGET.
 *   - Titans Heuristic, Galactic Armada, Passive Puncher - existing ours/sparring ports (cheap
 *     one-ply heuristics, no search budget to fix).
 *   - Sebba14Champion - newly ported real PUCT/UCT MCTS (ours/sparring/sebba14/), at
 *     fixedSims = SEARCH_BUDGET (a deviation from upstream added specifically for this
 *     reproducibility requirement - see Mcts.kt's port-notes header).
 *   - PlanetWarriorV2 - newly ported rolling-horizon evolutionary agent
 *     (ours/sparring/planetwarriorv2/), at fixedEvals = SEARCH_BUDGET (same kind of deviation,
 *     see PlanetWarriorV2Agent.kt's port-notes header).
 *   - EgoRoi - newly authored heuristic-only reimplementation of egocentric-gnn-master's
 *     sniper (ours/sparring/EgoRoiAgent.kt), no search budget (one-ply heuristic).
 *   - GreedyHeuristicAgent, SimpleEvoAgent - framework baselines (competition_entry /
 *     games.planetwars.agents.evo), same config already used in RunLeague.kt / RunSparring.kt.
 *     SimpleEvoAgent's `nEvals` is already a plain iteration count in that class (no clock), so
 *     it needed no deviation to be reproducible.
 *
 * Budget choices:
 *   SEARCH_BUDGET = 1200 "units of search" per move, applied uniformly to every agent that
 *   exposes a deterministic search-budget knob (RheaAgent.fixedRollouts, the new
 *   Mcts.fixedSims, the new PlanetWarriorV2Agent.fixedEvals). This is NOT a claim that one
 *   RheaAgent rollout, one Mcts simulation, and one PlanetWarriorV2 evaluation cost the same
 *   number of FLOPs - they don't (a RheaAgent rollout simulates a full horizon+tailTicks
 *   playout, ~184-202 ticks; an Mcts simulation does one tree descent plus, at the frontier, one
 *   80-tick two-sided rollout; a PlanetWarriorV2 evaluation forward-simulates up to
 *   sequenceLength/3 = 150 ticks). They are the same rough ORDER OF MAGNITUDE of simulated game
 *   ticks per unit, which is what "comparable" can honestly mean without profiling each engine's
 *   inner loop - and, more importantly, all three are then reproducible and immune to whatever
 *   else is running on this machine, which is the property this tournament actually needs.
 *
 * ≥25 mirrored pairs (50 games) per pairing, all-pairs round robin, coroutine-parallel across
 * cores (LeagueRunner), deterministic per-pair seeding (Harness.deriveSeed) off one master seed.
 */

private const val SEARCH_BUDGET = 1200

private fun rheaLitten(): RheaAgent = RheaAgent(fixedRollouts = SEARCH_BUDGET)

// torracat()/incineroar()/incineroarZ() (RheaAgent.kt companion factories) only take a
// timeBudgetMillis knob, not fixedRollouts - so these mirror those factories' parameter sets
// exactly (see ours/RheaAgent.kt for the provenance/justification of each parameter there) but
// construct RheaAgent directly so fixedRollouts can be set instead of racing the clock.
private fun rheaTorracat(): RheaAgent = RheaAgent(
    fixedRollouts = SEARCH_BUDGET,
    reinforce = true,
    oppModel = "none",
    useOpponentModel = false,
    warmup = true,
    firstMoveFraction = 0.6,
)

private fun rheaIncineroar(): RheaAgent = RheaAgent(
    fixedRollouts = SEARCH_BUDGET,
    horizon = 42,
    reinforce = true,
    oppModel = "none",
    useOpponentModel = false,
    warmup = true,
    firstMoveFraction = 0.6,
)

private fun rheaIncineroarZ(): RheaAgent = RheaAgent(
    fixedRollouts = SEARCH_BUDGET,
    horizon = 42,
    reinforce = true,
    oppModel = "none",
    useOpponentModel = false,
    warmup = true,
    firstMoveFraction = 0.6,
    sizeFloor = true,
    discount = 0.93,
)

private fun buildRoster(): List<NamedAgentFactory> = listOf(
    NamedAgentFactory("Litten") { rheaLitten() },
    NamedAgentFactory("Torracat") { rheaTorracat() },
    NamedAgentFactory("Incineroar") { rheaIncineroar() },
    NamedAgentFactory("Incineroar-Z") { rheaIncineroarZ() },
    NamedAgentFactory("TitansHeuristic") { TitansHeuristicAgent() },
    NamedAgentFactory("GalacticArmada") { GalacticArmadaAgent() },
    NamedAgentFactory("PassivePuncher") { PassivePuncherAgent() },
    NamedAgentFactory("Sebba14Champion") { Sebba14ChampionAgent(fixedSims = SEARCH_BUDGET) },
    NamedAgentFactory("PlanetWarriorV2") { PlanetWarriorV2Agent(fixedEvals = SEARCH_BUDGET) },
    NamedAgentFactory("EgoRoi") { EgoRoiAgent() },
    NamedAgentFactory("GreedyHeuristicAgent") { GreedyHeuristicAgent() },
    NamedAgentFactory("SimpleEvoAgent") {
        SimpleEvoAgent(
            useShiftBuffer = true,
            nEvals = 15,
            sequenceLength = 60,
            opponentModel = DoNothingAgent(),
            probMutation = 0.8,
        )
    },
)

private val BUDGET_NOTES: Map<String, String> = mapOf(
    "Litten" to "RheaAgent defaults, fixedRollouts=$SEARCH_BUDGET",
    "Torracat" to "RheaAgent torracat() config, fixedRollouts=$SEARCH_BUDGET",
    "Incineroar" to "RheaAgent incineroar() config (horizon=42), fixedRollouts=$SEARCH_BUDGET",
    "Incineroar-Z" to "RheaAgent incineroarZ() config (horizon=42, sizeFloor, discount=0.93), fixedRollouts=$SEARCH_BUDGET",
    "TitansHeuristic" to "one-ply heuristic, no search budget",
    "GalacticArmada" to "one-ply heuristic, no search budget",
    "PassivePuncher" to "reactive one-ply heuristic, no search budget",
    "Sebba14Champion" to "ported PUCT/UCT MCTS, fixedSims=$SEARCH_BUDGET (deviation added to Mcts.kt for this tournament; see its port-notes header)",
    "PlanetWarriorV2" to "ported rolling-horizon evolutionary agent, fixedEvals=$SEARCH_BUDGET (deviation added to PlanetWarriorV2Agent.kt for this tournament; see its port-notes header)",
    "EgoRoi" to "one-ply heuristic reimplementation (ROI sniper only), no search budget",
    "GreedyHeuristicAgent" to "framework baseline, one-ply heuristic",
    "SimpleEvoAgent" to "framework baseline, nEvals=15 (already a fixed iteration count, no clock)",
)

private fun pct(x: Double): String = "%.1f%%".format(x * 100.0)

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

fun main(args: Array<String>) = runBlocking {
    // Optional CLI override for smoke-testing: `-Pargs="<nPairsPerMatchup>"`. Defaults to 25
    // pairs (50 games) per pairing, per the tournament brief's minimum.
    val nPairsPerMatchup = args.getOrNull(0)?.toIntOrNull() ?: 25
    val masterSeed = 20260804L // fixed -> fully reproducible run
    val cores = Runtime.getRuntime().availableProcessors()
    val outDir = "results/tournament"

    val agents = buildRoster()

    println("Planet Wars tournament")
    println(
        "master seed = $masterSeed, pairs/matchup = $nPairsPerMatchup " +
            "(=> ${nPairsPerMatchup * 2} games/matchup), agents = ${agents.size}, " +
            "pairings = ${agents.size * (agents.size - 1) / 2}, cores = $cores"
    )
    println("search budget (RheaAgent.fixedRollouts / Mcts.fixedSims / PlanetWarriorV2Agent.fixedEvals) = $SEARCH_BUDGET")
    println()

    val startWall = System.currentTimeMillis()
    val league = Tournament.runAllPairs(agents, nPairsPerMatchup, masterSeed) { result, done, total ->
        val elapsed = (System.currentTimeMillis() - startWall) / 1000.0
        println(
            "[$done/$total, %.1fs] %s vs %s: %d-%d-%d (A winrate %s)".format(
                elapsed, result.nameA, result.nameB, result.winsA, result.winsB, result.draws, pct(result.winRateA)
            )
        )
        System.out.flush()
    }
    val elapsedS = (System.currentTimeMillis() - startWall) / 1000.0

    println("=== League standings (sorted by overall win rate) ===")
    printStandingsTable(league)
    println()
    println(
        "Total games: ${league.totalGames}, wall clock: ${"%.1f".format(elapsedS)}s, " +
            "throughput: ${"%.1f".format(league.gamesPerSecond)} games/s"
    )

    val totalExceptions = league.standings.sumOf { it.exceptions }
    println("Total exceptions across all agents: $totalExceptions" + if (totalExceptions == 0) " (clean run)" else " (!!)")

    val report = Tournament.buildReport(
        league = league,
        agentOrder = agents.map { it.name },
        budgetNotes = BUDGET_NOTES,
        masterSeed = masterSeed,
        nPairsPerMatchup = nPairsPerMatchup,
        cores = cores,
    )
    val files = Tournament.writeAll(report, outDir)
    println()
    println("Wrote:")
    files.forEach { println("  ${it.path}") }
}
