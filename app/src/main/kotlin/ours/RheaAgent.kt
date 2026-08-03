package ours

import games.planetwars.agents.Action
import games.planetwars.agents.PlanetWarsPlayer
import games.planetwars.core.GameParams
import games.planetwars.core.GameState
import games.planetwars.core.GameStateFactory
import games.planetwars.core.Player
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.random.Random

/**
 * Rolling horizon evolutionary agent built on [FastSim].
 *
 * Genome: a sequence of macro-action genes. Each gene is three small integers
 *   (sourceRank, targetRank, shipFraction)
 * decoded lazily against whatever the simulated state happens to be at that point
 * of the rollout, so a plan stays meaningful even when the state drifts. Ranked
 * selectors (rather than raw planet indices) keep the search space small and
 * transferable across the whole league parameter range.
 *
 * Rollout = `horizon` evolved genes (one every [macroTicks] ticks) followed by a
 * [tailTicks] heuristic playout for both sides. The tail is what buys real depth:
 * ~180 ticks of lookahead while only the opening ~24 ticks are actually searched.
 *
 * Search: shift buffer + (1+1) hill climber with random restarts, running as many
 * rollouts as fit inside [timeBudgetMillis] (or exactly [fixedRollouts] rollouts
 * when that is set, which makes an experiment reproducible and immune to CPU load).
 *
 * Opponent model: selectable, see [oppModel]. All models are evaluated from the flat
 * arrays so the cheap ones cost ~2n per simulated tick.
 *
 * Endgame handling: only planet garrisons count when the clock runs out, so ships
 * still in transit at maxTicks are worthless. The agent never launches a transport
 * that cannot land in time, and the value of holding a planet decays to zero as
 * the game ends (see [growthFactor]).
 */
