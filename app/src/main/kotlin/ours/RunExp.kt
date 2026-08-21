package ours

import competition_entry.GreedyHeuristicAgent
import games.planetwars.agents.PlanetWarsAgent
import games.planetwars.core.GameParamGenerator
import games.planetwars.core.GameParams
import games.planetwars.core.GameStateFactory
import games.planetwars.core.Player
import games.planetwars.agents.random.CarefulRandomAgent
import ours.harness.AgentFactory
import ours.harness.ForensicRunner
import ours.harness.GameRecord
import ours.harness.MatchRunner
import ours.harness.SessionRunner
import ours.harness.Wilson
import ours.harness.deriveSeed
import ours.sparring.AntiCatAgent
import ours.sparring.AntiReplicaAgent
import ours.sparring.GalacticArmadaAgent
import ours.sparring.PassivePuncherAgent
import ours.sparring.TitansHeuristicAgent
import ours.sparring.planetwarriorv2.PlanetWarriorV2Agent
import ours.sparring.sebba14.Sebba14ChampionAgent
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/*
 * ours.RunExp - the Charmeleon experiment driver.
 *
 * Everything here is built on top of ours.harness (mirrored seeded game-pairs, Wilson CIs)
 * without modifying it. The one thing it adds over ours.harness.RunLeague is
 *   (a) arbitrary RheaAgent configurations from the command line, and
 *   (b) per-seat (P1/P2) win rates, which are the regression guard for the FastSim
 *       stepAs seat bug, and which MatchResult does not retain.
 *
 * usage: ./gradlew runExp -Pargs="<mode> <args...>"
 *   gauntlet <pairs> <cfg>                       Rhea(cfg) vs the four sparring partners
 *   h2h      <pairs> <cfgA> <cfgB>               head to head, mirrored pairs
 *   sweep    <pairs> <baseCfg> <cfg1> <cfg2> ... every cfgN played head to head vs baseCfg
 *   xvsx     <pairs> <oppA> <oppB>               two NAMED opponents head to head, no Rhea seat
 *   qual     <pairs> <cfg>                       the 40ms/20-planet/1000-tick qualifier gate
 *   bench    <cfg>                               rollouts per move + cold-start timing
 *
 * A <cfg> is a comma separated key=value list, e.g.
 *   "budget=40,horizon=24,tail=160,opp=greedy"
 * Empty or "-" means every default (which is exactly the shipped Charmander config).
 */

// --------------------------------------------------------------------------------------
// config parsing
// --------------------------------------------------------------------------------------

data class RheaCfg(
    val budget: Long = 40,
    val horizon: Int = 24,
    val macro: Int = 1,
    val tail: Int = 160,
    val growth: Double = 1.0,
    val growthCap: Double = 1e9,
    val planetW: Double = 10.0,
    val transitW: Double = 0.85,
    val discount: Double = 0.97,
    val evalPeriod: Int = 10,
    val pmut: Double = 0.15,
    val restart: Int = 400,
    val oppPeriod: Int = 1,
    val safety: Double = 0.85,
    val src: Int = 4,
    val tgt: Int = 4,
    val fixed: Int = 0,
    val opp: String = "greedy",
    val agg: String = "min",
    val threads: Int = 1,
    val epochs: Int = 1,
    val warmup: Boolean = false,
    val reinforce: Boolean = false,
    val myTail: String = "tail",
    val firstMoveFraction: Double = 1.0,
    val pop: Int = 1,
    val atkMargin: Double = 0.0,
    val defMargin: Double = 0.0,
    val targetInflight: Boolean = false,
    val sizeFloor: Boolean = false,
    val fracSet: String = "blind",
    val inflightDedup: Boolean = false,
    // ---- section 24 evaluation terms ----
    val oppShipW: Double = 1.0,
    val squash: Double = 0.0,
    val squashMode: String = "level",
    val mutPolicy: String = "uniform",
    val nrpaAlpha: Double = 1.0,
    val accept: String = "greedy",
    val annealT0: Double = 0.0,
    val annealT1: Double = 0.0,
    // ---- section 38: speed-adaptive horizon (ours/SpeedAdaptiveRheaAgent.kt) ----
    val speedH: Int = 0,
    val speedThresh: Double = 3.0,
    val termW: Double = 0.0,
    val termTerrW: Double = 0.0,
    val trueTerm: Int = 0,
    val pwDecay: Double = 0.0,
    // ---- section 26: the elimination term ----
    val elimOn: Boolean = true,
    val elimBonus: Double = 100000.0,
    val elimDisc: Boolean = false,
    val elimSq: Boolean = false,
    val elimSpeedW: Double = 0.0,
    val projectDef: Boolean = false,
    val reinforceGate: Boolean = false,
    // ---- session 6: launch-slot pricing and evacuation ----
    val slotW: Double = 0.0,
    val slotMode: String = "count",
    val evac: Boolean = false,
    val evacMode: String = "fallback",
    val reinforceSize: Boolean = false,
    val anytime: Boolean = false,
    val anytimeCap: Double = 0.95,
    // ---- session-adaptive wrapper (ours/SessionAdaptiveAgent.kt) ----
    val adapt: Boolean = false,
    val adaptFrom: Int = 4,
    val adaptAtk: Double = 4.0,
    val adaptDef: Double = 2.0,
    val adaptReactive: Double = 0.20,
    val adaptVerbose: Boolean = false,
    // ---- dusk-necrozma: source-side arrival projection ----
    val projectSrc: Boolean = false,
) {
    /** The bare search agent. */
    fun build(seed: Long?): RheaAgent = RheaAgent(
        timeBudgetMillis = budget, horizon = horizon, macroTicks = macro, tailTicks = tail,
        growthFactor = growth, growthWeightCap = growthCap, planetWeight = planetW,
        transitWeight = transitW, discount = discount, evalPeriod = evalPeriod,
        probMutation = pmut, restartAfter = restart, oppPeriod = oppPeriod,
        useOpponentModel = opp != "none", safetyFraction = safety, rngSeed = seed,
        srcRanks = src, tgtRanks = tgt, fixedRollouts = fixed, oppModel = opp, oppAgg = agg,
        threads = threads, epochs = epochs, warmup = warmup, reinforce = reinforce, myTail = myTail,
        firstMoveFraction = firstMoveFraction, pop = pop,
        attackMargin = atkMargin, reinforceMargin = defMargin, targetInflight = targetInflight,
        sizeFloor = sizeFloor, fracSet = fracSet, inflightDedup = inflightDedup,
        oppShipWeight = oppShipW, evalSquash = squash, squashMode = squashMode,
        mutPolicy = mutPolicy, nrpaAlpha = nrpaAlpha,
        accept = accept, annealT0 = annealT0, annealT1 = annealT1,
        termEvalW = termW, termTerrW = termTerrW,
        trueTerminalTicks = trueTerm, planetWDecayTicks = pwDecay,
        elimOn = elimOn, elimBonus = elimBonus, elimDiscount = elimDisc, elimSquashIn = elimSq,
        elimSpeedW = elimSpeedW,
        projectDefence = projectDef, reinforceGate = reinforceGate,
        slotW = slotW, slotMode = slotMode, evac = evac, evacMode = evacMode,
        reinforceSize = reinforceSize,
        anytime = anytime, anytimeCapFraction = anytimeCap,
        projectSource = projectSrc,
    )

    /** The agent as it would actually be played, i.e. wrapped if session adaptation is on. */
    fun buildAgent(seed: Long?): PlanetWarsAgent {
        // speedH > 0 selects the horizon per game from the map's transporter speed.
        if (speedH > 0) {
            return SpeedAdaptiveRheaAgent(
                slow = copy(horizon = speedH, speedH = 0).build(seed),
                fast = build(seed),
                threshold = speedThresh,
            )
        }
        val r = build(seed)
        if (!adapt) return r
        return SessionAdaptiveAgent(
            inner = r, rhea = r, adaptFromGame = adaptFrom,
            reactiveThreshold = adaptReactive,
            reactiveAttackMargin = adaptAtk, aggressiveReinforceMargin = adaptDef,
            verbose = adaptVerbose,
        )
    }
}

