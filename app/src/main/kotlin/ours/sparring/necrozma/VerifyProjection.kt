package ours.sparring.necrozma

import games.planetwars.core.GameParamGenerator
import games.planetwars.core.GameStateFactory
import games.planetwars.core.Player
import ours.FastSim
import kotlin.random.Random

/*
 * ours.sparring.necrozma.VerifyProjection
 *
 * A differential test for the flagship claim of this workstream (NECROZMA.md section 4.1): that
 * NecrozmaAgent's in-flight defence projection reports the EXACT number of ships needed to take a
 * planet, including every transporter already in the air, ownership flips on the way, the
 * growth-then-resolve ordering, and the simultaneous netting of same-tick arrivals.
 *
 * Method. Generate a random map, run it forward with random launches on both sides so that a
 * realistic tangle of fleets is in flight, then for every (source, target) pair ask the agent's
 * estimator for `need`. Verify against the engine itself (ours.FastSim, which replays the
 * reference arithmetic bit-exactly) that:
 *
 *    launching exactly `need`                     DOES take the planet,   and
 *    launching `need - MARGIN` (the projected
 *    defence itself, to the last bit)            does NOT.
 *
 * `need` carries a deliberate `+1.0` margin, matching the field's convention and
 * `RheaAgent`'s - so the second check is the sharp one. Capture requires STRICTLY more than the
 * defence, so sending exactly the projected defence must leave the planet unflipped. That pins
 * the projection to the exact threshold: one tick of error in the arrival step, one missed or
 * extra growth tick, or a same-tick netting done sequentially instead of simultaneously all move
 * the threshold and break this direction.
 *
 * Both directions matter. Only checking sufficiency would pass a wildly over-cautious estimator;
 * only checking the threshold would pass one that is systematically a hair low.
 *
 * This is a standalone main rather than a JUnit test so that it never runs inside the main
 * lineage's build.
 */

/** the capture margin NecrozmaAgent adds on top of the projected defence */
private const val MARGIN = 1.0

/**
 * How far the projected defence may sit from the engine's own capture threshold and still count
 * as exact. The projection accumulates growth as one multiply (`growthRate * ticks`) while the
 * engine accumulates it as `ticks` separate additions, so the two agree only to floating-point
 * rounding, not bit-for-bit. 1e-6 ships is nine orders of magnitude below the `+1.0` margin.
 */
private const val TOLERANCE = 1e-6

