package ours.sparring.planetwarriorv2

import games.planetwars.agents.Action
import games.planetwars.agents.PlanetWarsPlayer
import games.planetwars.core.GameParams
import games.planetwars.core.GameState
import games.planetwars.core.Planet
import games.planetwars.core.Player
import kotlin.math.abs
import kotlin.math.max

/*
 * Local sparring-partner port of `DefensiveReactiveAgent11` (v1.1), a dependency of
 * PlanetWarriorV2 (its default `initialModel`, see PlanetWarriorV2Agent.kt) - not used directly
 * in the tournament roster, only as an internal building block, same provenance as
 * AdvancedForwardModel.kt in this package (see its header for the source URL / licensing note).
 *
 * Source:
 *   https://raw.githubusercontent.com/melihuustun/PWCompPlanetWarriorsV2/main/app/src/main/kotlin/games/planetwars/agents/GroupNAgents/DefensiveReactiveAgent/DefensiveReactiveAgent-v1.1.kt
 *
 * Port notes (deviations from the original):
 *   - package games.planetwars.agents.GroupNAgents.DefensiveReactiveAgent ->
 *     ours.sparring.planetwarriorv2; `import games.planetwars.core.*` / `kotlin.math.*`
 *     replaced with explicit imports (Planet/Player/GameState/GameParams, abs/max) to match this
 *     file's lint rules - no behavioural difference.
 *   - the source file's standalone `fun main() { ... }` smoke test was dropped (this repo's
 *     entry point is RunSparring.kt instead).
 * Everything else - the heuristic weights, the incoming-ships-info bookkeeping, defend-then-
 * attack decision order - is unchanged.
 */
class DefensiveReactiveAgent11 : PlanetWarsPlayer() {

    private var distances: Array<DoubleArray>? = null

    private val TOP_SOURCE_RATIO: Double = 0.2
    private val DEFENCE_GROWTH_RATE: Double = 0.7
    private val NEUTRAL_DISTANCE_WEIGHT: Double = 0.8
    private val ENEMY_DISTANCE_WEIGHT: Double = 0.4
    private val SMALL_SOURCE_TICK_DIVISOR: Double = 5.0

    private data class IncomingShipsInfo(
        var netShips: Double = 0.0,
        val attackingPlanetIds: MutableList<Int> = mutableListOf()
    )

    override fun prepareToPlayAs(player: Player, params: GameParams, opponent: String?): String {
        distances = null
        return super.prepareToPlayAs(player, params, opponent)
    }

    private fun defineDistances(gameState: GameState) {
        val newDistances = Array(gameState.planets.size) { DoubleArray(gameState.planets.size) }
        for (p in gameState.planets) {
            for (q in gameState.planets) {
                if (newDistances[p.id][q.id] != 0.0) continue
                if (p.id == q.id) {
                    newDistances[p.id][q.id] = 0.0
                    newDistances[q.id][p.id] = 0.0
                } else {
                    newDistances[p.id][q.id] = p.position.distance(q.position)
                    newDistances[q.id][p.id] = newDistances[p.id][q.id]
                }
            }
        }
        distances = newDistances
    }

    private fun getDist(source: Planet, target: Planet): Double {
        return distances!![source.id][target.id]
    }

