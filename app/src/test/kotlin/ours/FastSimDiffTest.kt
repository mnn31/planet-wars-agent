package ours

import games.planetwars.agents.Action
import games.planetwars.core.ForwardModel
import games.planetwars.core.GameParamGenerator
import games.planetwars.core.GameState
import games.planetwars.core.GameStateFactory
import games.planetwars.core.Player
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Differential test: FastSim must reproduce the reference ForwardModel exactly.
 *
 * We drive both models in lockstep with the same randomly generated (and
 * deliberately sometimes illegal) actions and compare planet ownership, garrison
 * sizes and transporter state after every single tick.
 */
class FastSimDiffTest {

    private val tol = 1e-9

    private fun randomAction(rng: Random, player: Player, state: GameState): Action {
        // 25% of the time do nothing at all
        if (rng.nextDouble() < 0.25) return Action.doNothing()
        val n = state.planets.size
        val src = rng.nextInt(n)
        val dst = rng.nextInt(n)
        val avail = state.planets[src].nShips
        val num = when (rng.nextInt(6)) {
            0 -> 0.0                       // zero-ship transporter
            1 -> avail                     // exactly all of them
            2 -> avail * 1.5 + 1.0         // more than available -> must fail silently
            3 -> avail * 0.5
            4 -> avail * 0.25
            else -> rng.nextDouble() * (avail + 1.0)
        }
        return Action(player, src, dst, num)
    }

    private fun compare(seed: Long, t: Int, ref: ForwardModel, fast: FastSim) {
        val planets = ref.state.planets
        assertEquals(planets.size, fast.n, "planet count mismatch (seed $seed, tick $t)")
        assertEquals(ref.state.gameTick, fast.tick, "tick mismatch (seed $seed, tick $t)")
        for (i in planets.indices) {
            val p = planets[i]
            assertEquals(
                FastSim.playerCode(p.owner), fast.owner[i],
                "owner mismatch seed=$seed tick=$t planet=$i (ref=${p.owner} fast=${fast.owner[i]})"
            )
            assertTrue(
                abs(p.nShips - fast.ships[i]) < tol,
                "ships mismatch seed=$seed tick=$t planet=$i ref=${p.nShips} fast=${fast.ships[i]}"
            )
            val tr = p.transporter
            if (tr == null) {
                assertEquals(-1, fast.tDest[i], "transporter should be absent seed=$seed tick=$t planet=$i")
            } else {
                assertTrue(fast.tDest[i] >= 0, "transporter should be present seed=$seed tick=$t planet=$i")
                assertEquals(tr.destinationIndex, fast.tDest[i], "transporter dest seed=$seed tick=$t planet=$i")
                assertEquals(FastSim.playerCode(tr.owner), fast.tOwner[i], "transporter owner seed=$seed tick=$t planet=$i")
                assertTrue(
                    abs(tr.nShips - fast.tShips[i]) < tol,
                    "transporter ships seed=$seed tick=$t planet=$i ref=${tr.nShips} fast=${fast.tShips[i]}"
                )
            }
        }
        assertEquals(ref.isTerminal(), fast.isTerminal(), "terminal mismatch seed=$seed tick=$t")
    }

    @Test
    fun fastSimMatchesReferenceModel() {
        val nGames = 60
        val nTicks = 600
        var totalTicks = 0
        for (seed in 0 until nGames) {
            val params = GameParamGenerator.randomParams(seed.toLong())
            val state = GameStateFactory(params, seed = seed.toLong() * 7919 + 13).createGame()
            val ref = ForwardModel(state.deepCopy(), params)
            val fast = FastSim(state.deepCopy(), params)
            val rng = Random(seed.toLong() * 104729 + 5)

            compare(seed.toLong(), -1, ref, fast)

            for (t in 0 until nTicks) {
                if (ref.isTerminal()) break
                val a1 = randomAction(rng, Player.Player1, ref.state)
                val a2 = randomAction(rng, Player.Player2, ref.state)
                ref.step(mapOf(Player.Player1 to a1, Player.Player2 to a2))
                fast.step(
                    a1.sourcePlanetId, a1.destinationPlanetId, a1.numShips,
                    a2.sourcePlanetId, a2.destinationPlanetId, a2.numShips
                )
                compare(seed.toLong(), t, ref, fast)
                totalTicks++
            }
        }
        println("FastSim differential test: $nGames games, $totalTicks ticks compared, all identical.")
        assertTrue(totalTicks >= nGames * 500, "expected at least ${nGames * 500} compared ticks, got $totalTicks")
    }

    /**
     * The same check but driven by the state-loading path: we reload FastSim from the
     * reference GameState every tick (which is what the agent does at each real move),
     * so partially travelled transporters have their remaining travel time recomputed.
     */
    @Test
    fun fastSimReloadFromMidGameStateMatches() {
        for (seed in 0 until 20) {
            val params = GameParamGenerator.randomParams(seed.toLong() + 500)
            val state = GameStateFactory(params, seed = seed.toLong() * 31 + 3).createGame()
            val ref = ForwardModel(state.deepCopy(), params)
            val fast = FastSim(state.deepCopy(), params)
            val rng = Random(seed.toLong() * 7 + 11)

            for (t in 0 until 400) {
                if (ref.isTerminal()) break
                // reload every tick: transporters are typically mid flight here
                fast.loadState(ref.state)
                compare(seed.toLong(), t, ref, fast)
                val a1 = randomAction(rng, Player.Player1, ref.state)
                val a2 = randomAction(rng, Player.Player2, ref.state)
                ref.step(mapOf(Player.Player1 to a1, Player.Player2 to a2))
                fast.step(
                    a1.sourcePlanetId, a1.destinationPlanetId, a1.numShips,
                    a2.sourcePlanetId, a2.destinationPlanetId, a2.numShips
                )
                compare(seed.toLong(), t, ref, fast)
            }
        }
    }

    /** Snapshot / restore must round-trip exactly so rollouts can reuse one sim object. */
    @Test
    fun snapshotRestoreRoundTrips() {
        val params = GameParamGenerator.randomParams(99L)
        val state = GameStateFactory(params, seed = 1234L).createGame()
        val fast = FastSim(state, params)
        val rng = Random(4242)
        // run a while so there is interesting state
        repeat(200) {
            fast.step(rng.nextInt(fast.n), rng.nextInt(fast.n), 3.0, rng.nextInt(fast.n), rng.nextInt(fast.n), 3.0)
        }
        val snap = fast.newSnapshot()
        fast.save(snap)
        val owner0 = fast.owner.copyOf()
        val ships0 = fast.ships.copyOf()
        val dest0 = fast.tDest.copyOf()
        repeat(200) {
            fast.step(rng.nextInt(fast.n), rng.nextInt(fast.n), 5.0, rng.nextInt(fast.n), rng.nextInt(fast.n), 5.0)
        }
        fast.restore(snap)
        for (i in 0 until fast.n) {
            assertEquals(owner0[i], fast.owner[i])
            assertTrue(abs(ships0[i] - fast.ships[i]) < 1e-12)
            assertEquals(dest0[i], fast.tDest[i])
        }
    }
}
