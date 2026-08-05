package ours.sparring.necrozma

import competition_entry.GreedyHeuristicAgent
import games.planetwars.agents.PlanetWarsAgent
import ours.RheaAgent
import ours.harness.AgentFactory
import ours.harness.MatchRunner
import ours.harness.Wilson
import games.planetwars.core.Player
import ours.sparring.EgoRoiAgent
import ours.sparring.GalacticArmadaAgent
import ours.sparring.PassivePuncherAgent
import ours.sparring.TitansHeuristicAgent
import ours.sparring.planetwarriorv2.PlanetWarriorV2Agent
import ours.sparring.sebba14.Sebba14ChampionAgent
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/*
 * ours.sparring.necrozma.RunNecro - the Necrozma experiment driver.
 *
 * Deliberately a separate driver from ours.RunExp (which belongs to the main lineage and is
 * read-only for this workstream). Built on the same ours.harness primitives, so mirrored
 * seeded game-pairs and Wilson CIs are identical and results are directly comparable.
 *
 * ALL measurement uses fixed-iteration search budgets (`fixed=N`), never wall-clock, because
 * another workstream shares this machine. Concurrency is capped by -Dpw.conc.
 *
 * usage:
 *   java -Dpw.conc=5 -Dpw.seed=... -cp <jar> ours.sparring.necrozma.RunNecroKt <mode> <args>
 *
 *   field  <pairs> <cfg>                 Necrozma(cfg) vs every ported field agent
 *   h2h    <pairs> <specA> <specB>       head to head, mirrored pairs
 *   sweep  <pairs> <baseSpec> <spec...>  every spec played head to head vs baseSpec
 *
 * A spec is either
 *   necro:<k=v,...>   a NecrozmaAgent configuration
 *   rhea:<k=v,...>    a RheaAgent configuration (fixed=, horizon=, ... - see below)
 *   incineroar | incineroarZ | maskedRoyal | torracat  (with :fixed=N)
 *   titans | armada | puncher | greedy | sebba14 | pwv2 | egoroi
 */

private const val DEFAULT_FIXED = 1200

// --------------------------------------------------------------------------------------
// spec parsing
// --------------------------------------------------------------------------------------

private fun kv(body: String): Map<String, String> =
    body.split(',').filter { it.isNotBlank() }.associate {
        val (k, v) = it.split('=', limit = 2); k.trim() to v.trim()
    }

private fun necroFactory(body: String, label: String): AgentFactory {
    val m = kv(body)
    fun i(k: String, d: Int) = m[k]?.toInt() ?: d
    fun dd(k: String, d: Double) = m[k]?.toDouble() ?: d
    fun b(k: String, d: Boolean) = m[k]?.toBoolean() ?: d
    val counter = AtomicInteger()
    val base = label.hashCode().toLong() * 0x9E3779B97F4A7C15uL.toLong()
    return {
        NecrozmaAgent(
            horizon = i("horizon", 42),
            macroTicks = i("macro", 1),
            tailTicks = i("tail", 160),
            growthFactor = dd("growth", 1.0),
            planetWeight = dd("planetW", 10.0),
            transitWeight = dd("transitW", 0.85),
            discount = dd("discount", 0.93),
            evalPeriod = i("evalPeriod", 10),
            probMutation = dd("pmut", 0.15),
            restartAfter = i("restart", 400),
            srcRanks = i("src", 4),
            tgtRanks = i("tgt", 4),
            evalSquash = dd("squash", 1000.0),
            elimBonus = dd("elim", 100000.0),
            fixedRollouts = i("fixed", DEFAULT_FIXED),
            timeBudgetMillis = (m["budget"]?.toLong() ?: 40L),
            warmup = b("warmup", true),
            rngSeed = base + counter.getAndIncrement() * 0x100000001B3L,
            project = b("project", true),
            timedDefence = b("timedDef", true),
            srcMode = m["srcMode"] ?: "garrison",
            slotW = dd("slotW", 0.0),
            evac = b("evac", false),
            reinforce = b("reinforce", true),
            sizeFloor = b("sizeFloor", true),
        ) as PlanetWarsAgent
    }
}