fun parseCfg(spec: String): RheaCfg {
    var c = RheaCfg()
    if (spec.isBlank() || spec == "-") return c
    for (tok in spec.split(',')) {
        if (tok.isBlank()) continue
        val (kRaw, v) = tok.split('=', limit = 2)
        c = when (kRaw.trim()) {
            "budget" -> c.copy(budget = v.toLong())
            "horizon" -> c.copy(horizon = v.toInt())
            "macro" -> c.copy(macro = v.toInt())
            "tail" -> c.copy(tail = v.toInt())
            "growth" -> c.copy(growth = v.toDouble())
            "growthCap" -> c.copy(growthCap = v.toDouble())
            "planetW" -> c.copy(planetW = v.toDouble())
            "transitW" -> c.copy(transitW = v.toDouble())
            "discount" -> c.copy(discount = v.toDouble())
            "evalPeriod" -> c.copy(evalPeriod = v.toInt())
            "pmut" -> c.copy(pmut = v.toDouble())
            "restart" -> c.copy(restart = v.toInt())
            "oppPeriod" -> c.copy(oppPeriod = v.toInt())
            "safety" -> c.copy(safety = v.toDouble())
            "src" -> c.copy(src = v.toInt())
            "tgt" -> c.copy(tgt = v.toInt())
            "fixed" -> c.copy(fixed = v.toInt())
            "opp" -> c.copy(opp = v)
            "agg" -> c.copy(agg = v)
            "threads" -> c.copy(threads = v.toInt())
            "epochs" -> c.copy(epochs = v.toInt())
            "warmup" -> c.copy(warmup = v.toBoolean())
            "reinforce" -> c.copy(reinforce = v.toBoolean())
            "myTail" -> c.copy(myTail = v)
            "firstMove" -> c.copy(firstMoveFraction = v.toDouble())
            "pop" -> c.copy(pop = v.toInt())
            "atkMargin" -> c.copy(atkMargin = v.toDouble())
            "defMargin" -> c.copy(defMargin = v.toDouble())
            "inflight" -> c.copy(targetInflight = v.toBoolean())
            "sizeFloor" -> c.copy(sizeFloor = v.toBoolean())
            "fracSet" -> c.copy(fracSet = v)
            "dedup" -> c.copy(inflightDedup = v.toBoolean())
            "oppShipW" -> c.copy(oppShipW = v.toDouble())
            "squash" -> c.copy(squash = v.toDouble())
            "sqMode" -> c.copy(squashMode = v)
            "mutPolicy" -> c.copy(mutPolicy = v)
            "nrpaAlpha" -> c.copy(nrpaAlpha = v.toDouble())
            "accept" -> c.copy(accept = v)
            "annealT0" -> c.copy(annealT0 = v.toDouble())
            "annealT1" -> c.copy(annealT1 = v.toDouble())
            "speedH" -> c.copy(speedH = v.toInt())
            "speedThresh" -> c.copy(speedThresh = v.toDouble())
            "termW" -> c.copy(termW = v.toDouble())
            "termTerrW" -> c.copy(termTerrW = v.toDouble())
            "trueTerm" -> c.copy(trueTerm = v.toInt())
            "pwDecay" -> c.copy(pwDecay = v.toDouble())
            "elimOn" -> c.copy(elimOn = v.toBoolean())
            "elimBonus" -> c.copy(elimBonus = v.toDouble())
            "elimDisc" -> c.copy(elimDisc = v.toBoolean())
            "elimSq" -> c.copy(elimSq = v.toBoolean())
            "elimSpeedW" -> c.copy(elimSpeedW = v.toDouble())
            "projectDef" -> c.copy(projectDef = v.toBoolean())
            "projectSrc" -> c.copy(projectSrc = v.toBoolean())
            "reinforceGate" -> c.copy(reinforceGate = v.toBoolean())
            "slotW" -> c.copy(slotW = v.toDouble())
            "slotMode" -> c.copy(slotMode = v)
            "evac" -> c.copy(evac = v.toBoolean())
            "evacMode" -> c.copy(evacMode = v)
            "reinforceSize" -> c.copy(reinforceSize = v.toBoolean())
            "anytime" -> c.copy(anytime = v.toBoolean())
            "anytimeCap" -> c.copy(anytimeCap = v.toDouble())
            "adapt" -> c.copy(adapt = v.toBoolean())
            "adaptFrom" -> c.copy(adaptFrom = v.toInt())
            "adaptAtk" -> c.copy(adaptAtk = v.toDouble())
            "adaptDef" -> c.copy(adaptDef = v.toDouble())
            "adaptReactive" -> c.copy(adaptReactive = v.toDouble())
            "adaptVerbose" -> c.copy(adaptVerbose = v.toBoolean())
            else -> throw IllegalArgumentException("unknown config key '$kRaw'")
        }
    }
    return c
}

