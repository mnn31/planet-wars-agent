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
    // ---- section 24: what the rollout's value function is actually made of ----
    /**
     * Weight on the OPPONENT's ships in the evaluation. Ours are always weighted 1.
     *
     * The defect this addresses is the one section 16.5 named and never fixed. `evaluate` is a
     * signed sum of ships + growth + planets, so an exchange of X of our ships for X of theirs
     * that does not flip a planet is worth **exactly zero**, and a rollout's value is a
     * discounted sum of those deltas. The search therefore cannot tell a capture from an
     * exchange, and every extra rollout makes it better at finding exchanges.
     *
     * `oppShipWeight < 1` makes a pure exchange strictly negative - it only pays if it buys
     * territory - which is the minimal change that gives the objective the distinction it lacks.
     * `1.0` (default) is bit-identical to every earlier configuration.
     */
    val oppShipWeight: Double = 1.0,
    /**
     * If > 0, every evaluation `e` inside a rollout is replaced by `S x tanh(e / S)`.
     *
     * The league win condition is the SIGN of the final ship difference; margin is discarded
     * (draws are thrown away). A linear evaluation therefore spends search effort buying the
     * 400th point of a lead that is already decisive, at the same marginal rate as the 4th point
     * of a lead that is not. A saturating evaluation is the probability-shaped objective the
     * scoring rule actually implies: near parity it is linear, far from it, flat.
     *
     * `0.0` (default) means no squashing and is bit-identical to every earlier configuration.
     */
    val evalSquash: Double = 0.0,
    /**
     * Extra, UNDISCOUNTED weight on `e(end of rollout) - e(start of rollout)`.
     *
     * The discounted-delta sum is algebraically a weighted average over the whole trajectory:
     * at `discount = 0.93` over ~21 evaluation points only ~25% of the weight sits on the final
     * state. That values a transient advantage in the middle of a rollout as much as one that
     * survives to the horizon. This term buys the horizon state back.
     */
    val termEvalW: Double = 0.0,
    /**
     * Extra, UNDISCOUNTED weight on the change in **ownership structure** over the rollout, i.e.
     * `growthWeight x growth + planetWeight` summed signed over owned planets, ships excluded.
     *
     * This is the "terminal-ownership" objective: what growth capacity does the position command
     * when the rollout ends, ignoring the material that happens to be standing on it. Unlike
     * [termEvalW] it is completely blind to attrition by construction.
     */
    val termTerrW: Double = 0.0,
    /**
     * Phase-aware TRUE-TERMINAL rollouts. When > 0 and the game has at most this many ticks
     * left, a rollout abandons the proxy entirely: it plays `horizon` genes and then the
     * heuristic tail **all the way to `maxTicks`**, and its value is the actual win condition -
     * the garrison difference at the final tick, undiscounted, with in-flight ships excluded
     * (which is what [FastSim.garrison] already does) and planets worth nothing beyond the ships
     * standing on them.
     *
     * The proxy is at its worst exactly here. `growthWeight` correctly decays to zero as the
     * clock runs out, but `planetWeight` does not, the discount keeps pricing a future that no
     * longer exists, and `transitWeight` credits ships that will be deleted. In the endgame we
     * can afford to simply simulate the truth instead, and the games that get this far are the
     * close ones that are actually in doubt.
     *
     * `0` (default) means never, i.e. every earlier configuration is unchanged.
     */
    val trueTerminalTicks: Int = 0,
    /**
     * If > 0, [planetWeight] is faded out linearly over the last this-many ticks of the game.
     *
     * `growthWeight` already decays to zero (it is literally `growthFactor x ticks left`), but
     * the flat per-planet bonus does not: at the final tick the evaluation still pays 10 for a
     * planet whose only contribution to the result is the ships standing on it. That is a small,
     * specific endgame mispricing rather than a tuning choice.
     */
    val planetWDecayTicks: Double = 0.0,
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

        /**
         * The evaluation-fixed competition configuration ("Masked Royal").
         *
         * Incineroar-Z plus exactly one change: [evalSquash] `= 1000`, i.e. every evaluation
         * inside a rollout is passed through `S x tanh(e / S)` before its delta is taken.
         *
         * **What the defect actually was.** Section 16.5 left the evaluation as the clearest open
         * lead with the diagnosis "a failed attack still scores a positive delta for the attrition
         * it inflicts, so the search cannot distinguish conquest from attrition". Section 24.2
         * measured that claim and it is **false**: decomposing the value of 18,889 committed
         * rollouts shows conquest is **90.0%** of everything the objective moves and attrition
         * proper — enemy ships destroyed — is **1.05%**. The arithmetic was always available:
         * `gwEff` is ~1798 early in a 2000-tick game, so a planet is worth 200-740 evaluation
         * units and a ship is worth 1.
         *
         * The real defect is one level up. The league scores the **sign** of the final ship
         * difference and discards margin, but the evaluation is **linear** in margin and sits at
         * a mean absolute value of 1609 (24.2). The search was buying the 1600th point of a
         * decided lead at the same marginal rate as the 4th point of an undecided one. Squashing
         * makes the objective concave in margin, which is the probability-shaped objective the
         * scoring rule implies, and it re-prices every delta by whether it moves the *sign*.
         *
         * The measured behavioural consequence (24.8) is not subtle: the committed plan reaches
         * elimination of the opponent in **23.3%** of rollouts against Incineroar-Z's **11.1%**,
         * and gets itself eliminated in **2.7%** against **5.4%**. Since no game in this notebook
         * has ever been decided by the tick limit (24.2b: 0 of 30, mean length 630 of `maxTicks`
         * 2000), elimination *is* the win condition, and capping the reward for margin is what
         * lets the `+/-100000` elimination term dominate the objective.
         *
         * Gates, all on master seeds no screen used (section 24.7):
         *  - h2h vs Incineroar-Z: **69.5%** over 200 mirrored games, CI [63.0%, 75.7%], on two
         *    seeds each individually significant (77.5% / 64.2%).
         *  - transfer: **78.0%** [64.8%, 87.2%] at double the rollout budget — it grows with
         *    search, as `sizeFloor` did.
         *  - gauntlet 100.0% (sweep held), qualifier 100.0%, `FastSimDiffTest` green.
         *  - vs Incineroar **96.7%** (Z is 90.0% on the same seed); vs Torracat **90.0%**
         *    (Z is 83.3%).
         *
         * Cost: `tanh` is ~21 calls per rollout and measures at **-3% rollouts/move**, which the
         * transfer result says is bought back many times over.
         *
         * Deliberately NOT included, all screened in 24.3 and all null or worse: `oppShipW`
         * (the attrition asymmetry this session was commissioned to build - 40.0% / 45.0%),
         * `termW` and `termTerrW` (terminal-state emphasis - 40.0% and a significantly worse
         * 25.0%), `trueTerm` (true-terminal endgame rollouts - the game never reaches the clock),
         * `pwDecay`, `growth=0.5` and `growthCap=700`.
         */
        fun maskedRoyal(timeBudgetMillis: Long, threads: Int = 1, epochs: Int = 1): RheaAgent = RheaAgent(
            timeBudgetMillis = timeBudgetMillis,
            horizon = 42,
            reinforce = true,
            oppModel = "none",
            useOpponentModel = false,
            warmup = true,
            firstMoveFraction = 0.6,
            sizeFloor = true,
            discount = 0.93,
            evalSquash = 1000.0,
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

    /**
     * Forensic instrumentation, `null` (off) by default and never set in a match.
     *
     *  - [planTrace] decomposes ONE rollout per move: the plan the search actually committed to.
     *  - [searchTrace] decomposes EVERY rollout, i.e. the objective surface the search climbs.
     *
     * Both are single-threaded only (they carry per-rollout scratch), which is fine because
     * every experiment in EXPERIMENTS.md runs `threads = 1`.
     */
    var planTrace: ValueTrace? = null
    var searchTrace: ValueTrace? = null

    /** growth weight in force for the current move: growthFactor x ticks left after the horizon */
    private var gwEff = 0.0

    /** planetWeight in force for the current move (faded in the endgame by [planetWDecayTicks]) */
    private var pwEff = planetWeight

    /** ticks a rollout must play to reach maxTicks, or 0 when the proxy evaluation is in use */
    private var terminalPlayout = 0

    // ---- section 24 evaluation terms, all no-ops at their defaults ----
    private val squashOn = evalSquash > 0.0
    private val termEvalOn = termEvalW != 0.0
    private val termTerrOn = termTerrW != 0.0

    /** `S x tanh(e / S)`, or the identity when [evalSquash] is off. */
    private fun sq(e: Double): Double =
        if (!squashOn) e else evalSquash * kotlin.math.tanh(e / evalSquash)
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
        pwEff = if (planetWDecayTicks > 0.0)
            planetWeight * (ticksLeftAfterHorizon / planetWDecayTicks).coerceIn(0.0, 1.0)
        else planetWeight

        // phase-aware true-terminal rollouts: in the endgame, simulate the win condition itself
        val ticksRemaining = params.maxTicks - gameState.gameTick
        terminalPlayout =
            if (trueTerminalTicks > 0 && ticksRemaining in 1..trueTerminalTicks) ticksRemaining else 0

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

        // forensics only: re-run the committed plan once with the value decomposition on.
        // rollout() restores from `root` on entry and getAction restores again below, so this
        // cannot leak state into the action that is returned.
        planTrace?.let { tr ->
            tr.moves++
            best.rollout(best.sim!!, best.root!!, best.genome, oppCodes[0], tr)
        }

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
            if (oppCodes.size == 1) return rollout(s, rt, g, oppCodes[0], searchTrace)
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
        fun rollout(s: FastSim, rt: FastSim.Snapshot, g: IntArray, oppCode: Int, tr: ValueTrace? = null): Double {
            s.restore(rt)
            var value = 0.0
            var w = 1.0
            // `tp > 0` is the true-terminal regime: no proxy evaluation at all, the rollout runs
            // to maxTicks and is scored on the actual win condition (see [trueTerminalTicks]).
            val tp = terminalPlayout
            val proxy = tp == 0
            var prev = if (proxy) sq(s.evaluate(me, gwEff, pwEff, transitWeight, oppShipWeight)) else 0.0
            val eStart = prev
            val terrStart = if (proxy && termTerrOn) s.evaluateTerritory(me, gwEff, pwEff) else 0.0
            if (tr != null) { s.evaluateParts(me, gwEff, pwEff, transitWeight, tr.prevParts); tr.rollouts++ }
            val geneTicks = horizon * macroTicks
            val total = if (proxy) geneTicks + tailTicks else maxOf(geneTicks, tp)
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
                if (proxy && (t % evalPeriod == 0 || t == total)) {
                    val e = sq(s.evaluate(me, gwEff, pwEff, transitWeight, oppShipWeight))
                    value += w * (e - prev)
                    prev = e
                    if (tr != null) tr.observe(s, me, gwEff, pwEff, transitWeight, w)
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
                    if (tr != null) { if (!hasOpp && hasMe) tr.elimWins++ else if (!hasMe) tr.elimLosses++ }
                    break
                }
            }
            if (!proxy) {
                // THE ACTUAL WIN CONDITION: sign of the garrison difference at maxTicks, with
                // in-flight ships excluded because they are deleted when the clock stops. The
                // elimination bonus above still applies and still dominates, as it should.
                return value + sq(s.garrison(me) - s.garrison(opp))
            }
            // Undiscounted terminal terms. Both default to 0.0, i.e. absent.
            if (termEvalOn) {
                value += termEvalW * (sq(s.evaluate(me, gwEff, pwEff, transitWeight, oppShipWeight)) - eStart)
            }
            if (termTerrOn) {
                value += termTerrW * (s.evaluateTerritory(me, gwEff, pwEff) - terrStart)
            }
            return value
        }
    }
}

