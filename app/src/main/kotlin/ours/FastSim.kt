package ours

import games.planetwars.core.GameParams
import games.planetwars.core.GameState
import games.planetwars.core.Player
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Flat-array re-implementation of [games.planetwars.core.ForwardModel].
 *
 * Semantics are replicated exactly (see FastSimDiffTest):
 *   step = applyActions -> updateTransporters -> updatePlanets -> gameTick++
 *
 * Key details copied from the reference engine:
 *  - a launch only succeeds if the source planet is owned by the acting player,
 *    has no transporter in flight and has at least `numShips` ships; otherwise it
 *    silently fails.
 *  - transporter arrival is checked BEFORE the position is advanced, and arrival
 *    means `distance(transporter.s, destination.position) < destination.radius`.
 *  - owned planets gain `growthRate` EVERY tick, including the tick on which
 *    combat is resolved; neutral planets never grow.
 *  - pending arrivals are netted per planet before being applied; a negative
 *    result flips ownership and the magnitude becomes the new garrison.
 *
 * Because a transporter travels in a straight line at constant velocity from a
 * fixed source planet centre to a fixed destination planet, the number of ticks
 * to arrival only depends on the (source, destination) pair. We precompute that
 * by literally replaying the reference floating point arithmetic once per pair,
 * so the precomputation is bit-exact rather than an analytic approximation.
 */
class FastSim(gs: GameState, val params: GameParams) {

    companion object {
        const val NEUTRAL = 0
        const val P1 = 1
        const val P2 = 2

        /** sentinel for "this transporter never gets within the destination radius" */
        const val NEVER = 1 shl 29

        fun playerCode(p: Player): Int = when (p) {
            Player.Player1 -> P1
            Player.Player2 -> P2
            Player.Neutral -> NEUTRAL
        }

        fun playerOf(code: Int): Player = when (code) {
            P1 -> Player.Player1
            P2 -> Player.Player2
            else -> Player.Neutral
        }
    }

    val n: Int = gs.planets.size

    // ---- static per-map data -------------------------------------------------
    val posX = DoubleArray(n)
    val posY = DoubleArray(n)
    val radius = DoubleArray(n)
    val growth = DoubleArray(n)

    /** euclidean distance between planet centres, indexed i * n + j */
    val dist = DoubleArray(n * n)

    /** ticks between launching at i and arriving at j (0 means "arrives on the launch tick") */
    val arriveTicks = IntArray(n * n)

    /**
     * `arriveTicks[k] + 8.0` and `growth[i] * 1000.0 + 1.0`, precomputed.
     *
     * Both appear inside the per-candidate target-ranking expression
     * `(growth * 1000 + 1) / ((defence + 2) * (ticks + 8))`, and both are functions of the map
     * alone, so a rollout recomputes them tens of thousands of times per move for no reason.
     * Same operands in the same order, so the doubles are bit-identical to the inline form.
     */
    val arriveTicksPlus8 = DoubleArray(n * n)
    val growthScore = DoubleArray(n)

    // ---- dynamic state -------------------------------------------------------
    val owner = IntArray(n)
    val ships = DoubleArray(n)

    /** destination planet of the transporter parked at planet i, or -1 for none */
    val tDest = IntArray(n)
    val tOwner = IntArray(n)
    val tShips = DoubleArray(n)

    /** ticks remaining before the arrival check succeeds; 0 means it arrives this tick */
    val tRemain = IntArray(n)

    var tick: Int = 0

    // ---- per-step scratch (no allocation in the hot loop) --------------------
    private val pend1 = DoubleArray(n)
    private val pend2 = DoubleArray(n)
    private val pendDirty = BooleanArray(n)
    private val dirtyList = IntArray(n)

