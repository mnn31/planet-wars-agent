package ours

import games.planetwars.agents.Action
import games.planetwars.core.*
import java.io.File

/**
 * Plays one game between two named agents and dumps every tick's state as JSON lines,
 * for rendering as an animated replay. Not part of the experiment pipeline.
 *
 * args: [seed] [outPath] — both optional.
 */
fun main(args: Array<String>) {
    val seed = args.getOrNull(0)?.toLongOrNull() ?: 424242L
    val outPath = args.getOrNull(1) ?: "replay.jsonl"

    val params = GameParamGenerator.randomParams(seed)
    val state = GameStateFactory(params).createGame()
    val model = ForwardModel(state, params)

    val p1 = RheaAgent.incineroarZ(timeBudgetMillis = 60)
    val p2 = RheaAgent.incineroar(timeBudgetMillis = 60)
    p1.prepareToPlayAs(Player.Player1, params)
    p2.prepareToPlayAs(Player.Player2, params)

    val sb = StringBuilder()
    // header line with params
    sb.append("""{"meta":{"numPlanets":${params.numPlanets},"speed":${params.transporterSpeed},"maxTicks":${params.maxTicks},"w":${params.width},"h":${params.height},"p1":"Incineroar-Z","p2":"Incineroar","seed":$seed}}""")
    sb.append('\n')

    fun dump() {
        val planets = state.planets.joinToString(",") { p ->
            val o = when (p.owner) { Player.Player1 -> 1; Player.Player2 -> 2; else -> 0 }
            """[$o,${"%.1f".format(p.nShips)},${"%.1f".format(p.position.x)},${"%.1f".format(p.position.y)},${"%.1f".format(p.radius)},${"%.3f".format(p.growthRate)}]"""
        }
        val fleets = state.planets.mapNotNull { it.transporter }.joinToString(",") { t ->
            val o = when (t.owner) { Player.Player1 -> 1; Player.Player2 -> 2; else -> 0 }
            """[$o,${"%.1f".format(t.nShips)},${"%.1f".format(t.s.x)},${"%.1f".format(t.s.y)}]"""
        }
        sb.append("""{"t":${state.gameTick},"p":[$planets],"f":[$fleets]}""")
        sb.append('\n')
    }

    dump()
    while (!model.isTerminal()) {
        val a1 = try { p1.getAction(state.deepCopy()) } catch (e: Exception) { Action.doNothing() }
        val a2 = try { p2.getAction(state.deepCopy()) } catch (e: Exception) { Action.doNothing() }
        model.step(mapOf(Player.Player1 to a1, Player.Player2 to a2))
        if (state.gameTick % 2 == 0) dump()
    }
    dump()

    val s1 = model.getShips(Player.Player1)
    val s2 = model.getShips(Player.Player2)
    sb.append("""{"result":{"p1Ships":${"%.1f".format(s1)},"p2Ships":${"%.1f".format(s2)},"winner":"${model.getLeader()}","ticks":${state.gameTick}}}""")
    sb.append('\n')

    File(outPath).writeText(sb.toString())
    println("wrote $outPath  ticks=${state.gameTick}  P1=${s1.toInt()} P2=${s2.toInt()} winner=${model.getLeader()}")
}
