package ours.sparring

import games.planetwars.agents.Action
import games.planetwars.agents.PlanetWarsPlayer
import games.planetwars.core.GameState
import games.planetwars.core.Planet
import games.planetwars.core.Player
import kotlin.random.Random

/*
 * Local sparring-partner port of the LLM-evolved Python agent "GalacticArmada"
 * (rank ~18/24 on the live leaderboard, LLaMEA lineage - see intel.md B.0/live standings).
 *
 * Source (public repo, FOR LOCAL TESTING ONLY - calibration opponent, never submitted to
 * the league):
 *   https://raw.githubusercontent.com/Priwinn/planet-wars-rts/main/app/src/main/python/agents/GalacticArmada.py
 *
 * The Python game model uses the same 640x480 board / same units as our Kotlin model
 * (confirmed by GameParams defaults on both sides), so every constant below (distance
 * thresholds 12/20/30/40, ship-count thresholds 5/10/20/40/50/100, weights 0.2/0.4/0.7,
 * safety margins 1.05/1.2, target-score weights 0.7/1.8/2.5, jitter +-0.2) is copied as-is.
 *
 * Port notes (deviations from the original):
 *   - Python -> Kotlin translation: list comprehensions -> filter/map, `min(iterable, key=)`
 *     -> minByOrNull (both are "first element with the minimum key" on ties, so tie-breaking
 *     behaviour matches).
 *   - Python's `int(...)` ship-count truncation is preserved via `.toInt().toDouble()` at each
 *     call site where the original truncates, so allocation sizes match exactly (our engine's
 *     nShips is a Double, but we truncate to reproduce the original's integer ship counts).
 *   - `random.uniform(-0.2, 0.2)` -> `Random.nextDouble(-0.2, 0.2)`; not seeded (the original
 *     used the shared, unseeded Python `random` module too), so this agent is intentionally
 *     stochastic across calls, same as upstream.
 *   - The original computes `all_planets = my_planets + enemy_planets + neutral_planets` but
 *     never reads it afterwards - dropped here as genuine dead code, no behavioural effect.
 *   - The "coordinated defense" loop in the original iterates `defending_planets` but returns
 *     on the very first planet that has a positive transfer amount (despite the comment
 *     "Coordinate defense with multiple planets") - that quirk is reproduced faithfully rather
 *     than "fixed", since the port is meant to be behaviourally faithful.
 *   - `arrival_ticks` is computed only over `nearby_enemies` (not `far_enemies`), with a
 *     default of 10 ticks if there are no nearby enemies - also reproduced as-is, including
 *     the case where the only threats are far enemies (arrival_ticks stays at the default 10).
 */
class GalacticArmadaAgent : PlanetWarsPlayer() {

    private val rng = Random(System.nanoTime() xor System.identityHashCode(this).toLong())