    /**
     * Number of planets currently owned by P1 / P2, maintained incrementally.
     *
     * `owner` is only ever written in three places - [loadState], [restore] and the combat
     * pass of [step] - so keeping the two counts up to date costs nothing on the hot path
     * (a flip is rare and already branches) and makes [isTerminal] O(1) instead of an O(n)
     * scan on every simulated tick. Purely bookkeeping: no arithmetic, no ordering and no
     * RNG consumption differs from the scan it replaces.
     */
    private var cnt1 = 0
    private var cnt2 = 0

    /**
     * The indices of the planets that are NOT neutral, and how many there are.
     *
     * A planet's owner is only ever set to P1 or P2 - nothing in this engine ever hands a
     * planet back to NEUTRAL - so once a planet leaves the neutral pool it stays out of it,
     * and this list only ever grows within a game. That makes the per-tick growth pass a flat
     * walk over the owned planets instead of an owner test on all `n`, which is the hottest
     * loop in the whole search. Ordering is irrelevant: each planet's growth update depends
     * only on that planet, so the doubles produced are bit-identical to the index-order scan.
     */
    private val ownedIdx = IntArray(n)
    private var nOwned = 0

    init {
        val speed = params.transporterSpeed
        for (i in 0 until n) {
            val p = gs.planets[i]
            posX[i] = p.position.x
            posY[i] = p.position.y
            radius[i] = p.radius
            growth[i] = p.growthRate
            growthScore[i] = p.growthRate * 1000.0 + 1.0
        }
        for (i in 0 until n) {
            for (j in 0 until n) {
                val dx = posX[j] - posX[i]
                val dy = posY[j] - posY[i]
                val m = sqrt(dx * dx + dy * dy)
                dist[i * n + j] = m
                // exactly mirror Vec2d: v = (t - s).normalize() * speed
                var vx = 0.0
                var vy = 0.0
                if (m > 0.0) {
                    val inv = 1.0 / m
                    vx = (dx * inv) * speed
                    vy = (dy * inv) * speed
                }
                val at = ticksToArrive(posX[i], posY[i], vx, vy, j, m)
                arriveTicks[i * n + j] = at
                arriveTicksPlus8[i * n + j] = at + 8.0
            }
        }
        loadState(gs)
    }

    /** Replays the reference movement loop to find the arrival tick from (sx, sy). */
    private fun ticksToArrive(sx0: Double, sy0: Double, vx: Double, vy: Double, dest: Int, roughDist: Double): Int {
        var sx = sx0
        var sy = sy0
        val tx = posX[dest]
        val ty = posY[dest]
        val r = radius[dest]
        val speed = params.transporterSpeed
        val limit = if (speed > 0.0) (4.0 * roughDist / speed).toInt() + 64 else 64
        var k = 0
        while (k <= limit) {
            val ex = sx - tx
            val ey = sy - ty
            if (sqrt(ex * ex + ey * ey) < r) return k
            sx += vx
            sy += vy
            k++
        }
        return NEVER
    }

    /** Copies the mutable part of a [GameState] into this sim. Static map data must already match. */
    fun loadState(gs: GameState) {
        tick = gs.gameTick
        var c1 = 0
        var c2 = 0
        var no = 0
        for (i in 0 until n) {
            val p = gs.planets[i]
            val oc = playerCode(p.owner)
            owner[i] = oc
            if (oc != NEUTRAL) {
                ownedIdx[no++] = i
                if (oc == P1) c1++ else c2++
            }
            ships[i] = p.nShips
            val t = p.transporter
            if (t == null) {
                tDest[i] = -1
                tShips[i] = 0.0
                tOwner[i] = 0
                tRemain[i] = 0
            } else {
                tDest[i] = t.destinationIndex
                tOwner[i] = playerCode(t.owner)
                tShips[i] = t.nShips
                // A transporter may already be part way along its route: replay from where it is.
                tRemain[i] = ticksToArrive(
                    t.s.x, t.s.y, t.v.x, t.v.y, t.destinationIndex,
                    dist[i * n + t.destinationIndex]
                )
            }
            pend1[i] = 0.0
            pend2[i] = 0.0
            pendDirty[i] = false
        }
        cnt1 = c1
        cnt2 = c2
        nOwned = no
    }