// --------------------------------------------------------------------------------------
// running matches with per-seat accounting
// --------------------------------------------------------------------------------------

class SeatResult(val nameA: String, val nameB: String) {
    var winsA = 0
    var winsB = 0
    var draws = 0

    // A's record split by the seat A occupied
    var aP1Wins = 0
    var aP1Games = 0
    var aP2Wins = 0
    var aP2Games = 0

    var maxMoveMsA = 0.0
    var maxMoveMsB = 0.0
    var slowA = 0
    var slowB = 0
    var excA = 0
    var excB = 0
    var movesA = 0L

    val n: Int get() = winsA + winsB + draws
    val scoreA: Double get() = winsA + 0.5 * draws
    val wrA: Double get() = if (n == 0) 0.0 else scoreA / n
    val ci: Pair<Double, Double> get() = Wilson.interval(scoreA, n)

    fun line(): String {
        val (lo, hi) = ci
        val p1 = if (aP1Games == 0) 0.0 else 100.0 * aP1Wins / aP1Games
        val p2 = if (aP2Games == 0) 0.0 else 100.0 * aP2Wins / aP2Games
        return ("%-34s vs %-24s  %3d-%3d-%2d  WR=%5.1f%%  CI=[%.1f%%, %.1f%%]  seat P1/P2=%.0f%%/%.0f%%  " +
                "maxMs A/B=%.0f/%.0f  slow=%d/%d  exc=%d/%d").format(
            nameA, nameB, winsA, winsB, draws, 100 * wrA, 100 * lo, 100 * hi, p1, p2,
            maxMoveMsA, maxMoveMsB, slowA, slowB, excA, excB
        )
    }
}

/** True if the Wilson 95% CI for A's win rate lies strictly above 50%. */
fun significantlyBetter(r: SeatResult): Boolean = r.ci.first > 0.5

private const val SLOW_MS = 40.0

// session 6: aggregate "did the new decode option ever fire" counters, filled by `evaltrace`
private val evacFiredTotal = java.util.concurrent.atomic.AtomicLong()
private val evacConsideredTotal = java.util.concurrent.atomic.AtomicLong()
private val rsFiredTotal = java.util.concurrent.atomic.AtomicLong()
private val rsLateTotal = java.util.concurrent.atomic.AtomicLong()

fun runMatch(
    nameA: String, fa: AgentFactory,
    nameB: String, fb: AgentFactory,
    nPairs: Int, masterSeed: Long, conc: Int,
    baseParams: GameParams? = null,
    slowMs: Double = SLOW_MS,
): SeatResult {
    val res = SeatResult(nameA, nameB)
    val pool = Executors.newFixedThreadPool(conc)
    val done = AtomicInteger()
    val outcomes = pool.invokeAll((0 until nPairs).map { idx ->
        Callable {
            val o = MatchRunner.playPair(idx, fa, fb, masterSeed, baseParams)
            val d = done.incrementAndGet()
            if (d % 25 == 0) System.err.println("    ... $d/$nPairs pairs")
            o
        }
    }).map { it.get() }.flatten()
    pool.shutdown()

    for (o in outcomes) {
        val aWon = if (o.agentAWasPlayer1) o.winner == Player.Player1 else o.winner == Player.Player2
        val bWon = if (o.agentAWasPlayer1) o.winner == Player.Player2 else o.winner == Player.Player1
        when {
            o.winner == Player.Neutral -> res.draws++
            aWon -> res.winsA++
            bWon -> res.winsB++
        }
        if (o.agentAWasPlayer1) {
            res.aP1Games++; if (aWon) res.aP1Wins++
        } else {
            res.aP2Games++; if (aWon) res.aP2Wins++
        }
        for (t in o.agentATimesNanos) {
            val ms = t / 1e6
            if (ms > res.maxMoveMsA) res.maxMoveMsA = ms
            if (ms > slowMs) res.slowA++
        }
        for (t in o.agentBTimesNanos) {
            val ms = t / 1e6
            if (ms > res.maxMoveMsB) res.maxMoveMsB = ms
            if (ms > slowMs) res.slowB++
        }
        res.movesA += o.agentATimesNanos.size
        res.excA += o.agentAExceptions
        res.excB += o.agentBExceptions
    }
    return res
}

// --------------------------------------------------------------------------------------
// modes
// --------------------------------------------------------------------------------------

private fun sparringField(): List<Pair<String, AgentFactory>> = listOf(
    "TitansHeuristic" to { TitansHeuristicAgent() as PlanetWarsAgent },
    "GalacticArmada" to { GalacticArmadaAgent() as PlanetWarsAgent },
    "PassivePuncher" to { PassivePuncherAgent() as PlanetWarsAgent },
    "GreedyHeuristic" to { GreedyHeuristicAgent() as PlanetWarsAgent },
)

/**
 * Parse an AntiCat spec into a factory.
 *
 *   anticat                                   standalone one-ply exploiter, all defaults
 *   anticat:attackMargin=4,intercept=false    standalone, knobs overridden
 *   anticat:~fixed=2400,horizon=42,...        HYBRID: knobs default, RHEA base after the '~'
 *   anticat:paybackGate=false~fixed=2400,...  hybrid with knobs
 *
 * The '~' separates AntiCat's own knobs from the RheaAgent configuration used as the
 * offensive proposal generator, because both halves use comma-separated key=value.
 */
