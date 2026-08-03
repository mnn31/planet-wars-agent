package ours.server

import games.planetwars.agents.PlanetWarsAgent
import games.planetwars.core.GameParams
import games.planetwars.core.GameState
import games.planetwars.core.Player
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.application.*
import io.ktor.server.routing.*
import io.ktor.server.websocket.*
import io.ktor.websocket.*
import json_rmi.*
import kotlinx.coroutines.channels.consumeEach
import kotlinx.serialization.PolymorphicSerializer
import kotlinx.serialization.json.*
import java.util.*
import kotlin.reflect.KClass
import kotlin.reflect.KParameter
import kotlin.reflect.full.createInstance

/**
 * Same configuration as the shared [json_rmi.json] except `prettyPrint = false`.
 *
 * The framework's shared instance pretty-prints, so every response we send is indented and
 * newline-separated. JSON whitespace carries no meaning and the client parses with
 * `parseToJsonElement`, so dropping it is invisible on the wire and saves both the formatting
 * work and the bytes. Same serializers module, same `type` discriminator, same
 * `encodeDefaults`/`ignoreUnknownKeys`, so every value round-trips identically.
 */
internal val compactJson = Json {
    serializersModule = customSerializersModule
    classDiscriminator = "type"
    prettyPrint = false
    encodeDefaults = true
    ignoreUnknownKeys = true
}

/**
 * Our own copy of [json_rmi.GameAgentServer], adapted for competition submission.
 *
 * The wire protocol is byte-for-byte the upstream one: same `init`/`invoke`/`end` requests, same
 * argument encoding, same `RemoteInvocationResponse` shape. Only the server-side *implementation*
 * differs, in three ways, all of them pure latency:
 *
 *  1. **No per-frame logging.** Upstream prints `"Frame $frameCount; Received: $request"` and
 *     `"Keys: ${agentMap.keys}"` on every frame, which string-formats the entire deserialised
 *     GameState ~2000x per game (intel.md A.11) inside the timed per-move window.
 *  2. **No reflection on the hot path.** Upstream resolves the method with
 *     `agent::class.members.firstOrNull { it.name == request.method }` and invokes it with
 *     `kFunction.call(...)`. `KClass.members` walks and materialises the whole member list on
 *     every single call, and `call` goes through `KCallable` boxing. Here the four protocol
 *     methods are dispatched by a `when` on the method name straight onto the
 *     [PlanetWarsAgent] interface. The reflective path is kept as a fallback so an agent with
 *     extra methods still works, but it is never taken in a real game.
 *  3. **Monomorphic argument decoding.** Upstream decodes every non-primitive argument through
 *     `PolymorphicSerializer(RemoteConstructable::class)`, which forces kotlinx-serialization to
 *     read a discriminator and look the concrete serializer up in the module on every move. Once
 *     the method is known the argument types are known too, so `getAction` decodes directly with
 *     `GameState.serializer()`.
 *
 * The upstream `json_rmi.GameAgentServer` is left untouched; this class lives in `ours.server`
 * so our submission's Dockerfile/entrypoint can point at a server we control without forking the
 * framework file in place.
 */