    override fun getAction(gameState: GameState): Action {
        val myPlanets = ArrayList<Planet>(gameState.planets.size)
        val mySourcePlanets = ArrayList<Planet>(gameState.planets.size)
        val myAttackingPlanets = ArrayList<Planet>(gameState.planets.size)
        val enemyPlanets = ArrayList<Planet>(gameState.planets.size)
        val attackingEnemyPlanets = ArrayList<Planet>(gameState.planets.size)

        for (p in gameState.planets) {
            if (p.owner == player) {
                myPlanets.add(p)
                if (p.transporter == null) {
                    mySourcePlanets.add(p)
                } else {
                    myAttackingPlanets.add(p)
                }
            } else {
                enemyPlanets.add(p)
                if (p.transporter != null) {
                    attackingEnemyPlanets.add(p)
                }
            }
        }

        if (distances == null || distances!!.size != gameState.planets.size) {
            defineDistances(gameState)
        }

        if (mySourcePlanets.isEmpty()) {
            return Action.doNothing()
        }

        val planetInfo =
            gameState.planets.associateBy(keySelector = { it.id }, valueTransform = { IncomingShipsInfo() })
                .toMutableMap()

        for (p in myAttackingPlanets) {
            val t = p.transporter ?: continue
            val destination = t.destinationIndex
            if (planetInfo.containsKey(destination)) {
                planetInfo[destination]!!.netShips += t.nShips
                planetInfo[destination]!!.attackingPlanetIds.add(p.id)
            }
        }

        for (p in attackingEnemyPlanets) {
            val t = p.transporter ?: continue
            val destination = t.destinationIndex
            if (planetInfo.containsKey(destination)) {
                planetInfo[destination]!!.netShips -= t.nShips
                planetInfo[destination]!!.attackingPlanetIds.add(p.id)
            }
        }

        for (planet in enemyPlanets) {
            if (!planetInfo.getOrElse(planet.id) { IncomingShipsInfo() }.attackingPlanetIds.isEmpty()) {
                if (planet.owner != Player.Neutral) {
                    planetInfo[planet.id]!!.netShips -= (determineShipsGenerated(gameState, planet, planetInfo))
                }
            }
        }
        val defendAction = defendStrategy(myPlanets, planetInfo, gameState, mySourcePlanets)
        if (defendAction != null) {
            return defendAction
        }
        return attackPlanetStrategy(enemyPlanets, gameState, planetInfo, mySourcePlanets)
    }

    private fun defendStrategy(myPlanets: List<Planet>, planetInfo: MutableMap<Int, IncomingShipsInfo>, gameState: GameState, mySourcePlanets: List<Planet>): Action? {
        for (planet in myPlanets) {
            var incomingNet = planet.nShips + planetInfo.getOrElse(planet.id) { IncomingShipsInfo() }.netShips

            if (planetInfo.getOrElse(planet.id) { IncomingShipsInfo() }.attackingPlanetIds.isNotEmpty()) {
                val shipsGenerated = determineShipsGenerated(gameState, planet, planetInfo)
                incomingNet += shipsGenerated
                planetInfo[planet.id]!!.netShips += shipsGenerated
            }

            if (incomingNet > 0) continue

            val needed = abs(incomingNet) + 1.0
            val source = getDefendSource(planet, mySourcePlanets, planetInfo)
            if (source == null) {
                continue
            }
            return Action(player, source.id, planet.id, getShipsToSend(needed, source))
        }
        return null
    }

    private fun getDefendSource(target: Planet, sourceList: List<Planet>, planetInfo: MutableMap<Int, IncomingShipsInfo>): Planet? {
        var source: Planet? = null
        var score = Double.MAX_VALUE
        for (s in sourceList) {
            if (s.id == target.id || s.transporter != null) continue
            val incomingNet = planetInfo.getOrElse(s.id) { IncomingShipsInfo() }.netShips
            val netShips = s.nShips + incomingNet
            if (netShips <= 0 || s.growthRate <= 0.0) continue
            val sscore: Double = getSourceHeuristicValue(s, target, netShips)
            if (sscore < score) {
                score = sscore
                source = s
            }
        }
        return source
    }

    private fun getSourceHeuristicValue(source: Planet, target: Planet, netShips: Double): Double {
        val d = getDist(source, target)
        return d / (netShips * (source.growthRate * DEFENCE_GROWTH_RATE))
    }