    override fun getAction(gameState: GameState): Action {
        val myPlanets0 = gameState.planets.filter {
            it.owner == player && it.transporter == null && it.nShips > 0.0
        }
        val enemyPlanets = gameState.planets.filter { it.owner == player.opponent() }
        val neutralPlanets = gameState.planets.filter { it.owner == Player.Neutral }

        if (myPlanets0.isEmpty()) return Action.doNothing()

        // Prioritize attacking enemy planets if they exist, otherwise attack neutral planets
        val targets = if (enemyPlanets.isNotEmpty()) enemyPlanets else neutralPlanets
        if (targets.isEmpty()) return Action.doNothing()

        // Sort my planets by ship count, descending
        val myPlanets = myPlanets0.sortedByDescending { it.nShips }

        // Find weakest friendly planet to defend
        val weakestPlanet = myPlanets.minByOrNull { it.nShips + it.growthRate * 5.0 } // 5 turns of growth

        // Consolidate forces on the strongest planet if close enough, but limit distance and ship count.
        val strongestPlanet = myPlanets[0]
        for (planet in myPlanets.drop(1)) {
            if (planet.position.distance(strongestPlanet.position) < 12.0 &&
                planet.nShips > 5.0 && strongestPlanet.nShips < 100.0
            ) {
                val transferAmount = minOf(planet.nShips * 0.2, 40.0).toInt().toDouble()
                return Action(player, planet.id, strongestPlanet.id, transferAmount)
            }
        }

        // Dynamic target evaluation incorporating distance, ship strength and growth rate
        for (source in myPlanets) {
            fun targetScore(target: Planet): Double {
                val distance = source.position.distance(target.position)
                var shipStrength = target.nShips
                shipStrength *= if (target.owner == Player.Neutral) 0.7 else 1.8
                val growthRate = target.growthRate
                // Add a small random factor to break ties and explore diverse targets
                val randomFactor = rng.nextDouble(-0.2, 0.2)
                return shipStrength + distance - 2.5 * growthRate + randomFactor
            }

            val target = targets.minByOrNull { targetScore(it) } ?: continue

            // Enhanced ship allocation strategy: Send enough ships for a successful attack, plus some margin
            val distance = source.position.distance(target.position)
            val eta = distance / params.transporterSpeed
            val estimatedDefense = target.nShips + target.growthRate * eta

            // Threat assessment: Increase the safety margin if the target is an enemy planet
            val safetyMargin = if (target.owner == player.opponent()) 1.2 else 1.05

            val requiredShips = (estimatedDefense * safetyMargin).toInt().toDouble()
            val availableShips = source.nShips
            // Conserve ships: Send a smaller percentage of ships, but more effectively.
            val sendShips = minOf(availableShips, requiredShips, (availableShips * 0.7).toInt().toDouble())

            if (sendShips > 0.0) {
                return Action(player, source.id, target.id, sendShips)
            }
        }

        // Improved defense action: Only defend if the weakest planet is under threat
        if (weakestPlanet != null) {
            // Check for nearby enemy planets that could attack the weakest planet
            val nearbyEnemies = enemyPlanets.filter { it.position.distance(weakestPlanet.position) < 20.0 }

            // Consider enemies further away as well, scaled by distance
            val farEnemies = enemyPlanets.filter {
                val d = it.position.distance(weakestPlanet.position)
                d >= 20.0 && d < 40.0
            }

            val allThreateningEnemies = nearbyEnemies + farEnemies

            if (allThreateningEnemies.isNotEmpty()) {
                // Assess the threat level: if the combined fleet size of nearby enemies is
                // larger than the defense of the weakest planet, defend it.
                val enemyFleetSize = nearbyEnemies.sumOf { it.nShips } + farEnemies.sumOf { it.nShips * 0.3 }
                // Predict enemy arrival based on distance and transporter speed (nearby enemies only,
                // matching the original; defaults to 10 ticks if there are none)
                val arrivalTicks = if (nearbyEnemies.isEmpty()) {
                    10.0
                } else {
                    nearbyEnemies.minOf { weakestPlanet.position.distance(it.position) / params.transporterSpeed }
                }

                val defense = weakestPlanet.nShips + weakestPlanet.growthRate * arrivalTicks // estimate growth until arrival

                if (enemyFleetSize > defense) {
                    // Prioritize defense by checking if we can overwhelm the enemy attack from several planets at once
                    val defendingPlanets = myPlanets.filter {
                        it.id != weakestPlanet.id && it.nShips > 10.0 &&
                            it.position.distance(weakestPlanet.position) < 30.0
                    }
                    val totalAvailableShips = defendingPlanets.sumOf { minOf(it.nShips * 0.4, 40.0) }
                    if (totalAvailableShips > (enemyFleetSize - defense)) {
                        // Coordinate defense with multiple planets (original returns on the first
                        // planet with a positive transfer amount - reproduced as-is)
                        for (planet in defendingPlanets) {
                            val transferAmount = minOf(planet.nShips * 0.4, 40.0).toInt().toDouble()
                            if (transferAmount > 0.0) {
                                return Action(player, planet.id, weakestPlanet.id, transferAmount)
                            }
                        }
                    } else {
                        // Transfer ships from the strongest planet to the weakest planet
                        if (strongestPlanet.id != weakestPlanet.id && strongestPlanet.nShips > 20.0) {
                            val transferAmount = minOf(strongestPlanet.nShips * 0.2, 50.0).toInt().toDouble()
                            return Action(player, strongestPlanet.id, weakestPlanet.id, transferAmount)
                        }
                    }
                }
            }
        }

        return Action.doNothing()
    }

    override fun getAgentType(): String = "Galactic Armada (local sparring port)"
}
