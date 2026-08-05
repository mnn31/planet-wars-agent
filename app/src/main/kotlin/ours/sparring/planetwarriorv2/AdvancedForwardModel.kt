package ours.sparring.planetwarriorv2

import games.planetwars.agents.Action
import games.planetwars.core.GameParams
import games.planetwars.core.GameState
import games.planetwars.core.Planet
import games.planetwars.core.Player
import games.planetwars.core.Transporter

/*
 * Local sparring-partner port of `games.planetwars.core.AdvancedForwardModel` from
 * https://github.com/melihuustun/PWCompPlanetWarriorsV2 (public, MIT-licensed fork of the
 * planet-wars-rts framework), a dependency of PlanetWarriorV2 (see PlanetWarriorV2Agent.kt).
 * FOR LOCAL TESTING ONLY - used here purely as a calibration opponent, never submitted to the
 * league. League rank ~16 as "planetwarriors-agent-v2-1" - intel.md B.0/B.8.
 *
 * Source:
 *   https://raw.githubusercontent.com/melihuustun/PWCompPlanetWarriorsV2/main/app/src/main/kotlin/games/planetwars/core/AdvancedForwardModel.kt
 *
 * This is functionally identical to (a slightly earlier fork of) this repo's own
 * ours/FastSim.kt-adjacent games.planetwars.core.ForwardModel - same mechanics, same
 * conflict-resolution-via-pending-map approach - just under the upstream repo's own class name,
 * which PlanetWarriorV2's rolling-horizon search calls directly. Kept as its own class (rather
 * than swapped for our ForwardModel) so this port stays a faithful, minimally-changed copy of
 * the algorithm actually measured on the live leaderboard.
 *
 * Port notes (deviations from the original):
 *   - package games.planetwars.core -> ours.sparring.planetwarriorv2 (this repo's convention of
 *     keeping ported code out of the framework's own packages); Planet/Player/Transporter/
 *     GameState/GameParams/Action now explicit imports from games.planetwars.core /
 *     games.planetwars.agents instead of being defined in the same package.
 *   - the source file's standalone `fun main() { ... }` smoke test (which actually benchmarked
 *     the *framework's* ForwardModel, not this class - a pre-existing upstream quirk) was
 *     dropped; this repo's entry point is RunSparring.kt instead.
 * Everything else - the two-phase pending-ships resolution, neutral vs. owned planet update
 * rules, `nUpdates`/`nFailedActions`/`nActions` companion counters - is unchanged.
 */
class AdvancedForwardModel(val state: GameState, val params: GameParams) {
    companion object {
        var nUpdates = 0
        var nFailedActions = 0
        var nActions = 0
    }

    fun step(actions: Map<Player, Action>) {
        applyActions(actions)
        val pending = HashMap<Int, MutableMap<Player, Double>>()
        updateTransporters(pending)
        updatePlanets(pending)
        nUpdates += 1
        state.gameTick++
    }

    fun applyActions(actions: Map<Player, Action>) {
        for ((player, action) in actions) {
            if (action == Action.DO_NOTHING) {
                continue
            }
            val source = state.planets[action.sourcePlanetId]
            val target = state.planets[action.destinationPlanetId]
            if (source.transporter == null && source.owner == player && source.nShips >= action.numShips) {
                source.nShips -= action.numShips
                val s = source.position
                val t = target.position
                val v = (t - s).normalize() * params.transporterSpeed
                val transporter =
                    Transporter(s, v, player, action.sourcePlanetId, action.destinationPlanetId, action.numShips)
                source.transporter = transporter
                nActions += 1
            } else {
                nFailedActions += 1
            }
        }
    }

    fun isTerminal(): Boolean {
        if (state.gameTick > params.maxTicks) {
            return true
        }
        return state.planets.none { it.owner == Player.Player1 } || state.planets.none { it.owner == Player.Player2 }
    }

    fun statusString(): String {
        return "Game tick: ${state.gameTick}; Player 1: ${getShips(Player.Player1).toInt()}; Player 2: ${getShips(Player.Player2).toInt()}; Leader: ${getLeader()}"
    }

    fun getShips(player: Player): Double {
        return state.planets.filter { it.owner == player }.sumOf { it.nShips }
    }

    fun getLeader(): Player {
        val s1 = getShips(Player.Player1)
        val s2 = getShips(Player.Player2)
        if (s1 == s2) {
            return Player.Neutral
        }
        return if (s1 > s2) Player.Player1 else Player.Player2
    }

    fun getGrowthRate(player: Player): Double {
        return state.planets.filter { it.owner == player }.sumOf { it.growthRate }
    }

    fun transporterArrival(
        destination: Planet,
        transporter: Transporter,
        pending: MutableMap<Int, MutableMap<Player, Double>>
    ) {
        if (pending[destination.id] == null) {
            pending[destination.id] = mutableMapOf(Player.Player1 to 0.0, Player.Player2 to 0.0)
        }
        pending[destination.id]!![transporter.owner] = pending[destination.id]!![transporter.owner]!! + transporter.nShips
    }

    private fun updateTransporters(pending: MutableMap<Int, MutableMap<Player, Double>>) {
        for (planet in state.planets) {
            val transporter = planet.transporter
            if (transporter != null) {
                val destinationPlanet = state.planets[transporter.destinationIndex]
                if (transporter.s.distance(destinationPlanet.position) < destinationPlanet.radius) {
                    transporterArrival(destinationPlanet, transporter, pending)
                    planet.transporter = null
                } else {
                    transporter.s += transporter.v
                }
            }
        }
    }

    private fun updateNeutralPlanet(planet: Planet, pending: MutableMap<Player, Double>? = null) {
        if (pending == null) {
            return
        }
        val playerOneIncoming = pending[Player.Player1] ?: 0.0
        val playerTwoIncoming = pending[Player.Player2] ?: 0.0
        val incoming = playerOneIncoming - playerTwoIncoming
        planet.nShips -= Math.abs(incoming)
        if (planet.nShips < 0) {
            planet.owner = if (incoming > 0) Player.Player1 else Player.Player2
            planet.nShips = -planet.nShips
        }
    }

    private fun updatePlayerPlanet(planet: Planet, pending: MutableMap<Player, Double>? = null) {
        planet.nShips += planet.growthRate
        if (pending == null) {
            return
        }
        val ownIncoming = pending[planet.owner] ?: 0.0
        val opponentIncoming = pending[planet.owner.opponent()] ?: 0.0
        planet.nShips += ownIncoming - opponentIncoming
        if (planet.nShips < 0) {
            planet.owner = planet.owner.opponent()
            planet.nShips = -planet.nShips
        }
    }

    private fun updatePlanets(pending: MutableMap<Int, MutableMap<Player, Double>>) {
        for (planet in state.planets) {
            if (planet.owner == Player.Neutral) {
                updateNeutralPlanet(planet, pending[planet.id])
            } else {
                updatePlayerPlanet(planet, pending[planet.id])
            }
        }
    }
}