fun antiCatFactory(spec: String): AgentFactory {
    var intercept = true
    var favourableOnly = true
    var defenceMargin = 2.0
    var attackMargin = 2.0
    var reinforceAllowance = 1.0
    var lockoutBonus = 8.0
    var paybackGate = true
    var upgradeAttacks = true
    var vetoUnderpowered = false
    var delayedSnipe = false
    var minSource = 4.0
    var reserve = 1.0
    val body = spec.substringAfter(':', "")
    val knobs = body.substringBefore('~')
    val baseSpec = if (body.contains('~')) body.substringAfter('~') else null
    for (tok in knobs.split(',')) {
        if (tok.isBlank()) continue
        val (k, v) = tok.split('=', limit = 2)
        when (k.trim()) {
            "intercept" -> intercept = v.toBoolean()
            "favourableOnly" -> favourableOnly = v.toBoolean()
            "defenceMargin" -> defenceMargin = v.toDouble()
            "attackMargin" -> attackMargin = v.toDouble()
            "reinforceAllowance" -> reinforceAllowance = v.toDouble()
            "lockoutBonus" -> lockoutBonus = v.toDouble()
            "paybackGate" -> paybackGate = v.toBoolean()
            "upgradeAttacks" -> upgradeAttacks = v.toBoolean()
            "vetoUnderpowered" -> vetoUnderpowered = v.toBoolean()
            "delayedSnipe" -> delayedSnipe = v.toBoolean()
            "minSource" -> minSource = v.toDouble()
            "reserve" -> reserve = v.toDouble()
            else -> throw IllegalArgumentException("unknown anticat key '$k'")
        }
    }
    val baseCfg = baseSpec?.let { parseCfg(it) }
    val counter = AtomicInteger()
    val seedBase = spec.hashCode().toLong() * 0x9E3779B97F4A7C15uL.toLong()
    return {
        AntiCatAgent(
            base = baseCfg?.build(seedBase + counter.getAndIncrement() * 0x100000001B3L),
            intercept = intercept, favourableOnly = favourableOnly, defenceMargin = defenceMargin,
            attackMargin = attackMargin, reinforceAllowance = reinforceAllowance,
            lockoutBonus = lockoutBonus, paybackGate = paybackGate,
            upgradeAttacks = upgradeAttacks, vetoUnderpowered = vetoUnderpowered,
            delayedSnipe = delayedSnipe,
            minSourceShips = minSource, sourceReserve = reserve,
        ) as PlanetWarsAgent
    }
}

/**
 * Resolve an opponent spec to (displayName, factory).
 *   titans | armada | puncher | greedy | careful
 *   sebba[:<sims>] | warrior[:<evals>]   ported league rivals, count-bounded search
 *   anti[:<evals>]              reconstruction of the WCCI 2026 winner from its published slides
 *   anticat[:k=v,...]
 *   rhea:<rheaCfg>              e.g. rhea:fixed=2400,horizon=42,...
 */
fun namedOpponent(spec: String): Pair<String, AgentFactory> {
    val head = spec.substringBefore(':').lowercase()
    val arg = spec.substringAfter(':', "").toIntOrNull()
    return when (head) {
        "titans", "titansheuristic" -> "TitansHeuristic" to { TitansHeuristicAgent() as PlanetWarsAgent }
        // Ported league rivals whose repos are public (NECROZMA.md 14). Both take a count-bounded
        // search budget rather than a clock so a shared machine cannot skew the comparison; the
        // default 1200 matches the fixed= budget these matches are run at on our side.
        "sebba", "sebba14" -> {
            val sims = arg ?: 1200
            "Sebba14Champion[$sims]" to { Sebba14ChampionAgent(fixedSims = sims) as PlanetWarsAgent }
        }
        "warrior", "planetwarrior" -> {
            val evals = arg ?: 1200
            "PlanetWarriorV2[$evals]" to { PlanetWarriorV2Agent(fixedEvals = evals) as PlanetWarsAgent }
        }
        // NOT a port - a reconstruction of anti-1 (Team Anti, WCCI 2026 winner) from the slide
        // deck its authors published, since their repo is private. Same count-bounded-budget
        // treatment as the two ports above, but its unit is a simulated tick, not a rollout;
        // see the file header of ours/sparring/AntiReplicaAgent.kt before comparing budgets.
        "anti", "antireplica" -> {
            val evals = arg ?: 1200
            "AntiReplica[$evals]" to { AntiReplicaAgent(fixedEvals = evals) as PlanetWarsAgent }
        }
        "armada", "galacticarmada" -> "GalacticArmada" to { GalacticArmadaAgent() as PlanetWarsAgent }
        "puncher", "passivepuncher" -> "PassivePuncher" to { PassivePuncherAgent() as PlanetWarsAgent }
        "greedy", "greedyheuristic" -> "GreedyHeuristic" to { GreedyHeuristicAgent() as PlanetWarsAgent }
        "careful", "carefulrandom" -> "CarefulRandom" to { CarefulRandomAgent() as PlanetWarsAgent }
        "anticat" -> spec to antiCatFactory(spec)
        /*
         * MEGA HERACROSS - the agent this branch serves. See the header of
         * ours/sparring/heracross/MegaEvolutionAgent.kt for provenance and measured strength.
         *
         * NO BUDGET ARGUMENT, deliberately. Unlike sebba/warrior/anti/necro, the promoted
         * HERACROSS form takes the `learnedImitation` branch out of `getAction` and never
         * reaches an anytime loop, so it has no rollout counter and no clock to bound. It
         * spends the same fixed compute every move whatever we do. Budget equivalence against
         * a `fixed=` opponent therefore has to be argued from measured wall clock, not matched
         * by construction - see labnotes/raw/heracross_bench.txt.
         *
         * Spec: "heracross", or "mega:<FORM>" to instantiate any other MegaForm by name.
         */
        "heracross" -> "MegaHeracross" to {
            ours.sparring.heracross.MegaEvolutionAgent(
                ours.sparring.heracross.MegaEvolutionAgent.MegaForm.HERACROSS
            ) as PlanetWarsAgent
        }
        "mega" -> {
            val formName = spec.substringAfter(':', "HERACROSS")
            val form = ours.sparring.heracross.MegaEvolutionAgent.MegaForm.entries
                .firstOrNull { it.name.equals(formName, true) }
                ?: error("unknown MegaForm '$formName'")
            "Mega[${form.name}]" to {
                ours.sparring.heracross.MegaEvolutionAgent(form) as PlanetWarsAgent
            }
        }
        // The strongest non-lineage opponent available: the Necrozma workstream's from-scratch
        // Masked-Royal-class search plus its own exact projection. EXPERIMENTS.md 28 flags the
        // sparring field as a saturated regression floor with no resolving power left, and
        // NECROZMA.md 5.8 puts this agent dead even with Masked Royal at equal rollouts, which
        // makes it the only external instrument in the building. Spec: "necro:<k=v,...>",
        // e.g. "necro:fixed=1200".
        "necro", "necrozma" -> {
            val body = spec.substringAfter(':', "")
            "Necro[$body]" to necroFactory(body, "N$body")
        }
        "rhea" -> {
            val cfg = spec.substringAfter(':')
            "Rhea[$cfg]" to seededFactory(parseCfg(cfg), "OPP$cfg")
        }
        else -> throw IllegalArgumentException("unknown opponent '$spec'")
    }
}

/**
 * Build a [ours.sparring.necrozma.NecrozmaAgent] from a `k=v,...` spec, mirroring
 * `ours.sparring.necrozma.RunNecro.necroFactory` exactly (same defaults, same seeding scheme) so
 * that a number taken here is comparable to one taken in NECROZMA.md. Nothing under
 * `ours/sparring/necrozma/` is modified; this only calls its public constructor.
 */