    private fun attackPlanetStrategy(enemyPlanets: List<Planet>, gameState: GameState, planetInfo: MutableMap<Int, IncomingShipsInfo>, mySourcePlanets: List<Planet>): Action {
        val planetsToAttack = enemyPlanets.filter {
            val targetNet = planetInfo.getOrElse(it.id) { IncomingShipsInfo() }.netShips - it.nShips
            targetNet <= 0
        }

        if (planetsToAttack.isEmpty()) {
            return Action.doNothing()
        }

        val optimalSources: List<Planet> =
            mySourcePlanets.sortedByDescending { it.nShips }.take(max(1, ((mySourcePlanets.size * TOP_SOURCE_RATIO).toInt() + 1)))

        var act = attackPlanetWithSource(planetsToAttack, optimalSources, planetInfo)
        val source = gameState.planets.get(act.sourcePlanetId)
        if (act.numShips == source.nShips / 2) {
            if (source.nShips <= (source.growthRate * (params.maxTicks / SMALL_SOURCE_TICK_DIVISOR))) {
                act = Action.doNothing()
            }
        }
        return act
    }

    private fun attackPlanetWithSource(targetList: List<Planet>, sourceList: List<Planet>, planetInfo: MutableMap<Int, IncomingShipsInfo>): Action {
        var source: Planet = sourceList[0]
        var target: Planet = targetList[0]
        var bestScore = Double.MAX_VALUE

        for (s in sourceList) {
            if (s.transporter != null) continue
            for (t in targetList) {
                val incomingNet = planetInfo.getOrElse(t.id) { IncomingShipsInfo() }.netShips - t.nShips
                val checkDist = getDist(s, t)

                val tScore = getHeuristicValue(incomingNet, checkDist, t)
                val sScore = checkDist / s.nShips
                val combinedScore = tScore + (sScore * 0.5)
                if (combinedScore < bestScore) {
                    source = s
                    target = t
                    bestScore = combinedScore
                }
            }
        }
        return Action(player, source.id, target.id, getShipsToSend(target.nShips - planetInfo.getOrElse(target.id) { IncomingShipsInfo() }.netShips + 1.0, source))
    }

    private fun getShipsToSend(needed: Double, source: Planet): Double {
        if (source.nShips >= needed) {
            return needed
        }
        return source.nShips / 2
    }

    private fun getHeuristicValue(netShips: Double, distance: Double, target: Planet): Double {
        return if (target.owner == Player.Neutral) {
            (netShips + (distance * NEUTRAL_DISTANCE_WEIGHT)) / (target.growthRate + 1)
        } else {
            netShips + (distance * ENEMY_DISTANCE_WEIGHT)
        }
    }

    private fun getTravelTime(gameState: GameState, source: Int, target: Planet): Double {
        return (gameState.planets[source].transporter!!.s.distance(target.position)) / params.transporterSpeed
    }

    private fun determineShipsGenerated(gameState: GameState, source: Planet, planetInfo: MutableMap<Int, IncomingShipsInfo>): Double {
        val info = planetInfo.getOrElse(source.id) { IncomingShipsInfo() }
        if (info.attackingPlanetIds.isEmpty()) return 0.0
        if (info.attackingPlanetIds.size == 1) return getTravelTime(gameState, info.attackingPlanetIds[0], source) * source.growthRate
        val events = info.attackingPlanetIds.map { attackerId ->
            val attacker = gameState.planets[attackerId]
            val t = getTravelTime(gameState, attackerId, source)

            val shipChange = if (attacker.owner == player) {
                attacker.transporter!!.nShips
            } else {
                -attacker.transporter!!.nShips
            }

            Pair(t, shipChange)
        }.sortedBy { it.first }

        var nShipsStore = source.nShips
        var lastTime = 0.0
        for ((t, x) in events) {
            val newTime = t - lastTime
            nShipsStore += newTime * source.growthRate
            nShipsStore += x

            if (nShipsStore <= 0) {
                return t * source.growthRate
            }
            lastTime = t
        }
        return lastTime * source.growthRate
    }

    override fun getAgentType(): String {
        return "Defensive Reactive Agent 1.1 (planetwarriorv2 port dependency)"
    }
}
