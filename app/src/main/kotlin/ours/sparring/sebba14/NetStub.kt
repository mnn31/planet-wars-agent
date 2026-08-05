package ours.sparring.sebba14

/*
 * DEVIATION FROM UPSTREAM: the original `az/net/OnnxNet.kt` wraps onnxruntime-java to run the
 * bundled AlphaZero net for priors/value. The task brief for this port explicitly says "no
 * neural net - useNet=false, skip OnnxNet entirely": ChampionAgent (see ChampionAgent.kt) never
 * sets useNet=true and never supplies a preloadedNet, so the net path in Mcts.kt is always dead
 * code for this agent. Rather than add an onnxruntime dependency (and a model.onnx resource)
 * this repo doesn't otherwise need, this file provides just enough of the original type surface
 * - the `OnnxNet` type (always null in practice) and `FeatureSpec.MAX_PLANETS` (referenced by
 * Mcts.priorsFromNet, which is unreachable when `net == null`) - for Mcts.kt to compile unchanged.
 *
 * If useNet is ever flipped on for this port, this stub must be replaced with the real
 * az/net/OnnxNet.kt + az/core/Featurizer.kt (both fetched but not wired in, see below) plus the
 * ai.onnxruntime dependency and a bundled model.onnx resource.
 */
object FeatureSpec {
    const val MAX_PLANETS = 30
}

/** Never constructed by this port (ChampionAgent always runs useNet=false); type-only stub. */
class OnnxNet private constructor() {
    class Output(val srcLogits: FloatArray, val tgtLogits: FloatArray, val value: Float)

    /** Unreachable: [fromResource] always returns null, so no live Mcts.Node ever holds an instance. */
    fun infer(state: games.planetwars.core.GameState, me: games.planetwars.core.Player, params: games.planetwars.core.GameParams): Output =
        throw UnsupportedOperationException("OnnxNet is a type-only stub in this port - useNet is always false")

    companion object {
        fun fromResource(path: String = "/az/model.onnx"): OnnxNet? = null
    }
}