    // ---- snapshots for rollouts ---------------------------------------------

    class Snapshot(n: Int) {
        val owner = IntArray(n)
        val ships = DoubleArray(n)
        val tDest = IntArray(n)
        val tOwner = IntArray(n)
        val tShips = DoubleArray(n)
        val tRemain = IntArray(n)
        var tick = 0
        /** planet counts and owned-planet index list that go with [owner]; see FastSim.cnt1 */
        var cnt1 = 0
        var cnt2 = 0
        val ownedIdx = IntArray(n)
        var nOwned = 0
    }

    fun newSnapshot() = Snapshot(n)

    fun save(s: Snapshot) {
        System.arraycopy(owner, 0, s.owner, 0, n)
        System.arraycopy(ships, 0, s.ships, 0, n)
        System.arraycopy(tDest, 0, s.tDest, 0, n)
        System.arraycopy(tOwner, 0, s.tOwner, 0, n)
        System.arraycopy(tShips, 0, s.tShips, 0, n)
        System.arraycopy(tRemain, 0, s.tRemain, 0, n)
        s.tick = tick
        s.cnt1 = cnt1
        s.cnt2 = cnt2
        System.arraycopy(ownedIdx, 0, s.ownedIdx, 0, nOwned)
        s.nOwned = nOwned
    }

    fun restore(s: Snapshot) {
        System.arraycopy(s.owner, 0, owner, 0, n)
        System.arraycopy(s.ships, 0, ships, 0, n)
        System.arraycopy(s.tDest, 0, tDest, 0, n)
        System.arraycopy(s.tOwner, 0, tOwner, 0, n)
        System.arraycopy(s.tShips, 0, tShips, 0, n)
        System.arraycopy(s.tRemain, 0, tRemain, 0, n)
        tick = s.tick
        cnt1 = s.cnt1
        cnt2 = s.cnt2
        System.arraycopy(s.ownedIdx, 0, ownedIdx, 0, s.nOwned)
        nOwned = s.nOwned
    }

    // ---- the forward model ---------------------------------------------------

    /**
     * One simultaneous-move tick. A source index < 0 means "do nothing".
     * Actions that are not legal fail silently, exactly as in the reference engine.
     */
    fun step(src1: Int, dst1: Int, num1: Double, src2: Int, dst2: Int, num2: Double) {
        applyAction(P1, src1, dst1, num1)
        applyAction(P2, src2, dst2, num2)

        // --- updateTransporters: arrival is tested before the move ---
        var nDirty = 0
        for (i in 0 until n) {
            val d = tDest[i]
            if (d >= 0) {
                if (tRemain[i] == 0) {
                    if (!pendDirty[d]) {
                        pendDirty[d] = true
                        dirtyList[nDirty++] = d
                    }
                    if (tOwner[i] == P1) pend1[d] += tShips[i] else pend2[d] += tShips[i]
                    tDest[i] = -1
                } else {
                    tRemain[i]--
                }
            }
        }

        // --- updatePlanets ---
        //
        // Split into "growth for everyone" + "combat on the handful of planets that actually
        // received a fleet". Planets are independent of each other here, and for a planet that
        // did receive ships the two passes evaluate exactly the reference sequence
        // `s = ships + growth; s = s + net; ships = s`, so every double is bit-identical to the
        // single fused loop this replaces. What it buys: the O(n) pass loses both the owner test
        // and the `pendDirty` test, and ownership changes are localised to the combat pass, which
        // is what lets [cnt1] / [ownedIdx] be maintained incrementally.
        var no = nOwned
        for (k in 0 until no) {
            val i = ownedIdx[k]
            ships[i] = ships[i] + growth[i]
        }

        for (k in 0 until nDirty) {
            val d = dirtyList[k]
            val o = owner[d]
            if (o == NEUTRAL) {
                val incoming = pend1[d] - pend2[d]
                var s = ships[d] - abs(incoming)
                if (s < 0) {
                    val w = if (incoming > 0) P1 else P2
                    owner[d] = w
                    if (w == P1) cnt1++ else cnt2++
                    ownedIdx[no++] = d
                    s = -s
                }
                ships[d] = s
            } else {
                var s = ships[d] + (if (o == P1) pend1[d] - pend2[d] else pend2[d] - pend1[d])
                if (s < 0) {
                    owner[d] = 3 - o
                    if (o == P1) { cnt1--; cnt2++ } else { cnt2--; cnt1++ }
                    s = -s
                }
                ships[d] = s
            }
            pendDirty[d] = false
            pend1[d] = 0.0
            pend2[d] = 0.0
        }
        nOwned = no
        tick++
    }