private fun rheaFactory(body: String, label: String): AgentFactory {
    val m = kv(body)
    fun i(k: String, d: Int) = m[k]?.toInt() ?: d
    fun dd(k: String, d: Double) = m[k]?.toDouble() ?: d
    fun b(k: String, d: Boolean) = m[k]?.toBoolean() ?: d
    val counter = AtomicInteger()
    val base = label.hashCode().toLong() * 0x9E3779B97F4A7C15uL.toLong()
    return {
        RheaAgent(
            timeBudgetMillis = (m["budget"]?.toLong() ?: 40L),
            horizon = i("horizon", 24),
            tailTicks = i("tail", 160),
            planetWeight = dd("planetW", 10.0),
            transitWeight = dd("transitW", 0.85),
            discount = dd("discount", 0.97),
            fixedRollouts = i("fixed", DEFAULT_FIXED),
            oppModel = m["opp"] ?: "greedy",
            useOpponentModel = (m["opp"] ?: "greedy") != "none",
            warmup = b("warmup", false),
            reinforce = b("reinforce", false),
            firstMoveFraction = dd("firstMoveFraction", 1.0),
            sizeFloor = b("sizeFloor", false),
            evalSquash = dd("squash", 0.0),
            rngSeed = base + counter.getAndIncrement() * 0x100000001B3L,
        ) as PlanetWarsAgent
    }
}

private fun presetRhea(name: String, body: String, label: String): AgentFactory {
    val m = kv(body)
    val fixed = m["fixed"]?.toInt() ?: DEFAULT_FIXED
    val budget = m["budget"]?.toLong() ?: 40L
    val counter = AtomicInteger()
    val base = label.hashCode().toLong() * 0x9E3779B97F4A7C15uL.toLong()
    return {
        val seed = base + counter.getAndIncrement() * 0x100000001B3L
        val a = when (name) {
            "torracat" -> RheaAgent.torracat(budget)
            "incineroar" -> RheaAgent.incineroar(budget)
            "incineroarz" -> RheaAgent.incineroarZ(budget)
            "maskedroyal" -> RheaAgent.maskedRoyal(budget)
            else -> throw IllegalArgumentException("unknown preset '$name'")
        }
        // rebuild with the fixed-rollout budget and a deterministic seed
        RheaAgent(
            timeBudgetMillis = budget, horizon = a.horizon, tailTicks = a.tailTicks,
            planetWeight = a.planetWeight, transitWeight = a.transitWeight, discount = a.discount,
            fixedRollouts = fixed, oppModel = a.oppModel, useOpponentModel = a.useOpponentModel,
            warmup = a.warmup, reinforce = a.reinforce, firstMoveFraction = a.firstMoveFraction,
            sizeFloor = a.sizeFloor, evalSquash = a.evalSquash, rngSeed = seed,
        ) as PlanetWarsAgent
    }
}

fun resolve(spec: String): Pair<String, AgentFactory> {
    val head = spec.substringBefore(':').lowercase()
    val body = spec.substringAfter(':', "")
    val m = kv(body)
    val fixed = m["fixed"]?.toInt() ?: DEFAULT_FIXED
    return when (head) {
        "necro", "necrozma" -> "Necro[$body]" to necroFactory(body, "N$body")
        "rhea" -> "Rhea[$body]" to rheaFactory(body, "R$body")
        "torracat", "incineroar", "incineroarz", "maskedroyal" ->
            "$head[$body]" to presetRhea(head, body, "P$head$body")
        "titans" -> "TitansHeuristic" to { TitansHeuristicAgent() as PlanetWarsAgent }
        "armada" -> "GalacticArmada" to { GalacticArmadaAgent() as PlanetWarsAgent }
        "puncher" -> "PassivePuncher" to { PassivePuncherAgent() as PlanetWarsAgent }
        "greedy" -> "GreedyHeuristic" to { GreedyHeuristicAgent() as PlanetWarsAgent }
        "egoroi" -> "EgoRoi" to { EgoRoiAgent() as PlanetWarsAgent }
        "sebba14" -> "Sebba14Champion" to { Sebba14ChampionAgent(fixedSims = fixed) as PlanetWarsAgent }
        "pwv2" -> "PlanetWarriorV2" to { PlanetWarriorV2Agent(fixedEvals = fixed) as PlanetWarsAgent }
        else -> throw IllegalArgumentException("unknown spec '$spec'")
    }
}

// --------------------------------------------------------------------------------------
// result plumbing
// --------------------------------------------------------------------------------------

class Res(val nameA: String, val nameB: String) {
    var winsA = 0; var winsB = 0; var draws = 0
    var aP1Wins = 0; var aP1Games = 0; var aP2Wins = 0; var aP2Games = 0
    var excA = 0; var excB = 0
    var maxMsA = 0.0; var maxMsB = 0.0

    val n: Int get() = winsA + winsB + draws
    val scoreA: Double get() = winsA + 0.5 * draws
    val wrA: Double get() = if (n == 0) 0.0 else scoreA / n
    val ci: Pair<Double, Double> get() = Wilson.interval(scoreA, n)
    val sig: Boolean get() = ci.first > 0.5