/**
 * Forensic decomposition of what a rollout's value is actually made of.
 *
 * A rollout's value is `sum over evaluation points k of discount^(k-1) x (e_k - e_(k-1))`, and
 * `e` is `ourShips - theirShips + ourTerritory - theirTerritory` where "territory" is
 * `growthWeight x growth + planetWeight` summed over owned planets. The territory pair can only
 * move when a planet changes hands, so splitting the delta four ways splits the rollout value
 * into exactly the part that is **conquest** (territory) and the part that is **material**
 * (ships: growth accrual on both sides, plus every ship destroyed in combat).
 *
 * This is the instrument behind EXPERIMENTS.md section 24. It is `null` in every match.
 */
class ValueTrace(val label: String = "") {
    /** per-rollout scratch: the four components at the previous evaluation point */
    val prevParts = DoubleArray(4)
    private val cur = DoubleArray(4)

    var rollouts = 0L
    var moves = 0L
    var evalPoints = 0L
    var elimWins = 0L
    var elimLosses = 0L

    // discounted signed contributions, split into the part that helped and the part that hurt
    var myShipsUp = 0.0      // our garrison/in-flight growing (growth accrual, captures)
    var myShipsDown = 0.0    // our ships dying or being spent
    var oppShipsUp = 0.0     // THEIR ships dying  (a positive contribution to our value)
    var oppShipsDown = 0.0   // their growth accrual
    var myTerrUp = 0.0       // planets flipping to us
    var myTerrDown = 0.0     // planets flipping away from us
    var oppTerrUp = 0.0      // planets leaving their hands (to us OR to neutral - cannot happen)
    var oppTerrDown = 0.0    // planets flipping to them

