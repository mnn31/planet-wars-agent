package ours.harness

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/*
 * ours.harness.Tournament
 *
 * Does NOT touch the game-playing engine at all - every individual game is still played by
 * ours.harness.MatchRunner (Harness.kt, untouched by this file), which already provides exactly
 * the coroutine-per-pair parallelism + deterministic per-pair seeding + Wilson CIs +
 * exception/timing instrumentation a matchup needs.
 *
 * What this file adds on top (see [runAllPairs]) is cross-MATCHUP parallelism: Harness.kt's own
 * `LeagueRunner.runLeague` runs the `agents.size choose 2` matchups in a plain sequential for
 * loop, parallelizing only WITHIN a matchup (across its nPairs game-pairs). That is fine for a
 * handful of matchups, but this tournament's roster is large enough (12 agents -> 66 matchups)
 * that running them one at a time leaves most of an 11-core machine idle between matchups (e.g.
 * a matchup between two cheap one-ply heuristics finishes almost instantly and then the whole
 * process blocks on the next matchup starting cold, instead of that idle capacity going to a
 * still-running expensive-search matchup). [runAllPairs] launches every matchup's
 * `MatchRunner.runMatch` call concurrently via `async` on `Dispatchers.Default` and awaits them
 * all; each `runMatch` call still internally launches its own nPairs coroutines the same way it
 * always has, so this is layering one more level of async on the same shared dispatcher pool,
 * not opening new threads - Kotlin's coroutines are cheap enough that this is safe even with a
 * few thousand in flight, and it removes the idle-between-matchups gap entirely. Aggregation
 * into standings then exactly replicates what `LeagueRunner.runLeague` does per matchup, just
 * over results that arrived out of order.
 *
 * The rest of this file turns the resulting LeagueResult into three artifacts:
 *
 *   - tournament.md          human-readable cross-table + standings (markdown)
 *   - tournament.json        the same data as machine-readable JSON
 *   - tournament_report.html a self-contained (no external CDNs/fonts/scripts) dark-friendly
 *                             HTML report: pairwise win-rate heatmap, a standings bar chart
 *                             (inline SVG), and a best/worst-matchup mini-profile per agent
 *
 * The HTML report's data is generated directly from the same in-memory LeagueResult that
 * tournament.json is serialized from (rather than shelling out to read the JSON file back in a
 * separate step) - byte-for-byte the same numbers, just without the redundant
 * write-then-reparse round trip. See RunTournament.kt for the roster and orchestration.
 */
object Tournament {

