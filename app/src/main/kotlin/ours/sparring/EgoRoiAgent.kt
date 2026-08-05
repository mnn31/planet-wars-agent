package ours.sparring

import games.planetwars.agents.Action
import games.planetwars.agents.PlanetWarsPlayer
import games.planetwars.core.GameParams
import games.planetwars.core.GameState
import games.planetwars.core.Player

/*
 * ours.sparring.EgoRoiAgent
 *
 * NOT a port - this is a from-scratch reimplementation of the HEURISTIC LAYER ONLY of
 * `egocentric-gnn-master` (rank 5 on the live leaderboard, intel.md B.4(b), repo
 * https://github.com/josephsarafidis/planet-wars-rts-submition @ de38a7a - public). That agent
 * is a MaskablePPO net with a hand-written "OPPORTUNISTIC SNIPER" heuristic that runs FIRST and
 * returns immediately whenever it finds a target with ROI > 1.0 - the net is only a fallback.
 * Per the task brief, only that sniper heuristic is reimplemented here (~100 lines, no net),
 * from the description in intel.md B.4(b) - the net's source was not read/ported.
 *
 * Reimplemented rules (intel.md B.4(b), quoted in the field comments below):
 *   roi = (target.growthRate x 5000) / (requiredShips x eta), x1.5 for neutrals
 *   requiredShips = int(target.nShips + incomingEnemy + growthRate x eta) + 2
 *   fires when roi > 1.0
 *   minimum_safe_garrison (reserve kept on a planet used as a source) = incomingEnemyToSource + 3
 *   one planet acts per tick (inherent to this engine's Action - always at most one attack/tick)
 *   50-tick cooldown per planet after it is used as an attack source (the task brief specifies
 *   50 ticks flat for this reimplementation; upstream's own cooldown is asymmetric - 50 ticks
 *   after a net-chosen move but only 5 after a heuristic snipe - since we only ever reimplement
 *   the snipe path here, 50 is the deliberately conservative, documented choice)
 *
 * Known weaknesses carried over from the source description (intel.md B.4(b)), reproduced
 * faithfully rather than fixed, since the point of this sparring partner is to be a realistic
 * calibration opponent with the SAME blind spots as the real rank-5 agent:
 *   - never reinforces or defends its own planets (targets are drawn only from
 *     `owner != player`) - a threatened planet can only be saved by its standing garrison.
 *   - skips any target that already has a friendly (this agent's own) fleet inbound, so it can
 *     never stack two waves on one planet.
 *   - `int(...)` truncation on the ship-count buffer plus a flat `+2` means capture sizing is
 *     systematically thin against fractional-ship growth, same as upstream.
 *
 * Deviations from the description (things intel.md does not fully specify, so a reasonable
 * choice had to be made and is documented here rather than silently guessed):
 *   - `eta` (travel ticks) is computed as `distance / transporterSpeed` (continuous, not
 *     ceil()'d to a whole tick) - matches the arithmetic style of the quoted ROI formula, which
 *     divides by `eta` directly rather than an integer tick count.
 *   - when no ROI > 1.0 target exists anywhere, the agent does nothing (upstream falls back to
 *     the PPO net in that case; there is no net here per the port brief, so DO_NOTHING is the
 *     faithful substitute for "the heuristic layer had nothing to offer").
 *   - among all (source, target) pairs with roi > 1.0, this reimplementation fires the single
 *     GLOBAL BEST one per tick (highest roi, ties broken by whichever is scanned first) rather
 *     than a specific "active planet, sorted by distance" traversal order, since the "one active
 *     planet per tick, distance-sorted" mechanism in the real agent exists to interleave with
 *     the (unported) net's own action, not to change which capture is judged best.
 */
class EgoRoiAgent(
    private val roiThreshold: Double = 1.0,
    private val cooldownTicks: Int = 50,
    private val minSourceShips: Double = 3.0,
) : PlanetWarsPlayer() {

    /** tick at/after which a planet (by id) is eligible to act as an attack source again */
    private val cooldownUntil = HashMap<Int, Int>()

    override fun prepareToPlayAs(player: Player, params: GameParams, opponent: String?): String {
        super.prepareToPlayAs(player, params, opponent)
        cooldownUntil.clear()
        return getAgentType()
    }

    override fun getAction(gameState: GameState): Action {
        val tick = gameState.gameTick
        val speed = params.transporterSpeed

        // incoming enemy ships per planet (indexed by planet id), computed once per tick
        val incomingEnemy = DoubleArray(gameState.planets.size)
        // planets we already have a fleet inbound to (can't stack a second wave - the "skip
        // targets with a friendly fleet already inbound" rule)
        val incomingFriendly = HashSet<Int>()
        for (p in gameState.planets) {
            val t = p.transporter ?: continue
            if (t.owner == player.opponent()) incomingEnemy[t.destinationIndex] += t.nShips
            else if (t.owner == player) incomingFriendly.add(t.destinationIndex)
        }

        var bestSourceId = -1
        var bestTargetId = -1
        var bestShips = 0.0
        var bestRoi = roiThreshold

        for (source in gameState.planets) {
            if (source.owner != player || source.transporter != null) continue
            if (source.nShips < minSourceShips) continue
            val onCooldown = tick < (cooldownUntil[source.id] ?: 0)
            if (onCooldown) continue

            // minimum_safe_garrison = incoming_enemy_ships[source] + 3
            val reserve = incomingEnemy[source.id] + 3.0
            val available = source.nShips - reserve
            if (available <= 0.0) continue

            for (target in gameState.planets) {
                if (target.owner == player) continue                 // never reinforces/defends
                if (incomingFriendly.contains(target.id)) continue   // already have a wave inbound

                val eta = source.position.distance(target.position) / speed
                if (eta <= 0.0) continue

                val requiredShips = (target.nShips + incomingEnemy[target.id] + target.growthRate * eta).toInt() + 2
                if (requiredShips <= 0 || requiredShips > available) continue

                var roi = (target.growthRate * 5000.0) / (requiredShips * eta)
                if (target.owner == Player.Neutral) roi *= 1.5

                if (roi > bestRoi) {
                    bestRoi = roi
                    bestSourceId = source.id
                    bestTargetId = target.id
                    bestShips = requiredShips.toDouble()
                }
            }
        }

        if (bestSourceId < 0) return Action.doNothing()

        cooldownUntil[bestSourceId] = tick + cooldownTicks
        return Action(player, bestSourceId, bestTargetId, bestShips)
    }

    override fun getAgentType(): String = "EgoRoi (heuristic-only reimpl of egocentric-gnn-master's sniper, ours)"
}
