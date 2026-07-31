package ours.sparring

import games.planetwars.agents.Action
import games.planetwars.agents.PlanetWarsPlayer
import games.planetwars.core.GameParams
import games.planetwars.core.GameState
import games.planetwars.core.Planet
import games.planetwars.core.Player

/*
 * PassivePuncherAgent - NOT a port. Our own one-ply, cheap, reactive/defensive sparring
 * opponent, written to exercise the same behavioural assumption anti-1 is suspected of
 * exploiting in everyone else (intel.md B.1/B.2): "assume the opponent is passive." This
 * agent is deliberately the opposite - it watches incoming transporters every tick and
 * reacts - so it gives our tuning loop something that punishes plans built on "the target
 * won't be reinforced" or "that planet will still be undefended when my fleet lands."
 *
 * Priorities, evaluated fresh every tick (no persistent plan/genome - purely reactive):
 *   1. Defense: for every planet we own, sum the ships of all enemy transporters currently
 *      inbound to it and find the earliest arrival. If our projected garrison at that time
 *      (current ships + growth until arrival) can't beat (incoming + buffer), reinforce from
 *      the fastest other planet that can get there - preferring one that lands before the
 *      attack, but sending from the fastest available even if it lands after (still better
 *      than abandoning the planet).
 *   2. Offense: attack from our strongest free planet. Targets are scored so that:
 *        - a target the opponent just emptied (sharp ship-count drop vs. the previous tick,
 *          detected from the retained previous GameState) gets a large priority bonus - this
 *          is the "snipe planets the opponent just emptied" behaviour;
 *        - a target with a transporter already in flight gets a smaller bonus, since the
 *          single-transporter-per-planet rule (intel.md A.6) means it cannot launch a second
 *          wave to save itself;
 *        - a target that some other free, well-stocked enemy planet could still reach before
 *          our fleet lands gets a penalty, since the opponent could reinforce it in time -
 *          this is the "prefer captures timed so the target cannot be re-reinforced" rule;
 *        - required ships are always the projected defense at arrival (with a small buffer),
 *          not a flat fraction of our fleet, so we don't overcommit.
 *   3. A launch is only ever considered if it can land at or before params.maxTicks - ships
 *      still in flight at the end of the game are worthless (intel.md A.5), so a transport
 *      that can't arrive in time is never sent, in defense or offense.
 */
class PassivePuncherAgent(
    private val defenseBufferShips: Double = 3.0,
    private val offenseBufferShips: Double = 2.0,
    private val minSourceShips: Double = 10.0,
    private val snipeDropThreshold: Double = 5.0,
) : PlanetWarsPlayer() {

    private var prevState: GameState? = null

    override fun prepareToPlayAs(player: Player, params: GameParams, opponent: String?): String {
        super.prepareToPlayAs(player, params, opponent)
        prevState = null
        return getAgentType()
    }

    override fun getAction(gameState: GameState): Action {
        val prev = prevState
        prevState = gameState.deepCopy()

        val speed = params.transporterSpeed
        val ticksLeft = (params.maxTicks - gameState.gameTick).toDouble()
        if (ticksLeft <= 0.0) return Action.doNothing()

        val myPlanets = gameState.planets.filter { it.owner == player }

        // ---- 1. Reactive defense -------------------------------------------------
        var defenseTarget: Planet? = null
        var defenseNeed = 0.0
        var defenseArrival = Double.MAX_VALUE

        for (mine in myPlanets) {
            var incoming = 0.0
            var earliestTicks = Double.MAX_VALUE
            for (p in gameState.planets) {
                val t = p.transporter ?: continue
                if (t.owner != player.opponent() || t.destinationIndex != mine.id) continue
                incoming += t.nShips
                val ticks = t.s.distance(mine.position) / speed
                if (ticks < earliestTicks) earliestTicks = ticks
            }
            if (incoming <= 0.0) continue
            val projectedGarrison = mine.nShips + mine.growthRate * earliestTicks
            val needed = incoming + defenseBufferShips - projectedGarrison
            if (needed > defenseNeed) {
                defenseTarget = mine
                defenseNeed = needed
                defenseArrival = earliestTicks
            }
        }

        if (defenseTarget != null && defenseNeed > 0.0) {
            val target = defenseTarget
            val reinforcers = myPlanets
                .filter { it.id != target.id && it.transporter == null && it.nShips > 2.0 }
                .map { src -> Triple(src, src.position.distance(target.position) / speed, src.nShips) }
                .filter { (_, ticks, _) -> ticks <= ticksLeft }

            if (reinforcers.isNotEmpty()) {
                val inTime = reinforcers.filter { it.second <= defenseArrival }
                val pool = if (inTime.isNotEmpty()) inTime else reinforcers
                val (src, _, srcShips) = pool.minBy { it.second }
                val sendAmount = minOf(srcShips, defenseNeed).coerceAtLeast(0.0)
                if (sendAmount > 0.0) {
                    return Action(player, src.id, target.id, sendAmount)
                }
            }
        }

        // ---- 2. Offense: strongest free planet attacks the best-scoring target ----
        val source = myPlanets
            .filter { it.transporter == null && it.nShips > minSourceShips }
            .maxByOrNull { it.nShips } ?: return Action.doNothing()

        val targets = gameState.planets.filter { it.owner != player }
        var bestTarget: Planet? = null
        var bestScore = Double.MAX_VALUE
        var bestRequired = 0.0

        for (target in targets) {
            val dist = source.position.distance(target.position)
            val ticks = dist / speed
            if (ticks > ticksLeft) continue // would still be in flight when the game ends

            val isEnemy = target.owner == player.opponent()
            val defense = if (isEnemy) target.nShips + target.growthRate * ticks else target.nShips
            val required = defense + offenseBufferShips

            // snipe bonus: this planet's garrison just dropped sharply (the opponent launched
            // a fleet from it last tick), so it is weak right now
            var snipeBonus = 0.0
            if (isEnemy && prev != null) {
                val prevPlanet = prev.planets.getOrNull(target.id)
                if (prevPlanet != null && prevPlanet.owner == player.opponent()) {
                    val drop = prevPlanet.nShips - target.nShips
                    if (drop > snipeDropThreshold) snipeBonus = 50.0
                }
            }

            // a busy enemy planet (transporter already in flight) cannot launch a second wave
            // to reinforce itself or a neighbour - the one-transporter-per-planet rule
            val busyBonus = if (isEnemy && target.transporter != null) 15.0 else 0.0

            // can some other free, well-stocked enemy planet still reach this target before we do?
            val reinforceable = isEnemy && gameState.planets.any { other ->
                other.id != target.id && other.owner == player.opponent() && other.transporter == null &&
                    other.nShips > 5.0 && other.position.distance(target.position) / speed <= ticks
            }
            val reinforcePenalty = if (reinforceable) 20.0 else 0.0

            val score = required + dist / 50.0 - snipeBonus - busyBonus + reinforcePenalty
            if (score < bestScore) {
                bestScore = score
                bestTarget = target
                bestRequired = required
            }
        }

        val target = bestTarget ?: return Action.doNothing()
        if (source.nShips <= bestRequired * 1.05) return Action.doNothing()
        return Action(player, source.id, target.id, minOf(source.nShips, bestRequired))
    }

    override fun getAgentType(): String = "Passive Puncher (reactive, ours)"
}