private fun necroFactory(body: String, label: String): AgentFactory {
    val m = body.split(',').filter { it.isNotBlank() }.associate {
        val (k, v) = it.split('=', limit = 2); k.trim() to v.trim()
    }
    fun i(k: String, d: Int) = m[k]?.toInt() ?: d
    fun dd(k: String, d: Double) = m[k]?.toDouble() ?: d
    fun b(k: String, d: Boolean) = m[k]?.toBoolean() ?: d
    val counter = AtomicInteger()
    val base = label.hashCode().toLong() * 0x9E3779B97F4A7C15uL.toLong()
    return {
        ours.sparring.necrozma.NecrozmaAgent(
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
            fixedRollouts = i("fixed", 0),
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

/**
 * Deterministic per-game agent seeds: each factory call gets the next seed in a fixed
 * sequence derived from the label, so a re-run of the same experiment sees the same
 * random stream even though the harness dispatches pairs across threads out of order.
 */
private fun seededFactory(cfg: RheaCfg, label: String): AgentFactory {
    val counter = AtomicInteger()
    val base = label.hashCode().toLong() * 0x9E3779B97F4A7C15uL.toLong()
    return { cfg.buildAgent(base + counter.getAndIncrement() * 0x100000001B3L) }
}

private fun bench(cfg: RheaCfg) {
    println("--- throughput / cold start (single threaded, machine load matters) ---")
    for (nPlanets in intArrayOf(10, 20, 30)) {
        val params = GameParamGenerator.randomParams(nPlanets.toLong())
            .copy(numPlanets = nPlanets, newMapEachRun = false)
        val state = GameStateFactory(params, seed = 42L).createGame()
        val agent = cfg.build(1234L)
        val prepStart = System.nanoTime()
        agent.prepareToPlayAs(Player.Player1, params)
        val prepMs = (System.nanoTime() - prepStart) / 1e6
        val coldStart = System.nanoTime()
        agent.getAction(state.deepCopy())
        val coldMs = (System.nanoTime() - coldStart) / 1e6
        var second = 0.0
        run {
            val t = System.nanoTime()
            agent.getAction(state.deepCopy())
            second = (System.nanoTime() - t) / 1e6
        }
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
        println(
            ("planets=%2d  prepareMs=%6.1f  coldMove=%6.2fms  2ndMove=%6.2fms  " +
                    "warmRollouts/move=%6.0f  rollouts/ms=%6.1f  worstWarmMove=%.2fms").format(
                nPlanets, prepMs, coldMs, second, rollouts / 50.0,
                rollouts / (nanos / 1e6), worst / 1e6
            )
        )
        agent.close()
    }
}

fun main(args: Array<String>) {
    val mode = args.getOrNull(0) ?: "bench"
    val conc = System.getProperty("pw.conc")?.toIntOrNull()
        ?: (Runtime.getRuntime().availableProcessors() - 1).coerceAtLeast(1)
    val seed = System.getProperty("pw.seed")?.toLongOrNull() ?: 20260731L
    val t0 = System.currentTimeMillis()
    println("# RunExp mode=$mode conc=$conc seed=$seed cores=${Runtime.getRuntime().availableProcessors()}")

    when (mode) {
        "bench" -> bench(parseCfg(args.getOrElse(1) { "-" }))

        "gauntlet" -> {
            val pairs = args[1].toInt()
            val spec = args.getOrElse(2) { "-" }
            val cfg = parseCfg(spec)
            println("# gauntlet: Rhea[$spec] vs sparring field, $pairs pairs (${pairs * 2} games) each")
            var sum = 0.0
            for ((name, f) in sparringField()) {
                val r = runMatch("Rhea[$spec]", seededFactory(cfg, spec), name, f, pairs, seed, conc)
                println(r.line())
                sum += r.wrA
            }
            println("# gauntlet mean win rate = %.1f%%".format(100.0 * sum / 4))
        }

        // Two configs run against the same field, alternating matchup by matchup inside one
        // process, so both see the same machine load. This is the fair way to check "does the
        // new config regress on the gauntlet" on a box we do not have to ourselves.
        "gauntlet2" -> {
            val pairs = args[1].toInt()
            val sa = args[2]
            val sb = args.getOrElse(3) { "-" }
            val ca = parseCfg(sa)
            val cb = parseCfg(sb)
            println("# matched gauntlet: A[$sa] and B[$sb], $pairs pairs each, interleaved")
            var sumA = 0.0
            var sumB = 0.0
            for ((name, f) in sparringField()) {
                val ra = runMatch("A[$sa]", seededFactory(ca, "A$sa"), name, f, pairs, seed, conc)
                println(ra.line())
                val rb = runMatch("B[$sb]", seededFactory(cb, "B$sb"), name, f, pairs, seed, conc)
                println(rb.line())
                sumA += ra.wrA; sumB += rb.wrA
            }
            println("# A mean = %.1f%%   B mean = %.1f%%".format(100 * sumA / 4, 100 * sumB / 4))
        }

        // fresh-JVM first-move cost at a given planet count; run one planet count per JVM or
        // the earlier iterations warm the later ones up and the measurement is meaningless
        "cold" -> {
            val cfg = parseCfg(args.getOrElse(1) { "-" })
            val nPlanets = args.getOrElse(2) { "30" }.toInt()
            val params = GameParamGenerator.randomParams(7L).copy(numPlanets = nPlanets, newMapEachRun = false)
            val state = GameStateFactory(params, seed = 99L).createGame()
            val agent = cfg.build(1234L)
            val p0 = System.nanoTime()
            agent.prepareToPlayAs(Player.Player1, params)
            val prepMs = (System.nanoTime() - p0) / 1e6
            val m0 = System.nanoTime()
            agent.getAction(state.deepCopy())
            val moveMs = (System.nanoTime() - m0) / 1e6
            val roll1 = agent.lastRollouts
            val m1 = System.nanoTime()
            agent.getAction(state.deepCopy())
            val move2Ms = (System.nanoTime() - m1) / 1e6
            println("COLD planets=%d prepareToPlayAs=%.1fms firstMove=%.2fms secondMove=%.2fms rollouts1=%d"
                .format(nPlanets, prepMs, moveMs, move2Ms, roll1))
            agent.close()
        }

        // Screen several configs against ONE named sparring partner. Self-play sweeps optimise
        // for beating ourselves, which does not automatically transfer to the matchup we are
        // actually losing; this is the transfer check.
        "vsone" -> {
            val pairs = args[1].toInt()
            val oppName = args[2]
            val (name, f) = sparringField().firstOrNull { it.first.equals(oppName, true) }
                ?: error("unknown sparring agent $oppName; have ${sparringField().map { it.first }}")
            println("# screening vs $name, $pairs pairs (${pairs * 2} games) each")
            for (i in 3 until args.size) {
                val spec = args[i]
                val r = runMatch("[$spec]", seededFactory(parseCfg(spec), "A$spec"), name, f, pairs, seed, conc)
                println(r.line())
            }
        }

        "h2h" -> {
            val pairs = args[1].toInt()
            val sa = args[2]
            val sb = args.getOrElse(3) { "-" }
            val r = runMatch(
                "A[$sa]", seededFactory(parseCfg(sa), "A$sa"),
                "B[$sb]", seededFactory(parseCfg(sb), "B$sb"),
                pairs, seed, conc
            )
            println(r.line())
            println("# significant = ${significantlyBetter(r)}")
        }

        "sweep" -> {
            val pairs = args[1].toInt()
            val baseSpec = args[2]
            val baseCfg = parseCfg(baseSpec)
            println("# sweep vs base [$baseSpec], $pairs pairs (${pairs * 2} games) each")
            for (i in 3 until args.size) {
                val spec = args[i]
                val r = runMatch(
                    "[$spec]", seededFactory(parseCfg(spec), "A$spec"),
                    "base", seededFactory(baseCfg, "B$baseSpec"),
                    pairs, seed, conc
                )
                println(r.line() + if (significantlyBetter(r)) "  *SIG*" else "")
            }
        }

        "qual" -> {
            val pairs = args[1].toInt()
            val spec = args.getOrElse(2) { "-" }
            val cfg = parseCfg(spec)
            val qp = GameParams(numPlanets = 20, maxTicks = 1000, newMapEachRun = false)
            val rc = runMatch("Rhea[$spec]", seededFactory(cfg, spec), "CarefulRandom",
                { CarefulRandomAgent() }, pairs, seed, conc, qp)
            val rg = runMatch("Rhea[$spec]", seededFactory(cfg, spec), "GreedyHeuristic",
                { GreedyHeuristicAgent() }, pairs, seed, conc, qp)
            println(rc.line())
            println(rg.line())
            println("# QUALIFIER average = %.1f%% (gate 60%%)".format(50.0 * (rc.wrA + rg.wrA)))
        }

        // Head to head against any named opponent (sparring field, AntiCat, or another Rhea).
        "vsx" -> {
            val pairs = args[1].toInt()
            val sa = args[2]
            val (oname, of) = namedOpponent(args[3])
            val r = runMatch("A[$sa]", seededFactory(parseCfg(sa), "A$sa"), oname, of, pairs, seed, conc)
            println(r.line())
            println("# significant = ${significantlyBetter(r)}")
        }

        /*
         * Two NAMED opponents head to head, with no Rhea on either side. Every other head-to-head
         * mode pins at least one seat to a Rhea config, so calibrating a newly added sparring
         * partner against the EXISTING field (is the new agent stronger than greedy? than titans?)
         * was not expressible - and calibrating it through us conflates "the new agent is weak"
         * with "we happen to beat it".
         */
        "xvsx" -> {
            val pairs = args[1].toInt()
            val (na, fa) = namedOpponent(args[2])
            val (nb, fb) = namedOpponent(args[3])
            val r = runMatch(na, fa, nb, fb, pairs, seed, conc)
            println(r.line())
            println("# significant = ${significantlyBetter(r)}")
        }

        // Screen several Rhea configs against one named opponent, interleaved in one process.
        "vsxsweep" -> {
            val pairs = args[1].toInt()
            val (oname, of) = namedOpponent(args[2])
            println("# screening vs $oname, $pairs pairs (${pairs * 2} games) each")
            for (i in 3 until args.size) {
                val spec = args[i]
                val r = runMatch("[$spec]", seededFactory(parseCfg(spec), "A$spec"), oname, of, pairs, seed, conc)
                println(r.line())
            }
        }

        // Screen several AntiCat configs against ONE Rhea config (the exploiter sweep).
        "exploitsweep" -> {
            val pairs = args[1].toInt()
            val spec = args[2]
            println("# AntiCat variants vs Rhea[$spec], $pairs pairs (${pairs * 2} games) each")
            for (i in 3 until args.size) {
                val (oname, of) = namedOpponent(args[i])
                val r = runMatch(oname, of, "Rhea[$spec]", seededFactory(parseCfg(spec), "B$spec"), pairs, seed, conc)
                println(r.line())
            }
        }

        /*
         * Per-game forensics: play <cfg> against every listed opponent and dump one fully
         * provenanced record per game (params, seed, seat, outcome, trajectory, action stats)
         * to a TSV. This is what turns "we lose 23% to X" into "we lose to X in this way".
         */
        "forensics" -> {
            val pairs = args[1].toInt()
            val spec = args[2]
            val outPath = args[3]
            val cfg = parseCfg(spec)
            val oppSpecs = if (args.size > 4) args.drop(4) else listOf("titans", "armada", "puncher", "greedy", "self")
            val file = java.io.File(outPath)
            file.parentFile?.mkdirs()
            val w = java.io.PrintWriter(java.io.BufferedWriter(java.io.FileWriter(file)))
            w.println(GameRecord.HEADER)
            val lock = Object()
            println("# forensics: Rhea[$spec] vs ${oppSpecs.joinToString(",")}, $pairs pairs each -> $outPath")
            for (osRaw in oppSpecs) {
                // "<opponent>*<pairs>" overrides the default pair count for that cell, so the
                // saturated matchups do not cost the same as the informative ones.
                val os = osRaw.substringBefore('*')
                val nPairs = osRaw.substringAfter('*', "").toIntOrNull() ?: pairs
                val (oname, of) = if (os == "self") "self" to seededFactory(cfg, "SELF$spec") else namedOpponent(os)
                val fa = seededFactory(cfg, "A$spec")
                val pool = Executors.newFixedThreadPool(conc)
                val done = AtomicInteger()
                val recs = pool.invokeAll((0 until nPairs).map { idx ->
                    Callable {
                        val r = ForensicRunner.playPairTraced("Rhea[$spec]", oname, idx, fa, of, seed, null)
                        val d = done.incrementAndGet()
                        if (d % 5 == 0) System.err.println("    ... $oname $d/$nPairs pairs")
                        r
                    }
                }).map { it.get() }.flatten()
                pool.shutdown()
                var wins = 0
                synchronized(lock) {
                    for (r in recs) { w.println(r.toLine()); if (r.aWon) wins++ }
                    w.flush()
                }
                System.err.println("DONE $oname")
                val (lo, hi) = Wilson.interval(wins.toDouble(), recs.size)
                println("%-24s  %3d-%3d of %3d  WR=%5.1f%%  CI=[%.1f%%, %.1f%%]".format(
                    oname, wins, recs.size - wins, recs.size, 100.0 * wins / recs.size, 100 * lo, 100 * hi))
            }
            w.close()
        }

        /*
         * Cross-game session test (intel.md A.11): ONE agent object per side plays a whole
         * block of games against ONE opponent object, exactly as a league pairing does.
         * usage: session <sessions> <gamesPerSession> <cfgA> <oppSpec1> [<oppSpec2> ...]
         * Every listed opponent gets its own set of sessions; seats alternate game to game.
         */
        "session" -> {
            val nSessions = args[1].toInt()
            val gamesPer = args[2].toInt()
            val sa = args[3]
            val cfgA = parseCfg(sa)
            val oppSpecs = args.drop(4)
            println("# session test: A[$sa], $nSessions sessions x $gamesPer games vs ${oppSpecs.joinToString(",")}")
            var totW = 0
            var totN = 0
            for (os in oppSpecs) {
                val (oname, of) = if (os.startsWith("self")) "self" to seededFactory(cfgA, "SELF$sa") else namedOpponent(os)
                val pool = Executors.newFixedThreadPool(conc)
                val results = pool.invokeAll((0 until nSessions).map { sIdx ->
                    Callable {
                        SessionRunner.runSession(
                            seededFactory(cfgA, "A$sa$sIdx")(), of(), gamesPer,
                            deriveSeed(seed, 7919 * (sIdx + 1) + os.hashCode())
                        )
                    }
                }).map { it.get() }
                pool.shutdown()
                val wins = results.sumOf { it.first }
                val n = results.sumOf { it.second }
                val (lo, hi) = Wilson.interval(wins.toDouble(), n)
                println("%-28s  %3d-%3d of %3d  WR=%5.1f%%  CI=[%.1f%%, %.1f%%]".format(
                    oname, wins, n - wins, n, 100.0 * wins / n, 100 * lo, 100 * hi))
                totW += wins; totN += n
            }
            val (lo, hi) = Wilson.interval(totW.toDouble(), totN)
            println("# SESSION TOTAL %d-%d of %d  WR=%.1f%%  CI=[%.1f%%, %.1f%%]".format(
                totW, totN - totW, totN, 100.0 * totW / totN, 100 * lo, 100 * hi))
        }

        /*
         * Decompose what the search's objective is actually made of.
         * usage: evaltrace <pairs> <cfgA> <oppSpec> [all|plan]
         *
         * Plays mirrored pairs exactly as `h2h` does but with ours.ValueTrace attached to our
         * agent, and prints how much of a rollout's value comes from CONQUEST (planets changing
         * hands, i.e. the growthWeight/planetWeight terms, which can only move on a flip) versus
         * MATERIAL (ships: growth accrual and every ship destroyed in combat). This is the
         * measurement behind EXPERIMENTS.md section 24. `plan` traces only the one rollout per
         * move that the search committed to; `all` traces every rollout the search scored.
         */
        "evaltrace" -> {
            val pairs = args[1].toInt()
            val sa = args[2]
            val oppSpec = args.getOrElse(3) { "self" }
            val what = args.getOrElse(4) { "plan" }
            val cfgA = parseCfg(sa)
            val traceAll = what == "all" || what == "both"
            val tracePlan = what == "plan" || what == "both"
            println("# evaltrace: A[$sa] vs $oppSpec, $pairs pairs, trace=$what")
            val agg = ValueTrace("aggregate")
            val lock = Object()
            var wins = 0
            var nGames = 0
            val ticks = java.util.ArrayList<Int>()
            val margins = java.util.ArrayList<Double>()
            var ranOut = 0
            var close = 0
            var closeWins = 0
            val pool = Executors.newFixedThreadPool(conc)
            pool.invokeAll((0 until pairs).map { idx ->
                Callable {
                    val (params, map) = ForensicRunner.mapFor(seed, idx, null)
                    for (swap in 0..1) {
                        val aIsP1 = swap == 0
                        val agA = cfgA.build(deriveSeed(seed, 104729 * (idx + 1) + swap))
                        val tr = ValueTrace("p$idx-s$swap")
                        if (tracePlan) agA.planTrace = tr
                        if (traceAll) agA.searchTrace = tr
                        val agB: PlanetWarsAgent =
                            if (oppSpec == "self") cfgA.build(deriveSeed(seed, 7919 * (idx + 1) + swap))
                            else namedOpponent(oppSpec).second()
                        val model = games.planetwars.core.ForwardModel(map.deepCopy(), params)
                        val p1 = if (aIsP1) agA else agB
                        val p2 = if (aIsP1) agB else agA
                        p1.prepareToPlayAs(Player.Player1, params)
                        p2.prepareToPlayAs(Player.Player2, params)
                        while (!model.isTerminal()) {
                            val a1 = p1.getAction(model.state.deepCopy())
                            val a2 = p2.getAction(model.state.deepCopy())
                            model.step(mapOf(Player.Player1 to a1, Player.Player2 to a2))
                        }
                        val w = model.getLeader()
                        val aWon = if (aIsP1) w == Player.Player1 else w == Player.Player2
                        val myShips = model.getShips(if (aIsP1) Player.Player1 else Player.Player2)
                        val opShips = model.getShips(if (aIsP1) Player.Player2 else Player.Player1)
                        val endTick = model.state.gameTick
                        val relMargin = if (myShips + opShips <= 0.0) 0.0
                            else kotlin.math.abs(myShips - opShips) / (myShips + opShips)
                        synchronized(lock) {
                            agg.add(tr); nGames++; if (aWon) wins++
                            ticks.add(endTick)
                            margins.add(relMargin)
                            if (endTick > params.maxTicks - 1) ranOut++
                            if (relMargin < 0.05) { close++; if (aWon) closeWins++ }
                        }
                        evacFiredTotal.addAndGet(agA.evacFired)
                        evacConsideredTotal.addAndGet(agA.evacConsidered)
                        rsFiredTotal.addAndGet(agA.reinforceSizeFired)
                        rsLateTotal.addAndGet(agA.reinforceSizeLate)
                        agA.close()
                    }
                    0
                }
            }).map { it.get() }
            pool.shutdown()
            println("# games=$nGames  A wins=$wins (%.1f%%)".format(100.0 * wins / nGames))
            if (evacFiredTotal.get() > 0L || evacConsideredTotal.get() > 0L ||
                rsFiredTotal.get() > 0L) {
                println(("# DECODE FIRING COUNTS -- evac: considered=%d fired=%d (%.2f%%);  " +
                        "reinforceSize: fired=%d of which late/recapture=%d (%.1f%%)").format(
                    evacConsideredTotal.get(), evacFiredTotal.get(),
                    if (evacConsideredTotal.get() == 0L) 0.0
                    else 100.0 * evacFiredTotal.get() / evacConsideredTotal.get(),
                    rsFiredTotal.get(), rsLateTotal.get(),
                    if (rsFiredTotal.get() == 0L) 0.0 else 100.0 * rsLateTotal.get() / rsFiredTotal.get()))
            }
            ticks.sort()
            fun q(f: Double) = if (ticks.isEmpty()) 0 else ticks[((ticks.size - 1) * f).toInt()]
            println(("# game length: mean=%.0f  p10=%d p50=%d p90=%d max=%d   " +
                    "reached the clock (no elimination) = %d/%d = %.1f%%").format(
                ticks.average(), q(0.1), q(0.5), q(0.9), ticks.last(), ranOut, nGames,
                100.0 * ranOut / nGames))
            for (thr in intArrayOf(200, 300, 400, 600, 800, 1200)) {
                val nAffected = ticks.count { it > 2000 - thr }
                println("#   games that ever reach ticksRemaining <= %4d : %3d/%3d = %5.1f%%".format(
                    thr, nAffected, nGames, 100.0 * nAffected / nGames))
            }
            println("# close games (final ship margin < 5%%): %d/%d, we won %d of them (%.1f%%)".format(
                close, nGames, closeWins, if (close == 0) 0.0 else 100.0 * closeWins / close))
            print(agg.report())
        }

        /*
         * Replay one recorded game tick by tick from its provenance fields.
         * usage: replay <masterSeed> <pair> <swap> <cfgA> <oppSpec>
         * Prints every launch by either side with the defence it was sized against, and every
         * arrival with whether it succeeded - i.e. exactly the sequence a loss taxonomy needs.
         */
        "replay" -> {
            val ms = args[1].toLong()
            val pair = args[2].toInt()
            val swap = args[3].toInt()
            val sa = args[4]
            val (oname, of) = if (args[5] == "self") "self" to seededFactory(parseCfg(sa), "SELF$sa")
            else namedOpponent(args[5])
            val (params, map) = ForensicRunner.mapFor(ms, pair, null)
            println("# replay seed=$ms pair=$pair swap=$swap  planets=${params.numPlanets} " +
                    "speed=%.3f neutral=%.3f maxTicks=${params.maxTicks}".format(
                        params.transporterSpeed, params.initialNeutralRatio))
            val aIsP1 = swap == 0
            val agA = seededFactory(parseCfg(sa), "A$sa")()
            val agB = of()
            val model = games.planetwars.core.ForwardModel(map.deepCopy(), params)
            val p1 = if (aIsP1) agA else agB
            val p2 = if (aIsP1) agB else agA
            p1.prepareToPlayAs(Player.Player1, params)
            p2.prepareToPlayAs(Player.Player2, params)
            fun tag(pl: Player) = if ((pl == Player.Player1) == aIsP1) "US " else "OPP"
            val n = map.planets.size
            val fDest = IntArray(n) { -1 }
            val fOwner = arrayOfNulls<Player>(n)
            val fShips = DoubleArray(n)
            val fWasOurs = BooleanArray(n)
            while (!model.isTerminal()) {
                val a1 = p1.getAction(model.state.deepCopy())
                val a2 = p2.getAction(model.state.deepCopy())
                for ((pl, a) in listOf(Player.Player1 to a1, Player.Player2 to a2)) {
                    if (a.sourcePlanetId < 0 || a.destinationPlanetId < 0) continue
                    val src = model.state.planets[a.sourcePlanetId]
                    val dst = model.state.planets[a.destinationPlanetId]
                    if (src.transporter != null || src.owner != pl || src.nShips < a.numShips) continue
                    println("t=%4d %s LAUNCH %2d->%2d ships=%6.1f  (src had %6.1f, target %s ships=%6.1f growth=%.3f)"
                        .format(model.state.gameTick, tag(pl), a.sourcePlanetId, a.destinationPlanetId,
                            a.numShips, src.nShips, dst.owner, dst.nShips, dst.growthRate))
                }
                for (i in 0 until n) {
                    val t = model.state.planets[i].transporter
                    if (t == null) { fDest[i] = -1 } else {
                        fDest[i] = t.destinationIndex; fOwner[i] = t.owner; fShips[i] = t.nShips
                        fWasOurs[i] = model.state.planets[t.destinationIndex].owner == t.owner
                    }
                }
                model.step(mapOf(Player.Player1 to a1, Player.Player2 to a2))
                for (i in 0 until n) {
                    val d = fDest[i]
                    if (d < 0 || model.state.planets[i].transporter != null) continue
                    val ow = fOwner[i] ?: continue
                    val won = model.state.planets[d].owner == ow
                    println("t=%4d %s ARRIVE %2d->%2d ships=%6.1f  %s  (planet now %s ships=%6.1f)%s"
                        .format(model.state.gameTick, tag(ow), i, d, fShips[i],
                            if (fWasOurs[i]) "reinforce" else if (won) "CAPTURED " else "REPELLED ",
                            model.state.planets[d].owner, model.state.planets[d].nShips,
                            if (!fWasOurs[i] && !won) "   <-- fleet wasted" else ""))
                }
            }
            val s1 = model.getShips(Player.Player1)
            val s2 = model.getShips(Player.Player2)
            println("# END tick=${model.state.gameTick} P1=%.1f P2=%.1f winner=${model.getLeader()} " +
                    "(A was ${if (aIsP1) "P1" else "P2"})".format(s1, s2))
        }

        else -> error("unknown mode $mode")
    }
    println("# wall clock: %.1fs".format((System.currentTimeMillis() - t0) / 1000.0))
}
