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
     * Where the [evalSquash] non-linearity is applied. Section 35 lists this interaction as the
     * one item of session 6's brief that was never reached.
     *
     *  - `"level"` (default, and what every shipped configuration uses) squashes each evaluation
     *    *level* and discounts the differences of squashed levels:
     *    `sum_k d^(k-1) (sq(e_k) - sq(e_(k-1)))`. Saturation is therefore per point in time: once
     *    a rollout is far ahead at tick k, further gains *at that tick* are worth almost nothing,
     *    but a later swing is scored on its own saturating curve.
     *  - `"total"` discounts the raw deltas and squashes once at the end:
     *    `sq(sum_k d^(k-1) (e_k - e_(k-1)))`. Saturation is over the *whole trajectory*, so the
     *    objective says "a won rollout is a won rollout" rather than "a won tick is a won tick".
     *
     * The two agree when the squash is off, and `"level"` is bit-identical to every earlier
     * configuration, so this parameter cannot change a shipped agent by accident.
     */
    val squashMode: String = "level",
    /**
     * Mutation-distribution policy for the (1+1) climber.
     *
     *  - `"uniform"` (default): resample a locus uniformly. Information-free, and what every
     *    shipped configuration uses.
     *  - `"nrpa"`: Nested Rollout Policy Adaptation (Rosin 2011; Cazenave's GNRPA). Keep a weight
     *    per (locus, value), Gibbs-sample from those weights, and after every improvement push the
     *    weights towards the values the new incumbent uses. The operator learns which source
     *    ranks, target ranks and fleet fractions are worth trying *on this board*.
     *
     * [nrpaAlpha] `= 0` leaves the softmax uniform forever, i.e. degenerates to `"uniform"`.
     */
    val mutPolicy: String = "uniform",
    val nrpaAlpha: Double = 1.0,
    /**
     * Acceptance rule for the climber, i.e. what happens to a candidate that scores WORSE than
     * the incumbent.
     *
     *  - `"greedy"` (default): reject it. This is a zero-temperature hill climb, and the only
     *    escape from a local optimum is [restartAfter], which throws the whole genome away.
     *  - `"metropolis"`: accept it with probability `exp(-(best - candidate) / T)` - the
     *    Metropolis-Hastings criterion. The genome is a vector of discrete spins (each locus takes
     *    one of a few values) and the rollout value is its energy, so this is literally simulated
     *    annealing on a Potts configuration, with the move's search budget as the anneal schedule.
     *
     * `T` falls geometrically from [annealT0] towards [annealT1] as the move's budget is consumed,
     * both expressed as a fraction of the incumbent's absolute score so the schedule is scale-free
     * across boards and evaluation settings. [annealT0] `= 0` disables it and is bit-identical to
     * `"greedy"`.
     */
    val accept: String = "greedy",
    val annealT0: Double = 0.0,
    val annealT1: Double = 0.0,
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
    // ---- section 26: the elimination term, and its commensurability with the evaluation ----
    /**
     * Master switch for the terminal elimination term. `true` (default) reproduces every earlier
     * configuration; `false` deletes the term outright and is the ABLATION arm — a term that
     * fires in a fifth of committed rollouts is either load-bearing or pure noise, and until it
     * is removed once nobody knows which.
     */
    val elimOn: Boolean = true,
    /**
     * Magnitude of the terminal elimination term, `+/-` this on the rollout's value.
     *
     * **The defect is commensurability, not tuning.** The shipped value is a hard-coded
     * `100000.0`, and with [evalSquash] `= 1000` every evaluation inside a rollout lives in
     * `(-1000, +1000)`, so a whole rollout's discounted delta sum is empirically a few thousand
     * at most (section 26.2 measures the distribution). A term two orders of magnitude larger
     * than the spread of everything it is added to is not a *weighted* term at all: it is
     * **lexicographic**. In every rollout where it fires, the ordering of that candidate against
     * every non-eliminating candidate is decided by this one bit, and all positional reasoning
     * the evaluation did is discarded.
     *
     * `100000.0` (default) is bit-identical to every earlier configuration.
     */
    val elimBonus: Double = 100000.0,
    /**
     * Discount the elimination term by the rollout weight `w` in force when it fires.
     *
     * The shipped term is added **undiscounted**, so eliminating the opponent at rollout tick 10
     * and at rollout tick 400 are worth exactly the same. Every other quantity in the rollout is
     * discounted at [discount] per evaluation point; the one terminal objective is not, which
     * means the objective is *indifferent to how fast it wins*. `false` (default) is the old
     * behaviour.
     */
    val elimDiscount: Boolean = false,
    /**
     * Express game-end in the same units as the rest of the evaluation.
     *
     * When true the elimination term stops being an additive constant bolted onto the value and
     * becomes the rollout's **final evaluation delta**: the terminal state is scored as though
     * its evaluation were `+/-[elimBonus]`, passed through the same `S x tanh(e/S)` squash as
     * every other evaluation point, and its delta against the previous evaluation is taken and
     * discounted exactly like every other delta. With squashing on this saturates the tanh
     * exactly — elimination becomes **the maximum achievable evaluation**, i.e. strictly the
     * strongest signal available, without being the *only* signal. `false` (default) is the old
     * additive constant.
     */
    val elimSquashIn: Boolean = false,
    /**
     * A **discounted speed bonus** added on top of the flat elimination term.
     *
     * This is the one region of the design space the rest of these parameters cannot reach, and
     * section 26.4's arithmetic says why. Because the flat term (100,000) is 59x the largest
     * value any rollout attains without it (1,688), the comparator is three disjoint tiers, and
     * *any* magnitude that keeps them disjoint produces the identical ordering. So changing the
     * magnitude cannot change a decision, and shrinking it far enough to matter destroys the tier
     * structure altogether. The only remaining lever is the ordering **inside** the winning tier,
     * which is currently by position alone ([elimDiscount] `= true` replaces it by speed alone,
     * at a scale that swamps position).
     *
     * `value += sgn * elimBonus + elimSpeedW * w * sgn` keeps the tiers exactly as they are and
     * orders within each tier by position **and** speed, blended at a scale the caller chooses.
     * At `elimSpeedW ~ 2000` the two are comparable, which is the point.
     *
     * `0.0` (default) is bit-identical to every earlier configuration.
     */
    val elimSpeedW: Double = 0.0,
    // ---- section 27: accuracy fixes of the sizeFloor family (NECROZMA.md section 7.1) ----
    /**
     * Use an exact arrival-time projection for a target's defence instead of extrapolating its
     * current garrison. See [Worker.selectTargets]. `false` (default) is bit-identical to every
     * earlier configuration.
     */
    val projectDefence: Boolean = false,
    /**
     * Only propose a reinforcement that actually LANDS IN TIME, sized at the exact projected
     * deficit at the step the planet is projected to fall. See [Worker.reinforceTargetGated].
     * `false` (default) is bit-identical to every earlier configuration.
     */
    val reinforceGate: Boolean = false,
    // ---- session 6: the two remaining Necrozma dossier leaks (NECROZMA.md 7.1(d), 7.3(4)) ----
    /**
     * Price of occupying a **launch slot**, charged inside the evaluation (and therefore inside
     * the [evalSquash] tanh, so it is priced in the same units as everything else).
     *
     * The engine gives a planet **at most one transporter in flight** (`FastSim.applyAction`
     * requires `tDest[src] == -1`) and a player **one action per tick**, so a launch commits two
     * scarce resources: the ships, and the source planet's ability to act at all until the fleet
     * lands. Section 16.6 measured us **slot-locked on 72.7% of ticks** — and `FastSim.evaluate`
     * charges nothing whatsoever for it. A failed or low-value launch costs its ships *and* the
     * slot for the whole flight; the objective only ever saw the ships.
     *
     * The term is `e -= slotW * (our locked planets - their locked planets)`, signed so that
     * tying up our own transporters is a cost and tying up theirs is a benefit. Because the
     * rollout scores **discounted deltas**, the flight *duration* is priced automatically and for
     * free: launching charges `slotW` at the tick of launch (weight `w_launch`) and refunds it at
     * the tick of arrival (weight `w_arrive < w_launch`), so a long flight is strictly more
     * expensive than a short one without the term having to mention time at all.
     *
     * `0.0` (default) is bit-identical to every earlier configuration: the branch is not taken.
     */
    val slotW: Double = 0.0,
    /**
     * How [slotW] measures "slot occupied".
     *
     *  - `"count"` (default): one unit per locked planet, i.e. the flight duration is priced only
     *    through the discount, as described above.
     *  - `"time"`: `tRemain` units per locked planet, i.e. an explicit slot-time cost proportional
     *    to the **remaining** flight ticks. This charges the whole expected lock-up at launch and
     *    then refunds one unit per tick, which is a much sharper immediate penalty.
     */
    val slotMode: String = "count",
    /**
     * **Evacuation** as a decode option (NECROZMA.md 7.3(4); no field agent has it).
     *
     * When one of our planets is projected to fall before any help can arrive, the ships standing
     * on it are not lost — they are *handed to the opponent*, because an ownership flip leaves the
     * attacker holding the surplus (`|garrison - incoming|`). Evacuating the garrison to the best
     * reachable planet of ours that is **not** itself doomed converts ships that would be captured
     * into ships that survive, and it costs the opponent the surplus they were counting on.
     *
     * This uses exactly the [projectDefence] machinery: [Worker.firstLossStep] over the fleets
     * already in the air, so there is no opponent model and nothing is predicted.
     *
     * It is an **addition to the action alphabet**, not a veto — the section 27.4 lesson. It never
     * removes an option the search could otherwise evaluate, except the redundant one where the
     * "reinforce" symbol falls through to an attack that target ranks 0..3 already reach.
     *
     * `false` (default) is bit-identical to every earlier configuration.
     */
    val evac: Boolean = false,
    /**
     * Where the evacuation option lives in the gene alphabet.
     *
     *  - `"fallback"` (default when [evac] is on): the existing "reinforce" symbol tries
     *    [Worker.reinforceTarget] first and evacuation only if that finds nothing. The alphabet
     *    size is unchanged, so every other gene value keeps its exact meaning — which is what the
     *    `srcMode = union` disaster (NECROZMA.md 7.3(5), −31 points) says to protect.
     *  - `"symbol"`: evacuation gets its own target symbol appended **after** the reinforce
     *    symbol. Ranks 0..3 and the reinforce symbol keep their indices, but every symbol is now
     *    drawn 1/6 of the time instead of 1/5.
     */
    val evacMode: String = "fallback",
    /**
     * **Exact sizing for the reinforce decode, with no veto** — the estimator half of defect (b)
     * (NECROZMA.md 7.1(b)) separated from the gate half that section 27.4 measured at −18 points.
     *
     * [reinforceGate] conflated two independent changes and only the harmful one was ever tested
     * in isolation. It (i) *refused* to launch when the fleet cannot land before the planet falls,
     * and (ii) *sized* the fleet at the exact projected deficit. Section 27.4's mechanism for why
     * (i) hurts — a "late" reinforcement lands on a freshly-captured, thinly-held planet and is
     * often a cheap recapture — is an argument against the veto and says nothing at all about the
     * sizing. The notebook's own general lesson is the same: **port estimators, not gates.**
     *
     * This is the estimator alone. Every planet the untimed version would consider is still
     * considered — nothing is vetoed — but the number of ships is computed from the projection:
     *
     *  - if we land at or before the projected fall, the requirement is the exact deficit at the
     *    step the planet is actually projected to fall (`projOther - projShips`), rather than
     *    `sum of every enemy fleet ever inbound` minus a garrison grown for *our* flight time;
     *  - if we land after it has already flipped, the requirement is the **post-capture surplus we
     *    have to beat at our own arrival step** (`projShips + projOther`), i.e. the launch is
     *    correctly priced as the recapture it actually is instead of as a defence that cannot
     *    happen.
     *
     * `false` (default) is bit-identical to every earlier configuration.
     */
    val reinforceSize: Boolean = false,
    // ---- session 6: anytime-clock robustness (safety, not strength) ----
    /**
     * Make the per-move deadline **self-correcting and hard-capped**, so the agent spends whatever
     * wall clock it actually gets instead of whatever it was told it would get.
     *
     * Two independent problems, both flagged by section 27.11 and neither previously addressed:
     *
     *  1. **The soft deadline is only checked between rollouts.** A projection-bearing rollout is
     *     coarser than the one this granularity was chosen for, and the champion's worst warm move
     *     at 30 planets measured **136.95 ms against a 127.5 ms internal deadline** — a 7.4%
     *     overshoot. With `anytime` on, the clock is additionally checked at every evaluation
     *     point inside a rollout (about 21 checks per rollout, ~1% of a rollout's cost) against a
     *     **hard** ceiling of `anytimeCapFraction x budgetMs`; a rollout that crosses it is
     *     abandoned and scored `-inf` so it can never be adopted, and the search then exits on its
     *     own because the soft deadline is necessarily already past.
     *  2. **The budget is assumed, not measured.** Every overshoot is fed into an EWMA and
     *     subtracted from the next move's span, so a host that is slower than the constants
     *     assumed pulls the deadline in automatically rather than timing out repeatedly. The span
     *     is floored at a quarter of its nominal value so a single pathological move cannot
     *     collapse the search.
     *
     * The first scored rollout of a move is never abandoned, so a move always has a scored
     * incumbent to play. `fixedRollouts > 0` ignores the clock entirely, so this parameter is
     * **inert in every experiment in this notebook** and cannot affect any win rate recorded here.
     *
     * `false` (default) is bit-identical to every earlier configuration.
     */
    val anytime: Boolean = false,
    /**
     * Hard ceiling for [anytime], as a fraction of the per-move budget. The soft deadline is
     * `safetyFraction` (0.85) of the budget; this is the wall a rollout is killed at. `0.95`
     * leaves the last 5% of the budget for the return trip through the serving path.
     */
    val anytimeCapFraction: Double = 0.95,
    // ---- dusk-necrozma: the source-side half of the section 27 projection ----
    /**
     * Rank the candidate **sources** by their *projected free* garrison instead of their raw
     * current garrison. See [Worker.selectSources] and [Worker.projectedFree].
     *
     * **The defect.** [projectDefence] made target pricing exact: a target is projected forward to
     * the step our fleet actually lands on, so late enemy fleets are ignored, our own in-flight
     * fleets reduce the requirement, and the neutral surplus is visible. The symmetric half was
     * never done. [Worker.selectSources] ranks every owned planet with a free transporter by
     * `s.ships[i]` alone, with no reference to anything already in the air aimed at it. A planet
     * holding 100 ships with 60 enemy ships two steps out is ranked identically to a safe planet
     * holding 100, and above a safe planet holding 90 — even though 60 of those 100 ships are
     * already spoken for by a fleet that is in the state and needs no opponent model to see.
     *
     * **What the projection is used for, and what it is deliberately NOT used for.** The ranking
     * key alone changes. The number of ships a launch may actually commit stays `s.ships[src]`,
     * which is *exact by construction*: [Worker.decodeGene] runs at the rollout step the action is
     * applied on, so "the ships at the time it would launch" is literally the current garrison.
     * There is therefore no sizing error to fix on the source side — only a **ranking** error, and
     * `srcRanks` truncation turns a ranking error into a visibility error, which is the part that
     * matters. This is worth stating loudly because the obvious framing of this change ("project
     * the source to the time it would launch") is **vacuous**: the launch time is now.
     *
     * **The key.** `min(s.ships[i], worst dip in ships-still-ours over i's inbound arrivals)`,
     * computed by [Worker.projectedFree] out of [Worker.project] — the same verified machinery, in
     * the same loop shape as [Worker.firstLossStep]. Two deliberate asymmetries:
     *
     *  - **A source with nothing inbound keeps exactly `s.ships[i]`.** No traffic, no correction,
     *    so on a quiet board the ranking is bit-identical to the shipped one.
     *  - **A source projected to be LOST is not demoted** — its key stays `s.ships[i]`. Demoting it
     *    would be a *preference* ("prefer to launch from safe planets"), which section 27.4 says is
     *    the class of change that has never gated, and it would also silently delete the
     *    evacuation option, since every ship on a doomed planet is launchable right now and is
     *    strictly better spent than surrendered. Only the "already spoken for" correction is
     *    applied, and only downward, and only where the planet survives to feel it.
     *
     * **The known risk, recorded before measuring.** NECROZMA.md 7.3(5) says explicitly *"Do NOT
     * widen source selection"*: `srcMode = union` cost **31 points**, because the genome indexes
     * into a *ranked list*, so re-ranking changes what every gene value means and the shift buffer
     * stops carrying information across ticks. This change re-ranks. It does not *widen* — the
     * candidate set and `srcRanks` are untouched, and the key only ever moves downward — but the
     * gene-meaning objection applies to it in full, and it is the leading a-priori explanation for
     * a negative result.
     *
     * `false` (default) is bit-identical to every earlier configuration: [Worker.selectSources]
     * does not take the branch and [Worker.buildEvents] is never called from it.
     */
    val projectSource: Boolean = false,

    /**
     * **beldum** — the evolution loop's gen001+gen002 promotions, behind ONE default-off switch so
     * that a single compiled tree carries both arms of the external gate. Off, every site below is
     * skipped and the agent is bit-identical to the gen000 working-tree champion. On, it enables:
     *
     * 1. **Forward staging** ([stageTransfer]) — an addition to the action alphabet, riding on the
     *    reinforce symbol's existing redundant fall-through (nothing threatened, nothing doomed ->
     *    currently just an attack that target ranks 0..3 already reach). Ships standing on a REAR
     *    planet — one far from every planet we do not own — are effectively out of the game: every
     *    capture from there is long-flighted, and under [sizeFloor] most of those launches are
     *    simply cancelled, so the gene is burned. Nothing in the alphabet can move that garrison
     *    somewhere useful, because our own planets are only ever reachable as targets when they are
     *    threatened ([reinforce]) or doomed ([evac]). This decodes to "send ships to a planet of
     *    ours strictly CLOSER to the front line than the source is", sized by the gene's own
     *    fraction locus, so the size locus stays live. The alphabet size is unchanged and no
     *    existing gene value changes meaning.
     *
     * 2. **Home guard** ([homeGuard]) — an attack-size decode BOUND that keeps a garrison back
     *    against the nearest strikeable enemy planet.
     */
    val beldum: Boolean = false,

    /**
     * **Home guard**: fraction of a nearby enemy garrison that a source must keep back when it
     * launches an attack. Inert unless [beldum] is on.
     *
     * The rollout's opponent model is `none`, so every plan the search scores is priced as if the
     * enemy never answers. A source emptied to the last ship therefore looks free, and the cost
     * only appears in the real game when a strong enemy planet within striking distance takes the
     * naked planet for nothing. This is a decode BOUND, not a preference: the launch is capped at
     * `avail - min(homeGuard x strongest reachable enemy garrison, 0.5 x avail)`, so at least half
     * the garrison is always still launchable and a quiet neighbourhood changes nothing at all.
     * "Reachable" means an enemy planet with a free transporter whose flight time to the source is
     * no longer than our own fleet's flight time to its target, i.e. it can strike inside the
     * window we are exposed for.
     */
    val homeGuard: Double = 0.5,

    /**
     * **Contest guard**: fraction of a nearby enemy garrison that is assumed to answer a capture
     * before our fleet lands. Inert unless [beldum] is on; set to 0.0 with [beldum] on to get the
     * gen002 arm (staging + home guard only).
     *
     * `projectDefence` prices a target against the fleets already in the air. It cannot see an
     * enemy planet that is simply *sitting there* with a free transporter, closer to the target
     * than we are - and because the rollout opponent does nothing, the search never discovers
     * that such a capture is answered for free. This is a decode BOUND: when the strongest enemy
     * planet that can reach the target STRICTLY BEFORE us could commit more ships than the
     * surplus our fleet would land with, the launch is cancelled outright and the gene becomes a
     * no-op, keeping both the ships and the source's launch slot. A target with no free enemy
     * planet in range changes nothing at all.
     */
    val contestGuard: Double = 0.5,

    /**
     * **Return guard** (the round 2 candidate sweep) — tempo-pricing for BUSY enemy planets in the
     * two threat scans that feed [homeGuard] and [contestGuard]. Inert unless [beldum] is on, and
     * with this flag off both scans are bit-identical to the gated beldum champion.
     *
     * Both [Worker.strikeThreat] and [Worker.reliefThreat] currently hard-skip any enemy planet
     * whose transporter is in flight (`tDest >= 0`), on the grounds that such a planet "cannot
     * launch again until it lands". That is true *right now* and false for the window the guards
     * actually care about: the guards ask "can the enemy drop ships on this planet before our
     * fleet resolves", and our fleet is typically many ticks out. A planet whose transporter
     * lands in `r` ticks can launch on tick `r` and still make the deadline whenever
     * `r + arriveTicks[k][target]` fits inside the window. Against an opponent that keeps its
     * transporters airborne most ticks — the greedy-dispatcher shape of the round-robin rivals —
     * today's scans therefore read threat = 0 precisely when the enemy is most active, and both
     * beldum-gated guards are largely disarmed.
     *
     * This is committed, visible state, not a prediction about intent: `tRemain` is published by
     * [FastSim] and the relaunch tick is `tRemain + 1` by the same semantics [Worker.buildEvents]
     * documents. No opponent model is involved — the scan still asks only what the enemy *can*
     * do, exactly as it does for a free transporter today. A busy planet is also credited the
     * garrison it provably accrues while waiting (`growth * r`), because it will be launching from
     * a bigger stack than it has now; without that credit the pricing would understate the very
     * threat it introduces.
     *
     * Cost, if the deadline cannot be met, is exactly zero: the planet is skipped as before.
     */
    val guardReturn: Boolean = false,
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

        /**
         * The estimator-fixed competition configuration ("Wolfe's Incineroar").
         *
         * Masked Royal plus exactly one change: [projectDefence] `= true`, i.e. a target's
         * defence is an **exact arrival-time projection** instead of an extrapolation of its
         * current garrison.
         *
         * **What the defect was.** `selectTargets` priced every target as
         * `ships[j] + growth[j] * ticks` and ignored every transporter already in the air — ours
         * and theirs alike. Three consequences, all previously observed under other names:
         * section 16.7's seven launches and 51 ships onto a planet one fleet of four would have
         * taken (our own in-flight fleets never reduced the requirement); the **neutral surplus**
         * being invisible, so a planet the opponent had just paid to open up was priced at its
         * pre-capture garrison; and attacking into an inbound enemy reinforcement priced as
         * though the reinforcement did not exist.
         *
         * The projection rolls each planet forward to the exact step our fleet would land on,
         * through every fleet resolving strictly before it, leaving fleets that land on the same
         * step to net simultaneously (the engine cancels them 1:1 before ownership is tested).
         * A fleet landing *after* us is therefore correctly ignored — which is what separates
         * this from `targetInflight`, the crude additive version that screened negative twice
         * (EXPERIMENTS.md 20.1) by adding fleets that land a hundred ticks late.
         *
         * Gates, all on master seeds no screen used (EXPERIMENTS.md section 27.8):
         *  - h2h vs Masked Royal: **61.5%** over 200 mirrored games, CI [54.6%, 68.0%], on two
         *    seeds each individually significant (61.0% / 62.0%), all four seat readings 58-64%.
         *  - transfer: positive at double the rollout budget.
         *  - gauntlet **100.0%** (a clean sweep; Masked Royal dropped a game in the same matched
         *    run), qualifier 100.0%, `FastSimDiffTest` green, `step()` untouched.
         *  - vs Incineroar-Z **96.7%** where Masked Royal is 70.0% on the same seed.
         *
         * Deliberately NOT included: [reinforceGate], the arrival-gated reinforcement from the
         * same dossier. It is **−18 points on its own** (31.7%, section 27.4) and worth nothing
         * on top of the projection (62.0% against 61.0%). Section 27.4 explains the sign: a
         * "late" reinforcement lands on a freshly-captured, thinly-held planet and is very often
         * a cheap recapture, and inside a search with a forward model a hand-coded veto removes
         * options the search was already pricing correctly.
         *
         * [beldum] and [guardReturn] both default to OFF, so a bare call is bit-identical to every
         * earlier release of this factory; the served path in [ours.server.buildLeagueAgent] opts
         * in explicitly, and that is the only place either is on.
         */
        fun wolfesIncineroar(
            timeBudgetMillis: Long,
            threads: Int = 1,
            epochs: Int = 1,
            beldum: Boolean = false,
            homeGuard: Double = 0.5,
            contestGuard: Double = 0.5,
            guardReturn: Boolean = false,
        ): RheaAgent = RheaAgent(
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
            projectDefence = true,
            threads = threads,
            epochs = epochs,
            beldum = beldum,
            homeGuard = homeGuard,
            contestGuard = contestGuard,
            guardReturn = guardReturn,
        )

        /** last entry is the special "send just enough to take it" option */
        val FRACS = doubleArrayOf(0.25, 0.5, 0.75, 1.0, -1.0)
        const val GENE_SIZE = 3

        const val OPP_NONE = 0
        const val OPP_GREEDY = 1
        const val OPP_TAIL = 2
        const val OPP_TITANS = 3
        const val OPP_DEFEND = 4

        /**
         * Upper bound on the relative arrival step examined when looking for the step at which
         * one of our planets falls. Only the arrival steps of fleets already in the air are ever
         * candidates, so this only has to exceed the longest flight on any league map.
         */
        const val LOSS_SCAN_LIMIT = 4096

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
    // ---- search-operator switches (section 38) ----
    private val nrpaOn = mutPolicy.lowercase() == "nrpa" && nrpaAlpha != 0.0
    private val annealOn = accept.lowercase() == "metropolis" && annealT0 > 0.0

    private val srcValues = srcRanks + 1

    /** true when evacuation has its own gene symbol rather than riding on the reinforce one */
    private val evacSymbolOn = evac && evacMode.lowercase() == "symbol"

    /** target gene alphabet: the real ranks plus, optionally, "reinforce" and "evacuate" symbols */
    private val tgtValues = tgtRanks + (if (reinforce) 1 else 0) + (if (evacSymbolOn) 1 else 0)
    /** widest locus alphabet, so the NRPA weight table can be a flat array */
    private val maxLocusValues = maxOf(srcValues, tgtValues, FRACS.size)

    /** the target-gene value that means "evacuate", or -1 when evacuation has no symbol */
    private val evacSym = if (evacSymbolOn) tgtRanks + (if (reinforce) 1 else 0) else -1
    private val myTailDefends = myTail.lowercase() == "defend"

    /** `macroTicks == 1`, i.e. a gene fires on every tick and `t % macroTicks` is always 0. */
    private val macroEvery1 = macroTicks == 1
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

    /**
     * Test-only probes for `ours.VerifyRheaProjection`, the differential test of
     * [projectDefence] against the engine. Never called from a match, and they touch only
     * worker 0's scratch, so they must not be used while a search is running.
     *
     * [probeNeedToTake] returns exactly what `selectTargets` would put in `tgtDef` plus the
     * `+1.0` capture margin, i.e. the number of ships the agent believes takes planet [dst].
     */
    fun probeNeedToTake(s: FastSim, who: Int, src: Int, dst: Int): Double? {
        if (!s.landsInTime(src, dst)) return null
        val w = workers[0]
        w.buildEvents(s)
        val ticks = s.arriveTicks[src * s.n + dst]
        w.project(s, dst, ticks + 1, who)
        if (w.projOwner == who) return null
        // Mirror `selectTargets` exactly, including its final guard. A non-positive `need` means
        // our own fleets landing on the SAME step already cover the defence (projOther is signed
        // against us, so our simultaneous arrivals make it negative) - the planet is not a
        // capture target at all, and `selectTargets` skips it.
        val need = w.projShips + w.projOther + 1.0
        return if (need <= 0.0) null else need
    }

    /** True if any transporter is currently inbound to [dst] (call after [probeNeedToTake]). */
    fun probeHasTraffic(dst: Int): Boolean = workers[0].hasTraffic(dst)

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

    /** true when [squashMode] moves the non-linearity from each level to the rollout total. */
    private val squashTotal = squashOn && squashMode.lowercase() == "total"

    /** `S x tanh(e / S)`, or the identity when [evalSquash] is off. */
    private fun sq(e: Double): Double =
        if (!squashOn) e else evalSquash * kotlin.math.tanh(e / evalSquash)

    /**
     * The squash as applied to an evaluation *level*. Identity in `squashMode = "total"`, where
     * the levels stay linear and [sq] is applied once to the accumulated value instead.
     */
    private fun sqLevel(e: Double): Double = if (squashTotal) e else sq(e)

    // ---- session 6: launch-slot pricing ----
    private val slotOn = slotW != 0.0
    private val slotByTime = slotMode.lowercase() == "time"

    /**
     * Signed launch-slot occupancy from our point of view: our locked planets minus theirs, in
     * whichever unit [slotMode] selects. Only called when [slotW] is non-zero.
     */
    private fun slotLoad(s: FastSim): Double {
        var mine = 0.0
        var theirs = 0.0
        for (i in 0 until s.n) {
            if (s.tDest[i] < 0) continue
            val u = if (slotByTime) (s.tRemain[i] + 1).toDouble() else 1.0
            if (s.tOwner[i] == me) mine += u else if (s.tOwner[i] == opp) theirs += u
        }
        return mine - theirs
    }

    /**
     * The rollout's evaluation point: `evaluate`, minus the launch-slot price, through the squash.
     *
     * With [slotW] `= 0.0` (the default) this is literally `sq(s.evaluate(...))`, i.e. the branch
     * is not taken and every earlier configuration is bit-identical.
     */
    private fun evalPos(s: FastSim): Double {
        val e = s.evaluate(me, gwEff, pwEff, transitWeight, oppShipWeight)
        return if (!slotOn) sqLevel(e) else sqLevel(e - slotW * slotLoad(s))
    }
    private var deadlineNanos = 0L
    private var movesThisGame = 0

    // ---- session 6: anytime clock ----
    private val anytimeOn = anytime && fixedRollouts <= 0
    /** hard ceiling for the current move; a rollout that crosses it is abandoned ([anytime]) */
    private var hardDeadlineNanos = Long.MAX_VALUE
    /** EWMA of how far past the soft deadline the last few moves actually ran */
    @Volatile
    private var overshootNanos = 0L

    /** observed overshoot EWMA in milliseconds; instrumentation for the session test */
    fun currentOvershootMs(): Double = overshootNanos / 1e6

    // ---- session 6: "does the new code path ever actually fire?" counters ----
    // Single-threaded instrumentation, read after a run. A null result from a decode option that
    // never fires is not a measurement of the option, and section 27.9's lesson is that a clean
    // result you did not verify is the one to distrust. Never read in a match.
    var evacFired = 0L
        private set
    var evacConsidered = 0L
        private set
    var reinforceSizeFired = 0L
        private set
    var reinforceSizeLate = 0L
        private set

    /** rollouts performed on the most recent move, and the wall clock used */
    var lastRollouts = 0
        private set
    var lastNanos = 0L
        private set

    /**
     * Each suffix is APPENDED and only when its flag is on, so the flag-off string is byte-for-byte
     * what every earlier release reported — and with [guardReturn] off alone the string is exactly
     * what beldum shipped. Both sit after the `-<budget>ms` field that [ours.server.ServerBench]
     * parses the budget out of, and neither carries a `<digits>ms` of its own, so that regex still
     * matches the budget and nothing else.
     */
    override fun getAgentType(): String =
        "RHEA-$horizon x$macroTicks+$tailTicks/$oppModel-${budgetMs}ms" +
            (if (beldum) "+beldum(hg=$homeGuard,cg=$contestGuard)" else "") +
            (if (guardReturn) "+gr" else "")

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
        val nominalSpan = (budgetMs * 1_000_000L * frac).toLong()
        // anytime: pull the deadline in by what the last few moves actually overran, floored at a
        // quarter of nominal so one pathological move cannot collapse the search
        val span = if (!anytimeOn) nominalSpan
        else (nominalSpan - overshootNanos).coerceAtLeast(nominalSpan / 4)
        deadlineNanos = t0 + span
        hardDeadlineNanos = if (!anytimeOn) Long.MAX_VALUE
        else t0 + (budgetMs * 1_000_000L * anytimeCapFraction).toLong()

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
        if (anytimeOn) {
            val over = (lastNanos - span).coerceAtLeast(0L)
            // EWMA with alpha = 1/4: fast enough to react inside one game, slow enough that a
            // single GC pause does not permanently cost us three quarters of the budget
            overshootNanos = (overshootNanos * 3 + over) / 4
        }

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

        /** best-ever genome of the Metropolis walk; null unless [annealOn] */
        val elite: IntArray? = if (annealOn) IntArray(genomeLen) else null
        var haveGenome = false
        var bestScore = -Double.MAX_VALUE
        var rollouts = 0

        // selection scratch
        val srcIdx = IntArray(srcRanks)
        val srcVal = DoubleArray(srcRanks)
        val tgtIdx = IntArray(tgtRanks)
        val tgtVal = DoubleArray(tgtRanks)
        val tgtDef = DoubleArray(tgtRanks)

        // ---- section 27: in-flight event index, for exact arrival-time projection ----
        // Every transporter in flight, indexed by DESTINATION as an intrusive linked list, so a
        // projection for planet j walks only the fleets actually aimed at j. Allocated lazily at
        // the first use so a configuration with both flags off pays nothing at all.
        private var evStep = IntArray(0)
        private var evOwner = IntArray(0)
        private var evShips = DoubleArray(0)
        private var evNext = IntArray(0)
        private var evHead = IntArray(0)

        /**
         * The destinations whose [evHead] entry the previous [buildEvents] left non-empty.
         * Clearing exactly those is equivalent to refilling the whole head array with -1 (the
         * only entries that can differ from -1 are the ones the previous build set), and turns
         * an O(n) fill on every gene decode into O(#fleets in flight).
         */
        private var evDirty = IntArray(0)
        private var evDirtyN = 0

        /** test-only: is any transporter inbound to [j]? Valid after [buildEvents]. */
        fun hasTraffic(j: Int): Boolean = j < evHead.size && evHead[j] >= 0

        /**
         * Index the in-flight fleets by destination.
         *
         * FastSim semantics: in a `step()` call a transporter whose `tRemain` is 0 on entry
         * arrives during that step, otherwise `tRemain` is decremented. So a transporter with
         * `tRemain == r` resolves on relative step `r + 1`, and a fleet launched NOW gets
         * `tRemain = arriveTicks[src*n+dst]` and therefore resolves on step `arriveTicks + 1`.
         * The two are directly comparable, which is what makes the timing correct at all.
         */
        fun buildEvents(s: FastSim) {
            val n = s.n
            if (evHead.size < n) {
                evStep = IntArray(n); evOwner = IntArray(n); evShips = DoubleArray(n)
                evNext = IntArray(n); evHead = IntArray(n) { -1 }; evDirty = IntArray(n)
                evDirtyN = 0
            }
            for (k in 0 until evDirtyN) evHead[evDirty[k]] = -1
            var nd = 0
            for (i in 0 until n) {
                val d = s.tDest[i]
                if (d < 0) continue
                evStep[i] = s.tRemain[i] + 1
                evOwner[i] = s.tOwner[i]
                evShips[i] = s.tShips[i]
                val h = evHead[d]
                if (h < 0) evDirty[nd++] = d
                evNext[i] = h
                evHead[d] = i
            }
            evDirtyN = nd
        }

        /** result of [project]; fields rather than an allocation, because this is the hot path */
        var projOwner = 0
        var projShips = 0.0
        var projOther = 0.0

        /**
         * Roll planet [j] forward to the start of relative step [arrival]: through every inbound
         * fleet resolving STRICTLY BEFORE `arrival`, plus the growth accruing up to it. The net
         * ships landing at exactly `arrival` from OTHER fleets are returned separately in
         * [projOther], signed so that positive means "extra defence against [who]".
         *
         * Fleets landing at exactly `arrival` are deliberately NOT resolved: they net
         * simultaneously with the fleet being sized, and resolving them sequentially instead of
         * simultaneously gives a different answer whenever a flip occurs. Owned planets grow
         * before arrivals resolve; neutral planets never grow, and an enemy fleet of `X` landing
         * on a neutral holding `G` leaves `X - G` — the "neutral surplus" the reference estimator
         * cannot see at all.
         */
        fun project(s: FastSim, j: Int, arrival: Int, who: Int) {
            var o = s.owner[j]
            var sh = s.ships[j]
            var other = 0.0
            val g = s.growth[j]
            if (evHead[j] < 0) {
                if (o != FastSim.NEUTRAL) sh += g * arrival
                projOwner = o; projShips = sh; projOther = 0.0
                return
            }
            var last = 0
            while (true) {
                var next = Int.MAX_VALUE
                var e = evHead[j]
                while (e >= 0) {
                    val st = evStep[e]
                    if (st in (last + 1)..arrival && st < next) next = st
                    e = evNext[e]
                }
                if (next == Int.MAX_VALUE) break
                if (o != FastSim.NEUTRAL) sh += g * (next - last)
                var p1 = 0.0
                var p2 = 0.0
                e = evHead[j]
                while (e >= 0) {
                    if (evStep[e] == next) {
                        if (evOwner[e] == FastSim.P1) p1 += evShips[e] else p2 += evShips[e]
                    }
                    e = evNext[e]
                }
                if (next == arrival) {
                    other = if (who == FastSim.P1) p2 - p1 else p1 - p2
                    last = next
                    break
                }
                if (o == FastSim.NEUTRAL) {
                    val inc = p1 - p2
                    sh -= kotlin.math.abs(inc)
                    if (sh < 0) { o = if (inc > 0) FastSim.P1 else FastSim.P2; sh = -sh }
                } else {
                    sh += if (o == FastSim.P1) p1 - p2 else p2 - p1
                    if (sh < 0) { o = 3 - o; sh = -sh }
                }
                last = next
            }
            if (o != FastSim.NEUTRAL && last < arrival) sh += g * (arrival - last)
            projOwner = o; projShips = sh; projOther = other
        }

        /**
         * The first relative step at or before [limit] at which planet [j] is projected to leave
         * [who]'s hands under currently-visible fleets, or -1 if it never does.
         */
        fun firstLossStep(s: FastSim, who: Int, j: Int, limit: Int): Int {
            var e = evHead[j]
            if (e < 0) return -1
            var bestStep = -1
            while (e >= 0) {
                val st = evStep[e]
                if (st in 1..limit) {
                    project(s, j, st, who)
                    if (projOwner != who) { if (bestStep < 0 || st < bestStep) bestStep = st }
                    else if (projOther > projShips) { if (bestStep < 0 || st < bestStep) bestStep = st }
                }
                e = evNext[e]
            }
            return bestStep
        }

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
         * [anytime] only: false while the move's first genome is being scored, so a move always
         * ends with at least one validly scored incumbent to play.
         */
        var canAbort = false

        /**
         * Prepare this worker for one move: reload the state, apply the shift buffer to the
         * incumbent genome, and score it. Leaves the worker ready for [searchUntil].
         */
        fun beginMove(gameState: GameState, p: GameParams) {
            val s = ensureSim(gameState, p)
            s.loadState(gameState)
            val rt = root!!
            s.save(rt)

            // NRPA's policy is a statement about THIS board: which source ranks, target ranks and
            // fractions pay off given the planets and fleets in front of us. Carrying the weights
            // into the next move applies stale preferences to a state that has moved on, and lets
            // them accumulate without bound over a 2000-tick game until the softmax is effectively
            // deterministic and both mutation and restart stop exploring at all. Reset per move.
            polW?.fill(0.0)

            // shift buffer: drop the gene we are about to play, append a fresh random one
            if (haveGenome) {
                System.arraycopy(genome, GENE_SIZE, genome, 0, genomeLen - GENE_SIZE)
                randomiseGene(genome, horizon - 1)
            } else {
                for (g in 0 until horizon) randomiseGene(genome, g)
                haveGenome = true
            }
            canAbort = false
            bestScore = evalGenome(s, rt, genome)
            canAbort = anytimeOn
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
            // Simulated annealing keeps the best-ever genome separately: the Metropolis walk is
            // allowed to wander downhill, but the move we actually play must never be worse than
            // the best configuration the walk visited.
            var eliteScore = bestScore
            if (annealOn) System.arraycopy(genome, 0, elite!!, 0, genomeLen)
            val start = System.nanoTime()
            val span = (deadline - start).coerceAtLeast(1L)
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
                val accepted = if (sc >= best) {
                    true
                } else if (annealOn) {
                    // Metropolis: P(accept) = exp(-dE / T), dE = best - sc > 0.
                    // Progress through the move's budget drives a geometric cooling schedule; the
                    // temperature is scaled by |best| so it is dimensionless across boards.
                    val prog = if (cap > 0) evals.toDouble() / cap
                               else ((System.nanoTime() - start).toDouble() / span).coerceIn(0.0, 1.0)
                    val t = (annealT0 * Math.pow(annealT1 / annealT0, prog)) *
                        (kotlin.math.abs(best) + 1.0)
                    t > 0.0 && rng.nextDouble() < kotlin.math.exp(-(best - sc) / t)
                } else {
                    false
                }
                if (accepted) {
                    if (sc > best) sinceImprove = 0 else sinceImprove++
                    best = sc
                    val tmp = genome; genome = candidate; candidate = tmp
                    if (annealOn && sc > eliteScore) {
                        eliteScore = sc
                        System.arraycopy(genome, 0, elite!!, 0, genomeLen)
                    }
                    if (nrpaOn) adaptPolicy(genome)
                } else {
                    sinceImprove++
                }
            }
            if (annealOn && eliteScore > best) {
                System.arraycopy(elite!!, 0, genome, 0, genomeLen)
                best = eliteScore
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

        fun locusValues(locus: Int): Int = when (locus % GENE_SIZE) {
            0 -> srcValues
            1 -> tgtValues
            else -> FRACS.size
        }

        fun randomiseLocus(g: IntArray, locus: Int) {
            if (nrpaOn) { sampleLocus(g, locus); return }
            when (locus % GENE_SIZE) {
                0 -> g[locus] = rng.nextInt(srcValues)
                1 -> g[locus] = rng.nextInt(tgtValues)
                else -> g[locus] = rng.nextInt(FRACS.size)
            }
        }

        // ---- NRPA-style adaptive rollout policy (Rosin 2011; Cazenave's GNRPA) --------------
        //
        // The shipped mutation operator resamples a locus UNIFORMLY, which is the only
        // information-free choice available. NRPA instead keeps a weight per (locus, value),
        // samples from a Gibbs/softmax over those weights, and after each improvement pushes the
        // weights towards the values the new best genome actually uses. Over a move's thousands of
        // rollouts the operator therefore learns which source ranks, target ranks and fleet
        // fractions are worth trying ON THIS BOARD, instead of rediscovering it by chance.
        //
        // This is a mutation-distribution change only: the (1+1) accept/reject rule, the shift
        // buffer, the restart rule and the evaluation are all untouched, and with [nrpaAlpha] = 0
        // the softmax stays uniform forever, so the operator degenerates to the shipped one.
        private val polW: DoubleArray? =
            if (nrpaOn) DoubleArray(genomeLen * maxLocusValues) else null
        private val polP = DoubleArray(if (nrpaOn) maxLocusValues else 0)

        /** Gibbs sample one locus from exp(w), writing the drawn value into [g]. */
        fun sampleLocus(g: IntArray, locus: Int) {
            val w = polW ?: return
            val n = locusValues(locus)
            val base = locus * maxLocusValues
            var max = Double.NEGATIVE_INFINITY
            for (v in 0 until n) if (w[base + v] > max) max = w[base + v]
            var sum = 0.0
            for (v in 0 until n) { val e = kotlin.math.exp(w[base + v] - max); polP[v] = e; sum += e }
            var r = rng.nextDouble() * sum
            for (v in 0 until n) { r -= polP[v]; if (r <= 0.0) { g[locus] = v; return } }
            g[locus] = n - 1
        }

        /**
         * The NRPA adaptation step, applied when a candidate becomes the new incumbent: raise the
         * weight of every value the winner uses by [nrpaAlpha], and lower every value in that
         * locus in proportion to how likely the current policy was to pick it. The net effect on
         * each locus is zero-sum, so the weights cannot run away.
         */
        fun adaptPolicy(best: IntArray) {
            val w = polW ?: return
            for (locus in 0 until genomeLen) {
                val n = locusValues(locus)
                val base = locus * maxLocusValues
                var max = Double.NEGATIVE_INFINITY
                for (v in 0 until n) if (w[base + v] > max) max = w[base + v]
                var sum = 0.0
                for (v in 0 until n) { val e = kotlin.math.exp(w[base + v] - max); polP[v] = e; sum += e }
                w[base + best[locus]] += nrpaAlpha
                for (v in 0 until n) w[base + v] -= nrpaAlpha * (polP[v] / sum)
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
            if (evacSymbolOn && tRank == evacSym) {
                if (evacuate(s, who, src)) return true
                // no doomed source to empty: fall through to a normal attack rather than waste
                // the gene, exactly as the reinforce symbol already does when nothing is threatened
            } else if (reinforce && tRank == tgtRanks) {
                if (reinforceTarget(s, who, src)) return true
                if (evac && !evacSymbolOn && evacuate(s, who, src)) return true
                if (stageTransfer(s, who, src, g[b + 2])) return true
            }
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
            if (beldum && homeGuard > 0.0 && num > 0.0) {
                val window = s.arriveTicks[src * s.n + dst]
                val reserve = kotlin.math.min(homeGuard * strikeThreat(s, who, src, window), 0.5 * avail)
                val cap = avail - reserve
                if (num > cap) {
                    val need = tgtDef[slot] + 1.0 + atkMarginEff
                    // keep the guard; cancel outright only when the capped fleet can no longer
                    // take the planet and the size floor would have refused it anyway
                    num = if (cap >= need || !sizeFloor) cap else 0.0
                }
            }
            if (beldum && contestGuard > 0.0 && num > 0.0) {
                // the ships that would actually be standing on the planet after the capture
                val surplus = num - (tgtDef[slot] + 1.0)
                val relief = reliefThreat(s, who, dst, s.arriveTicks[src * s.n + dst])
                if (relief > 0.0 && surplus < contestGuard * relief) num = 0.0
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
            if (reinforceGate) return reinforceTargetGated(s, who, src)
            if (reinforceSize) return reinforceTargetSized(s, who, src)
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

        /**
         * Arrival-gated reinforcement (defect (b) of NECROZMA.md section 7.1).
         *
         * The reference version above nets every enemy fleet inbound to `j` with **no reference
         * to when any of them lands**, and then estimates the garrison it has to top up using
         * *our own* travel time as the growth horizon. If their fleet lands in 3 ticks and ours
         * needs 40, it launches anyway — and the ships arrive at a planet that changed hands 37
         * ticks earlier. Because same-step arrivals cancel 1:1 before ownership is tested, and a
         * fleet one step late is worth exactly nothing once the planet has flipped, that is a
         * launch slot AND a fleet thrown away.
         *
         * This version finds the first step at which `j` is actually projected to fall, refuses
         * to launch unless we can be there by then, and sizes the fleet at the exact projected
         * deficit at that step. It needs no opponent model — every fleet it reasons about is
         * already visible in the state.
         */
        fun reinforceTargetGated(s: FastSim, who: Int, src: Int): Boolean {
            val n = s.n
            buildEvents(s)
            val base = src * n
            var best = -1
            var bestDeficit = 0.0
            var bestValue = -1.0
            for (j in 0 until n) {
                if (j == src || s.owner[j] != who) continue
                if (!s.landsInTime(src, j)) continue
                val ourStep = s.arriveTicks[base + j] + 1
                val loss = firstLossStep(s, who, j, LOSS_SCAN_LIMIT)
                if (loss < 0) continue
                if (ourStep > loss) continue      // cannot get there in time: keep the slot
                project(s, j, loss, who)
                val deficit = projOther - projShips
                if (deficit <= 0.0) continue
                val value = s.growth[j] * 1000.0 / (deficit + 1.0)
                if (value > bestValue) { bestValue = value; bestDeficit = deficit; best = j }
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

        /**
         * [reinforceTarget] with the requirement computed from the arrival-time projection and
         * **nothing vetoed** — see [reinforceSize] for why the veto and the estimator are two
         * different changes and only the veto was ever measured.
         *
         * Selection value is unchanged in spirit from the gated version (growth per unit of
         * requirement) so that the two cells differ only in what section 27.4 says they should.
         */
        fun reinforceTargetSized(s: FastSim, who: Int, src: Int): Boolean {
            val n = s.n
            buildEvents(s)
            val base = src * n
            var best = -1
            var bestNeed = 0.0
            var bestValue = -1.0
            var bestLate = false
            var lateHere: Boolean
            for (j in 0 until n) {
                lateHere = false
                if (j == src || s.owner[j] != who) continue
                if (!s.landsInTime(src, j)) continue
                if (evHead[j] < 0) continue                     // nothing is inbound: not threatened
                val loss = firstLossStep(s, who, j, LOSS_SCAN_LIMIT)
                if (loss < 0) continue                          // not projected to fall at all
                val ourStep = s.arriveTicks[base + j] + 1
                val need: Double
                if (ourStep <= loss) {
                    // we are there in time: the requirement is the deficit at the step it falls
                    project(s, j, loss, who)
                    need = projOther - projShips
                } else {
                    // it has already flipped by the time we land: this is a RECAPTURE, and the
                    // thing to beat is the surplus standing on it at OUR arrival step
                    project(s, j, ourStep, who)
                    if (projOwner == who) continue              // something else saved it first
                    need = projShips + projOther
                    lateHere = true
                }
                if (need <= 0.0) continue
                val value = s.growth[j] * 1000.0 / (need + 1.0)
                if (value > bestValue) { bestValue = value; bestNeed = need; best = j; bestLate = lateHere }
            }
            if (best < 0) return false
            reinforceSizeFired++
            if (bestLate) reinforceSizeLate++
            val avail = s.ships[src]
            var num = bestNeed + 1.0 + defMarginEff
            if (num > avail) num = avail
            if (num <= 0.0) return false
            decSrc = src
            decDst = best
            decNum = num
            return true
        }

        /**
         * **Evacuation** (NECROZMA.md 7.3(4)): [src] is projected to fall under fleets already in
         * the air, so its garrison is not merely at risk — on the flip it becomes the *attacker's*
         * garrison, because the engine leaves the surplus `|garrison - incoming|` in the winner's
         * hands. Launching those ships to a planet of ours that is **not** itself projected to
         * fall converts ships that would be captured into ships that survive, and simultaneously
         * denies the opponent the cushion they were about to inherit.
         *
         * Conditions, all read straight out of the state with no opponent model:
         *  - `src` must be projected to change hands at some step `doom` ([firstLossStep]);
         *  - the destination must be reachable and land **strictly before** `doom`, or the ships
         *    are simply captured in transit's stead — a fleet still in the air when the source
         *    flips is fine, but one aimed at a planet we no longer hold is not, so the
         *    destination is additionally required to be safe over the whole visible horizon;
         *  - the whole garrison goes: the planet is falling regardless, and a partial evacuation
         *    leaves ships behind for the attacker.
         *
         * Ties are broken towards the destination that is worth most to hold, then the nearest.
         */
        fun evacuate(s: FastSim, who: Int, src: Int): Boolean {
            if (!evac) return false
            evacConsidered++
            val avail = s.ships[src]
            if (avail <= 1.0) return false
            buildEvents(s)
            if (evHead[src] < 0) return false
            val doom = firstLossStep(s, who, src, LOSS_SCAN_LIMIT)
            if (doom < 0) return false
            val n = s.n
            val base = src * n
            var best = -1
            var bestScore = -1.0
            for (j in 0 until n) {
                if (j == src || s.owner[j] != who) continue
                if (!s.landsInTime(src, j)) continue
                val arrive = s.arriveTicks[base + j] + 1
                if (arrive >= doom) continue                                  // must beat the fall
                if (firstLossStep(s, who, j, LOSS_SCAN_LIMIT) >= 0) continue  // destination must hold
                val score = (s.growth[j] * 1000.0 + 1.0) / (arrive + 8.0)
                if (score > bestScore) { bestScore = score; best = j }
            }
            if (best < 0) return false
            evacFired++
            decSrc = src
            decDst = best
            decNum = avail
            return true
        }

        /**
         * The ranking key [selectSources] uses when [projectSource] is on: the **free** part of
         * `j`'s garrison, i.e. what is still ours after the fleets already in the air aimed at `j`
         * have resolved, floored by nothing and capped by what is on the planet today.
         *
         * This is not new projection math. It is the same walk over `j`'s inbound arrival steps
         * that [firstLossStep] does, calling the same [project]; the only difference is what it
         * accumulates. A separate function rather than a flag on [firstLossStep] because that one
         * returns a *step* and short-circuits on the first loss, and this one needs the worst
         * **dip** over the whole trajectory and must keep going past a step that does not lose the
         * planet.
         *
         * `project(s, j, st, who)` settles every fleet strictly before `st` and returns the net
         * ships landing at exactly `st` in [projOther], signed positive = "against [who]". So for
         * a planet of ours the garrison immediately after step `st` resolves is
         * `projShips - projOther`, which is exactly the quantity taken here.
         *
         * Returns `s.ships[j]` unchanged when nothing is inbound, and also when the planet is
         * projected to leave our hands — see [projectSource] for why the doomed case is
         * deliberately not a demotion.
         */
        fun projectedFree(s: FastSim, who: Int, j: Int): Double {
            val cur = s.ships[j]
            var e = evHead[j]
            if (e < 0) return cur
            var worst = cur
            while (e >= 0) {
                val st = evStep[e]
                if (st >= 1) {
                    project(s, j, st, who)
                    // Already out of our hands before this step resolves: not a demotion.
                    if (projOwner != who) return cur
                    val free = projShips - projOther
                    // Lost AT this step (`projOwner` is the owner BEFORE `st` resolves, so the
                    // flip shows up here as a negative remainder rather than in `projOwner`).
                    // Also not a demotion - see [projectSource] for why the doomed case is left
                    // alone rather than driven to zero.
                    if (free < 0.0) return cur
                    if (free < worst) worst = free
                }
                e = evNext[e]
            }
            return worst
        }

        // ---- beldum decode helpers ------------------------------------------------------------
        //
        // Evolved by the ab1 llmevo run (iterations 59 / 82 / 93) and
        // gated externally: 79.2% / 85.8% over the champion at fixed=1200 on two machines, and
        // 85.0% [77.5, 90.3] at fixed=4800. Ported here on top of the onix speedups, whose
        // changes are bit-identical, so the gate results carry over unchanged. 2026-08-21.
        //
        // Every function below is pure static geometry plus the CURRENT garrisons: nothing is
        // predicted, no opponent model is consulted, and none of them is reachable with
        // [beldum] off.
        //
        // ---- metang: [guardReturn] tempo-pricing inside the two threat scans -------------------
        //
        // Bred by the R2 candidate sweep (pricing-basis candidate horde), 2026-08-21. Internal
        // cells, all against the beldum champion on the same maps: screen 73.8% [63.2, 82.1]
        // n=80 (seed 99601), null control 52.5% ns on the same maps, hold@2400 67.5%
        // [56.6, 76.8] n=80 (seed 99602). External gate cells running (seeds 99610-12).
        //
        // The addition is confined to the two scans below and stays static geometry: `tRemain`
        // and `growth` are committed FastSim state, so a busy planet is priced at the tick its
        // transporter provably returns rather than being dropped from the scan. Nothing is
        // predicted and no opponent model is consulted, exactly as for a free transporter today.

        /**
         * Largest enemy garrison that could land on [i] within [window] ticks. With
         * [guardReturn] off, only enemy planets whose own transporter is free are counted (a
         * planet with a fleet already out cannot launch again until it lands); with it on, a busy
         * planet is priced at the tick its transporter returns. Static geometry plus the current
         * garrisons: nothing is predicted and no opponent model is involved.
         */
        fun strikeThreat(s: FastSim, who: Int, i: Int, window: Int): Double {
            val n = s.n
            var worst = 0.0
            for (k in 0 until n) {
                if (k == i) continue
                val o = s.owner[k]
                if (o == who || o == FastSim.NEUTRAL) continue
                // [guardReturn]: a busy planet is not unable to strike, it is merely LATE. Its
                // transporter resolves on relative step tRemain+1 (buildEvents semantics), so it
                // launches `rel` ticks from now off a garrison grown by `growth * rel`. With the
                // flag off, `rel` is 0 for every planet considered and the arithmetic below is
                // bit-identical to the beldum form.
                val rel = if (s.tDest[k] >= 0) {
                    if (!guardReturn) continue
                    s.tRemain[k] + 1
                } else 0
                if (rel + s.arriveTicks[k * n + i] > window) continue
                val v = s.ships[k] + s.growth[k] * rel
                if (v > worst) worst = v
            }
            return worst
        }

        /**
         * Largest enemy garrison that could be dropped onto [dst] STRICTLY BEFORE our own fleet
         * lands there. With [guardReturn] off, only enemy planets whose transporter is free are
         * counted (a planet with a fleet already out cannot launch again until it lands); with it
         * on, a busy planet is priced at the tick its transporter returns. Static geometry against
         * the current garrisons: nothing is predicted and no opponent model is involved.
         */
        fun reliefThreat(s: FastSim, who: Int, dst: Int, ticks: Int): Double {
            val n = s.n
            var worst = 0.0
            for (k in 0 until n) {
                if (k == dst) continue
                val o = s.owner[k]
                if (o == who || o == FastSim.NEUTRAL) continue
                // [guardReturn], mirror of strikeThreat: late is not the same as unable. The
                // exclusion stays STRICT here — relief only counts if it lands before we do.
                val rel = if (s.tDest[k] >= 0) {
                    if (!guardReturn) continue
                    s.tRemain[k] + 1
                } else 0
                if (rel + s.arriveTicks[k * n + dst] >= ticks) continue
                val v = s.ships[k] + s.growth[k] * rel
                if (v > worst) worst = v
            }
            return worst
        }

        /**
         * Distance from planet [i] to the nearest planet [who] does not own, i.e. how far from
         * the front line it sits. 0.0 when everything on the board is ours.
         */
        fun frontDistance(s: FastSim, who: Int, i: Int): Double {
            val n = s.n
            val base = i * n
            var d = Double.MAX_VALUE
            for (k in 0 until n) {
                if (k == i || s.owner[k] == who) continue
                val v = s.dist[base + k]
                if (v < d) d = v
            }
            return if (d == Double.MAX_VALUE) 0.0 else d
        }

        /**
         * **Forward staging** (see [beldum]): move part of a rear planet's garrison to a planet of
         * ours that is strictly closer to the front, sized by the gene's fraction locus [fIdx].
         * Nothing is predicted and no opponent model is involved - both distances are static map
         * geometry against the current ownership.
         */
        fun stageTransfer(s: FastSim, who: Int, src: Int, fIdx: Int): Boolean {
            if (!beldum) return false
            val avail = s.ships[src]
            if (avail <= 1.0) return false
            val n = s.n
            val dSrc = frontDistance(s, who, src)
            if (dSrc <= 0.0) return false
            val base = src * n
            var best = -1
            var bestScore = 0.0
            for (j in 0 until n) {
                if (j == src || s.owner[j] != who) continue
                if (!s.landsInTime(src, j)) continue
                val dJ = frontDistance(s, who, j)
                if (dJ >= dSrc) continue
                val ticks = s.arriveTicks[base + j]
                val score = (dSrc - dJ) / (ticks + 8.0)
                if (score > bestScore) { bestScore = score; best = j }
            }
            if (best < 0) return false
            val fr = FRACS[fIdx]
            var num = if (fr > 0.0) avail * fr else avail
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
            if (projectSource) buildEvents(s)
            for (i in 0 until n) {
                if (s.owner[i] != who || s.tDest[i] >= 0) continue
                val cur = s.ships[i]
                if (cur <= 0.0) continue
                // Ranking key only. `decodeGene` still commits out of `s.ships[src]`, which is
                // exact: the decode happens on the step the action is applied.
                val v = if (projectSource) projectedFree(s, who, i) else cur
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
            if (projectDefence) {
                // Exact arrival-time projection (defect (a) of NECROZMA.md section 7.1). The
                // reference estimator below extrapolates the CURRENT garrison and ignores every
                // transporter in the air, ours and theirs alike. `targetInflight` tried to patch
                // that by adding the opponent's in-flight ships unconditionally and screened
                // negative twice - but that hack adds a fleet landing 100 ticks after us to the
                // defence we have to beat. This projects each target forward to the exact step
                // our fleet would land on, so a fleet that lands after us is correctly ignored,
                // our own in-flight fleets correctly reduce the requirement, and the neutral
                // surplus (an enemy fleet of X onto a neutral holding G leaves X - G) is visible.
                buildEvents(s)
                // `landsInTime` inlined by hand, see [tailAction]: identical predicate.
                val maxT = s.params.maxTicks
                val nowTick = s.tick
                for (j in 0 until n) {
                    if (j == src) continue
                    val ticks = s.arriveTicks[base + j]
                    if (ticks >= FastSim.NEVER || nowTick + ticks > maxT) continue
                    project(s, j, ticks + 1, who)
                    if (projOwner == who) continue          // already ours when we would land
                    val defence = projShips + projOther
                    if (defence + 1.0 <= 0.0) continue
                    val v = s.growthScore[j] / ((defence + 2.0) * s.arriveTicksPlus8[base + j])
                    var pos: Int
                    if (cnt < tgtRanks) {
                        pos = cnt; cnt++
                    } else {
                        if (v <= tgtVal[tgtRanks - 1]) continue
                        pos = tgtRanks - 1
                    }
                    while (pos > 0 && tgtVal[pos - 1] < v) {
                        tgtVal[pos] = tgtVal[pos - 1]; tgtIdx[pos] = tgtIdx[pos - 1]
                        tgtDef[pos] = tgtDef[pos - 1]; pos--
                    }
                    tgtVal[pos] = v; tgtIdx[pos] = j; tgtDef[pos] = defence
                }
                return cnt
            }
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
            // `landsInTime` inlined by hand: one lookup of arriveTicks instead of two, and the
            // maxTicks / tick reads hoisted out of the loop. Same predicate, same arithmetic.
            val maxT = s.params.maxTicks
            val nowTick = s.tick
            for (j in 0 until n) {
                if (j == src) continue
                val oj = s.owner[j]
                if (oj == who) continue
                val ticks = s.arriveTicks[base + j]
                if (ticks >= FastSim.NEVER || nowTick + ticks > maxT) continue
                val req = s.ships[j] + 1.0 + if (oj == FastSim.NEUTRAL) 0.0 else s.growth[j] * ticks
                if (req >= srcShips) continue
                val score = s.growthScore[j] / ((req + 2.0) * s.arriveTicksPlus8[base + j])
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
            /** what the elimination term contributed to this rollout; instrumentation only */
            var elimContrib = 0.0
            // `tp > 0` is the true-terminal regime: no proxy evaluation at all, the rollout runs
            // to maxTicks and is scored on the actual win condition (see [trueTerminalTicks]).
            val tp = terminalPlayout
            val proxy = tp == 0
            var prev = if (proxy) evalPos(s) else 0.0
            val eStart = prev
            val terrStart = if (proxy && termTerrOn) s.evaluateTerritory(me, gwEff, pwEff) else 0.0
            if (tr != null) { s.evaluateParts(me, gwEff, pwEff, transitWeight, tr.prevParts); tr.rollouts++ }
            val geneTicks = horizon * macroTicks
            val total = if (proxy) geneTicks + tailTicks else maxOf(geneTicks, tp)
            var t = 0
            var gene = 0
            // Countdown replacements for the two per-tick `%` tests below. Both fire on exactly
            // the same ticks as the modulo they replace (`t % k == 0` for t = 0, k, 2k, ...);
            // they only avoid an integer division on every simulated tick. `evalPeriod <= 0`
            // keeps the original expression so that its ArithmeticException is preserved.
            val evalCounted = proxy && evalPeriod > 0
            var evalCd = evalPeriod
            while (t < total) {
                var mySrc = -1
                var myDst = -1
                var myNum = 0.0
                if (t < geneTicks) {
                    if (macroEvery1 || t % macroTicks == 0) {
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
                val doEval = if (evalCounted) {
                    if (--evalCd == 0) { evalCd = evalPeriod; true } else t == total
                } else {
                    proxy && (t % evalPeriod == 0 || t == total)
                }
                if (doEval) {
                    val e = evalPos(s)
                    value += w * (e - prev)
                    prev = e
                    if (tr != null) tr.observe(s, me, gwEff, pwEff, transitWeight, w)
                    w *= discount
                    // anytime: the soft deadline is only tested between rollouts, which is too
                    // coarse once a rollout carries a projection. This is the hard wall; a
                    // rollout that crosses it is abandoned and can never be adopted.
                    if (canAbort && System.nanoTime() > hardDeadlineNanos) return -Double.MAX_VALUE
                }
                if (s.isTerminal()) {
                    // Same two booleans the scan used to produce, read off FastSim's incrementally
                    // maintained ownership counts instead of rescanning every planet.
                    val hasMe = s.planetCountFast(me) > 0
                    val hasOpp = s.planetCountFast(opp) > 0
                    // `isTerminal` is also true at the tick limit, where both sides may survive;
                    // that case scores nothing here, exactly as it always has.
                    val sgn = if (!hasOpp && hasMe) 1.0 else if (!hasMe) -1.0 else 0.0
                    if (elimOn && sgn != 0.0) {
                        // Default path (`elimSquashIn` off, `elimDiscount` off) is literally
                        // `value += sgn * 100000.0`, i.e. bit-identical to every earlier config.
                        val raw = if (elimSquashIn) sq(sgn * elimBonus) - prev else sgn * elimBonus
                        elimContrib = (if (elimDiscount) w * raw else raw) + elimSpeedW * w * sgn
                        value += elimContrib
                    }
                    if (tr != null) {
                        if (sgn > 0) tr.elimWins++ else if (sgn < 0) tr.elimLosses++
                        if (sgn != 0.0) { tr.elimWSum += w; tr.elimTickSum += t }
                    }
                    break
                }
            }
            if (!proxy) {
                // THE ACTUAL WIN CONDITION: sign of the garrison difference at maxTicks, with
                // in-flight ships excluded because they are deleted when the clock stops. The
                // elimination bonus above still applies and still dominates, as it should.
                val pos = value - elimContrib + sq(s.garrison(me) - s.garrison(opp))
                val v = (if (squashTotal) sq(pos) else pos) + elimContrib
                tr?.observeRollout(v, elimContrib)
                return v
            }
            // Undiscounted terminal terms. Both default to 0.0, i.e. absent.
            if (termEvalOn) {
                value += termEvalW * (evalPos(s) - eStart)
            }
            if (termTerrOn) {
                value += termTerrW * (s.evaluateTerritory(me, gwEff, pwEff) - terrStart)
            }
            // squashMode = "total": the levels were left linear, so the non-linearity is applied
            // here, once, to the whole discounted trajectory. The elimination contribution is
            // held out of it and re-added afterwards: it is deliberately lexicographic (section
            // 24 measured it inert above ~4000) and squashing it to +/-evalSquash would silently
            // destroy that. "level" returns `value` unchanged, bit-for-bit.
            val out = if (squashTotal) sq(value - elimContrib) + elimContrib else value
            tr?.observeRollout(out, elimContrib)
            return out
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

    // ---- section 26: is the elimination term commensurable with the evaluation? ----
    /** sum of the discount weight `w` in force when the elimination term fired */
    var elimWSum = 0.0
    /** sum of the rollout tick at which the elimination term fired */
    var elimTickSum = 0.0
    /**
     * The distribution of a rollout's value with the elimination term REMOVED, which is the
     * spread the elimination term has to be commensurable with. If `max |value ex elim|` is far
     * below the elimination magnitude then the term is not weighted, it is **lexicographic**:
     * any eliminating candidate outranks every non-eliminating one regardless of position.
     */
    var vExElimAbsSum = 0.0
    var vExElimAbsMax = 0.0
    var vExElimSum = 0.0
    var vExElimCount = 0L
    /** the same distribution restricted to the rollouts where the elimination term did NOT fire */
    var vNoElimAbsSum = 0.0
    var vNoElimAbsMax = 0.0
    var vNoElimCount = 0L

    fun observeRollout(value: Double, elimContrib: Double) {
        val ex = value - elimContrib
        val a = kotlin.math.abs(ex)
        vExElimSum += ex; vExElimAbsSum += a; vExElimCount++
        if (a > vExElimAbsMax) vExElimAbsMax = a
        if (elimContrib == 0.0) {
            vNoElimAbsSum += a; vNoElimCount++
            if (a > vNoElimAbsMax) vNoElimAbsMax = a
        }
    }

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

    // ---- session 6: is the launch slot actually the scarce resource? ----
    /** planets of ours locked by a transporter in flight, summed over evaluation points */
    var myLockedSum = 0.0
    /** the same for the opponent */
    var oppLockedSum = 0.0
    /** planets of ours that exist at all, summed over evaluation points (the denominator) */
    var myPlanetSum = 0.0
    var oppPlanetSum = 0.0
    /** remaining flight ticks summed over our in-flight fleets, per evaluation point */
    var myLockTicksSum = 0.0
    /** evaluation points at which EVERY planet of ours was locked (no launch was possible) */
    var myFullyLocked = 0L

    fun observe(s: FastSim, me: Int, gw: Double, pw: Double, tw: Double, w: Double) {
        s.evaluateParts(me, gw, pw, tw, cur)
        evalPoints++
        run {
            val opp = 3 - me
            var ml = 0; var ol = 0; var mp = 0; var op = 0; var mt = 0
            for (i in 0 until s.n) {
                if (s.owner[i] == me) mp++ else if (s.owner[i] == opp) op++
                if (s.tDest[i] < 0) continue
                if (s.tOwner[i] == me) { ml++; mt += s.tRemain[i] + 1 } else if (s.tOwner[i] == opp) ol++
            }
            myLockedSum += ml; oppLockedSum += ol
            myPlanetSum += mp; oppPlanetSum += op
            myLockTicksSum += mt
            // a planet can only launch if WE own it and it has no transporter out; note that a
            // locked planet may also have been captured, so this counts free owned planets
            var free = 0
            for (i in 0 until s.n) if (s.owner[i] == me && s.tDest[i] < 0) free++
            if (free == 0) myFullyLocked++
        }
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
        elimWSum += o.elimWSum; elimTickSum += o.elimTickSum
        vExElimSum += o.vExElimSum; vExElimAbsSum += o.vExElimAbsSum; vExElimCount += o.vExElimCount
        if (o.vExElimAbsMax > vExElimAbsMax) vExElimAbsMax = o.vExElimAbsMax
        vNoElimAbsSum += o.vNoElimAbsSum; vNoElimCount += o.vNoElimCount
        if (o.vNoElimAbsMax > vNoElimAbsMax) vNoElimAbsMax = o.vNoElimAbsMax
        myShipsUp += o.myShipsUp; myShipsDown += o.myShipsDown
        oppShipsUp += o.oppShipsUp; oppShipsDown += o.oppShipsDown
        myTerrUp += o.myTerrUp; myTerrDown += o.myTerrDown
        oppTerrUp += o.oppTerrUp; oppTerrDown += o.oppTerrDown
        totalValue += o.totalValue; absTotal += o.absTotal
        eSum += o.eSum; eAbsSum += o.eAbsSum
        if (o.eAbsMax > eAbsMax) eAbsMax = o.eAbsMax
        myLockedSum += o.myLockedSum; oppLockedSum += o.oppLockedSum
        myPlanetSum += o.myPlanetSum; oppPlanetSum += o.oppPlanetSum
        myLockTicksSum += o.myLockTicksSum; myFullyLocked += o.myFullyLocked
    }

    val shipNet: Double get() = myShipsUp + myShipsDown + oppShipsUp + oppShipsDown
    val terrNet: Double get() = myTerrUp + myTerrDown + oppTerrUp + oppTerrDown

    fun report(): String {
        val d = if (absTotal == 0.0) 1.0 else absTotal
        fun pc(x: Double) = 100.0 * x / d
        return buildString {
            appendLine("--- ValueTrace[$label]  moves=$moves rollouts=$rollouts evalPoints=$evalPoints")
            appendLine("    elimination bonus fired: wins=$elimWins losses=$elimLosses")
            val nElim = elimWins + elimLosses
            if (nElim > 0) {
                appendLine("      fired in %.2f%% of rollouts;  mean discount weight w at firing = %.4f;  mean rollout tick = %.0f"
                    .format(100.0 * nElim / (if (rollouts == 0L) 1L else rollouts),
                        elimWSum / nElim, elimTickSum / nElim))
            }
            if (vExElimCount > 0L) {
                appendLine("    COMMENSURABILITY -- rollout value with the elimination term REMOVED:")
                appendLine("      n=%d  mean=%+.1f  mean |v|=%.1f  MAX |v|=%.1f".format(
                    vExElimCount, vExElimSum / vExElimCount, vExElimAbsSum / vExElimCount, vExElimAbsMax))
                if (vNoElimCount > 0L) {
                    appendLine("      non-eliminating rollouts only: n=%d  mean |v|=%.1f  MAX |v|=%.1f".format(
                        vNoElimCount, vNoElimAbsSum / vNoElimCount, vNoElimAbsMax))
                }
            }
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
            appendLine("    LAUNCH SLOTS (per evaluation point inside the traced rollouts):")
            appendLine("      our locked planets = %.2f of %.2f owned (%.1f%%);  theirs = %.2f of %.2f (%.1f%%)".format(
                myLockedSum / ep, myPlanetSum / ep,
                if (myPlanetSum == 0.0) 0.0 else 100.0 * myLockedSum / myPlanetSum,
                oppLockedSum / ep, oppPlanetSum / ep,
                if (oppPlanetSum == 0.0) 0.0 else 100.0 * oppLockedSum / oppPlanetSum))
            appendLine("      mean remaining flight ticks held by us = %.2f;  points with NO free planet of ours = %.2f%%".format(
                myLockTicksSum / ep, 100.0 * myFullyLocked / ep))
        }
    }
}