    /**
     * Same as [step] but with the actions labelled by who is acting rather than by
     * argument position - [step] takes (player1action, player2action) positionally,
     * which is very easy to get wrong when the agent is playing as Player2.
     */
    fun stepAs(actor: Int, aSrc: Int, aDst: Int, aNum: Double, oSrc: Int, oDst: Int, oNum: Double) {
        if (actor == P1) step(aSrc, aDst, aNum, oSrc, oDst, oNum)
        else step(oSrc, oDst, oNum, aSrc, aDst, aNum)
    }

    private fun applyAction(p: Int, src: Int, dst: Int, num: Double) {
        if (src < 0 || dst < 0) return
        if (tDest[src] == -1 && owner[src] == p && ships[src] >= num) {
            ships[src] -= num
            tDest[src] = dst
            tOwner[src] = p
            tShips[src] = num
            tRemain[src] = arriveTicks[src * n + dst]
        }
    }

    fun isTerminal(): Boolean {
        if (tick > params.maxTicks) return true
        return cnt1 == 0 || cnt2 == 0
    }

    /** Planets owned by [p], maintained incrementally (same value as [planetCount]). */
    fun planetCountFast(p: Int): Int = if (p == P1) cnt1 else if (p == P2) cnt2 else n - cnt1 - cnt2

    // ---- scoring helpers -----------------------------------------------------

    /** Garrison ships only, matching ForwardModel.getShips (in-transit ships do NOT count). */
    fun garrison(p: Int): Double {
        var s = 0.0
        for (i in 0 until n) if (owner[i] == p) s += ships[i]
        return s
    }

    /** Garrison plus the ships this player currently has in flight. */
    fun totalShips(p: Int): Double {
        var s = 0.0
        for (i in 0 until n) {
            if (owner[i] == p) s += ships[i]
            if (tDest[i] >= 0 && tOwner[i] == p) s += tShips[i]
        }
        return s
    }

    fun planetCount(p: Int): Int {
        var c = 0
        for (i in 0 until n) if (owner[i] == p) c++
        return c
    }

    fun growthOwned(p: Int): Double {
        var g = 0.0
        for (i in 0 until n) if (owner[i] == p) g += growth[i]
        return g
    }

    /**
     * Heuristic value of the position from the point of view of player [p].
     *
     * Planet control is weighted by growth rate, which is the real long run asset.
     * In-flight ships are credited because they land eventually - EXCEPT when they
     * cannot land before maxTicks, since only planet garrisons count at the end of
     * the game and anything still in transit is simply lost.
     */
    fun evaluate(p: Int, growthWeight: Double, planetWeight: Double = 0.0, transitWeight: Double = 1.0): Double =
        evaluate(p, growthWeight, planetWeight, transitWeight, 1.0)