    /**
     * All-pairs round robin, matchups run CONCURRENTLY (see file header) instead of
     * `LeagueRunner.runLeague`'s sequential-across-matchups loop. Otherwise identical semantics:
     * every distinct pair of agents plays a match of nPairsPerMatchup game-pairs, standings are
     * accumulated the same way, and the result is sorted by win rate descending.
     */
    suspend fun runAllPairs(
        agents: List<NamedAgentFactory>,
        nPairsPerMatchup: Int,
        masterSeed: Long,
        baseGameParams: games.planetwars.core.GameParams? = null,
        /** called (thread-safely) as each matchup finishes - purely for progress visibility */
        onMatchDone: ((MatchResult, done: Int, total: Int) -> Unit)? = null,
    ): LeagueResult = coroutineScope {
        require(agents.map { it.name }.toSet().size == agents.size) { "Agent names must be unique" }
        val startWall = System.currentTimeMillis()

        val pairs = ArrayList<Pair<Int, Int>>()
        for (i in agents.indices) for (j in i + 1 until agents.size) pairs.add(i to j)
        // Dispatch order does not affect RESULTS (each matchup's games are seeded independently
        // of when they happen to run - see deriveSeed below), only how evenly work interleaves on
        // the shared Dispatchers.Default pool. Left in agent-index order, every matchup involving
        // agents[0] (here, the most expensive fixed-search agent) gets submitted first, so cheap
        // one-ply-heuristic-vs-heuristic matchups queue behind a wall of expensive ones and don't
        // report progress for a long time even though their own games are nearly instant. A fixed
        // deterministic shuffle interleaves cheap and expensive matchups so throughput ramps
        // immediately and progress output stays informative throughout the run.
        pairs.shuffle(kotlin.random.Random(masterSeed))
        val total = pairs.size
        val doneCount = java.util.concurrent.atomic.AtomicInteger(0)

        val matches = pairs.map { (i, j) ->
            async(Dispatchers.Default) {
                val a = agents[i]; val b = agents[j]
                val matchupSeed = deriveSeed(masterSeed, i * 1000 + j)
                val result = MatchRunner.runMatch(a.name, a.factory, b.name, b.factory, nPairsPerMatchup, matchupSeed, baseGameParams)
                val done = doneCount.incrementAndGet()
                onMatchDone?.invoke(result, done, total)
                result
            }
        }.awaitAll()

        val standings = agents.associate { it.name to LeagueStanding(it.name) }
        for (result in matches) {
            val sa = standings.getValue(result.nameA)
            sa.wins += result.winsA; sa.losses += result.winsB; sa.draws += result.draws
            sa.gamesPlayed += result.nGames
            sa.actionTimesNanos.addAll(result.actionTimesA)
            sa.exceptions += result.exceptionsA
            sa.softOverruns += result.softOverrunsA

            val sb = standings.getValue(result.nameB)
            sb.wins += result.winsB; sb.losses += result.winsA; sb.draws += result.draws
            sb.gamesPlayed += result.nGames
            sb.actionTimesNanos.addAll(result.actionTimesB)
            sb.exceptions += result.exceptionsB
            sb.softOverruns += result.softOverrunsB
        }

        val totalWallClockMs = System.currentTimeMillis() - startWall
        val totalGames = matches.sumOf { it.nGames }
        val sorted = standings.values.sortedByDescending { it.winRate }
        LeagueResult(matches, sorted, totalWallClockMs, totalGames)
    }

    /** One row of the pairwise cross-table / JSON "pairwise" array - both directions of a match. */
    data class PairwiseRow(
        val a: String,
        val b: String,
        val winsA: Int,
        val winsB: Int,
        val draws: Int,
        val nGames: Int,
        val winRateA: Double,
        val winRateB: Double,
        val ciA: Pair<Double, Double>,
        val ciB: Pair<Double, Double>,
        val gamesPerSecond: Double,
        val exceptionsA: Int,
        val exceptionsB: Int,
        val softOverrunsA: Int,
        val softOverrunsB: Int,
    )

    class Report(
        val agentNames: List<String>,
        val standings: List<LeagueStanding>, // already sorted by win rate desc (from LeagueResult)
        val pairwise: List<PairwiseRow>,
        /** matrix[i][j] = win rate of agentNames[i] vs agentNames[j]; NaN on the diagonal / unknown */
        val winRateMatrix: Array<DoubleArray>,
        val budgetNotes: Map<String, String>,
        val masterSeed: Long,
        val nPairsPerMatchup: Int,
        val cores: Int,
        val totalGames: Int,
        val totalWallClockMs: Long,
        val gamesPerSecond: Double,
        val generatedAt: String,
    )

    fun buildReport(
        league: LeagueResult,
        agentOrder: List<String>,
        budgetNotes: Map<String, String>,
        masterSeed: Long,
        nPairsPerMatchup: Int,
        cores: Int,
    ): Report {
        val idx = agentOrder.withIndex().associate { (i, n) -> n to i }
        val matrix = Array(agentOrder.size) { DoubleArray(agentOrder.size) { Double.NaN } }
        val pairwise = ArrayList<PairwiseRow>()
        for (m in league.matches) {
            pairwise.add(
                PairwiseRow(
                    a = m.nameA, b = m.nameB, winsA = m.winsA, winsB = m.winsB, draws = m.draws, nGames = m.nGames,
                    winRateA = m.winRateA, winRateB = m.winRateB, ciA = m.ciA, ciB = m.ciB,
                    gamesPerSecond = m.gamesPerSecond, exceptionsA = m.exceptionsA, exceptionsB = m.exceptionsB,
                    softOverrunsA = m.softOverrunsA, softOverrunsB = m.softOverrunsB,
                )
            )
            val i = idx.getValue(m.nameA)
            val j = idx.getValue(m.nameB)
            matrix[i][j] = m.winRateA
            matrix[j][i] = m.winRateB
        }
        val now = DateTimeFormatter.ISO_INSTANT.format(Instant.now().atZone(ZoneOffset.UTC))
        return Report(
            agentNames = agentOrder,
            standings = league.standings,
            pairwise = pairwise,
            winRateMatrix = matrix,
            budgetNotes = budgetNotes,
            masterSeed = masterSeed,
            nPairsPerMatchup = nPairsPerMatchup,
            cores = cores,
            totalGames = league.totalGames,
            totalWallClockMs = league.totalWallClockMs,
            gamesPerSecond = league.gamesPerSecond,
            generatedAt = now,
        )
    }

