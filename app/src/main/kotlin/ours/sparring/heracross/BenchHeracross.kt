/*
 * TIMING PROBE for Mega Heracross (originally session 9's heracross verification lane).
 * Additive: nothing on the served path reads this file. Kept on the ship branch so the cost
 * numbers quoted in MegaEvolutionAgent's header stay reproducible from the submitted tree.
 *
 * Why it exists: `ours.RunExp`'s `bench` mode only benches a RheaCfg, and Mega Heracross is not
 * a Rhea. It is also COMPUTE-FLAT - the promoted HERACROSS form leaves `getAction` through the
 * `learnedImitation` branch and never reaches an anytime loop, so it has no rollout counter and
 * no clock to bound. That makes "match the budgets" impossible by construction; the only honest
 * substitute is to MEASURE what each side actually spends per move on this box and show the
 * arithmetic. This probe produces the Heracross half of that comparison, deliberately mirroring
 * `RunExp.bench` (same planet counts, same map seed, same warm-up shape) so the two tables are
 * directly comparable line for line.
 *
 * usage: benchHeracross [FORM]     (default HERACROSS)
 */
package ours.sparring.heracross

import games.planetwars.core.GameParamGenerator
import games.planetwars.core.GameStateFactory
import games.planetwars.core.Player

fun main(args: Array<String>) {
    val formName = args.getOrNull(0) ?: "HERACROSS"
    val form = MegaEvolutionAgent.MegaForm.entries.firstOrNull { it.name.equals(formName, true) }
        ?: error("unknown MegaForm '$formName'")
    println("--- Mega ${form.name} per-move wall clock (single threaded, machine load matters) ---")
    println("--- form.searchBudgetMs=${form.searchBudgetMs}  learnedImitation branch => no anytime loop ---")
    for (nPlanets in intArrayOf(10, 20, 30)) {
        val params = GameParamGenerator.randomParams(nPlanets.toLong())
            .copy(numPlanets = nPlanets, newMapEachRun = false)
        val state = GameStateFactory(params, seed = 42L).createGame()
        val agent = MegaEvolutionAgent(form)

        val prepStart = System.nanoTime()
        agent.prepareToPlayAs(Player.Player1, params)
        val prepMs = (System.nanoTime() - prepStart) / 1e6

        val coldStart = System.nanoTime()
        agent.getAction(state.deepCopy())
        val coldMs = (System.nanoTime() - coldStart) / 1e6

        val t2 = System.nanoTime()
        agent.getAction(state.deepCopy())
        val secondMs = (System.nanoTime() - t2) / 1e6

        repeat(30) { agent.getAction(state.deepCopy()) }
        var nanos = 0L
        var worst = 0L
        repeat(50) {
            val t = System.nanoTime()
            agent.getAction(state.deepCopy())
            val d = System.nanoTime() - t
            nanos += d
            if (d > worst) worst = d
        }
        println(
            ("planets=%2d  prepareMs=%6.1f  coldMove=%6.2fms  2ndMove=%6.2fms  " +
                "warmMove=%6.2fms  worstWarmMove=%.2fms").format(
                nPlanets, prepMs, coldMs, secondMs, nanos / 50.0 / 1e6, worst / 1e6
            )
        )
    }
}