    fun line(): String {
        val (lo, hi) = ci
        val p1 = if (aP1Games == 0) 0.0 else 100.0 * aP1Wins / aP1Games
        val p2 = if (aP2Games == 0) 0.0 else 100.0 * aP2Wins / aP2Games
        return ("%-30s vs %-24s %3d-%3d-%2d  WR=%5.1f%%  CI=[%5.1f%%,%5.1f%%]%s  seat=%.0f/%.0f  " +
            "maxMs=%.0f/%.0f  exc=%d/%d").format(
            nameA.take(30), nameB.take(24), winsA, winsB, draws, 100 * wrA, 100 * lo, 100 * hi,
            if (sig) " SIG" else "    ", p1, p2, maxMsA, maxMsB, excA, excB
        )
    }
}

fun run(nameA: String, fa: AgentFactory, nameB: String, fb: AgentFactory, nPairs: Int, seed: Long, conc: Int): Res {
    val res = Res(nameA, nameB)
    val pool = Executors.newFixedThreadPool(conc)
    val done = AtomicInteger()
    val outcomes = try {
        pool.invokeAll((0 until nPairs).map { idx ->
            Callable {
                val o = MatchRunner.playPair(idx, fa, fb, seed, null)
                val d = done.incrementAndGet()
                if (d % 10 == 0) System.err.println("      ... $d/$nPairs pairs")
                o
            }
        }).map { it.get() }.flatten()
    } finally { pool.shutdown() }

    for (o in outcomes) {
        val aWon = if (o.agentAWasPlayer1) o.winner == Player.Player1 else o.winner == Player.Player2
        val bWon = if (o.agentAWasPlayer1) o.winner == Player.Player2 else o.winner == Player.Player1
        when {
            o.winner == Player.Neutral -> res.draws++
            aWon -> res.winsA++
            bWon -> res.winsB++
        }
        if (o.agentAWasPlayer1) { res.aP1Games++; if (aWon) res.aP1Wins++ }
        else { res.aP2Games++; if (aWon) res.aP2Wins++ }
        for (t in o.agentATimesNanos) { val ms = t / 1e6; if (ms > res.maxMsA) res.maxMsA = ms }
        for (t in o.agentBTimesNanos) { val ms = t / 1e6; if (ms > res.maxMsB) res.maxMsB = ms }
        res.excA += o.agentAExceptions
        res.excB += o.agentBExceptions
    }
    return res
}

// --------------------------------------------------------------------------------------

private fun fieldSpecs(fixed: Int) = listOf(
    "titans", "armada", "sebba14:fixed=$fixed", "pwv2:fixed=$fixed", "egoroi", "greedy", "puncher",
)

fun main(args: Array<String>) {
    val mode = args.getOrNull(0) ?: "field"
    val conc = (System.getProperty("pw.conc")?.toIntOrNull() ?: 4).coerceAtMost(5)
    val seed = System.getProperty("pw.seed")?.toLongOrNull() ?: 900001L
    System.err.println("# mode=$mode conc=$conc seed=$seed")
    val t0 = System.currentTimeMillis()

    when (mode) {
        "field" -> {
            val pairs = args[1].toInt()
            val spec = args[2]
            val (na, fa) = resolve(spec)
            val fixed = kv(spec.substringAfter(':', ""))["fixed"]?.toInt() ?: DEFAULT_FIXED
            println("=== $na vs the ported field, $pairs pairs (${pairs * 2} games) each, seed $seed ===")
            for (os in fieldSpecs(fixed)) {
                val (nb, fb) = resolve(os)
                val r = run(na, fa, nb, fb, pairs, seed, conc)
                println(r.line())
            }
        }
        "h2h" -> {
            val pairs = args[1].toInt()
            val (na, fa) = resolve(args[2])
            val (nb, fb) = resolve(args[3])
            println(run(na, fa, nb, fb, pairs, seed, conc).line())
        }
        "sweep" -> {
            val pairs = args[1].toInt()
            val (nb, fb) = resolve(args[2])
            println("=== sweep vs $nb, $pairs pairs (${pairs * 2} games) per cell, seed $seed ===")
            for (i in 3 until args.size) {
                val (na, fa) = resolve(args[i])
                println(run(na, fa, nb, fb, pairs, seed, conc).line())
            }
        }
        else -> throw IllegalArgumentException("unknown mode '$mode'")
    }
    System.err.println("# done in ${(System.currentTimeMillis() - t0) / 1000}s")
}