    var totalValue = 0.0
    /** |contribution| summed, the denominator for "what fraction of the pressure is X" */
    var absTotal = 0.0

    /** the LEVEL of the evaluation at each point, which is what a squashing scale has to match */
    var eSum = 0.0
    var eAbsSum = 0.0
    var eAbsMax = 0.0

    fun observe(s: FastSim, me: Int, gw: Double, pw: Double, tw: Double, w: Double) {
        s.evaluateParts(me, gw, pw, tw, cur)
        evalPoints++
        val e = cur[0] - cur[1] + cur[2] - cur[3]
        eSum += e; eAbsSum += kotlin.math.abs(e)
        if (kotlin.math.abs(e) > eAbsMax) eAbsMax = kotlin.math.abs(e)
        val a = w * (cur[0] - prevParts[0])
        val b = w * -(cur[1] - prevParts[1])
        val c = w * (cur[2] - prevParts[2])
        val d = w * -(cur[3] - prevParts[3])
        if (a >= 0) myShipsUp += a else myShipsDown += a
        if (b >= 0) oppShipsUp += b else oppShipsDown += b
        if (c >= 0) myTerrUp += c else myTerrDown += c
        if (d >= 0) oppTerrUp += d else oppTerrDown += d
        totalValue += a + b + c + d
        absTotal += kotlin.math.abs(a) + kotlin.math.abs(b) + kotlin.math.abs(c) + kotlin.math.abs(d)
        System.arraycopy(cur, 0, prevParts, 0, 4)
    }

