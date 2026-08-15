package ours

import games.planetwars.agents.Action
import games.planetwars.agents.PlanetWarsAgent
import games.planetwars.core.GameParams
import games.planetwars.core.GameState
import games.planetwars.core.Player

/**
 * Picks the search horizon from the map's transporter speed, then delegates everything.
 *
 * ## Why
 *
 * The horizon is a number of game *ticks*, but a tick buys a different amount of strategic
 * progress on different maps: a fleet crossing distance `d` arrives after `d / transporterSpeed`
 * ticks, and `GameParamGenerator` draws that speed uniformly from 2.0 to 5.0. A fixed 42-tick
 * horizon therefore covers roughly 2.5x as many fleet arrivals on the fastest maps as on the
 * slowest ones. Section 38 measured the consequence directly: `horizon = 60` against the
 * champion's 42 is flat overall (49.2% over 120 games) but decomposes into
 *
 * | transporterSpeed | horizon=60 win rate | Wilson 95% |
 * |---|---|---|
 * | [2.0, 3.0) | **61.1%** | [44.9%, 75.2%] |
 * | [3.0, 4.0) | 47.9% | [34.5%, 61.7%] |
 * | [4.0, 5.01) | **38.9%** | [24.8%, 55.1%] |
 *
 * i.e. the two halves cancel. This wrapper is the candidate that tries to keep the left column
 * and drop the right one, and exists to be measured against the champion head to head - which is
 * a cheaper and more honest test than resolving those buckets, whose intervals still overlap.
 *
 * ## How
 *
 * Two fully-built [RheaAgent] instances, chosen between in [prepareToPlayAs], which the framework
 * calls once per game with that game's [GameParams]. Nothing inside [RheaAgent] is touched: its
 * genome is sized from `horizon` at construction, so a per-game horizon cannot be expressed as a
 * mutable field without reworking the allocation, and reworking the allocation would put the
 * champion's search on a modified code path for a candidate that has not gated. Two instances
 * cost two genome arrays and nothing else.
 *
 * With [slowHorizon] equal to the fast agent's horizon this is exactly the champion, so the
 * wrapper is safe to leave in the harness.
 */
class SpeedAdaptiveRheaAgent(
    private val slow: RheaAgent,
    private val fast: RheaAgent,
    /** speeds strictly below this use [slow]; the section-38 split point is 3.0 */
    private val threshold: Double = 3.0,
) : PlanetWarsAgent {

    private var active: RheaAgent = fast

    override fun prepareToPlayAs(player: Player, params: GameParams, opponent: String?): String {
        active = if (params.transporterSpeed < threshold) slow else fast
        // Only the selected agent is prepared: the other never sees this game and holding stale
        // state in it is harmless, since selection happens again at the next prepareToPlayAs.
        return active.prepareToPlayAs(player, params, opponent)
    }

    override fun getAction(gameState: GameState): Action = active.getAction(gameState)

    override fun getAgentType(): String =
        "SpeedAdaptive[<${threshold}:${slow.horizon} >=${threshold}:${fast.horizon}]"
}
