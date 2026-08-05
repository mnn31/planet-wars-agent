package ours.sparring.planetwarriorv2

import games.planetwars.agents.Action
import games.planetwars.agents.DoNothingAgent
import games.planetwars.agents.PlanetWarsAgent
import games.planetwars.agents.PlanetWarsPlayer
import games.planetwars.agents.random.CarefulRandomAgent
import games.planetwars.core.GameParams
import games.planetwars.core.GameState
import games.planetwars.core.Player
import kotlin.random.Random

/*
 * Local sparring-partner port of `PlanetWarriorV2`, from
 * https://github.com/melihuustun/PWCompPlanetWarriorsV2 (public, MIT-licensed fork of the
 * planet-wars-rts framework). FOR LOCAL TESTING ONLY - used here purely as a calibration
 * opponent, never submitted to the league. League rank ~16 as "planetwarriors-agent-v2-1" -
 * intel.md B.0/B.8: "MCTS, mid-table" (this specific variant is actually a rolling-horizon
 * evolutionary agent, not MCTS - the repo also ships an MCTS agent under a different class;
 * PlanetWarriorV2 is the one this port brief names explicitly).
 *
 * Algorithm: shift-buffer evolutionary search over a fixed-length action sequence (source-rank,
 * target-rank, ship-fraction triples decoded against a forward-simulated AdvancedForwardModel),
 * scored by end-of-rollout ship differential plus a growth-rate-differential term whose weight
 * decays across three game phases (opening / midgame / endgame, the last one dropping it to
 * zero so the search stops trading material for economy it won't have time to spend). Seeds
 * its very first sequence by replaying its own DefensiveReactiveAgent11 dependency through the
 * forward model rather than starting from noise.
 *
 * Source:
 *   https://raw.githubusercontent.com/melihuustun/PWCompPlanetWarriorsV2/main/app/src/main/kotlin/games/planetwars/agents/GroupNAgents/evo/PlanetWarriorV2.kt
 * Dependencies ported alongside (same package, see their own file headers for source URLs):
 *   AdvancedForwardModel.kt, DefensiveReactiveAgent11.kt.
 * CarefulRandomAgent / DoNothingAgent are this repo's own framework classes (same names, same
 * behaviour, already present in games.planetwars.agents.{random,} - no port needed).
 *
 * Port notes (deviations from the original):
 *   - package games.planetwars.agents.GroupNAgents.evo -> ours.sparring.planetwarriorv2; class
 *     renamed PlanetWarriorV2 -> PlanetWarriorV2Agent (this repo's `*Agent` naming convention);
 *     `data class` -> plain `class` (the upstream data class has no code that relies on
 *     generated equals/hashCode/copy(), and `player`/`params` inherited from PlanetWarsPlayer
 *     make a correct generated `copy()` impossible anyway - purely a class-modifier cleanup,
 *     zero behavioural difference).
 *   - dropped the unused `SimpleEvoAgent.ScoredSolution` and `BetterRandomAgent` imports (dead
 *     imports in the original - the class defines its own nested `ScoredSolution` which shadows
 *     the import, and `BetterRandomAgent` is never referenced) - no behavioural difference.
 *   - `FinalGameStateWrapperV2`'s `getAction`/`runForwardModel`/`initialForwardModel` inlined as
 *     private members of this class instead of a separate top-level data class - the original
 *     constructs a throwaway `FinalGameStateWrapperV2` per evaluation purely to hold five
 *     constructor args and an `AdvancedForwardModel`; inlining removes that indirection without
 *     changing any formula, weight, or control-flow decision.
 *   - the source file's standalone `fun main() { ... }` smoke test (which actually instantiated
 *     a different, unported class `AdvancedEvoAgent`) was dropped; this repo's entry point is
 *     RunSparring.kt instead.
 *   - added an optional [fixedEvals] constructor parameter (default 0 = disabled, i.e.
 *     bit-for-bit upstream `timeLimitMillis`-based wall-clock behaviour). When > 0, the
 *     mutate-and-evaluate loop in getAction runs exactly that many extra evaluations instead of
 *     racing the clock - same reasoning as RheaAgent.fixedRollouts / sebba14's Mcts.fixedSims:
 *     a reproducible, CPU-load-immune budget for the tournament roster, since this agent's
 *     upstream code has no rollout-count knob at all (only a millisecond budget).
 * Every weight, threshold, and control-flow decision (the three-phase economyWeight schedule,
 * the shift-buffer + periodic-remutation search, the endgame zero-point check, the
 * "don't waste small planets" attack guard) is otherwise unchanged.
 */