    fun add(o: ValueTrace) {
        rollouts += o.rollouts; moves += o.moves; evalPoints += o.evalPoints
        elimWins += o.elimWins; elimLosses += o.elimLosses
        myShipsUp += o.myShipsUp; myShipsDown += o.myShipsDown
        oppShipsUp += o.oppShipsUp; oppShipsDown += o.oppShipsDown
        myTerrUp += o.myTerrUp; myTerrDown += o.myTerrDown
        oppTerrUp += o.oppTerrUp; oppTerrDown += o.oppTerrDown
        totalValue += o.totalValue; absTotal += o.absTotal
        eSum += o.eSum; eAbsSum += o.eAbsSum
        if (o.eAbsMax > eAbsMax) eAbsMax = o.eAbsMax
    }

    val shipNet: Double get() = myShipsUp + myShipsDown + oppShipsUp + oppShipsDown
    val terrNet: Double get() = myTerrUp + myTerrDown + oppTerrUp + oppTerrDown

    fun report(): String {
        val d = if (absTotal == 0.0) 1.0 else absTotal
        fun pc(x: Double) = 100.0 * x / d
        return buildString {
            appendLine("--- ValueTrace[$label]  moves=$moves rollouts=$rollouts evalPoints=$evalPoints")
            appendLine("    elimination bonus fired: wins=$elimWins losses=$elimLosses")
            appendLine("    component            net value      share of |value| moved")
            appendLine("    our ships   up   %+14.1f  %6.2f%%".format(myShipsUp, pc(kotlin.math.abs(myShipsUp))))
            appendLine("    our ships   down %+14.1f  %6.2f%%".format(myShipsDown, pc(kotlin.math.abs(myShipsDown))))
            appendLine("    THEIR ships killed %+12.1f  %6.2f%%".format(oppShipsUp, pc(kotlin.math.abs(oppShipsUp))))
            appendLine("    their ships grown  %+12.1f  %6.2f%%".format(oppShipsDown, pc(kotlin.math.abs(oppShipsDown))))
            appendLine("    planets  gained    %+12.1f  %6.2f%%".format(myTerrUp, pc(kotlin.math.abs(myTerrUp))))
            appendLine("    planets  lost      %+12.1f  %6.2f%%".format(myTerrDown, pc(kotlin.math.abs(myTerrDown))))
            appendLine("    their planets taken%+12.1f  %6.2f%%".format(oppTerrUp, pc(kotlin.math.abs(oppTerrUp))))
            appendLine("    their planets won  %+12.1f  %6.2f%%".format(oppTerrDown, pc(kotlin.math.abs(oppTerrDown))))
            appendLine("    MATERIAL net  = %+14.1f   (%.2f%% of |value| moved)".format(
                shipNet, pc(kotlin.math.abs(myShipsUp) + kotlin.math.abs(myShipsDown) +
                        kotlin.math.abs(oppShipsUp) + kotlin.math.abs(oppShipsDown))))
            appendLine("    CONQUEST net  = %+14.1f   (%.2f%% of |value| moved)".format(
                terrNet, pc(kotlin.math.abs(myTerrUp) + kotlin.math.abs(myTerrDown) +
                        kotlin.math.abs(oppTerrUp) + kotlin.math.abs(oppTerrDown))))
            appendLine("    TOTAL value   = %+14.1f   (%.3f per rollout)".format(
                totalValue, if (rollouts == 0L) 0.0 else totalValue / rollouts))
            val fracConq = if (totalValue == 0.0) 0.0 else 100.0 * terrNet / totalValue
            appendLine("    conquest share of NET value = %.1f%%   material share = %.1f%%".format(
                fracConq, 100.0 - fracConq))
            val ep = if (evalPoints == 0L) 1.0 else evalPoints.toDouble()
            appendLine("    eval LEVEL: mean e = %+.1f   mean |e| = %.1f   max |e| = %.1f".format(
                eSum / ep, eAbsSum / ep, eAbsMax))
        }
    }
}
