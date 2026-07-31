package ours

import games.planetwars.agents.Action
import games.planetwars.agents.PlanetWarsPlayer
import games.planetwars.core.GameParams
import games.planetwars.core.GameState
import games.planetwars.core.Player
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
 * rollouts as fit inside [timeBudgetMillis].
 *
 * Opponent model: the greedy heuristic policy (same shape as GreedyHeuristicAgent)
 * evaluated from the flat arrays, so it costs ~2n per tick.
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
) : PlanetWarsPlayer() {

    companion object {
        /** number of distinct source ranks; the extra value encodes "wait" */
        const val SRC_RANKS = 4
        const val WAIT = SRC_RANKS
        const val SRC_VALUES = SRC_RANKS + 1
        const val TGT_RANKS = 4

        /** last entry is the special "send just enough to take it" option */
        val FRACS = doubleArrayOf(0.25, 0.5, 0.75, 1.0, -1.0)
        const val GENE_SIZE = 3
    }

    // Each agent gets its own generator. Random.Default is shared and CAS-contended,
    // which is a real throughput loss when many agents run on separate threads.
    private val rng: Random = Random(rngSeed ?: (System.nanoTime() * 6364136223846793005L + System.identityHashCode(this)))

    private var sim: FastSim? = null
    private var root: FastSim.Snapshot? = null
    private var me = FastSim.P1
    private var opp = FastSim.P2

    private val genomeLen = horizon * GENE_SIZE
    private var genome = IntArray(genomeLen)
    private var candidate = IntArray(genomeLen)
    private var bestEver = IntArray(genomeLen)
    private var bestEverScore = -Double.MAX_VALUE
    private var haveGenome = false

    // selection scratch
    private val srcIdx = IntArray(SRC_RANKS)
    private val srcVal = DoubleArray(SRC_RANKS)
    private val tgtIdx = IntArray(TGT_RANKS)
    private val tgtVal = DoubleArray(TGT_RANKS)
    private val tgtDef = DoubleArray(TGT_RANKS)

    // decoded action of the gene currently being applied
    private var decSrc = -1
    private var decDst = -1
    private var decNum = 0.0

    // opponent decoded action
    private var oppSrc = -1
    private var oppDst = -1
    private var oppNum = 0.0

    /** growth weight in force for the current move: growthFactor x ticks left after the horizon */
    private var gwEff = 0.0

    /** rollouts performed on the most recent move, and the wall clock used */
    var lastRollouts = 0
        private set
    var lastNanos = 0L
        private set

    override fun getAgentType(): String = "RHEA-$horizon x$macroTicks-${timeBudgetMillis}ms"

    override fun prepareToPlayAs(player: Player, params: GameParams, opponent: String?): String {
        super.prepareToPlayAs(player, params, opponent)
        me = FastSim.playerCode(player)
        opp = 3 - me
        sim = null
        haveGenome = false
        bestEverScore = -Double.MAX_VALUE
        return getAgentType()
    }

    override fun getAction(gameState: GameState): Action {
        val t0 = System.nanoTime()
        val deadline = t0 + (timeBudgetMillis * 1_000_000L * safetyFraction).toLong()

        val s = ensureSim(gameState)
        s.loadState(gameState)
        val rt = root!!
        s.save(rt)

        // a planet is worth the ships it will still make before the clock runs out,
        // measured from the end of the rollout; this decays to zero in the endgame
        val ticksLeftAfterHorizon = params.maxTicks - (s.tick + horizon * macroTicks + tailTicks)
        gwEff = (growthFactor * ticksLeftAfterHorizon).coerceIn(0.0, growthWeightCap)

        // shift buffer: drop the gene we are about to play, append a fresh random one
        if (haveGenome) {
            System.arraycopy(genome, GENE_SIZE, genome, 0, genomeLen - GENE_SIZE)
            randomiseGene(genome, horizon - 1)
        } else {
            for (g in 0 until horizon) randomiseGene(genome, g)
            haveGenome = true
        }

        var bestScore = rollout(s, rt, genome)
        var evals = 1
        var sinceImprove = 0
        System.arraycopy(genome, 0, bestEver, 0, genomeLen)
        bestEverScore = bestScore

        while (System.nanoTime() < deadline) {
            if (sinceImprove >= restartAfter) {
                // random restart; the incumbent is kept in bestEver
                for (g in 0 until horizon) randomiseGene(candidate, g)
                sinceImprove = 0
            } else {
                System.arraycopy(genome, 0, candidate, 0, genomeLen)
                mutate(candidate)
            }
            val sc = rollout(s, rt, candidate)
            evals++
            if (sc >= bestScore) {
                if (sc > bestScore) sinceImprove = 0 else sinceImprove++
                bestScore = sc
                val tmp = genome; genome = candidate; candidate = tmp
                if (sc > bestEverScore) {
                    bestEverScore = sc
                    System.arraycopy(genome, 0, bestEver, 0, genomeLen)
                }
            } else {
                sinceImprove++
            }
        }

        if (bestEverScore > bestScore) {
            System.arraycopy(bestEver, 0, genome, 0, genomeLen)
        }

        lastRollouts = evals
        lastNanos = System.nanoTime() - t0

        // decode the first gene against the real (root) state
        s.restore(rt)
        return if (decodeGene(s, me, genome, 0)) {
            Action(player, decSrc, decDst, decNum)
        } else {
            Action.doNothing()
        }
    }

    private fun ensureSim(gameState: GameState): FastSim {
        val cur = sim
        if (cur != null && cur.n == gameState.planets.size && sameMap(cur, gameState)) return cur
        val fresh = FastSim(gameState, params)
        sim = fresh
        root = fresh.newSnapshot()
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

    // ---- genome helpers ------------------------------------------------------

    private fun randomiseGene(g: IntArray, idx: Int) {
        val b = idx * GENE_SIZE
        g[b] = rng.nextInt(SRC_VALUES)
        g[b + 1] = rng.nextInt(TGT_RANKS)
        g[b + 2] = rng.nextInt(FRACS.size)
    }

    private fun randomiseLocus(g: IntArray, locus: Int) {
        when (locus % GENE_SIZE) {
            0 -> g[locus] = rng.nextInt(SRC_VALUES)
            1 -> g[locus] = rng.nextInt(TGT_RANKS)
            else -> g[locus] = rng.nextInt(FRACS.size)
        }
    }

    private fun mutate(g: IntArray) {
        // always change at least one locus so a candidate is never a pure copy
        val forced = rng.nextInt(genomeLen)
        randomiseLocus(g, forced)
        for (i in 0 until genomeLen) {
            if (i != forced && rng.nextDouble() < probMutation) randomiseLocus(g, i)
        }
    }

    // ---- decoding ------------------------------------------------------------

    /** Fills decSrc/decDst/decNum for gene [geneIdx]; returns false for "no action". */
    private fun decodeGene(s: FastSim, who: Int, g: IntArray, geneIdx: Int): Boolean {
        val b = geneIdx * GENE_SIZE
        val srcRank = g[b]
        if (srcRank == WAIT) return false
        val nSrc = selectSources(s, who)
        if (nSrc == 0) return false
        val src = srcIdx[if (srcRank < nSrc) srcRank else nSrc - 1]
        val nTgt = selectTargets(s, who, src)
        if (nTgt == 0) return false
        val tRank = g[b + 1]
        val slot = if (tRank < nTgt) tRank else nTgt - 1
        val dst = tgtIdx[slot]
        val avail = s.ships[src]
        val fr = FRACS[g[b + 2]]
        var num = if (fr > 0.0) {
            avail * fr
        } else {
            // "just enough": defence plus a small margin, capped at what we have
            val need = tgtDef[slot] + 1.0
            if (need >= avail) avail else need
        }
        if (num <= 0.0) return false
        if (num > avail) num = avail
        decSrc = src
        decDst = dst
        decNum = num
        return true
    }

    /** Top-[SRC_RANKS] owned planets with a free transporter, ranked by garrison size. */
    private fun selectSources(s: FastSim, who: Int): Int {
        var cnt = 0
        val n = s.n
        for (i in 0 until n) {
            if (s.owner[i] != who || s.tDest[i] >= 0) continue
            val v = s.ships[i]
            if (v <= 0.0) continue
            var pos: Int
            if (cnt < SRC_RANKS) {
                pos = cnt; cnt++
            } else {
                if (v <= srcVal[SRC_RANKS - 1]) continue
                pos = SRC_RANKS - 1
            }
            while (pos > 0 && srcVal[pos - 1] < v) {
                srcVal[pos] = srcVal[pos - 1]; srcIdx[pos] = srcIdx[pos - 1]; pos--
            }
            srcVal[pos] = v; srcIdx[pos] = i
        }
        return cnt
    }

    /**
     * Top-[TGT_RANKS] planets not owned by [who], ranked by
     * growth value per unit of (defence x travel time).
     */
    private fun selectTargets(s: FastSim, who: Int, src: Int): Int {
        var cnt = 0
        val n = s.n
        val base = src * n
        for (j in 0 until n) {
            if (j == src) continue
            val o = s.owner[j]
            if (o == who) continue
            // never launch ships that cannot land before the game ends: they are lost
            if (!s.landsInTime(src, j)) continue
            val ticks = s.arriveTicks[base + j]
            val defence = if (o == FastSim.NEUTRAL) s.ships[j] else s.ships[j] + s.growth[j] * ticks
            val v = (s.growth[j] * 1000.0 + 1.0) / ((defence + 2.0) * (ticks + 8.0))
            var pos: Int
            if (cnt < TGT_RANKS) {
                pos = cnt; cnt++
            } else {
                if (v <= tgtVal[TGT_RANKS - 1]) continue
                pos = TGT_RANKS - 1
            }
            while (pos > 0 && tgtVal[pos - 1] < v) {
                tgtVal[pos] = tgtVal[pos - 1]; tgtIdx[pos] = tgtIdx[pos - 1]; tgtDef[pos] = tgtDef[pos - 1]; pos--
            }
            tgtVal[pos] = v; tgtIdx[pos] = j; tgtDef[pos] = defence
        }
        return cnt
    }

    // ---- opponent model ------------------------------------------------------

    /** GreedyHeuristicAgent, expressed over the flat arrays. Returns false for do-nothing. */
    private fun greedyAction(s: FastSim, who: Int): Boolean {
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
     * Default policy used for our own side in the rollout tail (and as a fallback).
     * Strongest free planet, target chosen by growth value per unit of
     * (regrowth-compensated required ships x travel time), and we send exactly the
     * required ships so the source keeps the surplus as a reserve.
     * Fills decSrc/decDst/decNum. Returns false for do-nothing.
     */
    private fun tailAction(s: FastSim, who: Int): Boolean {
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

    // ---- rollout -------------------------------------------------------------

    /**
     * A rollout is: `horizon` evolved genes (one every [macroTicks] ticks), then a
     * heuristic-policy tail of [tailTicks] ticks for both players. The tail is what
     * buys deep lookahead cheaply - only the opening decisions are searched, the
     * continuation is played out by a fixed policy, MCTS-playout style.
     */
    private fun rollout(s: FastSim, rt: FastSim.Snapshot, g: IntArray): Double {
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
            } else if (tailAction(s, me)) {
                mySrc = decSrc; myDst = decDst; myNum = decNum
            }
            var os = -1
            var od = -1
            var on = 0.0
            if (useOpponentModel && t % oppPeriod == 0 && greedyAction(s, opp)) {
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