    // ---------------------------------------------------------------------------------- markdown

    private fun pct(x: Double): String = "%.1f%%".format(x * 100.0)

    fun renderMarkdown(r: Report): String {
        val sb = StringBuilder()
        sb.appendLine("# Planet Wars local tournament report")
        sb.appendLine()
        sb.appendLine("Generated: ${r.generatedAt}  ")
        sb.appendLine("Master seed: ${r.masterSeed}  ")
        sb.appendLine("Pairs per matchup: ${r.nPairsPerMatchup} (=> ${r.nPairsPerMatchup * 2} games/matchup)  ")
        sb.appendLine("Cores: ${r.cores}  ")
        sb.appendLine("Total games: ${r.totalGames}, wall clock: ${"%.1f".format(r.totalWallClockMs / 1000.0)}s, throughput: ${"%.1f".format(r.gamesPerSecond)} games/s")
        sb.appendLine()
        sb.appendLine("See `tournament_report.html` in this directory for the visual version (heatmap + standings chart), and `tournament.json` for the raw data.")
        sb.appendLine()

        sb.appendLine("## Search / evaluation budgets")
        sb.appendLine()
        sb.appendLine("| Agent | Budget |")
        sb.appendLine("|---|---|")
        for (name in r.agentNames) {
            sb.appendLine("| $name | ${r.budgetNotes[name] ?: "-"} |")
        }
        sb.appendLine()

        sb.appendLine("## Standings (sorted by overall win rate)")
        sb.appendLine()
        sb.appendLine("| # | Agent | W-L-D | Win rate | 95% CI | Games | p50/p99 (ms) | Exceptions | Slow moves |")
        sb.appendLine("|---:|---|---:|---:|---:|---:|---:|---:|---:|")
        r.standings.forEachIndexed { i, s ->
            val (lo, hi) = s.ci
            sb.appendLine(
                "| ${i + 1} | ${s.name} | ${s.wins}-${s.losses}-${s.draws} | ${pct(s.winRate)} | " +
                    "[${pct(lo)}, ${pct(hi)}] | ${s.gamesPlayed} | ${"%.2f".format(s.p50())}/${"%.2f".format(s.p99())} | " +
                    "${s.exceptions} | ${s.softOverruns} |"
            )
        }
        sb.appendLine()

        sb.appendLine("## Pairwise win-rate cross-table")
        sb.appendLine()
        sb.appendLine("Row agent's win rate against column agent. Diagonal is blank. Read as row-vs-column.")
        sb.appendLine()
        sb.append("| Agent |")
        for (name in r.agentNames) sb.append(" $name |")
        sb.appendLine()
        sb.append("|---|")
        for (name in r.agentNames) sb.append("---:|")
        sb.appendLine()
        for (i in r.agentNames.indices) {
            sb.append("| ${r.agentNames[i]} |")
            for (j in r.agentNames.indices) {
                if (i == j) { sb.append(" - |"); continue }
                val v = r.winRateMatrix[i][j]
                sb.append(if (v.isNaN()) " ? |" else " ${pct(v)} |")
            }
            sb.appendLine()
        }
        sb.appendLine()

        sb.appendLine("## Pairwise match detail")
        sb.appendLine()
        sb.appendLine("| Agent A | Agent B | W-L-D | Win rate A | 95% CI (A) | games/s | Exc A/B | Slow A/B |")
        sb.appendLine("|---|---|---:|---:|---:|---:|---:|---:|")
        for (p in r.pairwise) {
            val (lo, hi) = p.ciA
            sb.appendLine(
                "| ${p.a} | ${p.b} | ${p.winsA}-${p.winsB}-${p.draws} | ${pct(p.winRateA)} | [${pct(lo)}, ${pct(hi)}] | " +
                    "${"%.1f".format(p.gamesPerSecond)} | ${p.exceptionsA}/${p.exceptionsB} | ${p.softOverrunsA}/${p.softOverrunsB} |"
            )
        }
        sb.appendLine()
        return sb.toString()
    }