fun main() {
    var checked = 0
    var sufficientFail = 0
    var necessaryFail = 0
    var withTraffic = 0
    var maxErr = 0.0
    var maxErrWhere = "n/a"
    val firstFailures = StringBuilder()

    for (trial in 0 until 60) {
        val seed = 4242L + trial
        val params = GameParamGenerator.randomParams(seed).copy(newMapEachRun = false)
        val gs = GameStateFactory(params, seed).createGame()
        val sim = FastSim(gs, params)
        val rng = Random(seed)

        // Churn the position so there is genuine in-flight traffic: random legal launches from
        // both sides, sizes drawn to produce both successful and failed captures.
        for (t in 0 until 140) {
            fun pick(who: Int): Triple<Int, Int, Double> {
                val srcs = (0 until sim.n).filter { sim.owner[it] == who && sim.tDest[it] < 0 && sim.ships[it] > 1.0 }
                if (srcs.isEmpty()) return Triple(-1, -1, 0.0)
                val s = srcs[rng.nextInt(srcs.size)]
                val d = rng.nextInt(sim.n)
                if (d == s) return Triple(-1, -1, 0.0)
                return Triple(s, d, sim.ships[s] * (0.2 + 0.8 * rng.nextDouble()))
            }
            val (s1, d1, n1) = pick(FastSim.P1)
            val (s2, d2, n2) = pick(FastSim.P2)
            sim.step(s1, d1, n1, s2, d2, n2)
            if (sim.isTerminal()) break
        }
        if (sim.isTerminal()) continue

        for (mePlayer in listOf(Player.Player1, Player.Player2)) {
            val me = FastSim.playerCode(mePlayer)
            val agent = NecrozmaAgent(fixedRollouts = 1, warmup = false, rngSeed = 1L)
            agent.prepareToPlayAs(mePlayer, params, null)

            val snap = sim.newSnapshot()
            sim.save(snap)

            for (src in 0 until sim.n) {
                if (sim.owner[src] != me || sim.tDest[src] >= 0) continue
                for (dst in 0 until sim.n) {
                    if (dst == src) continue
                    val need = agent.probeNeedToTake(sim, me, src, dst) ?: continue
                    if (need > sim.ships[src]) continue // cannot be tested from this source
                    val arrival = sim.arriveTicks[src * sim.n + dst] + 1
                    if (arrival >= FastSim.NEVER) continue
                    checked++
                    if (agent.probeHasTraffic(dst)) withTraffic++

                    // --- sufficiency: exactly `need` must take it ---
                    val gotIt = replay(sim, snap, me, src, dst, need, arrival)
                    // --- threshold: binary-search the engine's own smallest capturing fleet and
                    //     compare it to the projected defence. This is the sharp test. ---
                    var lo = 0.0
                    var hi = need
                    repeat(60) {
                        val mid = 0.5 * (lo + hi)
                        if (replay(sim, snap, me, src, dst, mid, arrival)) hi = mid else lo = mid
                    }
                    val err = kotlin.math.abs((need - MARGIN) - hi)
                    if (err > maxErr) {
                        maxErr = err
                        maxErrWhere = "seed=$seed me=$me $src->$dst arrival=$arrival " +
                            "projectedDefence=%.9f engineThreshold=%.9f".format(need - MARGIN, hi)
                    }
                    val gotItAtDefence = err > TOLERANCE

                    if (!gotIt) {
                        sufficientFail++
                        if (firstFailures.length < 1200) {
                            firstFailures.append(
                                "  INSUFFICIENT seed=$seed me=$me $src->$dst need=%.6f arrival=$arrival\n".format(need)
                            )
                        }
                    }
                    if (gotItAtDefence) {
                        necessaryFail++
                        if (firstFailures.length < 2000) {
                            firstFailures.append(
                                "  THRESHOLD OFF by %.3e  seed=%d me=%d %d->%d arrival=%d%n"
                                    .format(err, seed, me, src, dst, arrival)
                            )
                        }
                    }
                }
            }
            sim.restore(snap)
        }
    }

    println("--- NecrozmaAgent in-flight defence projection, differential test vs FastSim ---")
    println("(source,target) pairs checked : $checked")
    println("  of which the target had in-flight traffic: $withTraffic")
    println("`need` was NOT enough to capture          : $sufficientFail")
    println("projected defence off the engine threshold by > %.0e: %d".format(TOLERANCE, necessaryFail))
    println("worst |projectedDefence - engineThreshold|  : %.3e ships".format(maxErr))
    println("  at: $maxErrWhere")
    if (firstFailures.isNotEmpty()) {
        println("first failures:")
        print(firstFailures)
    }
    println(if (sufficientFail == 0 && necessaryFail == 0) "RESULT: EXACT (green)" else "RESULT: FAILED")
}

/** Launch [num] from [src] to [dst] on a restored copy of [snap]; true if we own dst on arrival. */
private fun replay(
    sim: FastSim, snap: FastSim.Snapshot, me: Int, src: Int, dst: Int, num: Double, arrival: Int,
): Boolean {
    sim.restore(snap)
    if (num <= 0.0 || num > sim.ships[src]) { sim.restore(snap); return false }
    // step 1 carries the launch; the fleet resolves on relative step `arrival`
    for (t in 1..arrival) {
        if (t == 1) sim.stepAs(me, src, dst, num, -1, -1, 0.0)
        else sim.stepAs(me, -1, -1, 0.0, -1, -1, 0.0)
    }
    val owned = sim.owner[dst] == me
    sim.restore(snap)
    return owned
}
