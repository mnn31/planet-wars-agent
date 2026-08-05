package ours.sparring.necrozma

import games.planetwars.agents.Action
import games.planetwars.agents.PlanetWarsPlayer
import games.planetwars.core.GameParams
import games.planetwars.core.GameState
import games.planetwars.core.GameStateFactory
import games.planetwars.core.Player
import ours.FastSim
import kotlin.random.Random

/*
 * ours.sparring.necrozma.NecrozmaAgent
 *
 * Project Necrozma: an agent designed against the COMMON DEFECT TAXONOMY of the public
 * Planet Wars field (see NECROZMA.md section 3-4), not against any single rival.
 *
 * DESIGN CONSTRAINT, inherited from the AntiCat program (EXPERIMENTS.md sections 17, 19, 23.6):
 * counter-rules bolted on top of a strong search LOSE, monotonically (0 overrides 41.7%,
 * 1 override 33-42%, 4 overrides 20.8%). The only adversarial change that ever produced a
 * significant edge was `sizeFloor`, which is a change to what fleet sizes the search can
 * EXPRESS, and `evalSquash`, which is a change to what the objective PRICES.
 *
 * Necrozma therefore contains NO override layer. Every exploit is expressed as either
 *   (a) action generation - what moves the search is allowed to consider, or
 *   (b) evaluation - what the search is trying to maximise.
 *
 * The search itself is a (1+1) rolling-horizon evolutionary algorithm over ours.FastSim,
 * deliberately re-implemented rather than wrapped so that action generation and evaluation
 * are fully under this file's control. Its BASELINE configuration is a faithful restatement
 * of the main lineage's "Masked Royal" search (horizon 42, tail 160, discount 0.93,
 * evalSquash 1000, opponent model NONE, exact-size floor), so that every Necrozma flag can
 * be ablated against a known-good starting point rather than against an untuned one.
 *
 * ours/RheaAgent.kt and ours/FastSim.kt are READ-ONLY for this workstream; FastSim is used
 * as a library and RheaAgent was read for reference only.
 *
 * ---------------------------------------------------------------------------------------
 * THE NECROZMA FLAGS (each maps to a numbered defect in NECROZMA.md section 4)
 *
 *   project  (N2, defects D3/D5/D6/D10) - EXACT IN-FLIGHT DEFENCE PROJECTION.
 *       Instead of estimating a target's defence as `nShips + growthRate * travelTicks`,
 *       roll the target planet forward tick-exactly through every transporter already in
 *       flight, using FastSim's exact arrival ticks, and resolve ownership flips on the way.
 *       This is pure accuracy, not counter-knowledge - but the whole field gets it wrong in
 *       the same direction, and it subsumes four separate exploits at once:
 *         - the d/speed ETA error (the field ignores the target radius, which is
 *           growthRate*200 and therefore LARGEST on the planets worth taking)
 *         - the neutral-surplus pattern: a fleet of X onto a neutral holding G leaves only
 *           X-G, so a planet the field is about to "win" is projected at its real, tiny
 *           post-capture garrison instead of its current one
 *         - double-commit: our own in-flight fleets reduce the requirement, so the second
 *           fleet onto a planet we already take is never generated
 *         - walking into a reinforcement: their in-flight fleets raise it
 *
 *   timedDefence (N2b, defect D5) - a reinforcement is only generated when it actually
 *       LANDS IN TIME (our arrival step <= their arrival step), and is sized against the
 *       exact projected deficit. Same-tick arrivals cancel 1:1 (ForwardModel.updatePlayerPlanet),
 *       so landing on the same tick is full value and landing one tick late is worth nothing.
 *       The field, including sebba14's ActionGen, sizes defence with no arrival check at all.
 *
 *   srcMode = "union" (N1, defect D9) - source selection. The reference search ranks candidate
 *       sources by garrison size alone, so a small frontier planet that can take a neutral in
 *       five ticks is invisible while four fat rear planets are considered. "union" takes the
 *       top ranks by garrison AND the top ranks by frontier proximity.
 *
 *   slotW (N3, defect D2 + engine section 0.1) - LAUNCH-SLOT PRICING. A planet with a
 *       transporter in flight cannot launch again until it lands, and a player gets one action
 *       per tick, so launch slots are the real scarce resource. No agent in the field prices
 *       them: their objectives are linear in material and growth. This adds
 *       `-slotW * (our locked planets)` to the evaluation.
 *
 *   evac (N4, defect D4) - allows a launch from one of OUR planets to another of OUR planets
 *       when the source is projected to be lost anyway, banking ships that would otherwise be
 *       captured. The field has no evacuation move at all.
 */
