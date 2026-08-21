/*
 * PORTED VERBATIM (except this header + the `package` line) from the magnetic lab at
 *   magnet-lab/framework/app/src/main/kotlin/competition_entry/OpponentPolicyModel.kt
 * upstream md5 = c79fa9e94ce085402ae036d7696d8e5c, copied 2026-08-20.
 *
 * Loads `policy/opponent_policy.bin` (ExtraTrees, 9.3 MB) and `policy/opponent_hist_policy.bin`
 * (HistGradientBoosting "PWHG1", 2.2 MB) off the classpath. Both binaries were copied unchanged
 * from the magnetic lab tree into app/src/main/resources/policy/ and are COMMITTED ON THIS BRANCH,
 * because the served agent cannot start without them and the submission image builds from a
 * clone of this repo with no network access at runtime. md5s at packaging time:
 *   opponent_policy.bin        bcaaea463b390058767f1e576d2ed41c   9,293,385 bytes
 *   opponent_hist_policy.bin   b77de78b486bdaf6c3a6bd4c3d169f56   2,235,085 bytes
 *   opponent_policy.json       bea3324192a9b2cd07b22b33516a3e93       1,379 bytes
 *   opponent_hist_policy.json  031c9ee75cb47fd58c169685c8bb368e       1,426 bytes
 * Only `opponent_hist_policy.bin` is on the served path (the HERACROSS form sets
 * `learnedHistModel = true`); the ExtraTrees pair is retained so the other forms stay runnable.
 *
 * Provenance of the training data, from magnet-lab/LOG.md 214-251: 855,672 candidate rows
 * sampled from sealed containers of OUR OWN wolfes-incineroar / masked-royal / necrozma builds,
 * i.e. this model is an imitation of our own agents' action distribution. Despite the class
 * name, no rival or third-party agent was sampled.
 */
package ours.sparring.heracross

import games.planetwars.agents.Action
import games.planetwars.core.GameParams
import games.planetwars.core.GameState
import games.planetwars.core.Planet
import games.planetwars.core.Player
import games.planetwars.core.Transporter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.max

/** Runtime for the sealed-trace Extra Trees opponent policy. */
internal object OpponentPolicyModel {
    data class Prediction(val action: Action, val score: Double, val amountRatio: Double)
    private data class RankedPair(
        val source: Planet,
        val target: Planet,
        val features: FloatArray,
        val score: Double,
    )

    private data class FeatureContext(
        val ownPlanets: List<Planet>,
        val enemyPlanets: List<Planet>,
        val enemyReadyCount: Int,
        val friendlyIncomingShips: DoubleArray,
        val enemyIncomingShips: DoubleArray,
        val friendlyIncomingEta: IntArray,
        val enemyIncomingEta: IntArray,
        val readyShipRank: IntArray,
        val readyGrowthRank: IntArray,
        val planetGrowthRank: IntArray,
        val proximityRank: Array<IntArray>,
    )

    private class Tree(
        val left: IntArray,
        val right: IntArray,
        val feature: IntArray,
        val threshold: FloatArray,
        val value: FloatArray,
    ) {
        fun predict(features: FloatArray): Float {
            var node = 0
            while (left[node] >= 0) {
                node = if (features[feature[node]] <= threshold[node]) left[node] else right[node]
            }
            return value[node]
        }
    }

    private class HistTree(
        val left: IntArray,
        val right: IntArray,
        val feature: IntArray,
        val threshold: FloatArray,
        val value: FloatArray,
        val leaf: BooleanArray,
        val missingLeft: BooleanArray,
    ) {
        fun predict(features: FloatArray): Float {
            var node = 0
            while (!leaf[node]) {
                val featureValue = features[feature[node]]
                node = if (featureValue.isNaN()) {
                    if (missingLeft[node]) left[node] else right[node]
                } else if (featureValue <= threshold[node]) left[node] else right[node]
            }
            return value[node]
        }
    }

    private data class Forests(val ranker: List<Tree>, val amount: List<Tree>, val nFeatures: Int)
    private data class HistForests(
        val ranker: List<HistTree>,
        val amount: List<Tree>,
        val nFeatures: Int,
        val baseline: Float,
    )

    private val forests: Forests by lazy { loadForests() }
    private val histForests: HistForests by lazy { loadHistForests() }

    fun warmup(useHist: Boolean = false) {
        check(if (useHist) histForests.nFeatures == 36 else forests.nFeatures == 36)
    }

