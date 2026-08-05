package ours.sparring.sebba14

import games.planetwars.agents.Action
import games.planetwars.core.GameParams
import games.planetwars.core.GameState
import games.planetwars.core.GameStateFactory
import games.planetwars.core.Player
import kotlinx.serialization.json.Json

/*
 * Local sparring-partner port of Sebba14's shipped v2 agent, `az/agents/ChampionAgent.kt`
 * (from https://github.com/Sebba14/planet-wars-az-agent, commit 9d3b196 - public, MIT-licensed
 * fork of the planet-wars-rts framework. FOR LOCAL TESTING ONLY - used here purely as a
 * calibration opponent, never submitted to the league). Rank 7 on the live leaderboard as
 * "sebba14-v2" - see intel.md B.5, "the best public code reference": a real rollout-MCTS/UCT
 * agent (PUCT selection, FPU, forward-model rollouts to a heuristic leaf eval), no neural net.
 *
 * Source:
 *   https://raw.githubusercontent.com/Sebba14/planet-wars-az-agent/9d3b196/app/src/main/kotlin/az/agents/ChampionAgent.kt
 * Dependencies ported alongside (same package, see their own file headers for source URLs):
 *   Mcts.kt (az/search/Mcts.kt), Heuristics.kt (az/core/Heuristics.kt),
 *   ActionGen.kt (az/core/ActionGen.kt), MctsAgent.kt (az/agents/MctsAgent.kt),
 *   HeuristicAgent.kt (az/agents/HeuristicAgent.kt), TimeBudget.kt (az/core/TimeBudget.kt).
 *   NetStub.kt is NOT a port - see its own header - it is a minimal stand-in for
 *   az/net/OnnxNet.kt + az/core/Featurizer.kt, per the port brief: useNet=false, no neural net,
 *   OnnxNet skipped entirely (the real files were fetched for reference but not wired in, since
 *   ChampionAgent never sets useNet=true and adding the onnxruntime dependency + bundled
 *   model.onnx just to keep an always-null code path type-checking wasn't worth it).
 *
 * Port notes (deviations from the original):
 *   - package az.agents -> ours.sparring.sebba14; imports point at this package's copies.
 *   - class renamed ChampionAgent -> Sebba14ChampionAgent (this repo's naming convention, see
 *     RunTournament.kt) via a public subclass further down... actually: kept the class named
 *     `ChampionAgent` here (matches upstream 1:1) and the public roster name
 *     `Sebba14ChampionAgent` is a one-line subclass at the bottom of this file, so the tournament
 *     table shows an unambiguous name without touching the ported algorithm at all.
 *   - added an optional [fixedSims] constructor parameter (default 0 = disabled, i.e. bit-for-bit
 *     upstream clock-based behaviour) that is threaded through to every Mcts.search() call
 *     including the prepareToPlayAs warm-up searches - see MctsAgent.kt's port-notes header for
 *     why (this is what lets the tournament give it a comparable, reproducible, CPU-load-immune
 *     budget instead of a wall-clock one).
 * Everything else - budgetMs=28, cPuct=1.4, maxDepth=6, rolloutTicks=80, maxCandidates=28,
 * fpuReduction=0.2, evalPreset="vuln", firstMoveBudgetMs=6, the JSON-RMI warmSerialization()
 * trick - is unchanged.
 */
open class ChampionAgent(fixedSims: Int = 0) : MctsAgent(
    budgetMs = 28,
    cPuct = 1.4,
    maxDepth = 6,
    rolloutTicks = 80,
    maxCandidates = 28,
    fpuReduction = 0.2,
    ensureGreedy = false,
    evalPreset = "vuln",
    firstMoveBudgetMs = 6,  // tiny first-move budget - leave headroom for any residual cold-start cost
    fixedSims = fixedSims,
) {
    override fun getAgentType(): String = "AZ-MCTS-v2 (sebba14 port)"

    override fun prepareToPlayAs(player: Player, params: GameParams, opponent: String?): String {
        super.prepareToPlayAs(player, params, opponent)  // search-path JIT warmup + move counter reset
        warmSerialization()                              // JIT the JSON-RMI (de)serialization path
        return getAgentType()
    }

    /**
     * The lone WS-test timeout was always move 1 of a cold JVM - the first-ever JSON-RMI
     * (de)serialization of a GameState JIT-compiling. The server runs in THIS JVM, so round-tripping
     * a full-size GameState/Action here (prepareToPlayAs is not under the per-move timeout) compiles
     * those exact serializer code paths in advance, so the first timed move is already warm.
     */
    private fun warmSerialization() {
        try {
            val j = Json { ignoreUnknownKeys = true }
            val s: GameState = GameStateFactory(GameParams(numPlanets = 30)).createGame()
            repeat(15) {
                val str = j.encodeToString(GameState.serializer(), s)
                j.decodeFromString(GameState.serializer(), str)
                j.decodeFromString(Action.serializer(), j.encodeToString(Action.serializer(), Action.doNothing()))
            }
        } catch (_: Exception) { /* warmup must never fail the game */ }
    }
}

/** Roster-facing name (see ours.harness.Tournament) - identical behaviour to [ChampionAgent] above. */
class Sebba14ChampionAgent(fixedSims: Int = 0) : ChampionAgent(fixedSims) {
    override fun getAgentType(): String = "Sebba14Champion (sebba14 port, rank ~7-9 live league)"
}