class PlanetWarriorV2Agent(
    var flipAtLeastOneValue: Boolean = true,
    var probMutation: Double = 0.45,
    var sequenceLength: Int = 450,
    var nEvals: Int = 20,
    var useShiftBuffer: Boolean = true,
    var epsilon: Double = 1e-6,
    var timeLimitMillis: Long = 20,
    var opponentModel: PlanetWarsAgent = DoNothingAgent(),
    var initialModel: PlanetWarsAgent = DefensiveReactiveAgent11(),
    var secondModel: PlanetWarsAgent = CarefulRandomAgent(),
    var economyWeight: Double = 75.0,
    var economyWeight2: Double = 0.2,
    var secondPart: Double = 0.35,
    /** DEVIATION FROM UPSTREAM - see file header. 0 = disabled (original clock-based behaviour). */
    var fixedEvals: Int = 0,
) : PlanetWarsPlayer() {

    override fun getAgentType(): String {
        return "PlanetWarriorV2-$sequenceLength-$nEvals-$probMutation-$useShiftBuffer (planetwarriorv2 port)"
    }

    // neutral bug fixed by preparing the enemy agent
    override fun prepareToPlayAs(player: Player, params: GameParams, opponent: String?): String {
        super.prepareToPlayAs(player, params, opponent)
        opponentModel.prepareToPlayAs(player.opponent(), params, opponent)
        initialModel.prepareToPlayAs(player, params, opponent)
        secondModel.prepareToPlayAs(player, params, opponent)
        return getAgentType()
    }

    internal var random = Random

    var bestSolution: ScoredSolution? = null

    data class ScoredSolution(val score: Double, val solution: FloatArray)

    companion object {
        const val SHIFT_BY = 3
        private const val MIN_ACTION_SHIPS_EPS = 0.0
    }

    // ---- inlined FinalGameStateWrapperV2 (see port-notes header) --------------------------

    private fun wrapperGetAction(state: GameState, from: Float, to: Float, numShips: Float): Action {
        val myPlanets = state.planets.filter { it.owner == player && it.transporter == null }
        if (myPlanets.isEmpty()) return Action.doNothing()
        val otherPlanets = state.planets.filter { it.owner == player.opponent() || it.owner == Player.Neutral }
        if (otherPlanets.isEmpty()) return Action.doNothing()
        val source = myPlanets[(from * myPlanets.size).toInt()]
        val target = otherPlanets[(to * otherPlanets.size).toInt()]
        val shipsToSend = source.nShips * numShips
        if (shipsToSend <= MIN_ACTION_SHIPS_EPS) return Action.doNothing()
        return Action(player, source.id, target.id, shipsToSend)
    }

    private data class EvalOutcome(val score: Double, val growthRate: Double)

    private fun runForwardModel(state: GameState, seq: FloatArray): EvalOutcome {
        val fm = AdvancedForwardModel(state.deepCopy(), params)
        var ix = 0
        while (ix < seq.size && !fm.isTerminal()) {
            val from = seq[ix]
            val to = seq[ix + 1]
            val nShips = seq[ix + 2]

            val myAction = if (from == -1f || to == -1f || nShips == -1f) {
                Action.doNothing()
            } else {
                wrapperGetAction(fm.state, from, to, nShips)
            }
            val opponentAction = opponentModel.getAction(fm.state)
            fm.step(mapOf(player to myAction, player.opponent() to opponentAction))
            ix += SHIFT_BY
        }
        val score = fm.getShips(player) - fm.getShips(player.opponent())
        val growthRate = fm.getGrowthRate(player) - fm.getGrowthRate(player.opponent())
        return EvalOutcome(score, growthRate)
    }

    private fun initialForwardModel(state: GameState, model: PlanetWarsAgent, seqLength: Int): FloatArray {
        val fm = AdvancedForwardModel(state.deepCopy(), params)
        val p = FloatArray(seqLength)
        var ix = 0

        while (!fm.isTerminal() && ix < seqLength) {
            val playerAction = model.getAction(fm.state.deepCopy())
            val opponentAction = opponentModel.getAction(fm.state.deepCopy())

            val myPlanets = fm.state.planets.filter { it.owner == player && it.transporter == null }
            val otherPlanets = fm.state.planets.filter { it.owner == player.opponent() || it.owner == Player.Neutral }

            var from = 0
            var to = 0
            for (i in myPlanets.indices) {
                if (playerAction.sourcePlanetId == myPlanets[i].id) from = i
            }
            for (i in otherPlanets.indices) {
                if (playerAction.destinationPlanetId == otherPlanets[i].id) to = i
            }

            val sourcePlanet = fm.state.planets.find { it.id == playerAction.sourcePlanetId }
            val nShipsFraction = if (sourcePlanet != null && sourcePlanet.nShips > 0.0 && playerAction != Action.doNothing()) {
                (playerAction.numShips / sourcePlanet.nShips).toFloat().coerceIn(0.01f, 1.0f)
            } else {
                -1f
            }

            p[ix] = if (myPlanets.isNotEmpty()) from.toFloat() / myPlanets.size else -1f
            p[ix + 1] = if (otherPlanets.isNotEmpty()) to.toFloat() / otherPlanets.size else -1f
            p[ix + 2] = nShipsFraction
            ix += SHIFT_BY

            fm.step(mapOf(player to playerAction, player.opponent() to opponentAction))
        }
        for (i in ix until p.size) p[i] = random.nextFloat()
        return p
    }

    // ---- the search itself (unchanged from upstream) ---------------------------------------

    override fun getAction(gameState: GameState): Action {
        val startTime = System.currentTimeMillis()
        var ecoWeight: Double = economyWeight

        if (gameState.gameTick >= params.maxTicks - 200) {
            ecoWeight = 0.0
        } else if (gameState.gameTick + sequenceLength / 3 > params.maxTicks * secondPart) {
            ecoWeight = economyWeight * economyWeight2
        }

        if (bestSolution == null || !useShiftBuffer) {
            val solution = initialPoint(gameState, initialModel)
            val scores = evalSeq(gameState, solution)
            bestSolution = ScoredSolution(scores.score + ecoWeight * scores.growthRate, solution)
        } else {
            val nextSeq = shiftLeftAndRandomAppend(bestSolution!!.solution, SHIFT_BY)
            val scores = evalSeq(gameState, nextSeq)
            bestSolution = ScoredSolution(scores.score + ecoWeight * scores.growthRate, nextSeq)

            if (gameState.gameTick % 80 == 0) {
                val mut1 = initialPoint(gameState, initialModel)
                val scores1 = evalSeq(gameState, mut1)
                val mutScore1 = scores1.score + ecoWeight * scores1.growthRate
                if (mutScore1 >= bestSolution!!.score) {
                    bestSolution = ScoredSolution(mutScore1, mut1)
                }
            }

            if (gameState.gameTick >= params.maxTicks - 10 * params.transporterSpeed * 2) {
                val mut0 = zeroPoint()
                val scores0 = evalSeq(gameState, mut0)
                val mutScore0 = scores0.score + ecoWeight * scores0.growthRate
                if (mutScore0 >= bestSolution!!.score) {
                    bestSolution = ScoredSolution(mutScore0, mut0)
                }
            }
        }

        // Time-bounded (or, with fixedEvals > 0, count-bounded - see port-notes header) evolution:
        // mutate and evaluate until the budget runs out.
        var evalsDone = 0
        while (
            gameState.gameTick > gameState.planets.count { it.owner == player } * 0 &&
            (if (fixedEvals > 0) evalsDone < fixedEvals else System.currentTimeMillis() - startTime < timeLimitMillis)
        ) {
            val mut = mutate(bestSolution!!.solution, probMutation)
            val scores = evalSeq(gameState, mut)
            val mutScore = scores.score + ecoWeight * scores.growthRate
            if (mutScore >= bestSolution!!.score) {
                bestSolution = ScoredSolution(mutScore, mut)
            }
            evalsDone++
        }

        if (bestSolution!!.solution[0] == -1f || bestSolution!!.solution[1] == -1f || bestSolution!!.solution[2] == -1f) {
            return Action.doNothing()
        }

        return wrapperGetAction(gameState, bestSolution!!.solution[0], bestSolution!!.solution[1], bestSolution!!.solution[2])
    }

    private fun mutate(v: FloatArray, mutProb: Double): FloatArray {
        val n = v.size
        val x = FloatArray(n)
        var ix = random.nextInt(n)
        if (!flipAtLeastOneValue) {
            ix = -1
        }
        for (i in 0 until n) {
            if (i == ix || random.nextDouble() < mutProb * ((n.toDouble() - i.toDouble()) / n.toDouble())) {
                x[i] = random.nextFloat()
            } else {
                x[i] = v[i]
            }
        }
        return x
    }

    private fun initialPoint(gameState: GameState, model: PlanetWarsAgent): FloatArray {
        return initialForwardModel(gameState, model, sequenceLength)
    }

    private fun zeroPoint(): FloatArray {
        val p = FloatArray(sequenceLength)
        for (i in p.indices) p[i] = -1f
        return p
    }

    private fun shiftLeftAndRandomAppend(v: FloatArray, shiftBy: Int): FloatArray {
        val p = FloatArray(v.size)
        for (i in 0 until p.size - shiftBy) {
            p[i] = v[i + shiftBy]
        }
        for (i in 1 until shiftBy + 1) {
            p[p.size - i] = random.nextFloat()
        }
        return p
    }

    private fun evalSeq(state: GameState, seq: FloatArray): EvalOutcome = runForwardModel(state, seq)
}