    /**
     * [evaluate] with the opponent's ships weighted by [oppShipWeight] instead of by 1.
     *
     * With `oppShipWeight = 1.0` this is bit-identical to the four-argument overload (`1.0 * x`
     * is exact in IEEE-754 and the summation order is unchanged), which is what keeps every
     * configuration in EXPERIMENTS.md reproducible.
     *
     * Why the knob exists: with symmetric weights a 1-for-1 ship trade that does NOT flip a
     * planet is worth exactly zero, so the search is indifferent between an attack that captures
     * and an attack that merely kills. `oppShipWeight < 1` makes our own ships strictly more
     * valuable than theirs, so an exchange only pays when it buys territory. See section 24.
     */
    fun evaluate(
        p: Int, growthWeight: Double, planetWeight: Double, transitWeight: Double, oppShipWeight: Double
    ): Double {
        val opp = 3 - p
        val lastUsefulTick = params.maxTicks
        val oppTransit = oppShipWeight * transitWeight
        var s = 0.0
        for (i in 0 until n) {
            val o = owner[i]
            if (o == p) s += ships[i] + growthWeight * growth[i] + planetWeight
            else if (o == opp) s -= oppShipWeight * ships[i] + growthWeight * growth[i] + planetWeight
            val d = tDest[i]
            if (d >= 0 && tick + tRemain[i] <= lastUsefulTick) {
                if (tOwner[i] == p) s += transitWeight * tShips[i]
                else if (tOwner[i] == opp) s -= oppTransit * tShips[i]
            }
        }
        return s
    }

    /**
     * The **ownership-structure** part of [evaluate] alone: signed
     * `growthWeight x growth + planetWeight` summed over owned planets, with ships excluded.
     *
     * This is the quantity that only moves when a planet changes hands, i.e. the growth capacity
     * a position commands rather than the material standing on it. Used by the terminal-ownership
     * term of a rollout (`termTerrW`, section 24).
     */
    fun evaluateTerritory(p: Int, growthWeight: Double, planetWeight: Double): Double {
        val opp = 3 - p
        var s = 0.0
        for (i in 0 until n) {
            val o = owner[i]
            if (o == p) s += growthWeight * growth[i] + planetWeight
            else if (o == opp) s -= growthWeight * growth[i] + planetWeight
        }
        return s
    }

    /**
     * [evaluate] split into its four additive components, for forensics only.
     *
     *   out[0] = our ships   (garrison + credited in-flight)
     *   out[1] = their ships (garrison + credited in-flight)
     *   out[2] = our territory   (growthWeight x growth + planetWeight, summed over owned planets)
     *   out[3] = their territory
     *
     * By construction `evaluate(...) == out[0] - out[1] + out[2] - out[3]`. The point of the
     * split is that **out[2] and out[3] can only change when a planet changes owner**, whereas
     * out[0]/out[1] move on every tick from growth and on every arrival from combat. So the
     * territory pair is exactly the "conquest" part of a rollout's value and the ship pair is
     * exactly the "material/attrition" part. Nothing in the hot search path calls this.
     */
    fun evaluateParts(
        p: Int, growthWeight: Double, planetWeight: Double, transitWeight: Double, out: DoubleArray
    ) {
        val opp = 3 - p
        val lastUsefulTick = params.maxTicks
        var myShips = 0.0
        var oppShips = 0.0
        var myTerr = 0.0
        var oppTerr = 0.0
        for (i in 0 until n) {
            val o = owner[i]
            if (o == p) {
                myShips += ships[i]; myTerr += growthWeight * growth[i] + planetWeight
            } else if (o == opp) {
                oppShips += ships[i]; oppTerr += growthWeight * growth[i] + planetWeight
            }
            val d = tDest[i]
            if (d >= 0 && tick + tRemain[i] <= lastUsefulTick) {
                if (tOwner[i] == p) myShips += transitWeight * tShips[i]
                else if (tOwner[i] == opp) oppShips += transitWeight * tShips[i]
            }
        }
        out[0] = myShips; out[1] = oppShips; out[2] = myTerr; out[3] = oppTerr
    }

    /** True if a transporter launched now from [src] to [dst] would still land before the game ends. */
    fun landsInTime(src: Int, dst: Int): Boolean {
        val a = arriveTicks[src * n + dst]
        return a < NEVER && tick + a <= params.maxTicks
    }
}