    fun topActions(
        state: GameState,
        params: GameParams,
        actor: Player,
        limit: Int = 3,
        useHist: Boolean = false,
    ): List<Prediction> {
        val ready = state.planets.filter {
            it.owner == actor && it.transporter == null && it.nShips > 0.0
        }
        if (ready.isEmpty()) return emptyList()
        val nFeatures = if (useHist) histForests.nFeatures else forests.nFeatures
        val context = featureContext(state, params, actor, ready)
        val ranked = ArrayList<RankedPair>(ready.size * state.planets.size)
        for (source in ready) {
            for (target in state.planets) {
                if (source.id == target.id) continue
                val features = features(
                    state, params, actor, ready, source, target, context, nFeatures
                )
                val score = if (useHist) {
                    val raw = histForests.baseline +
                        histForests.ranker.sumOf { it.predict(features).toDouble() }
                    1.0 / (1.0 + exp(-raw.coerceIn(-40.0, 40.0)))
                } else {
                    forests.ranker.sumOf { it.predict(features).toDouble() } /
                        forests.ranker.size
                }
                ranked += RankedPair(source, target, features, score)
            }
        }
        return ranked.sortedByDescending { it.score }.take(limit).map { pair ->
            val amountForest = if (useHist) histForests.amount else forests.amount
            val ratio = (amountForest.sumOf { it.predict(pair.features).toDouble() } /
                amountForest.size).coerceIn(0.02, 1.0)
            val ships = (pair.source.nShips * ratio).coerceIn(
                minOf(0.01, pair.source.nShips), pair.source.nShips
            )
            Prediction(
                Action(actor, pair.source.id, pair.target.id, ships), pair.score, ratio
            )
        }
    }

    private fun features(
        state: GameState,
        params: GameParams,
        actor: Player,
        ready: List<Planet>,
        source: Planet,
        target: Planet,
        context: FeatureContext,
        nFeatures: Int,
    ): FloatArray {
        val enemy = actor.opponent()
        val ownPlanets = context.ownPlanets
        val enemyPlanets = context.enemyPlanets
        val sourceEnemyShips = context.enemyIncomingShips[source.id]
        val sourceEnemyEta = context.enemyIncomingEta[source.id]
        val targetFriendlyShips = context.friendlyIncomingShips[target.id]
        val targetEnemyShips = context.enemyIncomingShips[target.id]
        val targetFriendlyEta = context.friendlyIncomingEta[target.id]
        val targetEnemyEta = context.enemyIncomingEta[target.id]
        val distance = source.position.distance(target.position)
        val travel = travelTicks(source, target, params)
        var defense = target.nShips +
            if (target.owner == Player.Neutral) 0.0 else target.growthRate * travel
        defense -= targetFriendlyShips
        defense += targetEnemyShips
        val ownerCode = when {
            target.owner == actor -> 1.0
            target.owner == enemy -> -1.0
            else -> 0.0
        }
        val transporterCode = when {
            target.transporter?.owner == actor -> 1.0
            target.transporter?.owner == enemy -> -1.0
            else -> 0.0
        }
        val values = floatArrayOf(
            state.gameTick.toFloat(),
            actor.ordinal.toFloat(),
            params.numPlanets.toFloat(),
            params.transporterSpeed.toFloat(),
            ownPlanets.size.toFloat(),
            enemyPlanets.size.toFloat(),
            ownPlanets.sumOf { it.nShips }.toFloat(),
            enemyPlanets.sumOf { it.nShips }.toFloat(),
            ownPlanets.sumOf { it.growthRate }.toFloat(),
            enemyPlanets.sumOf { it.growthRate }.toFloat(),
            ready.size.toFloat(),
            context.enemyReadyCount.toFloat(),
            source.nShips.toFloat(),
            source.growthRate.toFloat(),
            (source.position.x / params.width).toFloat(),
            (source.position.y / params.height).toFloat(),
            sourceEnemyShips.toFloat(),
            sourceEnemyEta.toFloat(),
            ownerCode.toFloat(),
            target.nShips.toFloat(),
            target.growthRate.toFloat(),
            (target.position.x / params.width).toFloat(),
            (target.position.y / params.height).toFloat(),
            transporterCode.toFloat(),
            targetFriendlyShips.toFloat(),
            targetEnemyShips.toFloat(),
            targetFriendlyEta.toFloat(),
            targetEnemyEta.toFloat(),
            distance.toFloat(),
            travel.toFloat(),
            defense.toFloat(),
            (max(0.0, source.nShips - 0.35) - defense).toFloat(),
            context.readyShipRank[source.id].toFloat(),
            context.readyGrowthRank[source.id].toFloat(),
            context.planetGrowthRank[target.id].toFloat(),
            context.proximityRank[source.id][target.id].toFloat(),
        )
        check(values.size == nFeatures) {
            "Opponent policy feature mismatch: ${values.size} != $nFeatures"
        }
        return values
    }