class NecrozmaAgent(
    // ---- search shape (baseline = Masked Royal) ----
    val horizon: Int = 42,
    val macroTicks: Int = 1,
    val tailTicks: Int = 160,
    val growthFactor: Double = 1.0,
    val planetWeight: Double = 10.0,
    val transitWeight: Double = 0.85,
    val discount: Double = 0.93,
    val evalPeriod: Int = 10,
    val probMutation: Double = 0.15,
    val restartAfter: Int = 400,
    val srcRanks: Int = 4,
    val tgtRanks: Int = 4,
    val evalSquash: Double = 1000.0,
    val elimBonus: Double = 100000.0,
    // ---- budget ----
    val fixedRollouts: Int = 0,
    val timeBudgetMillis: Long = 40,
    val safetyFraction: Double = 0.85,
    val firstMoveFraction: Double = 0.6,
    val warmup: Boolean = true,
    val rngSeed: Long? = null,
    // ---- necrozma flags ----
    val project: Boolean = true,
    val timedDefence: Boolean = true,
    val srcMode: String = "garrison",
    val slotW: Double = 0.0,
    val evac: Boolean = false,
    val reinforce: Boolean = true,
    val sizeFloor: Boolean = true,
) : PlanetWarsPlayer() {

    companion object {
        const val GENE_SIZE = 3

        /**
         * Upper bound on the relative step examined by [Worker.firstLossStep]. Only the arrival
         * steps of fleets that are already in the air are ever candidates, and no transporter
         * flight exceeds this, so it is an "unbounded" scan in practice.
         */
        const val LOSS_SCAN_LIMIT = 4000

        /** The shipped configuration: everything Necrozma-specific that measured positive. */
        fun necrozma(fixed: Int = 0, budgetMs: Long = 40, seed: Long? = null): NecrozmaAgent =
            NecrozmaAgent(fixedRollouts = fixed, timeBudgetMillis = budgetMs, rngSeed = seed)

        /**
         * The ablation control: the same search with every Necrozma flag off, i.e. a
         * restatement of the main lineage's Masked Royal. Any Necrozma cell that does not beat
         * THIS is not evidence of anything.
         */
        fun control(fixed: Int = 0, budgetMs: Long = 40, seed: Long? = null): NecrozmaAgent =
            NecrozmaAgent(
                fixedRollouts = fixed, timeBudgetMillis = budgetMs, rngSeed = seed,
                project = false, timedDefence = false, srcMode = "garrison", slotW = 0.0, evac = false,
            )
    }

    // ---- derived ------------------------------------------------------------------------

    /** source gene alphabet: the real ranks plus one "wait" symbol */
    private val waitSym = srcRanks
    private val srcValues = srcRanks + 1

    /** target gene alphabet: the real ranks plus, optionally, one "reinforce" symbol */
    private val tgtValues = tgtRanks + if (reinforce) 1 else 0

    /** how many source slots the selector fills; "union" fills two ranked lists */
    private val unionSources = srcMode.lowercase() == "union"
    private val srcSlots = if (unionSources) srcRanks else srcRanks

    private val squashOn = evalSquash > 0.0
    private val slotOn = slotW != 0.0

    private val genomeLen = horizon * GENE_SIZE

    private var me = FastSim.P1
    private var opp = FastSim.P2

    private val baseSeed: Long =
        rngSeed ?: (System.nanoTime() * 6364136223846793005L + System.identityHashCode(this))

    private val worker = Worker(baseSeed)

    private var gwEff = 0.0
    private var deadlineNanos = 0L
    private var movesThisGame = 0

    var lastRollouts = 0
        private set
    var lastNanos = 0L
        private set

    private fun sq(e: Double): Double =
        if (!squashOn) e else evalSquash * kotlin.math.tanh(e / evalSquash)

    override fun getAgentType(): String =
        "Necrozma-$horizon+$tailTicks/proj=$project/def=$timedDefence/src=$srcMode/slot=$slotW/evac=$evac"

    override fun prepareToPlayAs(player: Player, params: GameParams, opponent: String?): String {
        super.prepareToPlayAs(player, params, opponent)
        me = FastSim.playerCode(player)
        opp = 3 - me
        worker.reset()
        movesThisGame = 0
        if (warmup) warmUp(params)
        return getAgentType()
    }

    /** prepareToPlayAs is not under the per-move timeout, so this is free JIT time. */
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
        deadlineNanos = t0 + (timeBudgetMillis * 1_000_000L * frac).toLong()

        val ticksLeftAfterHorizon = params.maxTicks - (gameState.gameTick + horizon * macroTicks + tailTicks)
        gwEff = (growthFactor * ticksLeftAfterHorizon).coerceAtLeast(0.0)

        worker.search(gameState, params)
        lastRollouts = worker.rollouts
        lastNanos = System.nanoTime() - t0

        val s = worker.sim!!
        s.restore(worker.root!!)
        return if (worker.decodeGene(s, me, worker.genome, 0)) {
            Action(player, worker.decSrc, worker.decDst, worker.decNum)
        } else {
            Action.doNothing()
        }
    }

    // ---- test-only hooks (see VerifyProjection.kt); never called during play ----------------

    /**
     * The exact ships needed to take [dst] launching now from [src], or null when it is not a
     * capture target. Rebuilds the in-flight index first, so it is safe to call on an arbitrary
     * [FastSim] state that this agent has never searched.
     */
    fun probeNeedToTake(s: FastSim, who: Int, src: Int, dst: Int): Double? {
        worker.ensureArrays(s.n)
        worker.buildEvents(s)
        val v = worker.needToTake(s, who, src, dst)
        return if (v <= 0.0) null else v
    }

    /** True if any transporter is currently inbound to [dst] (call after [probeNeedToTake]). */
    fun probeHasTraffic(dst: Int): Boolean = worker.hasTraffic(dst)

    // =========================================================================================
    // One hill climber. Owns its sim, its genome lineage, its RNG and all scratch arrays.
    // =========================================================================================
    private inner class Worker(seed: Long) {
        val rng: Random = Random(seed)

        var sim: FastSim? = null
        var root: FastSim.Snapshot? = null

        var genome = IntArray(genomeLen)
        var candidate = IntArray(genomeLen)
        var haveGenome = false
        var bestScore = -Double.MAX_VALUE
        var rollouts = 0
        var sinceImprove = 0

        // ---- selection scratch ----
        val srcIdx = IntArray(srcSlots)
        val srcVal = DoubleArray(srcSlots)
        val tgtIdx = IntArray(tgtRanks)
        val tgtVal = DoubleArray(tgtRanks)

        /** ships needed to TAKE tgtIdx[k], exact under [project] */
        val tgtNeed = DoubleArray(tgtRanks)

        // ---- projection scratch: per-planet inbound arrival events ----
        /** arrival step (1-based, relative to now) of the transporter parked at planet i, or -1 */
        var evStep = IntArray(0)
        var evOwner = IntArray(0)
        var evShips = DoubleArray(0)
        /** head of the per-destination singly-linked list of transporter indices */
        var evHead = IntArray(0)
        var evNext = IntArray(0)
        var evDirty = false

        // decoded action of the gene currently being applied
        var decSrc = -1
        var decDst = -1
        var decNum = 0.0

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
            ensureArrays(fresh.n)
            haveGenome = false
            return fresh
        }

        fun ensureArrays(n: Int) {
            if (evHead.size == n) return
            evStep = IntArray(n); evOwner = IntArray(n); evShips = DoubleArray(n)
            evHead = IntArray(n); evNext = IntArray(n)
        }

        fun hasTraffic(dst: Int): Boolean = dst < evHead.size && evHead[dst] >= 0

        private fun sameMap(s: FastSim, gs: GameState): Boolean {
            for (i in 0 until s.n) {
                val p = gs.planets[i]
                if (s.posX[i] != p.position.x || s.posY[i] != p.position.y || s.radius[i] != p.radius) return false
            }
            return true
        }

        // -------------------------------------------------------------------------------------
        // N2: exact in-flight projection
        // -------------------------------------------------------------------------------------

        /**
         * Index every transporter currently in flight by its DESTINATION, recording the exact
         * step at which it resolves.
         *
         * FastSim semantics: in a `step()` call, a transporter whose `tRemain` is 0 on entry
         * arrives during that step; otherwise `tRemain` is decremented. So a transporter with
         * `tRemain == r` right now resolves on relative step `r + 1`. A fleet we launch NOW gets
         * `tRemain = arriveTicks[src*n+dst]`, so it also resolves on step `arriveTicks + 1`.
         * The two are therefore directly comparable, which is what makes the timing exploits
         * expressible at all.
         */
        fun buildEvents(s: FastSim) {
            val n = s.n
            java.util.Arrays.fill(evHead, -1)
            for (i in 0 until n) {
                val d = s.tDest[i]
                if (d < 0) continue
                evStep[i] = s.tRemain[i] + 1
                evOwner[i] = s.tOwner[i]
                evShips[i] = s.tShips[i]
                evNext[i] = evHead[d]
                evHead[d] = i
            }
            evDirty = false
        }

        /** result of a projection, written here to avoid allocating in the hot loop */
        var projOwner = 0
        var projShips = 0.0

        /**
         * Roll planet [j] forward to the START of relative step [arrival] - i.e. through every
         * inbound fleet that resolves STRICTLY BEFORE `arrival`, plus the growth that accrues on
         * every step up to and including `arrival` - and additionally return, in [projOther],
         * the net ships arriving at exactly step `arrival` from OTHER fleets, signed so that a
         * positive value means "more defence for whoever holds the planet then".
         *
         * Owned planets grow every tick and growth is applied BEFORE arrivals resolve
         * (ForwardModel.updatePlayerPlanet); neutral planets never grow. Ownership flips leave
         * the surplus as the new garrison, which is the whole point of the neutral-surplus
         * exploit: after an enemy fleet of X lands on a neutral holding G, the planet holds
         * X - G, not G.
         */
        var projOther = 0.0

        fun project(s: FastSim, j: Int, arrival: Int) {
            var o = s.owner[j]
            var sh = s.ships[j]
            var other = 0.0
            val g = s.growth[j]
            if (evHead[j] < 0) {
                // no inbound traffic at all: closed form
                if (o != FastSim.NEUTRAL) sh += g * arrival
                projOwner = o; projShips = sh; projOther = 0.0
                return
            }
            // Walk the steps that actually carry an event. Between events only growth accrues,
            // so the walk is O(number of inbound fleets), not O(arrival).
            var last = 0
            while (true) {
                // next event step strictly greater than `last` and <= arrival
                var next = Int.MAX_VALUE
                var e = evHead[j]
                while (e >= 0) {
                    val st = evStep[e]
                    if (st in (last + 1)..arrival && st < next) next = st
                    e = evNext[e]
                }
                if (next == Int.MAX_VALUE) break
                if (o != FastSim.NEUTRAL) sh += g * (next - last)
                // net the fleets resolving at exactly this step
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
                    // Do NOT resolve these: they net simultaneously with the fleet we are sizing,
                    // and resolving them sequentially instead of simultaneously gives a different
                    // answer whenever a flip occurs (engine section 0.3). Signed as "ships arriving
                    // AGAINST us", i.e. theirs minus ours, which is the correct sign in all three
                    // ownership cases - for an enemy or neutral target it is extra defence to beat,
                    // and for one of our own planets it is the attack a reinforcement must cover.
                    other = if (me == FastSim.P1) p2 - p1 else p1 - p2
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
         * Ships needed to capture [j] when launching NOW from [src], or -1 when it is not a
         * capture target (already ours at arrival, or our own fleets already take it).
         */
        fun needToTake(s: FastSim, who: Int, src: Int, j: Int): Double {
            val a = s.arriveTicks[src * s.n + j]
            if (a >= FastSim.NEVER || s.tick + a > params.maxTicks) return -1.0
            val arrival = a + 1
            if (!project) {
                // the reference estimator, kept as the ablation control
                val ticks = a
                val def = if (s.owner[j] == FastSim.NEUTRAL) s.ships[j] else s.ships[j] + s.growth[j] * ticks
                return def + 1.0
            }
            project(s, j, arrival)
            if (projOwner == who) return -1.0
            // projOther is already signed as "extra defence against us"
            val need = projShips + projOther + 1.0
            return if (need <= 0.0) -1.0 else need
        }

        // -------------------------------------------------------------------------------------
        // action generation
        // -------------------------------------------------------------------------------------

        /**
         * Fill [srcIdx] with candidate launch sources.
         *
         * "garrison" reproduces the reference selector: top-[srcRanks] free planets by garrison.
         * "union" (N1) splits the slots between the fattest planets and the planets closest to
         * the contested frontier, because the field's defensive responses are all sourced from
         * whatever planet is NEAREST the threat, and a cheap frontier launch is the move that
         * both wins tempo and is invisible to a garrison-ranked selector.
         */
        fun selectSources(s: FastSim, who: Int): Int {
            val n = s.n
            if (!unionSources) {
                var cnt = 0
                for (i in 0 until n) {
                    if (s.owner[i] != who || s.tDest[i] >= 0) continue
                    val v = s.ships[i]
                    if (v <= 0.0) continue
                    var pos: Int
                    if (cnt < srcSlots) { pos = cnt; cnt++ } else {
                        if (v <= srcVal[srcSlots - 1]) continue
                        pos = srcSlots - 1
                    }
                    while (pos > 0 && srcVal[pos - 1] < v) {
                        srcVal[pos] = srcVal[pos - 1]; srcIdx[pos] = srcIdx[pos - 1]; pos--
                    }
                    srcVal[pos] = v; srcIdx[pos] = i
                }
                return cnt
            }
            // union mode: half the slots by garrison, half by frontier proximity
            val half = (srcSlots + 1) / 2
            var cnt = 0
            for (i in 0 until n) {
                if (s.owner[i] != who || s.tDest[i] >= 0) continue
                val v = s.ships[i]
                if (v <= 0.0) continue
                var pos: Int
                if (cnt < half) { pos = cnt; cnt++ } else {
                    if (v <= srcVal[half - 1]) continue
                    pos = half - 1
                }
                while (pos > 0 && srcVal[pos - 1] < v) {
                    srcVal[pos] = srcVal[pos - 1]; srcIdx[pos] = srcIdx[pos - 1]; pos--
                }
                srcVal[pos] = v; srcIdx[pos] = i
            }
            // frontier score: garrison divided by distance to the nearest planet we do not own
            var cnt2 = cnt
            for (i in 0 until n) {
                if (s.owner[i] != who || s.tDest[i] >= 0) continue
                val v = s.ships[i]
                if (v <= 1.0) continue
                var already = false
                for (k in 0 until cnt) if (srcIdx[k] == i) { already = true; break }
                if (already) continue
                var nearest = Double.MAX_VALUE
                val bi = i * n
                for (j in 0 until n) {
                    if (j == i || s.owner[j] == who) continue
                    val d = s.dist[bi + j]
                    if (d < nearest) nearest = d
                }
                if (nearest == Double.MAX_VALUE) continue
                val fv = v / (nearest + 1.0)
                var pos: Int
                if (cnt2 < srcSlots) { pos = cnt2; cnt2++ } else {
                    if (fv <= srcVal[srcSlots - 1]) continue
                    pos = srcSlots - 1
                }
                while (pos > cnt && srcVal[pos - 1] < fv) {
                    srcVal[pos] = srcVal[pos - 1]; srcIdx[pos] = srcIdx[pos - 1]; pos--
                }
                srcVal[pos] = fv; srcIdx[pos] = i
            }
            return cnt2
        }

        /** Top-[tgtRanks] capture targets from [src], ranked by growth per unit of cost x time. */
        fun selectTargets(s: FastSim, who: Int, src: Int): Int {
            var cnt = 0
            val n = s.n
            val base = src * n
            if (project && evDirty) buildEvents(s)
            for (j in 0 until n) {
                if (j == src) continue
                if (!project && s.owner[j] == who) continue
                if (!s.landsInTime(src, j)) continue
                val need = needToTake(s, who, src, j)
                if (need <= 0.0) continue
                val ticks = s.arriveTicks[base + j]
                val v = (s.growth[j] * 1000.0 + 1.0) / ((need + 1.0) * (ticks + 8.0))
                var pos: Int
                if (cnt < tgtRanks) { pos = cnt; cnt++ } else {
                    if (v <= tgtVal[tgtRanks - 1]) continue
                    pos = tgtRanks - 1
                }
                while (pos > 0 && tgtVal[pos - 1] < v) {
                    tgtVal[pos] = tgtVal[pos - 1]; tgtIdx[pos] = tgtIdx[pos - 1]; tgtNeed[pos] = tgtNeed[pos - 1]; pos--
                }
                tgtVal[pos] = v; tgtIdx[pos] = j; tgtNeed[pos] = need
            }
            return cnt
        }

        /**
         * The "reinforce" decode. Under [timedDefence] this is materially different from the
         * reference version: a reinforcement is only proposed when our fleet actually LANDS IN
         * TIME, and the deficit is the exact projected one.
         *
         * Mechanism (engine section 0.3): same-tick arrivals cancel 1:1 before ownership is
         * tested, so a defensive fleet landing on the same step as the attack is worth exactly
         * its size, and one landing a single step later is worth nothing at all if the planet
         * flipped. Every published agent in the field sizes defence without an arrival check.
         */
        fun reinforceTarget(s: FastSim, who: Int, src: Int): Boolean {
            val n = s.n
            if (project && evDirty) buildEvents(s)
            val base = src * n
            var best = -1
            var bestDeficit = 0.0
            var bestValue = -1.0
            for (j in 0 until n) {
                if (j == src || s.owner[j] != who) continue
                val a = s.arriveTicks[base + j]
                if (a >= FastSim.NEVER || s.tick + a > params.maxTicks) continue
                val ourArrival = a + 1

                if (!timedDefence || !project) {
                    // Ablation control - the reference behaviour: net all in-flight fleets and
                    // ignore when any of them lands, using OUR travel time as the growth horizon.
                    if (evDirty) buildEvents(s)
                    var inc = 0.0
                    var any = false
                    var e = evHead[j]
                    while (e >= 0) {
                        if (evOwner[e] != who) { inc += evShips[e]; any = true } else inc -= evShips[e]
                        e = evNext[e]
                    }
                    if (!any || inc <= 0.0) continue
                    val deficit = inc - (s.ships[j] + s.growth[j] * a)
                    if (deficit > bestDeficit) { bestDeficit = deficit; best = j }
                    continue
                }

                // timed: find the FIRST step at which this planet is projected to be lost, over
                // ALL visible fleets (not just the ones landing before us - arriving early is
                // perfectly good, arriving late is worth nothing), and only defend it if we can
                // be there by then.
                val loss = firstLossStep(s, who, j, LOSS_SCAN_LIMIT)
                if (loss < 0) continue
                if (ourArrival > loss) continue // we cannot get there in time - do not waste the slot
                project(s, j, loss)
                // projShips is our garrison after growth; projOther is the net attack landing then
                val deficit = projOther - projShips
                if (deficit <= 0.0) continue
                val value = s.growth[j] * 1000.0 / (deficit + 1.0)
                if (value > bestValue) { bestValue = value; bestDeficit = deficit; best = j }
            }
            if (best < 0) return false
            val avail = s.ships[src]
            var num = bestDeficit + 1.0
            if (num > avail) num = avail
            if (num <= 0.0) return false
            decSrc = src
            decDst = best
            decNum = num
            return true
        }

        /**
         * The first relative step at or before [limit] at which planet [j] is projected to leave
         * [who]'s hands under currently-visible fleets, or -1 if it never does.
         */
        fun firstLossStep(s: FastSim, who: Int, j: Int, limit: Int): Int {
            var e = evHead[j]
            if (e < 0) return -1
            // candidate steps are exactly the arrival steps of inbound fleets
            var bestStep = -1
            while (e >= 0) {
                val st = evStep[e]
                if (st in 1..limit) {
                    project(s, j, st)
                    // at step st, projShips is the garrison after growth and projOther is the net
                    // hostile arrival; the planet is lost if the hostile net exceeds the garrison
                    if (projOwner != who) { if (bestStep < 0 || st < bestStep) bestStep = st }
                    else if (projOther > projShips) { if (bestStep < 0 || st < bestStep) bestStep = st }
                }
                e = evNext[e]
            }
            return bestStep
        }

        /**
         * N4 evacuation: when [src] is projected to fall, launching its garrison to a planet of
         * ours that is not projected to fall converts ships that would be captured into ships
         * that survive. Returns true and fills the decoded action.
         */
        fun evacuate(s: FastSim, who: Int, src: Int): Boolean {
            if (!evac) return false
            if (project && evDirty) buildEvents(s)
            if (evHead[src] < 0) return false
            val doom = firstLossStep(s, who, src, LOSS_SCAN_LIMIT)
            if (doom < 0) return false
            val n = s.n
            val base = src * n
            var best = -1
            var bestScore = -1.0
            for (j in 0 until n) {
                if (j == src || s.owner[j] != who) continue
                val a = s.arriveTicks[base + j]
                if (a >= FastSim.NEVER || s.tick + a > params.maxTicks) continue
                if (a + 1 >= doom) continue // the ships must land somewhere before the source falls
                if (firstLossStep(s, who, j, LOSS_SCAN_LIMIT) >= 0) continue // destination must be safe
                val score = 1.0 / (a + 1.0)
                if (score > bestScore) { bestScore = score; best = j }
            }
            if (best < 0) return false
            val avail = s.ships[src]
            if (avail <= 1.0) return false
            decSrc = src
            decDst = best
            decNum = avail
            return true
        }

        // ---- genome ---------------------------------------------------------------------

        fun randomiseGene(g: IntArray, idx: Int) {
            val b = idx * GENE_SIZE
            g[b] = rng.nextInt(srcValues)
            g[b + 1] = rng.nextInt(tgtValues)
            g[b + 2] = rng.nextInt(5)
        }

        fun randomiseLocus(g: IntArray, locus: Int) {
            when (locus % GENE_SIZE) {
                0 -> g[locus] = rng.nextInt(srcValues)
                1 -> g[locus] = rng.nextInt(tgtValues)
                else -> g[locus] = rng.nextInt(5)
            }
        }

        fun mutate(g: IntArray) {
            val forced = rng.nextInt(genomeLen)
            randomiseLocus(g, forced)
            for (i in 0 until genomeLen) {
                if (i != forced && rng.nextDouble() < probMutation) randomiseLocus(g, i)
            }
        }

        /** Fills decSrc/decDst/decNum for gene [geneIdx]; returns false for "no action". */
        fun decodeGene(s: FastSim, who: Int, g: IntArray, geneIdx: Int): Boolean {
            val b = geneIdx * GENE_SIZE
            val srcRank = g[b]
            if (srcRank == waitSym) return false
            evDirty = true
            val nSrc = selectSources(s, who)
            if (nSrc == 0) return false
            val src = srcIdx[if (srcRank < nSrc) srcRank else nSrc - 1]

            val tRank = g[b + 1]
            if (reinforce && tRank == tgtRanks) {
                if (reinforceTarget(s, who, src)) return true
                if (evacuate(s, who, src)) return true
            }
            val nTgt = selectTargets(s, who, src)
            if (nTgt == 0) return false
            val slot = if (tRank < nTgt) tRank else nTgt - 1
            val dst = tgtIdx[slot]
            val avail = s.ships[src]
            val need = tgtNeed[slot]

            // Size options are all expressed RELATIVE TO WHAT THE TARGET NEEDS, which is the
            // encoding fix that EXPERIMENTS.md 16.5/20.3 measured at +70 points on its own:
            // a fraction-of-source decode produces an under-strength fleet most of the time.
            var num = when (g[b + 2]) {
                0 -> need                            // exactly enough
                1 -> need + 2.0                      // small fixed cushion
                2 -> need * 1.25 + 1.0               // proportional cushion
                3 -> need + 0.5 * (avail - need)     // halfway to everything
                else -> avail                        // full commit
            }
            if (!sizeFloor && g[b + 2] != 0) {
                // ablation control: the defence-blind fraction encoding
                num = avail * (0.25 * (g[b + 2]))
            }
            if (num > avail) num = avail
            if (num < need) {
                if (sizeFloor) { if (need <= avail) num = need else return false }
            }
            if (num <= 0.0) return false
            decSrc = src
            decDst = dst
            decNum = num
            return true
        }

        // ---- evaluation -----------------------------------------------------------------

        /**
         * The objective. `FastSim.evaluate` is signed material + growth-weighted territory with
         * in-flight ships credited only when they can still land before maxTicks; [slotW] adds
         * the launch-slot price (N3) that nothing in the field charges.
         */
        fun evalState(s: FastSim): Double {
            var e = s.evaluate(me, gwEff, planetWeight, transitWeight)
            if (slotOn) {
                var mine = 0
                var theirs = 0
                for (i in 0 until s.n) {
                    val d = s.tDest[i]
                    if (d < 0) continue
                    if (s.tOwner[i] == me) mine++ else theirs++
                }
                e -= slotW * (mine - theirs)
            }
            return sq(e)
        }

        /** Our own policy for the rollout tail: strongest free planet, best value target, exact size. */
        fun tailAction(s: FastSim, who: Int): Boolean {
            val n = s.n
            var src = -1
            var srcShips = 2.0
            for (i in 0 until n) {
                if (s.owner[i] != who || s.tDest[i] >= 0) continue
                val v = s.ships[i]
                if (v > srcShips) { srcShips = v; src = i }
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
                if (score > bestScore) { bestScore = score; best = j; bestReq = req }
            }
            if (best < 0) return false
            decSrc = src; decDst = best; decNum = bestReq
            return true
        }

        /**
         * One rollout: [horizon] evolved genes, then a heuristic tail. The opponent is NOT
         * simulated (EXPERIMENTS.md section 4: simulating a competent opponent flattens the
         * search landscape and costs up to 52 points; the ordering across five models was
         * perfectly monotone in the wrong direction).
         */
        fun rollout(s: FastSim, rt: FastSim.Snapshot, g: IntArray): Double {
            s.restore(rt)
            evDirty = true
            var value = 0.0
            var w = 1.0
            var prev = evalState(s)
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
                        if (decodeGene(s, me, g, gene)) { mySrc = decSrc; myDst = decDst; myNum = decNum }
                        gene++
                    }
                } else if (tailAction(s, me)) {
                    mySrc = decSrc; myDst = decDst; myNum = decNum
                }
                s.stepAs(me, mySrc, myDst, myNum, -1, -1, 0.0)
                evDirty = true
                t++
                if (t % evalPeriod == 0 || t == total) {
                    val e = evalState(s)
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
                    val sgn = if (!hasOpp && hasMe) 1.0 else if (!hasMe) -1.0 else 0.0
                    if (sgn != 0.0) value += sgn * elimBonus
                    break
                }
            }
            return value
        }

        // ---- the climb -------------------------------------------------------------------

        fun beginMove(gameState: GameState, p: GameParams) {
            val s = ensureSim(gameState, p)
            s.loadState(gameState)
            val rt = root!!
            s.save(rt)
            if (haveGenome) {
                System.arraycopy(genome, GENE_SIZE, genome, 0, genomeLen - GENE_SIZE)
                randomiseGene(genome, horizon - 1)
            } else {
                for (g in 0 until horizon) randomiseGene(genome, g)
                haveGenome = true
            }
            bestScore = rollout(s, rt, genome)
            rollouts = 1
            sinceImprove = 0
        }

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
                val sc = rollout(s, rt, candidate)
                evals++
                if (sc >= best) {
                    if (sc > best) sinceImprove = 0 else sinceImprove++
                    best = sc
                    val tmp = genome; genome = candidate; candidate = tmp
                } else sinceImprove++
            }
            rollouts = evals
            bestScore = best
        }

        fun search(gameState: GameState, p: GameParams) {
            beginMove(gameState, p)
            searchUntil(deadlineNanos, fixedRollouts)
        }

        fun searchFixed(gameState: GameState, n: Int) {
            val s = sim ?: return
            s.loadState(gameState)
            val rt = root!!
            s.save(rt)
            for (g in 0 until horizon) randomiseGene(genome, g)
            var best = rollout(s, rt, genome)
            var evals = 1
            while (evals < n) {
                System.arraycopy(genome, 0, candidate, 0, genomeLen)
                mutate(candidate)
                val sc = rollout(s, rt, candidate)
                evals++
                if (sc >= best) { best = sc; val tmp = genome; genome = candidate; candidate = tmp }
            }
        }
    }
}