class RheaAgent(
    val timeBudgetMillis: Long = 40,
    val horizon: Int = 24,
    val macroTicks: Int = 1,
    val tailTicks: Int = 160,
    /**
     * Multiplier on the "ships this planet will still produce before the game ends"
     * term. 1.0 means a planet is valued at exactly growthRate x remaining ticks,
     * which is what it is actually worth given only garrisons count at the end.
     * This decays automatically towards zero in the endgame.
     */
    val growthFactor: Double = 1.0,
    val growthWeightCap: Double = 1e9,
    val planetWeight: Double = 10.0,
    val transitWeight: Double = 0.85,
    val discount: Double = 0.97,
    val evalPeriod: Int = 10,
    val probMutation: Double = 0.15,
    val restartAfter: Int = 400,
    val oppPeriod: Int = 1,
    val useOpponentModel: Boolean = true,
    /**
     * Fraction of [timeBudgetMillis] the search is allowed to use. The remainder
     * absorbs the granularity of the between-rollout clock check plus JIT/GC jitter,
     * so we stay under a hard league timeout (a timeout costs us the whole tick).
     */
    val safetyFraction: Double = 0.85,
    rngSeed: Long? = null,
    // ---- added for the Charmeleon experiments; defaults reproduce the old behaviour ----
    /** number of distinct source ranks a gene can select between */
    val srcRanks: Int = 4,
    /** number of distinct target ranks a gene can select between */
    val tgtRanks: Int = 4,
    /**
     * When > 0 the search performs exactly this many rollouts per move and ignores
     * the clock. Used for hyper-parameter experiments: it removes CPU-load noise and
     * makes a run reproducible. Never use this in a real match.
     */
    val fixedRollouts: Int = 0,
    /**
     * Opponent policy simulated inside rollouts. One of
     *   none | greedy | tail | titans | defend
     * Several may be combined with '+', e.g. "greedy+titans", in which case every
     * candidate is evaluated once per model and the scores aggregated with [oppAgg].
     */
    val oppModel: String = "greedy",
    /** aggregation across multiple opponent models: min (worst case) or mean */
    val oppAgg: String = "min",
    /**
     * When true a gene may also choose "reinforce": send ships to one of OUR OWN planets that
     * is about to be lost to fleets already in flight. The shipped Charmander agent has no
     * reinforcement move at all - `selectTargets` skips every planet we own - so a planet of
     * ours can only ever be saved by the garrison already standing on it.
     */
    val reinforce: Boolean = false,
    /** policy played for our own side during the rollout tail: tail | defend */
    val myTail: String = "tail",
    /**
     * Population size per hill climber. 1 = the shipped (1+1) climber. Anything larger runs a
     * steady state (mu+1) EA instead: the whole population is carried across moves through the
     * shift buffer, a uniformly chosen parent is mutated each iteration and the child replaces
     * the population's worst member if it beats it.
     */
    val pop: Int = 1,
    /** number of hill climbers run in parallel (1 = single threaded) */
    val threads: Int = 1,
    /**
     * Number of migration epochs the per-move budget is split into when [threads] > 1.
     *
     * `epochs = 1` is the original design: every worker runs one completely independent hill
     * climb for the whole move and the best final genome is played. EXPERIMENTS.md section 6.2
     * measured that at +5 points (not significant) for 3.8x the CPU, and section 6.4 explains
     * why: independent shallow climbs mostly rediscover the same mediocre plans, whereas the
     * same CPU spent deepening ONE climb was worth +15 points.
     *
     * `epochs > 1` turns the worker pool into a coarse-grained island model: the budget is cut
     * into `epochs` slices and at each slice boundary the best genome found by any worker is
     * broadcast to every worker, which then continues mutating it under its own RNG. That is
     * one lineage sampled `threads`-wide instead of `threads` separate lineages, which is the
     * shape section 6.4 argued for.
     */
    val epochs: Int = 1,
    /**
     * Run a synthetic warm-up search inside prepareToPlayAs (untimed) so the JIT cost and the
     * FastSim travel-table precompute are paid outside the per-move budget. Defaults to false
     * purely so that `RheaAgent(budget)` still reproduces the shipped Charmander behaviour
     * bit-for-bit; the shipped configuration turns it on.
     */
    val warmup: Boolean = false,
    /**
     * Extra shrink applied to the budget of the FIRST move of each game. A timeout costs the
     * whole tick, and the first move of a game is the one most likely to be hit by residual
     * JIT/GC/scheduling jitter (this is sebba14's firstMoveBudgetMs trick, see intel.md B.5).
     * One shortened tick out of 2000 is free; a timeout is not.
     */
    val firstMoveFraction: Double = 1.0,
    /**
     * Extra ships added to a "just enough" attack, on top of `defence-at-arrival + 1`.
     *
     * The FRACS = -1.0 decode sizes a capture at exactly the defence it can see, which is
     * correct against an opponent that does nothing and catastrophic against one that answers:
     * two ships shipped into the target after we commit destroys the entire fleet. Since
     * `oppModel = "none"` the search cannot discover this for itself - every rollout it runs
     * says the defender is asleep - so the allowance has to be injected from outside the search.
     *
     * Defaults to 0.0, which reproduces Litten/Torracat/Incineroar bit-for-bit.
     */
    val attackMargin: Double = 0.0,
    /**
     * Extra ships added to a reinforcement on top of `deficit + 1`. Same argument in the mirror:
     * a defence sized at exactly the incoming fleet is beaten by an attacker who added anything
     * at all. Defaults to 0.0.
     */
    val reinforceMargin: Double = 0.0,
    /**
     * Count fleets already in flight when estimating a target's defence at arrival.
     *
     * There is an asymmetry in the shipped agent that is a plain accuracy bug rather than a
     * tuning choice: [Worker.reinforceTarget] nets both sides' in-flight fleets when it works
     * out how badly one of our own planets is threatened, but [Worker.selectTargets] - which
     * decides what to attack and, through `tgtDef`, how many ships to send - looks only at the
     * garrison and its growth. So we systematically under-size attacks on a planet the
     * opponent is already reinforcing, and over-value a planet our own fleet is already about
     * to take. Both are visible in the GameState we are handed; nothing has to be predicted.
     *
     * Defaults to false so every configuration in this notebook still reproduces.
     */
    val targetInflight: Boolean = false,
    /**
     * Never launch an attack that cannot beat the defence it is aimed at.
     *
     * `FRACS = [0.25, 0.5, 0.75, 1.0, -1.0]`. Only the last entry, the "just enough" decode,
     * looks at the target at all; the other **four out of five** size the fleet as a fraction of
     * the SOURCE's garrison and never compare it to anything. A gene drawn uniformly therefore
     * produces a defence-blind fleet size 80% of the time.
     *
     * Measured consequence (section 16.4, from a tick-by-tick replay): **49.5% of the agent's
     * launches carry fewer ships than the target's current garrison**, and section 16.2 measured
     * 48% of arriving offensive fleets being repelled. Those are the same number seen from two
     * directions.
     *
     * With this on, a fraction decode is raised to `defence-at-arrival + 1 + attackMargin` when
     * the source can afford it, and is cancelled outright when it cannot - the gene becomes a
     * no-op and the search spends that tick on something else. Given that the agent has a free
     * launch slot on only about a third of ticks (section 16.2), cancelling a doomed launch is
     * not a lost move, it is a slot kept.
     *
     * Defaults to false so every configuration in this notebook still reproduces.
     */
    val sizeFloor: Boolean = false,
    /**
     * The fleet-size alphabet a gene's third locus decodes through.
     *
     *  - `"blind"` (default, reproduces every earlier configuration): `FRACS`, i.e. four
     *    fractions of the SOURCE's garrison plus one "just enough".
     *  - `"aware"`: five sizes all expressed relative to what the TARGET actually needs.
     *
     * The motivation is what [sizeFloor] revealed rather than what it fixed. With `sizeFloor` on,
     * any fraction below the floor is raised to it, so `0.25` and `0.5` mostly collapse onto the
     * same value and the effective alphabet has degenerated to roughly {floor, 0.75 x garrison,
     * garrison}. Three of five gene values now mean the same thing, which wastes the search's
     * resolution. `"aware"` spends those five values on distinctions that still exist once the
     * floor is in place: how much margin above the required amount to send.
     */
    val fracSet: String = "blind",
    /**
     * Skip a target that our own in-flight fleets already suffice to take, WITHOUT also inflating
     * the estimated defence by the opponent's in-flight fleets.
     *
     * `targetInflight` did both at once and screened negative twice (EXPERIMENTS.md 20.1), but the
     * waste it was aimed at is real and was observed directly: seven launches and 51 ships sent at
     * a three-ship planet because `selectTargets` never looks at what we already have in the air
     * (16.7). This isolates the half of the change with the evidence behind it.
     */
    val inflightDedup: Boolean = false,
) : PlanetWarsPlayer() {

    companion object {
        /**
         * The shipped competition configuration ("Torracat").
         *
         * The constructor defaults deliberately still reproduce the previous shipped agent
         * ("Litten", = git HEAD) bit-for-bit, so that every experiment recorded in EXPERIMENTS.md
         * stays reproducible by passing plain defaults. This factory is the one place that names
         * the configuration we actually play. Each deviation from the defaults is justified by a
         * measured, significant result:
         *
         *  - `reinforce = true`      +15 pts head to head  (EXPERIMENTS.md section 3)
         *  - `oppModel = "none"`     +21 pts head to head  (EXPERIMENTS.md section 4)
         *  - `warmup = true`         3.4x more search on move 1, free (section 5)
         *  - `firstMoveFraction`     first move 23 ms instead of 34.5 ms (section 5)
         *
         * Combined: 90.75% over 400 mirrored games versus the defaults, Wilson 95% CI
         * [87.5%, 93.3%].
         */
        fun torracat(timeBudgetMillis: Long, threads: Int = 1): RheaAgent = RheaAgent(
            timeBudgetMillis = timeBudgetMillis,
            reinforce = true,
            oppModel = "none",
            useOpponentModel = false,
            warmup = true,
            firstMoveFraction = 0.6,
            threads = threads,
        )

        /**
         * The league-regime competition configuration ("Incineroar").
         *
         * Torracat plus exactly one search change: `horizon = 42` instead of 24. The league
         * runs at 200 ms/move against the qualifier's 40 ms (intel.md A.3 vs A.9), which is
         * ~3.8x the rollouts, and at that budget a longer searched prefix pays for itself:
         * measured at 61.0% over 200 mirrored games versus Torracat with both sides at 150 ms,
         * Wilson 95% CI [54.1%, 67.5%] (EXPERIMENTS.md section 13), with no regression at the
         * 35 ms qualifier budget (55.5% [48.6%, 62.2%]).
         *
         * The *time management* that makes the league budget usable at all is deliberately not
         * in here - it is session-level state and lives in [ours.server.TwoPhaseRheaAgent], so
         * that this factory stays a pure statement about search configuration.
         *
         * `threads`/`epochs` default to the single-threaded search. The island model of
         * section 12 is implemented and measured: migration fixes session 1's independent
         * climbers (40% -> 56% at equal total rollouts) but does not beat one deep climb
         * significantly, so parallel search is off by default and one argument away.
         */
        fun incineroar(timeBudgetMillis: Long, threads: Int = 1, epochs: Int = 1): RheaAgent = RheaAgent(
            timeBudgetMillis = timeBudgetMillis,
            horizon = 42,
            reinforce = true,
            oppModel = "none",
            useOpponentModel = false,
            warmup = true,
            firstMoveFraction = 0.6,
            threads = threads,
            epochs = epochs,
        )

        /**
         * The counter-hardened competition configuration ("Incineroar-Z").
         *
         * Incineroar plus exactly two changes:
         *
         *  1. [sizeFloor] - a fleet is never launched at a size that cannot take the planet it is
         *     aimed at. It is raised to `defence-at-arrival + 1` when the source can afford it,
         *     and cancelled otherwise.
         *  2. `discount = 0.93` instead of 0.97 - the rollout's per-evaluation-point discount.
         *     The shipped 0.97 was validated by session 1 only against 1.0 (turning it off costs
         *     21 points); no sweep before this one tried a value *below* it. The gradient is
         *     monotone: 0.93 > 0.97 > 0.99 (41.7%) > 1.0 (28.7%).
         *
         * The defect it fixes was found by per-game forensics rather than by sweeping
         * (EXPERIMENTS.md sections 16.2-16.7): four of the five `FRACS` entries size a fleet as a
         * fraction of the SOURCE and never look at the target, so **49.5% of launches were
         * under-strength at launch** and **48-51% of arriving offensive fleets were repelled** -
         * the same number measured independently against the gauntlet, against a mirror, and by
         * replaying a game tick by tick.
         *
         * Gates, all on master seeds no screen used:
         *  - `sizeFloor` alone: **70.0%** over 200 mirrored games vs Incineroar, CI
         *    [63.3%, 75.9%] (72.0% / 68.0% on two seeds, each individually significant), and
         *    **87.5%** at double the rollout budget. Sections 20.3, 20.4.
         *  - both changes: **86.7%** over 120 mirrored games vs Incineroar, CI [79.4%, 91.6%],
         *    seat split 88%/85%. Section 23.1.
         *
         * Deliberately NOT included: `atkMargin` (screened the same but addresses a hypothesis
         * the ablation refuted), `inflight` (negative twice), `macro=2` (flat), and every
         * AntiCat-inspired override (all negative, section 19).
         */
        fun incineroarZ(timeBudgetMillis: Long, threads: Int = 1, epochs: Int = 1): RheaAgent = RheaAgent(
            timeBudgetMillis = timeBudgetMillis,
            horizon = 42,
            reinforce = true,
            oppModel = "none",
            useOpponentModel = false,
            warmup = true,
            firstMoveFraction = 0.6,
            sizeFloor = true,
            discount = 0.93,
            threads = threads,
            epochs = epochs,
        )

        /** last entry is the special "send just enough to take it" option */
        val FRACS = doubleArrayOf(0.25, 0.5, 0.75, 1.0, -1.0)
        const val GENE_SIZE = 3

        const val OPP_NONE = 0
        const val OPP_GREEDY = 1
        const val OPP_TAIL = 2
        const val OPP_TITANS = 3
        const val OPP_DEFEND = 4

        fun parseOppModel(spec: String): IntArray = spec.split('+').map {
            when (it.trim().lowercase()) {
                "none", "" -> OPP_NONE
                "greedy" -> OPP_GREEDY
                "tail" -> OPP_TAIL
                "titans" -> OPP_TITANS
                "defend" -> OPP_DEFEND
                else -> throw IllegalArgumentException("unknown opponent model '$it'")
            }
        }.toIntArray()
    }

    /** "wait" source rank: the extra value beyond the real ranks */
    private val wait = srcRanks
    private val srcValues = srcRanks + 1

    /** target gene alphabet: the real ranks plus, optionally, one "reinforce" symbol */
    private val tgtValues = tgtRanks + if (reinforce) 1 else 0
    private val myTailDefends = myTail.lowercase() == "defend"
    private val targetAware = fracSet.lowercase() == "aware"

    private val oppCodes: IntArray =
        if (!useOpponentModel) intArrayOf(OPP_NONE) else parseOppModel(oppModel)
    private val oppAggMin = oppAgg.lowercase() != "mean"

    // Each agent gets its own generator. Random.Default is shared and CAS-contended,
    // which is a real throughput loss when many agents run on separate threads.
    private val baseSeed: Long =
        rngSeed ?: (System.nanoTime() * 6364136223846793005L + System.identityHashCode(this))

    private val genomeLen = horizon * GENE_SIZE

    private var me = FastSim.P1
    private var opp = FastSim.P2

    private val nWorkers = threads.coerceAtLeast(1)
    private val nEpochs = epochs.coerceAtLeast(1)
    private val workers: Array<Worker> = Array(nWorkers) { Worker(baseSeed + it * 0x9E3779B97F4A7C15uL.toLong()) }
    private var pool: ExecutorService? = null

    /**
     * The per-move budget actually in force. Initialised from [timeBudgetMillis] so the
     * constructor semantics are unchanged, but mutable so that session-level time management
     * can raise it once we know we are past the 40 ms qualifier and into the 200 ms league
     * (see [ours.server.TwoPhaseRheaAgent]). Written between games, read once per move.
     */
    @Volatile
    private var budgetMs: Long = timeBudgetMillis

    /** Session-level time management hook. Call between games, never mid-move. */
    fun setTimeBudgetMillis(ms: Long) {
        budgetMs = ms.coerceAtLeast(1L)
    }

    /** The per-move budget currently in force (see [setTimeBudgetMillis]). */
    fun currentBudgetMillis(): Long = budgetMs

    /**
     * Margins actually in force. Mutable for the same reason the budget is: they are the lever
     * a cross-game opponent model has to pull (see [ours.SessionAdaptiveAgent]). Written
     * between games, read inside the rollout.
     */
    @Volatile
    private var atkMarginEff: Double = attackMargin

    @Volatile
    private var defMarginEff: Double = reinforceMargin

    fun setAttackMargin(x: Double) { atkMarginEff = x.coerceAtLeast(0.0) }
    fun setReinforceMargin(x: Double) { defMarginEff = x.coerceAtLeast(0.0) }
    fun currentAttackMargin(): Double = atkMarginEff
    fun currentReinforceMargin(): Double = defMarginEff

    /** growth weight in force for the current move: growthFactor x ticks left after the horizon */
    private var gwEff = 0.0
    private var deadlineNanos = 0L
    private var movesThisGame = 0

    /** rollouts performed on the most recent move, and the wall clock used */
    var lastRollouts = 0
        private set
    var lastNanos = 0L
        private set

    override fun getAgentType(): String = "RHEA-$horizon x$macroTicks+$tailTicks/$oppModel-${budgetMs}ms"

    override fun prepareToPlayAs(player: Player, params: GameParams, opponent: String?): String {
        super.prepareToPlayAs(player, params, opponent)
        me = FastSim.playerCode(player)
        opp = 3 - me
        for (w in workers) w.reset()
        movesThisGame = 0
        if (warmup) warmUp(params)
        return getAgentType()
    }

    /**
     * prepareToPlayAs is not under the per-move timeout, so this is free time. We build a
     * synthetic map of exactly the shape we are about to be given and run a full search on
     * it. That JIT-compiles FastSim's constructor (the travel-time precompute), the rollout
     * loop, the evaluator and the decoders, so the real first move is not a cold one.
     */
    private fun warmUp(params: GameParams) {
        if (horizon <= 0) return
        try {
            val synthetic = GameStateFactory(params.copy(newMapEachRun = false), seed = 12345L).createGame()
            repeat(3) {
                val probe = Worker(baseSeed xor 0x5DEECE66DL)
                probe.ensureSim(synthetic, params)
                probe.searchFixed(synthetic, 400)
            }
        } catch (t: Throwable) {
            // a warm-up failure must never cost us the game
        }
    }

    override fun getAction(gameState: GameState): Action {
        val t0 = System.nanoTime()
        val frac = if (movesThisGame == 0) safetyFraction * firstMoveFraction else safetyFraction
        movesThisGame++
        val span = (budgetMs * 1_000_000L * frac).toLong()
        deadlineNanos = t0 + span

        // a planet is worth the ships it will still make before the clock runs out,
        // measured from the end of the rollout; this decays to zero in the endgame
        val ticksLeftAfterHorizon = params.maxTicks - (gameState.gameTick + horizon * macroTicks + tailTicks)
        gwEff = (growthFactor * ticksLeftAfterHorizon).coerceIn(0.0, growthWeightCap)

        // horizon 0 = "no search at all", i.e. the bare heuristic tail policy. Kept as a
        // control condition: if the evolution cannot beat this, the search is not earning
        // its budget.
        if (horizon == 0) {
            val w = workers[0]
            val s = w.ensureSim(gameState, params)
            s.loadState(gameState)
            lastRollouts = 0
            lastNanos = System.nanoTime() - t0
            return if (w.myTailPolicy(s, me)) Action(player, w.decSrc, w.decDst, w.decNum)
            else Action.doNothing()
        }

        val best: Worker
        if (nWorkers == 1) {
            val w = workers[0]
            w.search(gameState, params)
            best = w
        } else if (nEpochs <= 1 || pop > 1) {
            // original design: fully independent climbers, best final genome played
            val p = ensurePool()
            val tasks = workers.map { w -> Callable { w.search(gameState, params); 0 } }
            p.invokeAll(tasks)
            best = workers[bestWorkerIndex()]
        } else {
            // island model: one lineage, sampled nWorkers-wide, resynchronised nEpochs times
            val p = ensurePool()
            p.invokeAll(workers.map { w -> Callable { w.beginMove(gameState, params); 0 } })
            var bi = bestWorkerIndex()
            val fixedTotal = fixedRollouts
            for (e in 1..nEpochs) {
                // broadcast the incumbent before each epoch after the first
                if (e > 1) {
                    val src = workers[bi]
                    for (i in 0 until nWorkers) if (i != bi) workers[i].adopt(src.genome, src.bestScore)
                }
                val epochDeadline = t0 + span * e / nEpochs
                val epochCap = if (fixedTotal > 0) fixedTotal * e / nEpochs else 0
                val tasks = workers.map { w -> Callable { w.searchUntil(epochDeadline, epochCap); 0 } }
                p.invokeAll(tasks)
                bi = bestWorkerIndex()
            }
            best = workers[bi]
        }

        lastRollouts = workers.sumOf { it.rollouts }
        lastNanos = System.nanoTime() - t0

        val s = best.sim!!
        s.restore(best.root!!)
        return if (best.decodeGene(s, me, best.genome, 0)) {
            Action(player, best.decSrc, best.decDst, best.decNum)
        } else {
            Action.doNothing()
        }
    }

    private fun ensurePool(): ExecutorService = pool ?: Executors.newFixedThreadPool(nWorkers) { r ->
        Thread(r, "rhea-worker").apply { isDaemon = true; priority = Thread.NORM_PRIORITY }
    }.also { pool = it }

    /** Highest-scoring worker, with a deterministic tie-break on worker index. */
    private fun bestWorkerIndex(): Int {
        var bi = 0
        for (i in 1 until nWorkers) if (workers[i].bestScore > workers[bi].bestScore) bi = i
        return bi
    }

    /** Shuts down the worker pool. Only needed by long-lived experiment drivers. */
    fun close() {
        pool?.shutdownNow()
        pool = null
    }

    // ==========================================================================
    // One independent hill climber: its own sim, its own genome lineage, its own RNG.
    // ==========================================================================
    private inner class Worker(seed: Long) {
        val rng: Random = Random(seed)

        var sim: FastSim? = null
        var root: FastSim.Snapshot? = null

        var genome = IntArray(genomeLen)
        var candidate = IntArray(genomeLen)
        var haveGenome = false
        var bestScore = -Double.MAX_VALUE
        var rollouts = 0

        // selection scratch
        val srcIdx = IntArray(srcRanks)
        val srcVal = DoubleArray(srcRanks)
        val tgtIdx = IntArray(tgtRanks)
        val tgtVal = DoubleArray(tgtRanks)
        val tgtDef = DoubleArray(tgtRanks)

        // decoded action of the gene currently being applied
        var decSrc = -1
        var decDst = -1
        var decNum = 0.0

        // opponent decoded action
        var oppSrc = -1
        var oppDst = -1
        var oppNum = 0.0

        /** per-planet net incoming enemy ships, used by the defensive opponent model */
        var incoming: DoubleArray = DoubleArray(0)

        /** per-planet ships in flight, split by side, for [targetInflight] */
        var inflightOpp: DoubleArray = DoubleArray(0)
        var inflightMine: DoubleArray = DoubleArray(0)

        fun reset() {
            sim = null
            root = null
            haveGenome = false
            bestScore = -Double.MAX_VALUE
        }

        fun ensureSim(gameState: GameState, p: GameParams): FastSim {
            val cur = sim
            if (cur != null && cur.n == gameState.planets.size && sameMap(cur, gameState)) return cur
            val fresh = FastSim(gameState, p)
            sim = fresh
            root = fresh.newSnapshot()
            incoming = DoubleArray(fresh.n)
            inflightOpp = DoubleArray(fresh.n)
            inflightMine = DoubleArray(fresh.n)
            haveGenome = false
            return fresh
        }

        private fun sameMap(s: FastSim, gs: GameState): Boolean {
            for (i in 0 until s.n) {
                val p = gs.planets[i]
                if (s.posX[i] != p.position.x || s.posY[i] != p.position.y || s.radius[i] != p.radius) return false
            }
            return true
        }

        // steady state (mu+1) population, only allocated when pop > 1
        var popG: Array<IntArray>? = null
        var popS: DoubleArray = DoubleArray(0)

        /** stall counter, carried across epochs of the same move */
        var sinceImprove = 0

        /**
         * Prepare this worker for one move: reload the state, apply the shift buffer to the
         * incumbent genome, and score it. Leaves the worker ready for [searchUntil].
         */
        fun beginMove(gameState: GameState, p: GameParams) {
            val s = ensureSim(gameState, p)
            s.loadState(gameState)
            val rt = root!!
            s.save(rt)

            // shift buffer: drop the gene we are about to play, append a fresh random one
            if (haveGenome) {
                System.arraycopy(genome, GENE_SIZE, genome, 0, genomeLen - GENE_SIZE)
                randomiseGene(genome, horizon - 1)
            } else {
                for (g in 0 until horizon) randomiseGene(genome, g)
                haveGenome = true
            }
            bestScore = evalGenome(s, rt, genome)
            rollouts = 1
            sinceImprove = 0
        }

        /**
         * Continue the (1+1) climb until [deadline] nanos, or until [cap] total rollouts on
         * this move when cap > 0 (the [fixedRollouts] path, which ignores the clock).
         */
        fun searchUntil(deadline: Long, cap: Int) {
            val s = sim!!
            val rt = root!!
            var best = bestScore
            var evals = rollouts
            while (if (cap > 0) evals < cap else System.nanoTime() < deadline) {
                if (sinceImprove >= restartAfter) {
                    for (g in 0 until horizon) randomiseGene(candidate, g)
                    sinceImprove = 0
                } else {
                    System.arraycopy(genome, 0, candidate, 0, genomeLen)
                    mutate(candidate)
                }
                val sc = evalGenome(s, rt, candidate)
                evals++
                if (sc >= best) {
                    if (sc > best) sinceImprove = 0 else sinceImprove++
                    best = sc
                    val tmp = genome; genome = candidate; candidate = tmp
                } else {
                    sinceImprove++
                }
            }
            rollouts = evals
            bestScore = best
        }

        /** Island migration: take another worker's incumbent as our own and keep climbing. */
        fun adopt(g: IntArray, score: Double) {
            if (score <= bestScore) return
            System.arraycopy(g, 0, genome, 0, genomeLen)
            bestScore = score
            sinceImprove = 0
        }

        /** Full search for one move, honouring either the clock or [fixedRollouts]. */
        fun search(gameState: GameState, p: GameParams) {
            if (pop > 1) { searchPop(gameState, p); return }
            beginMove(gameState, p)
            searchUntil(deadlineNanos, fixedRollouts)
        }

        /** Steady state (mu+1) EA variant of [search]. */
        fun searchPop(gameState: GameState, p: GameParams) {
            val s = ensureSim(gameState, p)
            s.loadState(gameState)
            val rt = root!!
            s.save(rt)

            var P = popG
            if (P == null || !haveGenome) {
                P = Array(pop) { IntArray(genomeLen) }
                popS = DoubleArray(pop)
                for (k in 0 until pop) for (g in 0 until horizon) randomiseGene(P[k], g)
                popG = P
                haveGenome = true
            } else {
                for (k in 0 until pop) {
                    System.arraycopy(P[k], GENE_SIZE, P[k], 0, genomeLen - GENE_SIZE)
                    randomiseGene(P[k], horizon - 1)
                }
            }
            var evals = 0
            for (k in 0 until pop) { popS[k] = evalGenome(s, rt, P[k]); evals++ }

            val fixed = fixedRollouts
            while (if (fixed > 0) evals < fixed else System.nanoTime() < deadlineNanos) {
                val parent = rng.nextInt(pop)
                System.arraycopy(P[parent], 0, candidate, 0, genomeLen)
                mutate(candidate)
                val sc = evalGenome(s, rt, candidate)
                evals++
                var worst = 0
                for (k in 1 until pop) if (popS[k] < popS[worst]) worst = k
                if (sc >= popS[worst]) {
                    System.arraycopy(candidate, 0, P[worst], 0, genomeLen)
                    popS[worst] = sc
                }
            }
            var bi = 0
            for (k in 1 until pop) if (popS[k] > popS[bi]) bi = k
            System.arraycopy(P[bi], 0, genome, 0, genomeLen)
            rollouts = evals
            bestScore = popS[bi]
        }

        /** Warm-up variant: never touches the clock and never keeps state. */
        fun searchFixed(gameState: GameState, n: Int) {
            val s = sim ?: return
            s.loadState(gameState)
            val rt = root!!
            s.save(rt)
            for (g in 0 until horizon) randomiseGene(genome, g)
            var best = evalGenome(s, rt, genome)
            var evals = 1
            while (evals < n) {
                System.arraycopy(genome, 0, candidate, 0, genomeLen)
                mutate(candidate)
                val sc = evalGenome(s, rt, candidate)
                evals++
                if (sc >= best) {
                    best = sc
                    val tmp = genome; genome = candidate; candidate = tmp
                }
            }
        }

        // ---- genome helpers --------------------------------------------------

        fun randomiseGene(g: IntArray, idx: Int) {
            val b = idx * GENE_SIZE
            g[b] = rng.nextInt(srcValues)
            g[b + 1] = rng.nextInt(tgtValues)
            g[b + 2] = rng.nextInt(FRACS.size)
        }

        fun randomiseLocus(g: IntArray, locus: Int) {
            when (locus % GENE_SIZE) {
                0 -> g[locus] = rng.nextInt(srcValues)
                1 -> g[locus] = rng.nextInt(tgtValues)
                else -> g[locus] = rng.nextInt(FRACS.size)
            }
        }

        fun mutate(g: IntArray) {
            // always change at least one locus so a candidate is never a pure copy
            val forced = rng.nextInt(genomeLen)
            randomiseLocus(g, forced)
            for (i in 0 until genomeLen) {
                if (i != forced && rng.nextDouble() < probMutation) randomiseLocus(g, i)
            }
        }

        // ---- decoding --------------------------------------------------------

        /** Fills decSrc/decDst/decNum for gene [geneIdx]; returns false for "no action". */
        fun decodeGene(s: FastSim, who: Int, g: IntArray, geneIdx: Int): Boolean {
            val b = geneIdx * GENE_SIZE
            val srcRank = g[b]
            if (srcRank == wait) return false
            val nSrc = selectSources(s, who)
            if (nSrc == 0) return false
            val src = srcIdx[if (srcRank < nSrc) srcRank else nSrc - 1]
            val tRank = g[b + 1]
            if (reinforce && tRank == tgtRanks && reinforceTarget(s, who, src)) return true
            val nTgt = selectTargets(s, who, src)
            if (nTgt == 0) return false
            val slot = if (tRank < nTgt) tRank else nTgt - 1
            val dst = tgtIdx[slot]
            val avail = s.ships[src]

            if (targetAware) {
                // Every option is expressed relative to what the target needs, so all five gene
                // values stay distinct once sizeFloor is in force (see [fracSet]).
                val need = tgtDef[slot] + 1.0 + atkMarginEff
                if (need > avail) return false
                val n2 = when (g[b + 2]) {
                    0 -> need                                   // exact
                    1 -> need + 2.0                             // exact + a small fixed margin
                    2 -> need * 1.25 + 1.0                      // exact + proportional margin
                    3 -> need + 0.5 * (avail - need)            // halfway to everything
                    else -> avail                               // everything
                }
                val num2 = if (n2 > avail) avail else n2
                if (num2 <= 0.0) return false
                decSrc = src
                decDst = dst
                decNum = num2
                return true
            }

            val fr = FRACS[g[b + 2]]
            var num = if (fr > 0.0) {
                val raw = avail * fr
                if (sizeFloor) {
                    val need = tgtDef[slot] + 1.0 + atkMarginEff
                    // raise to a size that actually takes the planet, or cancel the launch
                    if (raw < need) { if (need <= avail) need else 0.0 } else raw
                } else raw
            } else {
                // "just enough": defence plus a small margin, capped at what we have
                val need = tgtDef[slot] + 1.0 + atkMarginEff
                if (need >= avail) avail else need
            }
            if (num <= 0.0) return false
            if (num > avail) num = avail
            decSrc = src
            decDst = dst
            decNum = num
            return true
        }

        /**
         * "Reinforce" decode: pick the planet of ours that is worst off against fleets already
         * in flight and send it just enough ships to survive them. Fills decSrc/decDst/decNum.
         * Returns false when nothing of ours is actually threatened, in which case the caller
         * falls back to a normal attack target.
         */
        fun reinforceTarget(s: FastSim, who: Int, src: Int): Boolean {
            val n = s.n
            val other = 3 - who
            var anyThreat = false
            java.util.Arrays.fill(incoming, 0.0)
            for (i in 0 until n) {
                val d = s.tDest[i]
                if (d < 0) continue
                if (s.tOwner[i] == other) { incoming[d] += s.tShips[i]; anyThreat = true }
                else incoming[d] -= s.tShips[i]
            }
            if (!anyThreat) return false
            val base = src * n
            var best = -1
            var bestDeficit = 0.0
            for (j in 0 until n) {
                if (j == src || s.owner[j] != who) continue
                val inc = incoming[j]
                if (inc <= 0.0) continue
                if (!s.landsInTime(src, j)) continue
                val eta = s.arriveTicks[base + j]
                val deficit = inc - (s.ships[j] + s.growth[j] * eta)
                if (deficit > bestDeficit) { bestDeficit = deficit; best = j }
            }
            if (best < 0) return false
            val avail = s.ships[src]
            var num = bestDeficit + 1.0 + defMarginEff
            if (num > avail) num = avail
            if (num <= 0.0) return false
            decSrc = src
            decDst = best
            decNum = num
            return true
        }

        /** Top-[srcRanks] owned planets with a free transporter, ranked by garrison size. */
        fun selectSources(s: FastSim, who: Int): Int {
            var cnt = 0
            val n = s.n
            for (i in 0 until n) {
                if (s.owner[i] != who || s.tDest[i] >= 0) continue
                val v = s.ships[i]
                if (v <= 0.0) continue
                var pos: Int
                if (cnt < srcRanks) {
                    pos = cnt; cnt++
                } else {
                    if (v <= srcVal[srcRanks - 1]) continue
                    pos = srcRanks - 1
                }
                while (pos > 0 && srcVal[pos - 1] < v) {
                    srcVal[pos] = srcVal[pos - 1]; srcIdx[pos] = srcIdx[pos - 1]; pos--
                }
                srcVal[pos] = v; srcIdx[pos] = i
            }
            return cnt
        }

        /**
         * Top-[tgtRanks] planets not owned by [who], ranked by
         * growth value per unit of (defence x travel time).
         */
        fun selectTargets(s: FastSim, who: Int, src: Int): Int {
            var cnt = 0
            val n = s.n
            val base = src * n
            if (targetInflight || inflightDedup) {
                java.util.Arrays.fill(inflightOpp, 0.0)
                java.util.Arrays.fill(inflightMine, 0.0)
                for (i in 0 until n) {
                    val d = s.tDest[i]
                    if (d < 0) continue
                    if (s.tOwner[i] == who) inflightMine[d] += s.tShips[i] else inflightOpp[d] += s.tShips[i]
                }
            }
            for (j in 0 until n) {
                if (j == src) continue
                val o = s.owner[j]
                if (o == who) continue
                // never launch ships that cannot land before the game ends: they are lost
                if (!s.landsInTime(src, j)) continue
                val ticks = s.arriveTicks[base + j]
                var defence = if (o == FastSim.NEUTRAL) s.ships[j] else s.ships[j] + s.growth[j] * ticks
                // dedup only: a planet our own fleets already take is not a target, but the
                // defence estimate is left alone (see [inflightDedup])
                if (inflightDedup && !targetInflight && inflightMine[j] > defence) continue
                if (targetInflight) {
                    // fleets the OTHER side already has in the air make this harder, and are
                    // plainly visible in the state - the shipped estimator simply ignores them
                    defence += inflightOpp[j]
                    // ...and a planet our own fleet is already big enough to take is not a
                    // target at all. Committing a second transporter to it would burn one of
                    // the few free launch slots we have (section 16.1: we are slot-locked ~2/3
                    // of all ticks) for nothing.
                    if (inflightMine[j] > defence) continue
                }
                val v = (s.growth[j] * 1000.0 + 1.0) / ((defence + 2.0) * (ticks + 8.0))
                var pos: Int
                if (cnt < tgtRanks) {
                    pos = cnt; cnt++
                } else {
                    if (v <= tgtVal[tgtRanks - 1]) continue
                    pos = tgtRanks - 1
                }
                while (pos > 0 && tgtVal[pos - 1] < v) {
                    tgtVal[pos] = tgtVal[pos - 1]; tgtIdx[pos] = tgtIdx[pos - 1]; tgtDef[pos] = tgtDef[pos - 1]; pos--
                }
                tgtVal[pos] = v; tgtIdx[pos] = j; tgtDef[pos] = defence
            }
            return cnt
        }

        // ---- opponent models -------------------------------------------------

        /** Dispatches to the requested opponent policy. Fills oppSrc/oppDst/oppNum. */
        fun oppAction(s: FastSim, who: Int, code: Int): Boolean = when (code) {
            OPP_GREEDY -> greedyAction(s, who)
            OPP_TAIL -> {
                val ok = tailAction(s, who)
                if (ok) { oppSrc = decSrc; oppDst = decDst; oppNum = decNum }
                ok
            }
            OPP_TITANS -> titansAction(s, who)
            OPP_DEFEND -> defendAction(s, who)
            else -> false
        }

        /** GreedyHeuristicAgent, expressed over the flat arrays. Returns false for do-nothing. */
        fun greedyAction(s: FastSim, who: Int): Boolean {
            val n = s.n
            var src = -1
            var srcShips = -1.0
            for (i in 0 until n) {
                if (s.owner[i] != who || s.tDest[i] >= 0) continue
                val v = s.ships[i]
                if (v > 10.0 && v > srcShips) {
                    srcShips = v; src = i
                }
            }
            if (src < 0) return false
            val base = src * n
            var best = -1
            var bestScore = Double.MAX_VALUE
            for (j in 0 until n) {
                if (s.owner[j] == who) continue
                val strength = if (s.owner[j] == FastSim.NEUTRAL) s.ships[j] else s.ships[j] * 1.5
                val score = strength + s.dist[base + j] - 2.0 * s.growth[j]
                if (score < bestScore) {
                    bestScore = score; best = j
                }
            }
            if (best < 0) return false
            val estimatedDefence = s.ships[best] + s.growth[best] * (s.dist[base + best] / params.transporterSpeed)
            if (srcShips <= estimatedDefence) return false
            oppSrc = src
            oppDst = best
            oppNum = srcShips / 2.0
            return true
        }

        /**
         * TeamTitans-family heuristic (see ours.sparring.TitansHeuristicAgent, which is a port of
         * their published V1 StrategicHeuristicAgent), expressed over the flat arrays.
         *
         * The published agent scans every (source, target) pair, which is O(n^2) per simulated
         * tick and far too slow to run inside a rollout. We keep their target scoring verbatim
         * but only consider the strongest launch-capable source, which is what their scoring
         * picks the overwhelming majority of the time anyway (their efficiency term is divided
         * by 50, so it rarely overturns the growth/distance terms).
         */
        fun titansAction(s: FastSim, who: Int): Boolean {
            val n = s.n
            val other = 3 - who
            var src = -1
            var srcShips = 1.0
            for (i in 0 until n) {
                if (s.owner[i] != who || s.tDest[i] >= 0) continue
                val v = s.ships[i]
                if (v > srcShips) { srcShips = v; src = i }
            }
            if (src < 0) return false
            val base = src * n

            // nearest-enemy distance per target is their "threat" term; precompute lazily
            var best = -1
            var bestScore = -Double.MAX_VALUE
            var bestReq = 0.0
            for (j in 0 until n) {
                if (j == src) continue
                val o = s.owner[j]
                if (o == who) continue
                val travel = s.dist[base + j] / params.transporterSpeed
                val req = if (o == FastSim.NEUTRAL) s.ships[j] + 1.0
                else s.ships[j] + 1.0 + s.growth[j] * travel
                if (srcShips < req * 1.1 || srcShips - req < 5.0) continue
                var score = s.growth[j] * 3.0
                score -= s.dist[base + j] / 100.0 * 2.0
                score -= req / 50.0
                if (o == other) {
                    score += s.growth[j] * 1.5
                    if (s.growth[j] > 0.075) score += 2.0
                } else {
                    if (s.growth[j] > 0.05) score += s.growth[j] * 10.0
                }
                var closestEnemy = Double.MAX_VALUE
                val bj = j * n
                for (k in 0 until n) {
                    if (s.owner[k] != other) continue
                    val d = s.dist[bj + k]
                    if (d < closestEnemy) closestEnemy = d
                }
                if (closestEnemy < 150.0) score += (200.0 - closestEnemy) / 50.0 * 1.5
                if (score > bestScore) { bestScore = score; best = j; bestReq = req }
            }
            if (best < 0) return false
            oppSrc = src
            oppDst = best
            oppNum = bestReq
            return true
        }

        /**
         * Reactive defender: if one of [who]'s planets is about to be lost to fleets already in
         * flight, reinforce it from the nearest planet that can get there in time with enough
         * ships. Otherwise fall back to the tail policy. This is the model that a passive or
         * greedy opponent model most badly mis-predicts - it is what makes an "obvious" capture
         * of a defended planet not actually work.
         */
        fun defendAction(s: FastSim, who: Int): Boolean {
            val n = s.n
            val other = 3 - who
            java.util.Arrays.fill(incoming, 0.0)
            var anyThreat = false
            for (i in 0 until n) {
                val d = s.tDest[i]
                if (d < 0) continue
                if (s.tOwner[i] == other) { incoming[d] += s.tShips[i]; anyThreat = true }
                else incoming[d] -= s.tShips[i]
            }
            if (anyThreat) {
                var worst = -1
                var worstDeficit = 0.0
                for (j in 0 until n) {
                    if (s.owner[j] != who) continue
                    val inc = incoming[j]
                    if (inc <= 0.0) continue
                    // rough arrival horizon: use the mean remaining flight time of the threats
                    val deficit = inc - s.ships[j]
                    if (deficit > worstDeficit) { worstDeficit = deficit; worst = j }
                }
                if (worst >= 0) {
                    var src = -1
                    var bestCost = Double.MAX_VALUE
                    for (i in 0 until n) {
                        if (i == worst || s.owner[i] != who || s.tDest[i] >= 0) continue
                        if (s.ships[i] <= worstDeficit + 1.0) continue
                        val t = s.arriveTicks[i * n + worst]
                        if (t >= FastSim.NEVER) continue
                        val cost = t.toDouble()
                        if (cost < bestCost) { bestCost = cost; src = i }
                    }
                    if (src >= 0) {
                        oppSrc = src
                        oppDst = worst
                        oppNum = worstDeficit + 1.0
                        return true
                    }
                }
            }
            val ok = tailAction(s, who)
            if (ok) { oppSrc = decSrc; oppDst = decDst; oppNum = decNum }
            return ok
        }

        /**
         * Default policy used for our own side in the rollout tail (and as a fallback).
         * Strongest free planet, target chosen by growth value per unit of
         * (regrowth-compensated required ships x travel time), and we send exactly the
         * required ships so the source keeps the surplus as a reserve.
         * Fills decSrc/decDst/decNum. Returns false for do-nothing.
         */
        /** Policy played for our own side during the tail; see [myTail]. */
        fun myTailPolicy(s: FastSim, who: Int): Boolean {
            if (!myTailDefends) return tailAction(s, who)
            // reuse the reactive defender, but it writes oppSrc/... so copy across
            val ok = defendAction(s, who)
            if (ok) { decSrc = oppSrc; decDst = oppDst; decNum = oppNum }
            return ok
        }

        fun tailAction(s: FastSim, who: Int): Boolean {
            val n = s.n
            var src = -1
            var srcShips = 2.0
            for (i in 0 until n) {
                if (s.owner[i] != who || s.tDest[i] >= 0) continue
                val v = s.ships[i]
                if (v > srcShips) {
                    srcShips = v; src = i
                }
            }
            if (src < 0) return false
            val base = src * n
            var best = -1
            var bestScore = 0.0
            var bestReq = 0.0
            for (j in 0 until n) {
                if (j == src || s.owner[j] == who) continue
                if (!s.landsInTime(src, j)) continue
                val ticks = s.arriveTicks[base + j]
                val req = s.ships[j] + 1.0 + if (s.owner[j] == FastSim.NEUTRAL) 0.0 else s.growth[j] * ticks
                if (req >= srcShips) continue
                val score = (s.growth[j] * 1000.0 + 1.0) / ((req + 2.0) * (ticks + 8.0))
                if (score > bestScore) {
                    bestScore = score; best = j; bestReq = req
                }
            }
            if (best < 0) return false
            decSrc = src
            decDst = best
            decNum = bestReq
            return true
        }

        // ---- rollout ---------------------------------------------------------

        /** Score of a genome, aggregated over every configured opponent model. */
        fun evalGenome(s: FastSim, rt: FastSim.Snapshot, g: IntArray): Double {
            if (oppCodes.size == 1) return rollout(s, rt, g, oppCodes[0])
            var acc = if (oppAggMin) Double.MAX_VALUE else 0.0
            for (c in oppCodes) {
                val v = rollout(s, rt, g, c)
                if (oppAggMin) { if (v < acc) acc = v } else acc += v
            }
            return if (oppAggMin) acc else acc / oppCodes.size
        }

        /**
         * A rollout is: `horizon` evolved genes (one every [macroTicks] ticks), then a
         * heuristic-policy tail of [tailTicks] ticks for both players. The tail is what
         * buys deep lookahead cheaply - only the opening decisions are searched, the
         * continuation is played out by a fixed policy, MCTS-playout style.
         */
        fun rollout(s: FastSim, rt: FastSim.Snapshot, g: IntArray, oppCode: Int): Double {
            s.restore(rt)
            var value = 0.0
            var w = 1.0
            var prev = s.evaluate(me, gwEff, planetWeight, transitWeight)
            val geneTicks = horizon * macroTicks
            val total = geneTicks + tailTicks
            var t = 0
            var gene = 0
            while (t < total) {
                var mySrc = -1
                var myDst = -1
                var myNum = 0.0
                if (t < geneTicks) {
                    if (t % macroTicks == 0) {
                        if (decodeGene(s, me, g, gene)) {
                            mySrc = decSrc; myDst = decDst; myNum = decNum
                        }
                        gene++
                    }
                } else if (myTailPolicy(s, me)) {
                    mySrc = decSrc; myDst = decDst; myNum = decNum
                }
                var os = -1
                var od = -1
                var on = 0.0
                if (oppCode != OPP_NONE && t % oppPeriod == 0 && oppAction(s, opp, oppCode)) {
                    os = oppSrc; od = oppDst; on = oppNum
                }
                s.stepAs(me, mySrc, myDst, myNum, os, od, on)
                t++
                if (t % evalPeriod == 0 || t == total) {
                    val e = s.evaluate(me, gwEff, planetWeight, transitWeight)
                    value += w * (e - prev)
                    prev = e
                    w *= discount
                }
                if (s.isTerminal()) {
                    var hasMe = false
                    var hasOpp = false
                    for (i in 0 until s.n) {
                        if (s.owner[i] == me) hasMe = true else if (s.owner[i] == opp) hasOpp = true
                    }
                    if (!hasOpp && hasMe) value += 100000.0
                    else if (!hasMe) value -= 100000.0
                    break
                }
            }
            return value
        }
    }
}