    private fun featureContext(
        state: GameState,
        params: GameParams,
        actor: Player,
        ready: List<Planet>,
    ): FeatureContext {
        val enemy = actor.opponent()
        val n = state.planets.size
        val friendlyIncomingShips = DoubleArray(n)
        val enemyIncomingShips = DoubleArray(n)
        val friendlyIncomingEta = IntArray(n) { 999 }
        val enemyIncomingEta = IntArray(n) { 999 }
        for (fleetSource in state.planets) {
            val fleet = fleetSource.transporter ?: continue
            val targetId = fleet.destinationIndex
            val eta = arrivalTicks(fleet, state.planets[targetId], params)
            if (fleet.owner == actor) {
                friendlyIncomingShips[targetId] += fleet.nShips
                friendlyIncomingEta[targetId] = minOf(friendlyIncomingEta[targetId], eta)
            } else if (fleet.owner == enemy) {
                enemyIncomingShips[targetId] += fleet.nShips
                enemyIncomingEta[targetId] = minOf(enemyIncomingEta[targetId], eta)
            }
        }

        fun ranks(items: List<Planet>, value: (Planet) -> Double): IntArray {
            val result = IntArray(n) { -1 }
            items.sortedByDescending(value).forEachIndexed { rank, planet ->
                result[planet.id] = rank
            }
            return result
        }

        val proximityRank = Array(n) { IntArray(n) { -1 } }
        for (source in ready) {
            state.planets.asSequence()
                .filter { it.id != source.id }
                .sortedBy { source.position.distance(it.position) }
                .forEachIndexed { rank, target -> proximityRank[source.id][target.id] = rank }
        }
        val ownPlanets = state.planets.filter { it.owner == actor }
        val enemyPlanets = state.planets.filter { it.owner == enemy }
        return FeatureContext(
            ownPlanets = ownPlanets,
            enemyPlanets = enemyPlanets,
            enemyReadyCount = enemyPlanets.count {
                it.transporter == null && it.nShips > 0.0
            },
            friendlyIncomingShips = friendlyIncomingShips,
            enemyIncomingShips = enemyIncomingShips,
            friendlyIncomingEta = friendlyIncomingEta,
            enemyIncomingEta = enemyIncomingEta,
            readyShipRank = ranks(ready) { it.nShips },
            readyGrowthRank = ranks(ready) { it.growthRate },
            planetGrowthRank = ranks(state.planets) { it.growthRate },
            proximityRank = proximityRank,
        )
    }

    private fun travelTicks(source: Planet, target: Planet, params: GameParams): Int {
        val effective = max(0.0, source.position.distance(target.position) - target.radius)
        return max(1, ceil(effective / params.transporterSpeed).toInt() + 1)
    }

    private fun arrivalTicks(fleet: Transporter, target: Planet, params: GameParams): Int {
        val effective = max(0.0, fleet.s.distance(target.position) - target.radius)
        return max(1, ceil(effective / params.transporterSpeed).toInt() + 1)
    }

    private fun loadForests(): Forests {
        val bytes = OpponentPolicyModel::class.java.classLoader
            .getResourceAsStream("policy/opponent_policy.bin")
            ?.use { it.readBytes() }
            ?: error("Missing policy/opponent_policy.bin")
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val magic = ByteArray(5)
        buffer.get(magic)
        check(String(magic, Charsets.US_ASCII) == "PWET1") { "Invalid opponent policy model" }
        val nFeatures = buffer.int
        val rankerCount = buffer.int
        val amountCount = buffer.int
        val ranker = List(rankerCount) { readTree(buffer) }
        val amount = List(amountCount) { readTree(buffer) }
        check(!buffer.hasRemaining()) { "Trailing bytes in opponent policy model" }
        return Forests(ranker, amount, nFeatures)
    }

    private fun readTree(buffer: ByteBuffer): Tree {
        val size = buffer.int
        val left = IntArray(size)
        val right = IntArray(size)
        val feature = IntArray(size)
        val threshold = FloatArray(size)
        val value = FloatArray(size)
        repeat(size) { node ->
            left[node] = buffer.int
            right[node] = buffer.int
            feature[node] = buffer.int
            threshold[node] = buffer.float
            value[node] = buffer.float
        }
        return Tree(left, right, feature, threshold, value)
    }

    private fun loadHistForests(): HistForests {
        val bytes = OpponentPolicyModel::class.java.classLoader
            .getResourceAsStream("policy/opponent_hist_policy.bin")
            ?.use { it.readBytes() }
            ?: error("Missing policy/opponent_hist_policy.bin")
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val magic = ByteArray(5)
        buffer.get(magic)
        check(String(magic, Charsets.US_ASCII) == "PWHG1") { "Invalid histogram policy model" }
        val nFeatures = buffer.int
        val rankerCount = buffer.int
        val amountCount = buffer.int
        val baseline = buffer.float
        val ranker = List(rankerCount) { readHistTree(buffer) }
        val amount = List(amountCount) { readTree(buffer) }
        check(!buffer.hasRemaining()) { "Trailing bytes in histogram policy model" }
        return HistForests(ranker, amount, nFeatures, baseline)
    }

    private fun readHistTree(buffer: ByteBuffer): HistTree {
        val size = buffer.int
        val left = IntArray(size)
        val right = IntArray(size)
        val feature = IntArray(size)
        val threshold = FloatArray(size)
        val value = FloatArray(size)
        val leaf = BooleanArray(size)
        val missingLeft = BooleanArray(size)
        repeat(size) { node ->
            left[node] = buffer.int
            right[node] = buffer.int
            feature[node] = buffer.int
            threshold[node] = buffer.float
            value[node] = buffer.float
            leaf[node] = buffer.get().toInt() != 0
            missingLeft[node] = buffer.get().toInt() != 0
        }
        return HistTree(left, right, feature, threshold, value, leaf, missingLeft)
    }
}