class QuietGameAgentServer(
    private val port: Int,
    private val agentClass: KClass<out PlanetWarsAgent>,
    /**
     * A/B switch for the serving-path optimisations, used by [ours.server.ServerBench] to
     * measure what they are worth. `true` restores the upstream behaviour on the hot path
     * (reflective dispatch, polymorphic argument decoding, pretty-printed responses) while
     * still suppressing the per-frame logging. Never enabled in the competition entry point.
     */
    private val legacyDispatch: Boolean = false,
) {
    private var server: ApplicationEngine? = null
    private val agentMap = mutableMapOf<String, PlanetWarsAgent>()
    private var frameCount = 0

    /** the Json instance used on the wire: compact normally, the framework's pretty one in legacy mode */
    private val wire: Json get() = if (legacyDispatch) json else compactJson

    fun start(wait: Boolean = true) {
        println("Starting QuietGameAgentServer on port $port with agent class ${agentClass.simpleName}" +
            (if (legacyDispatch) " [LEGACY dispatch]" else "") + "...")
        server = embeddedServer(Netty, port = port) {
            install(WebSockets)
            routing {
                webSocket("/ws") {
                    incoming.consumeEach { frame ->
                        frameCount++
                        if (frame is Frame.Text) {
                            val request = wire.decodeFromString(RemoteInvocationRequest.serializer(), frame.readText())
                            // NOTE: deliberately no per-frame logging here (see class doc) -
                            // it costs a full GameState serialization every tick inside the
                            // timed per-move window.

                            val response = try {
                                when (request.requestType) {
                                    RpcConstants.TYPE_INIT -> {
                                        val id = UUID.randomUUID().toString()
                                        val instance = agentClass.createInstance()
                                        agentMap[id] = instance
                                        RemoteInvocationResponse("ok", wire.encodeToJsonElement(mapOf("objectId" to id)))
                                    }

                                    RpcConstants.TYPE_INVOKE -> {
                                        val agent = agentMap[request.objectId] ?: error("No such object")
                                        RemoteInvocationResponse("ok", invoke(agent, request))
                                    }

                                    RpcConstants.TYPE_END -> {
                                        val removed = agentMap.remove(request.objectId)
                                        val msg = if (removed != null) "Agent removed" else "No such agent"
                                        RemoteInvocationResponse("ok", wire.encodeToJsonElement(mapOf("message" to msg)))
                                    }

                                    else -> throw IllegalArgumentException("Unknown request type: ${request.requestType}")
                                }
                            } catch (e: Exception) {
                                e.printStackTrace()
                                RemoteInvocationResponse("error", error = e.message)
                            }

                            send(wire.encodeToString(RemoteInvocationResponse.serializer(), response))
                        }
                    }
                }
            }
        }.start(wait = wait)
    }

    fun stop() {
        server?.stop(gracePeriodMillis = 1000, timeoutMillis = 2000)
        println("QuietGameAgentServer stopped agent $agentClass after $frameCount frames.")
    }

    /**
     * Direct dispatch for the four methods the league protocol ever calls, producing exactly the
     * same JSON the reflective upstream path produces for each of them:
     *   - `getAction(GameState) : Action`          -> polymorphic RemoteConstructable
     *   - `prepareToPlayAs(Player, GameParams, String?) : String` -> JSON string
     *   - `getAgentType() : String`                -> JSON string
     *   - `processGameOver(GameState) : Unit`      -> JSON null
     * Anything else falls back to the original reflective path.
     */
    private fun invoke(agent: PlanetWarsAgent, request: RemoteInvocationRequest): JsonElement =
        if (legacyDispatch) reflectiveInvoke(agent, request) else when (request.method) {
            "getAction" -> {
                val state = compactJson.decodeFromJsonElement(GameState.serializer(), request.args[0])
                compactJson.encodeToJsonElement(
                    PolymorphicSerializer(RemoteConstructable::class), agent.getAction(state)
                )
            }

            "getAgentType" -> JsonPrimitive(agent.getAgentType())

            "prepareToPlayAs" -> {
                val player = compactJson.decodeFromJsonElement(Player.serializer(), request.args[0])
                val params = compactJson.decodeFromJsonElement(GameParams.serializer(), request.args[1])
                val opponent = request.args.getOrNull(2)?.let {
                    if (it is JsonNull) null else it.jsonPrimitive.content
                }
                JsonPrimitive(
                    if (request.args.size > 2) agent.prepareToPlayAs(player, params, opponent)
                    else agent.prepareToPlayAs(player, params)
                )
            }

            "processGameOver" -> {
                agent.processGameOver(compactJson.decodeFromJsonElement(GameState.serializer(), request.args[0]))
                JsonNull
            }

            else -> reflectiveInvoke(agent, request)
        }

    /** The original upstream path, kept for any method not on [PlanetWarsAgent]. */
    private fun reflectiveInvoke(agent: PlanetWarsAgent, request: RemoteInvocationRequest): JsonElement {
        val kFunction = agent::class.members.firstOrNull { it.name == request.method }
            ?: error("Unknown method: ${request.method}")
        val params = kFunction.parameters.drop(1).mapIndexed { i, p ->
            decodeArgument(p, request.args[i])
        }
        return when (val result = kFunction.call(agent, *params.toTypedArray())) {
            is RemoteConstructable -> wire.encodeToJsonElement(
                PolymorphicSerializer(RemoteConstructable::class), result
            )
            is Player -> wire.encodeToJsonElement(Player.serializer(), result)
            is String -> JsonPrimitive(result)
            is Int -> JsonPrimitive(result)
            is Double -> JsonPrimitive(result)
            is Boolean -> JsonPrimitive(result)
            null -> JsonNull
            else -> error("Cannot serialize result of type: ${result::class.simpleName}")
        }
    }

    private fun decodeArgument(p: KParameter, jsonArg: JsonElement): Any = when (p.type.classifier) {
        Player::class -> wire.decodeFromJsonElement(Player.serializer(), jsonArg)
        String::class -> jsonArg.jsonPrimitive.content
        Int::class -> jsonArg.jsonPrimitive.int
        Double::class -> jsonArg.jsonPrimitive.double
        Boolean::class -> jsonArg.jsonPrimitive.boolean
        else -> wire.decodeFromJsonElement(PolymorphicSerializer(RemoteConstructable::class), jsonArg)
    }
}