    // -------------------------------------------------------------------------------------- json

    private fun jsonStr(s: String): String {
        val sb = StringBuilder("\"")
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                else -> sb.append(c)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    private fun jsonNum(x: Double): String = if (x.isNaN() || x.isInfinite()) "null" else x.toString()

    fun renderJson(r: Report): String {
        val sb = StringBuilder()
        sb.append("{\n")
        sb.append("  \"meta\": {\n")
        sb.append("    \"generatedAt\": ${jsonStr(r.generatedAt)},\n")
        sb.append("    \"masterSeed\": ${r.masterSeed},\n")
        sb.append("    \"nPairsPerMatchup\": ${r.nPairsPerMatchup},\n")
        sb.append("    \"nGamesPerMatchup\": ${r.nPairsPerMatchup * 2},\n")
        sb.append("    \"cores\": ${r.cores},\n")
        sb.append("    \"totalGames\": ${r.totalGames},\n")
        sb.append("    \"totalWallClockMs\": ${r.totalWallClockMs},\n")
        sb.append("    \"gamesPerSecond\": ${jsonNum(r.gamesPerSecond)}\n")
        sb.append("  },\n")

        sb.append("  \"agents\": [")
        sb.append(r.agentNames.joinToString(", ") { jsonStr(it) })
        sb.append("],\n")

        sb.append("  \"budgetNotes\": {\n")
        sb.append(r.agentNames.joinToString(",\n") { "    ${jsonStr(it)}: ${jsonStr(r.budgetNotes[it] ?: "")}" })
        sb.append("\n  },\n")

        sb.append("  \"standings\": [\n")
        sb.append(r.standings.withIndex().joinToString(",\n") { (i, s) ->
            val (lo, hi) = s.ci
            "    {\"rank\": ${i + 1}, \"name\": ${jsonStr(s.name)}, \"wins\": ${s.wins}, \"losses\": ${s.losses}, " +
                "\"draws\": ${s.draws}, \"gamesPlayed\": ${s.gamesPlayed}, \"winRate\": ${jsonNum(s.winRate)}, " +
                "\"ciLow\": ${jsonNum(lo)}, \"ciHigh\": ${jsonNum(hi)}, \"p50Ms\": ${jsonNum(s.p50())}, " +
                "\"p99Ms\": ${jsonNum(s.p99())}, \"exceptions\": ${s.exceptions}, \"softOverruns\": ${s.softOverruns}}"
        })
        sb.append("\n  ],\n")

        sb.append("  \"pairwise\": [\n")
        sb.append(r.pairwise.joinToString(",\n") { p ->
            "    {\"a\": ${jsonStr(p.a)}, \"b\": ${jsonStr(p.b)}, \"winsA\": ${p.winsA}, \"winsB\": ${p.winsB}, " +
                "\"draws\": ${p.draws}, \"nGames\": ${p.nGames}, \"winRateA\": ${jsonNum(p.winRateA)}, " +
                "\"winRateB\": ${jsonNum(p.winRateB)}, \"ciLowA\": ${jsonNum(p.ciA.first)}, \"ciHighA\": ${jsonNum(p.ciA.second)}, " +
                "\"gamesPerSecond\": ${jsonNum(p.gamesPerSecond)}, \"exceptionsA\": ${p.exceptionsA}, \"exceptionsB\": ${p.exceptionsB}, " +
                "\"softOverrunsA\": ${p.softOverrunsA}, \"softOverrunsB\": ${p.softOverrunsB}}"
        })
        sb.append("\n  ],\n")

        sb.append("  \"winRateMatrix\": [\n")
        sb.append(r.winRateMatrix.joinToString(",\n") { row ->
            "    [" + row.joinToString(", ") { jsonNum(it).toString() } + "]"
        })
        sb.append("\n  ]\n")

        sb.append("}\n")
        return sb.toString()
    }

    // -------------------------------------------------------------------------------------- html

    /** Green (good) -> yellow -> red (bad) for a win rate in [0,1], as an "rgb(r,g,b)" string. */
    private fun heatColor(winRate: Double): String {
        if (winRate.isNaN()) return "transparent"
        val t = winRate.coerceIn(0.0, 1.0)
        // 0.0 -> red (200,60,60), 0.5 -> amber (200,170,60), 1.0 -> green (60,170,90)
        val (r, g, b) = if (t < 0.5) {
            val u = t / 0.5
            Triple(200, (60 + u * (170 - 60)).toInt(), 60)
        } else {
            val u = (t - 0.5) / 0.5
            Triple((200 - u * (200 - 60)).toInt(), (170 + u * (170 - 170)).toInt(), (60 + u * (90 - 60)).toInt())
        }
        return "rgb($r,$g,$b)"
    }

    private fun esc(s: String): String = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private fun standingsBarChartSvg(r: Report): String {
        val n = r.standings.size
        val rowH = 28
        val chartW = 640
        val labelW = 220
        val barMaxW = chartW - labelW - 60
        val h = n * rowH + 20
        val sb = StringBuilder()
        sb.append("<svg viewBox=\"0 0 $chartW $h\" xmlns=\"http://www.w3.org/2000/svg\" role=\"img\" aria-label=\"Standings by win rate\">")
        r.standings.forEachIndexed { i, s ->
            val y = 10 + i * rowH
            val barW = (s.winRate * barMaxW).coerceIn(0.0, barMaxW.toDouble())
            val color = heatColor(s.winRate)
            sb.append("<text x=\"0\" y=\"${y + rowH / 2 + 4}\" class=\"barlabel\">${esc(s.name)}</text>")
            sb.append("<rect x=\"$labelW\" y=\"$y\" width=\"$barMaxW\" height=\"${rowH - 8}\" class=\"bartrack\" />")
            sb.append("<rect x=\"$labelW\" y=\"$y\" width=\"${"%.1f".format(barW)}\" height=\"${rowH - 8}\" fill=\"$color\" />")
            sb.append("<text x=\"${labelW + barMaxW + 8}\" y=\"${y + rowH / 2 + 4}\" class=\"barvalue\">${pct(s.winRate)}</text>")
        }
        sb.append("</svg>")
        return sb.toString()
    }

    private fun heatmapTableHtml(r: Report): String {
        val sb = StringBuilder()
        sb.append("<div class=\"heatmap-wrap\"><table class=\"heatmap\"><thead><tr><th class=\"corner\"></th>")
        for (name in r.agentNames) sb.append("<th class=\"colhead\"><div class=\"rot\">${esc(name)}</div></th>")
        sb.append("</tr></thead><tbody>")
        for (i in r.agentNames.indices) {
            sb.append("<tr><th class=\"rowhead\">${esc(r.agentNames[i])}</th>")
            for (j in r.agentNames.indices) {
                if (i == j) { sb.append("<td class=\"diag\">-</td>"); continue }
                val v = r.winRateMatrix[i][j]
                val color = heatColor(v)
                val label = if (v.isNaN()) "?" else pct(v)
                sb.append("<td style=\"background:$color\" title=\"${esc(r.agentNames[i])} vs ${esc(r.agentNames[j])}: $label\">$label</td>")
            }
            sb.append("</tr>")
        }
        sb.append("</tbody></table></div>")
        return sb.toString()
    }

    private fun miniProfilesHtml(r: Report): String {
        val sb = StringBuilder()
        sb.append("<div class=\"profiles\">")
        for (i in r.agentNames.indices) {
            val name = r.agentNames[i]
            var bestJ = -1; var bestV = Double.NEGATIVE_INFINITY
            var worstJ = -1; var worstV = Double.POSITIVE_INFINITY
            for (j in r.agentNames.indices) {
                if (i == j) continue
                val v = r.winRateMatrix[i][j]
                if (v.isNaN()) continue
                if (v > bestV) { bestV = v; bestJ = j }
                if (v < worstV) { worstV = v; worstJ = j }
            }
            val standing = r.standings.firstOrNull { it.name == name }
            sb.append("<div class=\"profile-card\">")
            sb.append("<h3>${esc(name)}</h3>")
            if (standing != null) {
                sb.append("<div class=\"profile-stat\">Overall win rate: <b>${pct(standing.winRate)}</b> (${standing.wins}-${standing.losses}-${standing.draws}, ${standing.gamesPlayed} games)</div>")
                sb.append("<div class=\"profile-stat\">Budget: ${esc(r.budgetNotes[name] ?: "-")}</div>")
            }
            if (bestJ >= 0) sb.append("<div class=\"profile-stat good\">Best matchup: vs ${esc(r.agentNames[bestJ])} (${pct(bestV)})</div>")
            if (worstJ >= 0) sb.append("<div class=\"profile-stat bad\">Worst matchup: vs ${esc(r.agentNames[worstJ])} (${pct(worstV)})</div>")
            sb.append("</div>")
        }
        sb.append("</div>")
        return sb.toString()
    }

    fun renderHtml(r: Report): String {
        val css = """
            :root {
              --bg: #0f1216; --panel: #171b21; --text: #e6e9ef; --muted: #9aa4b2;
              --border: #2a2f38; --accent: #6fb3ff;
            }
            @media (prefers-color-scheme: light) {
              :root { --bg: #f5f6f8; --panel: #ffffff; --text: #1a1d23; --muted: #545c68; --border: #dde1e7; --accent: #1c6fd6; }
            }
            :root[data-theme="dark"] { --bg: #0f1216; --panel: #171b21; --text: #e6e9ef; --muted: #9aa4b2; --border: #2a2f38; --accent: #6fb3ff; }
            :root[data-theme="light"] { --bg: #f5f6f8; --panel: #ffffff; --text: #1a1d23; --muted: #545c68; --border: #dde1e7; --accent: #1c6fd6; }
            * { box-sizing: border-box; }
            body { background: var(--bg); color: var(--text); font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Helvetica, Arial, sans-serif; margin: 0; padding: 24px; }
            h1 { font-size: 1.5rem; margin: 0 0 4px 0; }
            h2 { font-size: 1.15rem; margin: 32px 0 12px 0; border-bottom: 1px solid var(--border); padding-bottom: 6px; }
            h3 { font-size: 1rem; margin: 0 0 8px 0; }
            .meta { color: var(--muted); font-size: 0.9rem; margin-bottom: 8px; }
            .panel { background: var(--panel); border: 1px solid var(--border); border-radius: 10px; padding: 16px; margin-bottom: 20px; overflow-x: auto; }
            table { border-collapse: collapse; font-size: 0.85rem; }
            th, td { padding: 6px 10px; text-align: right; white-space: nowrap; }
            th.rowhead, td:first-child { text-align: left; }
            table.standings th { color: var(--muted); border-bottom: 1px solid var(--border); text-align: right; }
            table.standings th:nth-child(2) { text-align: left; }
            table.standings td:nth-child(2) { text-align: left; font-weight: 600; }
            table.standings tr:nth-child(even) { background: rgba(127,127,127,0.06); }
            .heatmap-wrap { overflow-x: auto; }
            table.heatmap th, table.heatmap td { border: 1px solid var(--border); text-align: center; font-size: 0.78rem; padding: 4px 8px; color: #111; }
            table.heatmap th.rowhead { color: var(--text); background: var(--panel); text-align: left; }
            table.heatmap th.corner { background: var(--panel); border: none; }
            table.heatmap th.colhead { color: var(--text); background: var(--panel); height: 90px; vertical-align: bottom; }
            table.heatmap .rot { writing-mode: vertical-rl; transform: rotate(180deg); white-space: nowrap; margin: 0 auto; }
            table.heatmap td.diag { background: var(--panel); color: var(--muted); }
            .barlabel { font-size: 12px; fill: var(--text); }
            .barvalue { font-size: 12px; fill: var(--muted); }
            .bartrack { fill: rgba(127,127,127,0.15); }
            .profiles { display: grid; grid-template-columns: repeat(auto-fill, minmax(240px, 1fr)); gap: 12px; }
            .profile-card { background: var(--panel); border: 1px solid var(--border); border-radius: 10px; padding: 12px 14px; }
            .profile-stat { font-size: 0.85rem; color: var(--muted); margin-top: 4px; }
            .profile-stat b { color: var(--text); }
            .profile-stat.good { color: #4caf70; }
            .profile-stat.bad { color: #e0655f; }
            .legend { display: flex; align-items: center; gap: 6px; font-size: 0.8rem; color: var(--muted); margin-top: 8px; }
            .legend .swatch { width: 14px; height: 14px; border-radius: 3px; display: inline-block; }
            footer { color: var(--muted); font-size: 0.8rem; margin-top: 32px; }
        """.trimIndent()

        val sb = StringBuilder()
        sb.append("<!doctype html>\n<html lang=\"en\">\n<head>\n<meta charset=\"utf-8\">\n")
        sb.append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n")
        sb.append("<title>Planet Wars Tournament Report</title>")
        sb.append("<style>\n$css\n</style>\n</head>\n<body>\n")
        sb.append("<h1>Planet Wars local tournament report</h1>")
        sb.append("<div class=\"meta\">Generated ${esc(r.generatedAt)} &middot; master seed ${r.masterSeed} &middot; ")
        sb.append("${r.nPairsPerMatchup} pairs/matchup (${r.nPairsPerMatchup * 2} games/matchup) &middot; ${r.cores} cores &middot; ")
        sb.append("${r.totalGames} total games in ${"%.1f".format(r.totalWallClockMs / 1000.0)}s (${"%.1f".format(r.gamesPerSecond)} games/s)</div>")

        sb.append("<h2>Standings</h2><div class=\"panel\">")
        sb.append("<table class=\"standings\"><thead><tr><th>#</th><th>Agent</th><th>W-L-D</th><th>Win rate</th><th>95% CI</th><th>Games</th><th>p50/p99 (ms)</th><th>Exc</th><th>Slow</th></tr></thead><tbody>")
        r.standings.forEachIndexed { i, s ->
            val (lo, hi) = s.ci
            sb.append(
                "<tr><td>${i + 1}</td><td>${esc(s.name)}</td><td>${s.wins}-${s.losses}-${s.draws}</td>" +
                    "<td>${pct(s.winRate)}</td><td>[${pct(lo)}, ${pct(hi)}]</td><td>${s.gamesPlayed}</td>" +
                    "<td>${"%.2f".format(s.p50())}/${"%.2f".format(s.p99())}</td><td>${s.exceptions}</td><td>${s.softOverruns}</td></tr>"
            )
        }
        sb.append("</tbody></table></div>")

        sb.append("<h2>Standings by win rate</h2><div class=\"panel\">")
        sb.append(standingsBarChartSvg(r))
        sb.append("</div>")

        sb.append("<h2>Pairwise win-rate heatmap</h2><div class=\"panel\">")
        sb.append("<div class=\"meta\">Row agent's win rate against column agent (green = row agent favoured, red = column agent favoured).</div>")
        sb.append(heatmapTableHtml(r))
        sb.append("<div class=\"legend\"><span class=\"swatch\" style=\"background:${heatColor(0.05)}\"></span>0%")
        sb.append("<span class=\"swatch\" style=\"background:${heatColor(0.5)}\"></span>50%")
        sb.append("<span class=\"swatch\" style=\"background:${heatColor(0.95)}\"></span>100%</div>")
        sb.append("</div>")

        sb.append("<h2>Per-agent profile</h2><div class=\"panel\">")
        sb.append(miniProfilesHtml(r))
        sb.append("</div>")

        sb.append("<footer>ours.harness.Tournament / RunTournament.kt &middot; local calibration only, never submitted to the league.</footer>")
        sb.append("\n</body>\n</html>\n")
        return sb.toString()
    }

    // -------------------------------------------------------------------------------- filesystem

    fun writeAll(r: Report, outDir: String): List<File> {
        val dir = File(outDir)
        dir.mkdirs()
        val mdFile = File(dir, "tournament.md")
        val jsonFile = File(dir, "tournament.json")
        val htmlFile = File(dir, "tournament_report.html")
        mdFile.writeText(renderMarkdown(r))
        jsonFile.writeText(renderJson(r))
        htmlFile.writeText(renderHtml(r))
        return listOf(mdFile, jsonFile, htmlFile)
    }
}
