/*
 * MEGA HERACROSS - the agent served by this branch (`AGENT_IMPL` default, see
 * ours/server/ServerMain.kt).
 *
 * PROVENANCE. Built in the separate magnetic lab, not this one, and ported here VERBATIM
 * (except this header + the `package` line) from
 *   magnet-lab/framework/app/src/main/kotlin/competition_entry/MegaEvolutionAgent.kt
 * upstream md5 = 7e7eb1fc2c9c5eeb4bfc42325eecded2, copied 2026-08-20, packaged 2026-08-21.
 * Its candidate ranker is an IMITATION of our own deployed agents: `OpponentPolicyModel` is a
 * HistGradientBoosting policy trained on 855,672 candidate rows of decision traces harvested
 * from sealed containers of our own wolfes-incineroar / masked-royal / necrozma builds
 * (magnet-lab/LOG.md 214-251). No third-party or rival agent was sampled, decompiled or
 * imitated: every trace source is an agent this project wrote and deployed itself.
 *
 * MEASURED STRENGTH (labnotes/raw/heracross_powered.txt, labnotes/SHARED_NOTES.md):
 *   - vs champion @fixed=1200 (qualifier-strength): 360-240, 60.0% over n=600, significant on
 *     two independent virgin seeds (99201: 63.9%, 99202: 62.8%).
 *   - vs champion @fixed=4800 (DEPLOYED-strength, ~league 150 ms): 90-90, 50.0% over n=180,
 *     [42.8, 57.2], NOT significant. No difference detected against the deployed agent.
 *   - sweeps titans / armada 40-0; leads necrozma 60.0% (n=60, not significant).
 *   - cost: 0.26 / 0.57 / 0.75 ms per warm move at 10 / 20 / 30 planets, i.e. 46-73x cheaper
 *     than the champion at fixed=1200; worst move observed in match play ~20 ms.
 *
 * READ THE 4800 CELL BEFORE TREATING THIS AS AN UPGRADE. It beats the champion at qualifier
 * strength and merely TIES it at deployed strength. The lab record's own verdict is that this
 * agent does not clear goal clause 1. Its established value is being champion-class at ~0 CPU
 * cost, not being stronger than what is already deployed.
 *
 * WHAT IT IS (see the report in labnotes/raw/heracross_*.txt): the HERACROSS form sets
 * `learnedImitation = true`, so `getAction` short-circuits into `chooseSafeLearnedAction`
 * before any of the rollout / RHEA / operation-planner branches. Its move candidates come
 * from `OpponentPolicyModel` - a HistGradientBoosting policy trained on decision traces
 * harvested from OUR OWN deployed containers (wolfes / masked / necrozma). It runs no
 * anytime search: `form.searchBudgetMs = 24` is dead code on this path, so the agent is
 * COMPUTE-FLAT and has no count-bounded budget knob to match against `fixed=`.
 *
 * The framework classes it imports (games.planetwars.core.*, games.planetwars.agents.*) are
 * byte-identical between the two repos - verified by diff on GameState/ForwardModel/
 * GameParams/GameParamGenerator/GameStateFactory/AgentInterfaces - so nothing was adapted.
 */
package ours.sparring.heracross

import games.planetwars.agents.Action
import games.planetwars.agents.PlanetWarsPlayer
import games.planetwars.core.ForwardModel
import games.planetwars.core.GameParams
import games.planetwars.core.GameState
import games.planetwars.core.Planet
import games.planetwars.core.Player
import games.planetwars.core.Transporter
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * A deterministic, allocation-based Planet Wars agent.
 *
 * The four forms expose deliberately small changes to the same policy so they can be
 * compared honestly. Mega Metagross is the balanced competition form.
 */
class MegaEvolutionAgent(
    private val form: MegaForm = MegaForm.entries.firstOrNull {
        it.name.equals(System.getenv("MEGA_FORM"), ignoreCase = true)
    } ?: MegaForm.HERACROSS,
) : PlanetWarsPlayer() {

    enum class MegaForm(
        val displayName: String,
        val horizon: Int,
        val safetyTicks: Double,
        val neutralBias: Double,
        val enemyBias: Double,
        val distanceTax: Double,
        val rolloutDepth: Int,
        val rolloutWidth: Int,
        val signatureMove: String,
        val searchBudgetMs: Long = 0,
        val staticRootOnly: Boolean = false,
        val coordinatedAttacks: Boolean = false,
        val fullPayload: Boolean = false,
        val neutralFirstTicks: Int = 0,
        val neutralCaptureGoal: Int = 0,
        val modelOpponent: Boolean = false,
        val focusBonus: Double = 0.0,
        val counterWeight: Double = 0.0,
        val rawActionSpace: Boolean = false,
        val growthEvalWeight: Double = 90.0,
        val planetEvalWeight: Double = 2.5,
        val exposedSourceBonus: Double = 0.0,
        val countTransitInEval: Boolean = true,
        val concaveEval: Boolean = false,
        val forcedThreatResponse: Boolean = false,
        val operationPlanner: Boolean = false,
        val responseBranches: Int = 0,
        val operationNeutralTicks: Int = 0,
        val operationNeutralGoal: Int = 0,
        val operationPeaceTicks: Int = 0,
        val arrivalPlanner: Boolean = false,
        val rheaPlanner: Boolean = false,
        val learnedRootModel: Boolean = false,
        val learnedImitation: Boolean = false,
        val learnedSafeSelection: Boolean = false,
        val learnedPriorWeight: Double = 120.0,
        val learnedHistModel: Boolean = false,
        val earlyEnemyEtaLimit: Int = 0,
        val learnedCandidateLimit: Int = 4,
        val transporterLockWeight: Double = 0.0,
        val player2LockWeightMultiplier: Double = 1.0,
    ) {
        METAGROSS("Mega Metagross", 520, 14.0, 1.00, 1.08, 0.018, 150, 6, "Meteor Mash"),
        LUCARIO("Mega Lucario", 420, 9.0, 0.88, 1.22, 0.013, 90, 4, "Aura Sphere"),
        SCEPTILE("Mega Sceptile", 650, 12.0, 1.18, 0.96, 0.022, 0, 0, "Leaf Blade"),
        GARDEVOIR("Mega Gardevoir", 560, 20.0, 0.92, 1.02, 0.020, 0, 0, "Future Sight"),
        ALAKAZAM("Mega Alakazam", 560, 18.0, 0.96, 1.08, 0.016, 420, 12, "Psyshock", 32,
            coordinatedAttacks = true),
        MEWTWO("Mega Mewtwo X", 560, 18.0, 0.98, 1.10, 0.015, 640, 42, "Psystrike", 35, true,
            coordinatedAttacks = true),
        SWAMPERT("Mega Swampert", 600, 16.0, 1.16, 0.94, 0.016, 0, 0, "Muddy Water",
            fullPayload = true),
        DIANCIE("Mega Diancie", 620, 17.0, 1.35, 0.88, 0.014, 0, 0, "Diamond Storm",
            fullPayload = true, neutralFirstTicks = 100, neutralCaptureGoal = 2),
        GALLADE("Mega Gallade", 560, 18.0, 1.04, 1.05, 0.015, 320, 14, "Sacred Sword", 32,
            coordinatedAttacks = true, neutralFirstTicks = 90, neutralCaptureGoal = 2,
            modelOpponent = true),
        BEEDRILL("Mega Beedrill", 520, 14.0, 1.00, 1.18, 0.012, 0, 0, "Fell Stinger",
            coordinatedAttacks = true, focusBonus = 0.85),
        ABSOL("Mega Absol", 560, 16.0, 1.06, 1.04, 0.014, 0, 0, "Sucker Punch",
            fullPayload = true, focusBonus = 0.30, counterWeight = 0.75),
        RAYQUAZA("Mega Rayquaza", 560, 16.0, 1.04, 1.08, 0.013, 640, 42, "Dragon Ascent", 35,
            staticRootOnly = true, rawActionSpace = true),
        LATIAS("Mega Latias", 560, 17.0, 1.04, 1.06, 0.014, 280, 42, "Mist Ball", 32,
            modelOpponent = true, rawActionSpace = true),
        HOUNDOOM("Mega Houndoom", 540, 15.0, 1.00, 1.12, 0.012, 280, 42, "Inferno", 28,
            modelOpponent = true, rawActionSpace = true, exposedSourceBonus = 18.0,
            forcedThreatResponse = true),
        GENGAR("Mega Gengar", 540, 15.0, 1.00, 1.12, 0.012, 280, 42, "Shadow Lock", 28,
            modelOpponent = true, rawActionSpace = true, exposedSourceBonus = 18.0,
            focusBonus = 12.0, forcedThreatResponse = true),
        TYRANITAR("Mega Tyranitar", 600, 18.0, 1.02, 1.10, 0.010, 300, 42, "Sand Siege", 28,
            modelOpponent = true, rawActionSpace = true, exposedSourceBonus = 10.0,
            focusBonus = 32.0, forcedThreatResponse = true),
        BLASTOISE("Mega Blastoise", 600, 18.0, 1.02, 1.10, 0.010, 0, 0, "Hydro Operation", 0,
            operationPlanner = true, responseBranches = 1,
            operationNeutralTicks = 110, operationNeutralGoal = 2, operationPeaceTicks = 80),
        SCIZOR("Mega Scizor", 600, 18.0, 1.02, 1.10, 0.010, 0, 0, "Steel Operation", 0,
            operationPlanner = true, responseBranches = 2,
            operationNeutralTicks = 110, operationNeutralGoal = 2, operationPeaceTicks = 80),
        SALAMENCE("Mega Salamence", 540, 15.0, 1.00, 1.12, 0.012, 280, 42, "Sky Ledger", 28,
            modelOpponent = true, rawActionSpace = true, exposedSourceBonus = 18.0,
            arrivalPlanner = true, responseBranches = 1),
        KANGASKHAN("Mega Kangaskhan", 420, 12.0, 1.00, 1.08, 0.012, 42, 160, "Parental RHEA", 30,
            rheaPlanner = true, modelOpponent = true),
        MEDICHAM("Mega Medicham", 560, 16.0, 1.02, 1.10, 0.012, 220, 42, "Pure Power", 28,
            rawActionSpace = true, exposedSourceBonus = 18.0, learnedRootModel = true),
        SABLEYE("Mega Sableye", 560, 16.0, 1.02, 1.10, 0.012, 0, 0, "Mirror Coat", 0,
            learnedImitation = true),
        AUDINO("Mega Audino", 560, 16.0, 1.02, 1.10, 0.012, 120, 4, "Healing Wish", 24,
            learnedImitation = true, learnedSafeSelection = true),
        MAWILE("Mega Mawile", 560, 16.0, 1.02, 1.10, 0.012, 120, 4, "Play Rough", 24,
            learnedImitation = true, learnedSafeSelection = true, learnedPriorWeight = 60.0),
        ALTARIA("Mega Altaria", 560, 16.0, 1.02, 1.10, 0.012, 120, 4, "Pixilate", 24,
            learnedImitation = true, learnedSafeSelection = true, learnedPriorWeight = 240.0),
        CAMERUPT("Mega Camerupt", 560, 16.0, 1.02, 1.10, 0.012, 120, 4, "Sheer Force", 24,
            learnedImitation = true, learnedSafeSelection = true, learnedPriorWeight = 360.0),
        GYARADOS("Mega Gyarados", 560, 16.0, 1.02, 1.10, 0.012, 120, 4, "Mold Breaker", 24,
            learnedImitation = true, learnedSafeSelection = true, learnedPriorWeight = 90.0),
        CHARIZARD_Y("Mega Charizard Y", 560, 16.0, 1.02, 1.10, 0.012, 120, 4, "Drought", 24,
            learnedImitation = true, learnedSafeSelection = true, learnedPriorWeight = 105.0),
        AMPHAROS("Mega Ampharos", 560, 16.0, 1.02, 1.10, 0.012, 120, 4, "Dragon Pulse", 24,
            learnedImitation = true, learnedSafeSelection = true, learnedPriorWeight = 120.0,
            learnedHistModel = true),
        ABOMASNOW("Mega Abomasnow", 560, 16.0, 1.02, 1.10, 0.012, 120, 4, "Snow Warning", 24,
            learnedImitation = true, learnedSafeSelection = true, learnedPriorWeight = 105.0,
            learnedHistModel = true),
        STEELIX("Mega Steelix", 560, 16.0, 1.02, 1.10, 0.012, 120, 4, "Gyro Ball", 24,
            neutralFirstTicks = 90, neutralCaptureGoal = 2,
            learnedImitation = true, learnedSafeSelection = true, learnedPriorWeight = 120.0,
            learnedHistModel = true),
        AGGRON("Mega Aggron", 560, 16.0, 1.02, 1.10, 0.012, 120, 4, "Heavy Slam", 24,
            neutralFirstTicks = 90, neutralCaptureGoal = 3,
            learnedImitation = true, learnedSafeSelection = true, learnedPriorWeight = 120.0,
            learnedHistModel = true),
        VENUSAUR("Mega Venusaur", 560, 16.0, 1.02, 1.10, 0.012, 120, 4, "Thick Fat", 24,
            neutralFirstTicks = 90, neutralCaptureGoal = 2,
            learnedImitation = true, learnedSafeSelection = true, learnedPriorWeight = 120.0,
            learnedHistModel = true, earlyEnemyEtaLimit = 45),
        BLAZIKEN("Mega Blaziken", 560, 16.0, 1.02, 1.10, 0.012, 120, 4, "Speed Boost", 24,
            neutralFirstTicks = 90, neutralCaptureGoal = 2,
            learnedImitation = true, learnedSafeSelection = true, learnedPriorWeight = 120.0,
            learnedHistModel = true, earlyEnemyEtaLimit = 60),
        GARCHOMP("Mega Garchomp", 560, 16.0, 1.02, 1.10, 0.012, 120, 8, "Rough Skin", 24,
            learnedImitation = true, learnedSafeSelection = true, learnedPriorWeight = 120.0,
            learnedHistModel = true, learnedCandidateLimit = 8, transporterLockWeight = 6.0),
        AERODACTYL("Mega Aerodactyl", 560, 16.0, 1.02, 1.10, 0.012, 120, 8, "Tough Claws", 24,
            learnedImitation = true, learnedSafeSelection = true, learnedPriorWeight = 120.0,
            learnedHistModel = true, learnedCandidateLimit = 8, transporterLockWeight = 10.0),
        LATIOS("Mega Latios", 560, 16.0, 1.02, 1.10, 0.012, 120, 8, "Luster Purge", 24,
            learnedImitation = true, learnedSafeSelection = true, learnedPriorWeight = 120.0,
            learnedHistModel = true, learnedCandidateLimit = 8, transporterLockWeight = 10.0,
            player2LockWeightMultiplier = 1.5),
        SHARPEDO("Mega Sharpedo", 560, 16.0, 1.02, 1.10, 0.012, 120, 8, "Strong Jaw", 24,
            learnedImitation = true, learnedSafeSelection = true, learnedPriorWeight = 120.0,
            learnedHistModel = true, learnedCandidateLimit = 8, transporterLockWeight = 10.0,
            player2LockWeightMultiplier = 2.0),
        HERACROSS("Mega Heracross", 560, 16.0, 1.02, 1.10, 0.012, 120, 8, "Skill Link", 24,
            learnedImitation = true, learnedSafeSelection = true, learnedPriorWeight = 120.0,
            learnedHistModel = true, learnedCandidateLimit = 8, transporterLockWeight = 12.5,
            player2LockWeightMultiplier = 1.6),
        BANETTE("Mega Banette", 560, 16.0, 1.02, 1.10, 0.012, 120, 8, "Prankster", 24,
            learnedImitation = true, learnedSafeSelection = true, learnedPriorWeight = 120.0,
            learnedHistModel = true, learnedCandidateLimit = 8, transporterLockWeight = 15.0,
            player2LockWeightMultiplier = 4.0 / 3.0),
        MANECTRIC("Mega Manectric", 520, 15.0, 1.00, 1.10, 0.014, 280, 42, "Wild Charge", 32,
            modelOpponent = true, rawActionSpace = true, exposedSourceBonus = 18.0,
            countTransitInEval = false),
        LOPUNNY("Mega Lopunny", 540, 15.0, 1.00, 1.10, 0.012, 300, 42, "High Jump Kick", 32,
            modelOpponent = true, rawActionSpace = true, exposedSourceBonus = 16.0,
            concaveEval = true),
    }

    private data class Arrival(val tick: Int, val owner: Player, val ships: Double)
    private data class Projection(val owner: Player, val ships: Double)
    private data class Candidate(val score: Double, val action: Action)
    private data class Donor(val source: Planet, val capacity: Double, val eta: Int)
    private data class OperationPlan(
        val kind: OperationKind,
        val target: Planet,
        val first: Donor,
        val amount: Double,
        val score: Double,
    )
    private enum class OperationKind { DEFEND, CAPTURE }
    private data class Operation(val kind: OperationKind, val targetId: Int, val startedTick: Int)
    private var initialOwnedPlanets: Int? = null
    private var activeOperation: Operation? = null
    private var rheaBest: FloatArray? = null
    private var rheaRng: Random = Random(0)

    override fun getAgentType(): String = "${form.displayName} — ${form.signatureMove} v1"

    override fun prepareToPlayAs(player: Player, params: GameParams, opponent: String?): String {
        initialOwnedPlanets = null
        activeOperation = null
        rheaBest = null
        rheaRng = Random(params.numPlanets * 65_537 + player.ordinal * 977)
        if (form.learnedRootModel || form.learnedImitation) {
            OpponentPolicyModel.warmup(useHist = form.learnedHistModel)
        }
        return super.prepareToPlayAs(player, params, opponent)
    }

    override fun getAction(gameState: GameState): Action {
        val remaining = params.maxTicks - gameState.gameTick
        if (remaining <= 1) return Action.doNothing()
        if (initialOwnedPlanets == null) {
            initialOwnedPlanets = gameState.planets.count { it.owner == player }
        }

        val ready = gameState.planets.filter {
            it.owner == player && it.transporter == null && it.nShips > 0.75
        }
        if (ready.isEmpty()) return Action.doNothing()

        val horizon = min(remaining, form.horizon)
        val capacities = ready.associateWith { safeDispatchCapacity(gameState, it, horizon) }
        if (form.learnedImitation) {
            if (form.learnedSafeSelection) {
                return chooseSafeLearnedAction(gameState, capacities, remaining)
            }
            return OpponentPolicyModel.topActions(gameState, params, player, limit = 1)
                .firstOrNull()?.action ?: Action.doNothing()
        }
        if (form.rheaPlanner) {
            return chooseRheaAction(gameState)
        }
        if (form.operationPlanner) {
            return chooseOperationAction(gameState, capacities, remaining)
        }
        if (form.arrivalPlanner) {
            chooseIntervalAction(gameState, capacities, remaining)?.let { return it }
        }
        if (form.forcedThreatResponse) {
            urgentRescue(gameState, capacities, remaining)?.let { return it }
        }
        if (form.rawActionSpace) {
            val raw = generateRawCandidates(gameState, capacities, remaining)
            if (raw.isEmpty()) return Action.doNothing()
            if (form.learnedRootModel) {
                return chooseByLearnedResponses(gameState, raw, capacities, remaining)
            }
            return if (form.staticRootOnly) chooseStaticRoot(gameState, raw)
                else chooseByRollout(gameState, raw)
        }
        val candidates = ArrayList<Candidate>(ready.size * gameState.planets.size)
        val combinedCapacity = capacities.values.sum()

        for (source in ready) {
            val safeCapacity = capacities[source] ?: 0.0
            if (safeCapacity <= 0.5) continue

            for (target in gameState.planets) {
                if (target.id == source.id) continue
                val eta = travelTicks(source, target)
                if (eta >= remaining || eta >= horizon) continue

                val candidate = evaluateDispatch(
                    gameState, source, target, safeCapacity, combinedCapacity, eta, horizon
                )
                if (candidate != null) candidates.add(candidate)
            }
        }

        val viable = candidates.filter { it.score > 0.0 }
        if (viable.isEmpty()) return Action.doNothing()
        val ownedNow = gameState.planets.count { it.owner == player }
        val buildingExpansionLead = gameState.gameTick < form.neutralFirstTicks &&
            ownedNow < (initialOwnedPlanets ?: ownedNow) + form.neutralCaptureGoal
        val phaseCandidates = if (buildingExpansionLead) {
            viable.filter {
                gameState.planets[it.action.destinationPlanetId].owner == Player.Neutral
            }.ifEmpty { viable }
        } else viable
        if (form.rolloutDepth <= 0) return phaseCandidates.maxBy { it.score }.action
        if (form.staticRootOnly) return chooseStaticRoot(gameState, phaseCandidates)
        return chooseByRollout(gameState, phaseCandidates)
    }

    private fun chooseRheaAction(state: GameState): Action {
        val genesPerTick = 1
        val depth = form.rolloutDepth
        val length = genesPerTick * depth
        val shifted = rheaBest?.let { previous ->
            FloatArray(length) { index ->
                if (index < length - genesPerTick) previous[index + genesPerTick]
                else rheaRng.nextFloat()
            }
        } ?: FloatArray(length) { rheaRng.nextFloat() }

        var best = shifted
        var bestScore = evaluateRheaSequence(state, best, depth)
        val deadline = System.nanoTime() + form.searchBudgetMs * 1_000_000L
        var evaluations = 1
        while (evaluations < form.rolloutWidth &&
            (evaluations < 4 || System.nanoTime() < deadline)
        ) {
            val mutant = best.copyOf()
            val forced = rheaRng.nextInt(length)
            for (index in mutant.indices) {
                if (index == forced || rheaRng.nextDouble() < 1.0 / length) {
                    mutant[index] = rheaRng.nextFloat()
                }
            }
            val score = evaluateRheaSequence(state, mutant, depth)
            if (score >= bestScore) {
                best = mutant
                bestScore = score
            }
            evaluations++
        }
        rheaBest = best
        return decodeRheaAction(state, player, best, 0)
    }

    private fun evaluateRheaSequence(state: GameState, genes: FloatArray, depth: Int): Double {
        val model = ForwardModel(state.deepCopy(), params)
        var tick = 0
        while (tick < depth && !model.isTerminal()) {
            val action = decodeRheaAction(model.state, player, genes, tick)
            val opponentAction = if (form.modelOpponent) {
                rheaCandidateActions(model.state, player.opponent()).firstOrNull()?.action
                    ?: Action.doNothing()
            } else Action.doNothing()
            model.step(mapOf(player to action, player.opponent() to opponentAction))
            tick++
        }
        return rheaStateValue(model.state, player)
    }

    private fun decodeRheaAction(
        state: GameState,
        actor: Player,
        genes: FloatArray,
        offset: Int,
    ): Action {
        val options = rheaCandidateActions(state, actor)
        if (options.isEmpty()) return Action.doNothing()
        val gene = genes[offset.coerceAtMost(genes.lastIndex)].toDouble()
        return options[min(options.lastIndex, (gene * options.size).toInt())].action
    }

    private fun rheaCandidateActions(state: GameState, actor: Player): List<Candidate> {
        val enemy = actor.opponent()
        val ready = state.planets.filter {
            it.owner == actor && it.transporter == null && it.nShips > 0.9
        }
        val options = ArrayList<Candidate>(ready.size * state.planets.size)
        for (source in ready) {
            val capacity = max(0.0, source.nShips - 0.35)
            if (capacity <= 0.55) continue
            for (target in state.planets) {
                if (target.id == source.id) continue
                val eta = travelTicks(source, target)
                if (eta >= params.maxTicks - state.gameTick || eta > 220) continue
                val incoming = state.planets.mapNotNull { it.transporter }.filter {
                    it.destinationIndex == target.id
                }
                if (target.owner == actor) {
                    val hostile = incoming.filter { it.owner == enemy }.sumOf { it.nShips }
                    if (hostile <= 0.0) continue
                    val friendly = incoming.filter { it.owner == actor }.sumOf { it.nShips }
                    val defenseAtArrival = target.nShips + target.growthRate * eta + friendly
                    val need = max(0.55, hostile - defenseAtArrival + 0.75 + target.growthRate * 6.0)
                    if (need <= capacity) {
                        val score = 80.0 + target.growthRate * 240.0 - eta * 0.03 - need * 0.05
                        options += Candidate(score, Action(actor, source.id, target.id, need))
                    }
                    continue
                }

                var defense = target.nShips +
                    if (target.owner == Player.Neutral) 0.0 else target.growthRate * eta
                for (fleet in incoming) {
                    if (fleet.owner == actor) defense -= fleet.nShips else defense += fleet.nShips
                }
                val required = max(0.55, defense + 0.75 + target.growthRate * 5.0)
                if (required <= capacity) {
                    val futureValue = target.growthRate *
                        if (target.owner == enemy) 190.0 else 105.0
                    var score = (futureValue - required) / (required + 3.0) - eta * 0.002
                    if (target.owner == enemy) score += 1.5
                    if (target.transporter != null) score += 2.0
                    options += Candidate(score, Action(actor, source.id, target.id, required))
                } else if (target.owner == enemy && target.transporter != null) {
                    val score = target.growthRate * 90.0 + capacity / (defense + 4.0) - eta * 0.003
                    options += Candidate(score, Action(actor, source.id, target.id, capacity))
                }
            }
        }
        val ranked = options.sortedByDescending { it.score }.take(20).toMutableList()
        ranked += Candidate(-0.25, Action.doNothing())
        return ranked
    }

    private fun rheaStateValue(state: GameState, actor: Player): Double {
        val enemy = actor.opponent()
        var ownShips = 0.0
        var enemyShips = 0.0
        var ownGrowth = 0.0
        var enemyGrowth = 0.0
        var ownPlanets = 0
        var enemyPlanets = 0
        var fleetPotential = 0.0
        for (planet in state.planets) {
            when (planet.owner) {
                actor -> { ownShips += planet.nShips; ownGrowth += planet.growthRate; ownPlanets++ }
                enemy -> { enemyShips += planet.nShips; enemyGrowth += planet.growthRate; enemyPlanets++ }
                else -> Unit
            }
            val fleet = planet.transporter
            if (fleet?.owner == actor) {
                ownShips += fleet.nShips
                val target = state.planets[fleet.destinationIndex]
                val eta = arrivalTicks(fleet, target)
                val defense = target.nShips +
                    if (target.owner == Player.Neutral) 0.0 else target.growthRate * eta
                if (target.owner != actor) {
                    fleetPotential += min(fleet.nShips, defense) * 0.30
                    if (fleet.nShips > defense) {
                        fleetPotential += target.growthRate * 100.0
                    }
                }
            }
            if (fleet?.owner == enemy) enemyShips += fleet.nShips
        }
        return ownShips - enemyShips + 96.0 * (ownGrowth - enemyGrowth) +
            2.5 * (ownPlanets - enemyPlanets) + fleetPotential
    }

    /** Event-driven tactical layer: defend exact visible losses, steal one tick after an
     * opponent-funded flip, or capture a source whose transporter and garrison are committed. */
    private fun chooseIntervalAction(
        state: GameState,
        capacities: Map<Planet, Double>,
        remaining: Int,
    ): Action? {
        buildDefenseOperation(state, capacities, remaining)?.let { plan ->
            return Action(player, plan.first.source.id, plan.target.id, plan.amount)
        }

        val enemy = player.opponent()
        var bestScore = Double.NEGATIVE_INFINITY
        var bestAction: Action? = null

        // Late-land immediately after an already visible enemy flip. The enemy pays the
        // neutral/defender cost; we pay only its post-combat remnant.
        for (target in state.planets.filter { it.owner != enemy }) {
            val flip = firstEnemyFlipTick(state, target, min(remaining, 260)) ?: continue
            for ((source, capacity) in capacities) {
                if (source.id == target.id || capacity <= 0.5) continue
                val eta = travelTicks(source, target)
                val lateness = eta - (flip + 1)
                if (lateness !in 0..4 || eta >= remaining) continue
                val before = project(state, target, eta)
                if (before.owner != enemy) continue
                val required = before.ships + 0.75 + target.growthRate * 5.0
                if (required > capacity) continue
                val score = 1_000.0 + target.growthRate * 600.0 - required -
                    lateness * 18.0 - eta * 0.02
                if (score > bestScore) {
                    bestScore = score
                    bestAction = Action(player, source.id, target.id, required)
                }
            }
        }
        if (bestAction != null) return bestAction

        // A planet with its transporter away is mechanically committed. Test a capture against
        // the single strongest ready reinforcement that can arrive near our landing time.
        for (target in state.planets.filter { it.owner == enemy && it.transporter != null }) {
            for ((source, capacity) in capacities) {
                if (source.id == target.id || capacity <= 0.5) continue
                val eta = travelTicks(source, target)
                if (eta >= remaining || eta > 220) continue
                val response = state.planets.asSequence()
                    .filter { it.owner == enemy && it.transporter == null && it.id != target.id }
                    .map { donor ->
                        Arrival(travelTicks(donor, target), enemy, max(0.0, donor.nShips - 0.35))
                    }
                    .filter { it.ships > 0.5 && it.tick <= eta + 12 }
                    .maxByOrNull { it.ships / (3.0 + it.tick * 0.05) }
                val extras = listOfNotNull(response)
                if (projectMany(state, target, min(remaining, eta + 20), extras).owner != enemy) continue
                var low = 0.0
                var high = capacity
                repeat(15) {
                    val amount = (low + high) / 2.0
                    val outcome = projectMany(
                        state, target, min(remaining, eta + 20),
                        extras + Arrival(eta, player, amount),
                    )
                    if (outcome.owner == player) high = amount else low = amount
                }
                val amount = min(capacity, high + 0.75 + target.growthRate * 6.0)
                val outcome = projectMany(
                    state, target, min(remaining, eta + 20),
                    extras + Arrival(eta, player, amount),
                )
                if (outcome.owner != player) continue
                val score = target.growthRate * 520.0 - amount - eta * 0.08
                if (score > bestScore && score > 0.0) {
                    bestScore = score
                    bestAction = Action(player, source.id, target.id, amount)
                }
            }
        }
        return bestAction
    }

    private fun firstEnemyFlipTick(state: GameState, target: Planet, horizon: Int): Int? {
        val enemy = player.opponent()
        if (arrivalsFor(state, target.id).none { it.owner == enemy }) return null
        for (tick in 1..horizon) {
            if (project(state, target, tick).owner == enemy) return tick
        }
        return null
    }

    /**
     * Receding-horizon operation planner. Unlike the root-action search, this values the
     * complete multi-launch campaign needed to defend or capture one planet. Only the first
     * launch is executed; the operation is rebuilt from the newly visible state next tick.
     */
    private fun chooseOperationAction(
        state: GameState,
        capacities: Map<Planet, Double>,
        remaining: Int,
    ): Action {
        buildDefenseOperation(state, capacities, remaining)?.let { plan ->
            activeOperation = Operation(OperationKind.DEFEND, plan.target.id, state.gameTick)
            return Action(player, plan.first.source.id, plan.target.id, plan.amount)
        }

        val active = activeOperation
        if (active != null) {
            val target = state.planets[active.targetId]
            val hostileIncoming = arrivalsFor(state, target.id).any { it.owner == player.opponent() }
            // If the top-level defense pass found no remaining deficit, this defense is fully
            // funded. Its donors stay locked, but unrelated free sources may start another job.
            if (active.kind == OperationKind.DEFEND) {
                activeOperation = null
            } else if (state.gameTick - active.startedTick > 220 ||
                (active.kind == OperationKind.CAPTURE && target.owner == player && !hostileIncoming)
            ) {
                activeOperation = null
            } else {
                val continuation = buildCaptureOperation(
                    state, target, capacities, remaining, continuation = true
                )
                if (continuation != null) {
                    return Action(
                        player, continuation.first.source.id, target.id, continuation.amount
                    )
                }
                // The campaign is fully funded with already committed fleets. Start a separate
                // operation from other free sources instead of idling until the first one lands.
                activeOperation = null
            }
        }

        val ownedNow = state.planets.count { it.owner == player }
        val pendingNeutralTargets = state.planets.mapNotNull { it.transporter }.filter {
            it.owner == player && state.planets[it.destinationIndex].owner == Player.Neutral
        }.map { it.destinationIndex }.distinct().size
        val buildingExpansionLead = state.gameTick < form.operationNeutralTicks &&
            ownedNow + pendingNeutralTargets <
            (initialOwnedPlanets ?: ownedNow) + form.operationNeutralGoal
        val consolidating = state.gameTick < form.operationPeaceTicks
        val eligibleTargets = state.planets.asSequence().filter {
            it.owner != player &&
                (!buildingExpansionLead || it.owner == Player.Neutral) &&
                (!consolidating || favorableNeutral(state, it))
        }
        val best = eligibleTargets
            .mapNotNull { buildCaptureOperation(state, it, capacities, remaining, continuation = false) }
            .maxByOrNull { it.score }
            ?: return Action.doNothing()

        if (best.score <= 0.0) return Action.doNothing()
        activeOperation = Operation(OperationKind.CAPTURE, best.target.id, state.gameTick)
        return Action(player, best.first.source.id, best.target.id, best.amount)
    }

    private fun buildDefenseOperation(
        state: GameState,
        capacities: Map<Planet, Double>,
        remaining: Int,
    ): OperationPlan? {
        var best: OperationPlan? = null
        for (target in state.planets.filter { it.owner == player }) {
            val hostile = arrivalsFor(state, target.id).filter { it.owner == player.opponent() }
            if (hostile.isEmpty()) continue
            val horizon = min(remaining, (hostile.maxOfOrNull { it.tick } ?: 1) + 36)
            if (projectMany(state, target, horizon, emptyList()).owner == player) continue

            val available = capacities.mapNotNull { (source, capacity) ->
                if (source.id == target.id || capacity <= 0.5) null
                else Donor(source, capacity, travelTicks(source, target))
            }.filter { it.eta < horizon }.toMutableList()
            val selected = mutableListOf<Donor>()
            val extras = mutableListOf<Arrival>()
            while (available.isNotEmpty()) {
                val launchDelay = selected.size
                val donor = available.maxByOrNull { candidate ->
                    val arrival = min(horizon, candidate.eta + launchDelay)
                    val outcome = projectMany(
                        state, target, horizon,
                        extras + Arrival(arrival, player, candidate.capacity),
                    )
                    projectionControl(outcome) /
                        (candidate.capacity + 2.0 + candidate.eta * 0.015)
                } ?: break
                available.remove(donor)
                selected += donor
                extras += Arrival(min(horizon, donor.eta + launchDelay), player, donor.capacity)
                if (projectMany(state, target, horizon, extras).owner == player) break
            }
            if (selected.isEmpty() || projectMany(state, target, horizon, extras).owner != player) continue
            val first = selected.minBy { it.eta }
            val score = target.growthRate * 500.0 + target.nShips -
                selected.sumOf { it.capacity } * 0.15 - first.eta * 0.02
            val plan = OperationPlan(OperationKind.DEFEND, target, first, first.capacity, score)
            if (best == null || plan.score > best!!.score) best = plan
        }
        return best
    }

    private fun buildCaptureOperation(
        state: GameState,
        target: Planet,
        capacities: Map<Planet, Double>,
        remaining: Int,
        continuation: Boolean,
    ): OperationPlan? {
        if (target.owner == player && !continuation) return null
        val donors = capacities.mapNotNull { (source, capacity) ->
            if (source.id == target.id || capacity <= 0.5) null
            else Donor(source, capacity, travelTicks(source, target))
        }.filter { it.eta < remaining }.toMutableList()
        if (donors.isEmpty()) return null

        val enemy = player.opponent()
        val earliestOurArrival = donors.minOf { it.eta }
        val neutralContestDeadline = earliestOurArrival + 16
        val replyLimit = if (target.owner == Player.Neutral) {
            min(1, form.responseBranches)
        } else form.responseBranches
        val opponentReplies = state.planets.asSequence()
            .filter { it.owner == enemy && it.transporter == null && it.id != target.id }
            .map { source -> Donor(source, max(0.0, source.nShips - 0.35), travelTicks(source, target)) }
            .filter {
                it.capacity > 0.5 && it.eta < remaining &&
                    (target.owner != Player.Neutral || it.eta <= neutralContestDeadline)
            }
            .sortedByDescending { it.capacity / (3.0 + it.eta * 0.08) }
            .take(replyLimit)
            .mapIndexed { index, donor -> Arrival(donor.eta + index, enemy, donor.capacity) }
            .toList()

        val maxEta = maxOf(
            donors.maxOfOrNull { it.eta } ?: 1,
            opponentReplies.maxOfOrNull { it.tick } ?: 1,
        )
        val horizon = min(remaining, min(260, max(120, maxEta + 40)))
        if (projectMany(state, target, horizon, opponentReplies).owner == player) return null

        val selected = mutableListOf<Donor>()
        val friendlyExtras = mutableListOf<Arrival>()
        while (donors.isNotEmpty()) {
            val launchDelay = selected.size
            val donor = donors.maxByOrNull { candidate ->
                val arrival = min(horizon, candidate.eta + launchDelay)
                val outcome = projectMany(
                    state, target, horizon,
                    opponentReplies + friendlyExtras + Arrival(arrival, player, candidate.capacity),
                )
                projectionControl(outcome) /
                    (candidate.capacity + 3.0 + candidate.eta * 0.02)
            } ?: break
            donors.remove(donor)
            selected += donor
            friendlyExtras += Arrival(
                min(horizon, donor.eta + launchDelay), player, donor.capacity
            )
            val outcome = projectMany(state, target, horizon, opponentReplies + friendlyExtras)
            if (outcome.owner == player && outcome.ships > 0.75 + target.growthRate * 8.0) break
        }

        val outcome = projectMany(state, target, horizon, opponentReplies + friendlyExtras)
        if (selected.isEmpty() || outcome.owner != player) return null
        val first = selected.first()
        val otherFriendly = selected.drop(1).mapIndexed { index, donor ->
            Arrival(min(horizon, donor.eta + index + 1), player, donor.capacity)
        }
        var low = 0.0
        var high = first.capacity
        repeat(15) {
            val amount = (low + high) / 2.0
            val firstArrival = Arrival(min(horizon, first.eta), player, amount)
            val trial = projectMany(
                state, target, horizon, opponentReplies + otherFriendly + firstArrival
            )
            if (trial.owner == player && trial.ships > 0.75) high = amount else low = amount
        }
        val amount = min(first.capacity, high + 0.75 + target.growthRate * 8.0)
        val total = amount + selected.drop(1).sumOf { it.capacity }
        val futureTicks = min(600, remaining)
        val ownershipSwing = if (target.owner == enemy) 2.0 else 1.0
        val strategicValue = target.growthRate * futureTicks * ownershipSwing +
            if (target.owner == enemy) target.nShips * 0.45 else 0.0
        val lockCost = selected.sumOf { it.capacity * it.eta } * 0.003
        val continuationBonus = if (continuation) 35.0 else 0.0
        val ownSources = state.planets.filter { it.owner == player }
        val enemySources = state.planets.filter { it.owner == enemy }
        val ownDistance = ownSources.minOfOrNull { it.position.distance(target.position) } ?: 640.0
        val enemyDistance = enemySources.minOfOrNull { it.position.distance(target.position) } ?: 640.0
        val positionAdvantage = if (target.owner == Player.Neutral) {
            (enemyDistance - ownDistance) * 0.02
        } else 0.0
        val score = (strategicValue - total - lockCost) / (total + 5.0) +
            target.growthRate * 18.0 + continuationBonus + positionAdvantage
        return OperationPlan(OperationKind.CAPTURE, target, first, amount, score)
    }

    private fun favorableNeutral(state: GameState, target: Planet): Boolean {
        if (target.owner != Player.Neutral) return false
        val ownDistance = state.planets.asSequence().filter { it.owner == player }
            .minOfOrNull { it.position.distance(target.position) } ?: return false
        val enemyDistance = state.planets.asSequence().filter { it.owner == player.opponent() }
            .minOfOrNull { it.position.distance(target.position) } ?: return true
        return ownDistance <= enemyDistance + 15.0
    }

    private fun projectionControl(projection: Projection): Double = when {
        projection.owner == player -> 1_000_000.0 + projection.ships
        projection.owner == player.opponent() -> -1_000_000.0 - projection.ships
        else -> -projection.ships
    }

    private fun urgentRescue(
        state: GameState,
        capacities: Map<Planet, Double>,
        remaining: Int,
    ): Action? {
        var bestScore = Double.NEGATIVE_INFINITY
        var bestAction: Action? = null
        for (target in state.planets.filter { it.owner == player }) {
            val hostile = arrivalsFor(state, target.id).filter { it.owner == player.opponent() }
            if (hostile.isEmpty()) continue
            val horizon = min(remaining, (hostile.maxOfOrNull { it.tick } ?: 0) + 28)
            if (project(state, target, horizon).owner == player) continue
            for ((source, capacity) in capacities) {
                if (source.id == target.id || capacity <= 0.5) continue
                val eta = travelTicks(source, target)
                if (eta >= horizon) continue
                if (project(
                        state, target, horizon, Arrival(eta, player, capacity)
                    ).owner != player
                ) continue
                var low = 0.0
                var high = capacity
                repeat(14) {
                    val amount = (low + high) / 2.0
                    val outcome = project(state, target, horizon, Arrival(eta, player, amount))
                    if (outcome.owner == player && outcome.ships > 0.5) high = amount else low = amount
                }
                val amount = min(capacity, high + 0.75 + target.growthRate * 8.0)
                val score = target.growthRate * 220.0 + target.nShips - amount - eta * 0.02
                if (score > bestScore) {
                    bestScore = score
                    bestAction = Action(player, source.id, target.id, amount)
                }
            }
        }
        return bestAction
    }

    private fun generateRawCandidates(
        state: GameState,
        capacities: Map<Planet, Double>,
        remaining: Int,
    ): List<Candidate> {
        val candidates = ArrayList<Candidate>()
        val horizon = min(remaining, 180)
        for ((source, capacity) in capacities) {
            if (capacity <= 0.5) continue
            for (target in state.planets) {
                if (target.id == source.id) continue
                val eta = travelTicks(source, target)
                if (eta >= horizon || eta >= remaining) continue
                val hostileIncoming = arrivalsFor(state, target.id).any { it.owner == player.opponent() }
                if (target.owner == player && !hostileIncoming) continue

                val amounts = if (target.owner == player && hostileIncoming) {
                    doubleArrayOf(capacity)
                } else doubleArrayOf(capacity, capacity * 0.55)
                val committedFriendly = state.planets.mapNotNull { it.transporter }.filter {
                    it.owner == player && it.destinationIndex == target.id
                }.sumOf { it.nShips }
                val baseline = project(state, target, horizon)
                for (amount in amounts) {
                    if (amount <= 0.5) continue
                    val after = project(state, target, horizon, Arrival(eta, player, amount))
                    var score = utility(after) - utility(baseline) - amount
                    score += when (target.owner) {
                        Player.Neutral -> target.growthRate * 28.0
                        player.opponent() -> target.growthRate * 48.0
                        else -> if (after.owner == player && baseline.owner != player) 12.0 else 0.0
                    }
                    if (target.owner == player.opponent() && target.transporter != null) {
                        score += form.exposedSourceBonus / (target.nShips + 1.0)
                    }
                    if (target.owner != player && committedFriendly > 0.0) {
                        score += form.focusBonus * committedFriendly / (target.nShips + 4.0)
                    }
                    if (after.owner == player && baseline.owner != player) score += 4.0
                    score -= eta * form.distanceTax
                    candidates += Candidate(score, Action(player, source.id, target.id, amount))
                }
            }
        }
        return candidates.sortedByDescending { it.score }.take(form.rolloutWidth)
    }

    private fun chooseByLearnedResponses(
        state: GameState,
        baseCandidates: List<Candidate>,
        capacities: Map<Planet, Double>,
        remaining: Int,
    ): Action {
        val enemy = player.opponent()
        val predictions = OpponentPolicyModel.topActions(state, params, enemy, limit = 3)
        if (predictions.isEmpty()) return chooseByRollout(state, baseCandidates)

        val candidates = ArrayList<Candidate>(baseCandidates.size + 12)
        for (candidate in baseCandidates) {
            val counterBonus = predictions.filter {
                it.action.sourcePlanetId == candidate.action.destinationPlanetId
            }.sumOf { it.score * 20.0 }
            candidates += candidate.copy(score = candidate.score + counterBonus)
        }
        candidates += learnedDefenseCandidates(state, capacities, predictions, remaining)
        val shortlist = candidates
            .distinctBy {
                Triple(
                    it.action.sourcePlanetId,
                    it.action.destinationPlanetId,
                    (it.action.numShips * 10.0).toInt(),
                )
            }
            .sortedByDescending { it.score }
            .take(form.rolloutWidth)
        if (shortlist.isEmpty()) return Action.doNothing()

        val branches = predictions.map { it.action } + Action.doNothing()
        val deadline = System.nanoTime() + form.searchBudgetMs * 1_000_000L
        val depth = min(form.rolloutDepth, remaining)
        var bestAction = shortlist.first().action
        var bestScore = Double.NEGATIVE_INFINITY
        var roots = 0
        for (candidate in shortlist) {
            if (roots >= 3 && System.nanoTime() >= deadline) break
            val branchValues = ArrayList<Double>(branches.size)
            for (opponentAction in branches) {
                val model = ForwardModel(state.deepCopy(), params)
                var tick = 0
                while (tick < depth && !model.isTerminal()) {
                    model.step(mapOf(
                        player to if (tick == 0) candidate.action else Action.doNothing(),
                        enemy to if (tick == 0) opponentAction else Action.doNothing(),
                    ))
                    tick++
                }
                branchValues += rolloutValue(model, player)
            }
            val worst = branchValues.minOrNull() ?: Double.NEGATIVE_INFINITY
            val mean = branchValues.average()
            val score = worst + mean * 0.18 + candidate.score * 3.0
            if (score > bestScore) {
                bestScore = score
                bestAction = candidate.action
            }
            roots++
        }
        return bestAction
    }

    /**
     * Keep the learned policy's operation choice, but reject its two most damaging failure
     * modes: overlooking a visible loss and stripping a source that must absorb an incoming
     * fleet. The remaining learned shortlist is evaluated in the exact forward model against
     * the opponent model's highest-probability replies. This is deliberately root-only so the
     * decision stays inside the competition budget.
     */
    private fun chooseSafeLearnedAction(
        state: GameState,
        capacities: Map<Planet, Double>,
        remaining: Int,
    ): Action {
        buildDefenseOperation(state, capacities, remaining)?.let { plan ->
            return Action(player, plan.first.source.id, plan.target.id, plan.amount)
        }

        val learned = OpponentPolicyModel.topActions(
            state,
            params,
            player,
            limit = if (form.neutralFirstTicks > 0) 10 else form.learnedCandidateLimit,
            useHist = form.learnedHistModel,
        )
        val candidates = learned.mapNotNull { prediction ->
            val source = state.planets.getOrNull(prediction.action.sourcePlanetId)
                ?: return@mapNotNull null
            val capacity = capacities[source] ?: return@mapNotNull null
            if (capacity <= 0.5) return@mapNotNull null
            val amount = min(prediction.action.numShips, capacity)
            if (amount <= 0.5) return@mapNotNull null
            prediction.copy(
                action = Action(
                    player,
                    prediction.action.sourcePlanetId,
                    prediction.action.destinationPlanetId,
                    amount,
                ),
            )
        }.distinctBy {
            Triple(
                it.action.sourcePlanetId,
                it.action.destinationPlanetId,
                (it.action.numShips * 10.0).toInt(),
            )
        }.take(form.rolloutWidth)
        if (candidates.isEmpty()) return Action.doNothing()

        val ownedNow = state.planets.count { it.owner == player }
        val pendingNeutralTargets = state.planets.mapNotNull { it.transporter }.filter {
            it.owner == player && state.planets[it.destinationIndex].owner == Player.Neutral
        }.map { it.destinationIndex }.distinct().size
        val buildingExpansionLead = state.gameTick < form.neutralFirstTicks &&
            ownedNow + pendingNeutralTargets <
            (initialOwnedPlanets ?: ownedNow) + form.neutralCaptureGoal
        val phaseCandidates = if (buildingExpansionLead) {
            val neutralCandidates = candidates.filter {
                state.planets[it.action.destinationPlanetId].owner == Player.Neutral
            }
            if (form.earlyEnemyEtaLimit > 0) {
                candidates.filter { candidate ->
                    val action = candidate.action
                    val target = state.planets[action.destinationPlanetId]
                    target.owner == Player.Neutral ||
                        (target.owner == player.opponent() && travelTicks(
                            state.planets[action.sourcePlanetId], target
                        ) <= form.earlyEnemyEtaLimit)
                }.ifEmpty { neutralCandidates.ifEmpty { candidates } }
            } else neutralCandidates.ifEmpty { candidates }
        } else candidates

        return phaseCandidates.maxBy { candidate ->
            val action = candidate.action
            val target = state.planets[action.destinationPlanetId]
            val source = state.planets[action.sourcePlanetId]
            val eta = travelTicks(source, target)
            val horizon = min(remaining, max(eta + 48, 120))
            val baseline = project(state, target, horizon)
            val after = project(
                state,
                target,
                horizon,
                Arrival(eta, player, action.numShips),
            )
            val controlSwing = utility(after) - utility(baseline)
            val captureBonus = if (after.owner == player && baseline.owner != player) {
                target.growthRate * (max(0, horizon - eta) + 80.0) +
                    if (baseline.owner == player.opponent()) 24.0 else 0.0
            } else 0.0
            val lockWeight = form.transporterLockWeight *
                if (player == Player.Player2) form.player2LockWeightMultiplier else 1.0
            candidate.score * form.learnedPriorWeight + controlSwing + captureBonus -
                action.numShips * 0.65 - eta * 0.02 -
                lockWeight * source.growthRate * eta
        }.action
    }

    private fun learnedDefenseCandidates(
        state: GameState,
        capacities: Map<Planet, Double>,
        predictions: List<OpponentPolicyModel.Prediction>,
        remaining: Int,
    ): List<Candidate> {
        val enemy = player.opponent()
        val rescues = ArrayList<Candidate>()
        for (prediction in predictions) {
            val predicted = prediction.action
            val target = state.planets[predicted.destinationPlanetId]
            if (target.owner != player) continue
            val enemySource = state.planets[predicted.sourcePlanetId]
            val enemyEta = travelTicks(enemySource, target)
            val horizon = min(remaining, enemyEta + 28)
            val enemyArrival = Arrival(enemyEta, enemy, predicted.numShips)
            val baseline = projectMany(state, target, horizon, listOf(enemyArrival))
            if (baseline.owner == player && baseline.ships > 1.0) continue
            for ((source, capacity) in capacities) {
                if (source.id == target.id || capacity <= 0.5) continue
                val eta = travelTicks(source, target)
                if (eta >= horizon) continue
                val full = projectMany(
                    state, target, horizon,
                    listOf(enemyArrival, Arrival(eta, player, capacity)),
                )
                if (full.owner != player) continue
                var low = 0.0
                var high = capacity
                repeat(14) {
                    val amount = (low + high) / 2.0
                    val result = projectMany(
                        state, target, horizon,
                        listOf(enemyArrival, Arrival(eta, player, amount)),
                    )
                    if (result.owner == player && result.ships > 0.5) high = amount else low = amount
                }
                val amount = min(capacity, high + 0.75 + target.growthRate * 6.0)
                val score = 80.0 + prediction.score * 180.0 + target.growthRate * 240.0 -
                    amount * 0.08 - eta * 0.02
                rescues += Candidate(score, Action(player, source.id, target.id, amount))
            }
        }
        return rescues
    }

    private fun chooseStaticRoot(state: GameState, candidates: List<Candidate>): Action {
        val shortlist = candidates.sortedByDescending { it.score }.take(form.rolloutWidth)
        val deadline = System.nanoTime() + form.searchBudgetMs * 1_000_000L
        var scored = shortlist.map { candidate ->
            candidate to staticRootValue(state, candidate.action, min(160, params.maxTicks - state.gameTick))
        }.sortedByDescending { it.second }
        var depth = 320
        while (System.nanoTime() < deadline && depth <= form.rolloutDepth && scored.isNotEmpty()) {
            val survivors = scored.take(max(2, scored.size / 3))
            scored = survivors.map { (candidate, _) ->
                candidate to staticRootValue(
                    state, candidate.action, min(depth, params.maxTicks - state.gameTick)
                )
            }.sortedByDescending { it.second }
            depth *= 2
        }
        return scored.firstOrNull()?.first?.action ?: shortlist.first().action
    }

    private fun staticRootValue(state: GameState, action: Action, depth: Int): Double {
        val model = ForwardModel(state.deepCopy(), params)
        var tick = 0
        while (tick < depth && !model.isTerminal()) {
            model.step(mapOf(
                player to if (tick == 0) action else Action.doNothing(),
                player.opponent() to Action.doNothing(),
            ))
            tick++
        }
        return rolloutValue(model, player)
    }

    /**
     * Validate the best heuristic dispatches in the real forward model. Both sides use the
     * same deliberately cheap expansion/attack policy after the root. The opponent remains
     * static except for fleets already in flight, matching the modelling assumption documented
     * by the Anti WCCI winner slides; opponent modelling is a separate later experiment.
     */
    private fun chooseByRollout(state: GameState, candidates: List<Candidate>): Action {
        val shortlist = candidates.sortedByDescending { it.score }.take(form.rolloutWidth)
        val budgetNanos = form.searchBudgetMs * 1_000_000L
        val started = System.nanoTime()
        val deadline = started + budgetNanos
        val rng = Random(state.gameTick * 65_537 + player.ordinal * 977 + state.planets.size)
        var bestAction = shortlist.first().action
        var bestScore = Double.NEGATIVE_INFINITY
        var iteration = 0
        val minimumRoots = min(3, shortlist.size)

        do {
            if (iteration >= minimumRoots && budgetNanos > 0L && System.nanoTime() >= deadline) break
            val candidate = shortlist[iteration % shortlist.size]
            val completedRounds = iteration / shortlist.size
            val requestedDepth = when {
                completedRounds >= 8 -> form.rolloutDepth
                completedRounds >= 3 -> min(form.rolloutDepth, 260)
                else -> min(form.rolloutDepth, 140)
            }
            val depth = min(requestedDepth, params.maxTicks - state.gameTick)
            val model = ForwardModel(state.deepCopy(), params)
            var tick = 0
            while (tick < depth && !model.isTerminal()) {
                if (tick > 0 && tick % 8 == 0 && budgetNanos > 0L && System.nanoTime() >= deadline) break
                val myAction = if (tick == 0) candidate.action else rolloutAction(model.state, player, rng)
                val theirAction = if (form.modelOpponent) {
                    rolloutAction(model.state, player.opponent(), rng)
                } else Action.doNothing()
                model.step(mapOf(player to myAction, player.opponent() to theirAction))
                tick++
            }
            val score = rolloutValue(model, player) + candidate.score * 4.0
            if (score > bestScore) {
                bestScore = score
                bestAction = candidate.action
            }
            iteration++
        } while (
            iteration < shortlist.size &&
            (iteration < minimumRoots || budgetNanos == 0L || System.nanoTime() < deadline)
        )
        return bestAction
    }

    private fun rolloutValue(model: ForwardModel, actor: Player): Double {
        if (model.isTerminal()) {
            val leader = model.getLeader()
            if (leader == actor) return 1_000_000.0
            if (leader == actor.opponent()) return -1_000_000.0
        }
        val state = model.state
        var ownShips = 0.0
        var enemyShips = 0.0
        var ownGrowth = 0.0
        var enemyGrowth = 0.0
        var ownPlanets = 0
        var enemyPlanets = 0
        var ownConcave = 0.0
        var enemyConcave = 0.0
        for (planet in state.planets) {
            when (planet.owner) {
                actor -> {
                    ownShips += planet.nShips; ownGrowth += planet.growthRate; ownPlanets++
                    ownConcave += sqrt(max(0.0, planet.nShips) + 1.0)
                }
                actor.opponent() -> {
                    enemyShips += planet.nShips; enemyGrowth += planet.growthRate; enemyPlanets++
                    enemyConcave += sqrt(max(0.0, planet.nShips) + 1.0)
                }
                else -> Unit
            }
            val fleet = planet.transporter
            if (form.countTransitInEval) {
                if (fleet?.owner == actor) ownShips += fleet.nShips
                if (fleet?.owner == actor.opponent()) enemyShips += fleet.nShips
            }
        }
        val material = if (form.concaveEval) {
            4.0 * (ownConcave - enemyConcave) + 0.20 * (ownShips - enemyShips)
        } else ownShips - enemyShips
        return material +
            form.growthEvalWeight * (ownGrowth - enemyGrowth) +
            form.planetEvalWeight * (ownPlanets - enemyPlanets)
    }

    /** Fast symmetric policy used only inside rollouts. */
    private fun rolloutAction(state: GameState, actor: Player, rng: Random): Action {
        val options = ArrayList<Pair<Double, Action>>()
        val enemy = actor.opponent()
        val ready = state.planets.filter { it.owner == actor && it.transporter == null && it.nShips > 1.0 }
        val combinedCapacity = ready.sumOf { max(0.0, it.nShips - 0.35) }
        for (source in ready) {
            val capacity = source.nShips - 0.35
            for (target in state.planets) {
                if (target.id == source.id) continue
                val eta = travelTicks(source, target)
                if (target.owner == actor) {
                    val hostile = arrivalsFor(state, target.id).filter { it.owner == enemy }
                    if (hostile.isEmpty()) continue
                    val rescueHorizon = min(180, (hostile.maxOfOrNull { it.tick } ?: eta) + 24)
                    val baseline = project(state, target, rescueHorizon)
                    if (baseline.owner == actor && baseline.ships > 1.0) continue
                    if (project(
                            state, target, rescueHorizon, Arrival(eta, actor, capacity)
                        ).owner != actor
                    ) continue
                    var low = 0.0
                    var high = capacity
                    repeat(12) {
                        val amount = (low + high) / 2.0
                        val saved = project(
                            state, target, rescueHorizon, Arrival(eta, actor, amount)
                        )
                        if (saved.owner == actor && saved.ships > 0.5) high = amount else low = amount
                    }
                    val amount = min(capacity, high + 0.75 + target.growthRate * 8.0)
                    val urgency = 30.0 + target.growthRate * 120.0 - eta * 0.01
                    options += urgency to Action(actor, source.id, target.id, amount)
                    continue
                }
                var defense = target.nShips
                if (target.owner != Player.Neutral) defense += target.growthRate * eta

                // Credit/debit fleets that are already committed to this target.
                for (fleetSource in state.planets) {
                    val fleet = fleetSource.transporter ?: continue
                    if (fleet.destinationIndex != target.id) continue
                    if (fleet.owner == actor) defense -= fleet.nShips else if (fleet.owner == enemy) defense += fleet.nShips
                }

                val required = max(0.55, defense + 0.65)
                val productionSwing = target.growthRate * max(0, 220 - eta) *
                    if (target.owner == enemy) 2.0 else 1.0
                if (required <= capacity) {
                    val score = (productionSwing - max(0.0, defense)) / (required + 3.0) - eta * 0.0015
                    if (score > 0.0) options += score to Action(actor, source.id, target.id, required)
                } else if (target.owner == enemy && combinedCapacity > required * 1.03) {
                    val score = productionSwing / (required + 8.0) - eta * 0.0015
                    if (score > 0.0) options += score to Action(actor, source.id, target.id, capacity)
                }
            }
        }
        if (options.isEmpty()) return Action.doNothing()
        val top = options.sortedByDescending { it.first }.take(5)
        if (top.size == 1 || rng.nextDouble() < 0.62) return top.first().second
        return top[rng.nextInt(top.size)].second
    }

    /** Maximum we can remove without allowing a currently visible attack to flip the source. */
    private fun safeDispatchCapacity(state: GameState, source: Planet, horizon: Int): Double {
        val hostileArrivals = arrivalsFor(state, source.id).filter { it.owner == player.opponent() }
        if (hostileArrivals.isEmpty()) return max(0.0, source.nShips - 0.35)

        val dangerHorizon = min(horizon, (hostileArrivals.maxOfOrNull { it.tick } ?: 0) + 16)
        // Holding cannot save this planet: evacuate or inflict damage with doomed troops.
        if (project(state, source, dangerHorizon, null, source.nShips).owner != player) {
            return max(0.0, source.nShips - 0.10)
        }

        var low = 0.0
        var high = max(0.0, source.nShips - 0.35)
        repeat(16) {
            val removed = (low + high) / 2.0
            val outcome = project(state, source, dangerHorizon, null, source.nShips - removed)
            if (outcome.owner == player && outcome.ships > 0.25) low = removed else high = removed
        }
        return low
    }

    private fun evaluateDispatch(
        state: GameState,
        source: Planet,
        target: Planet,
        capacity: Double,
        combinedCapacity: Double,
        eta: Int,
        horizon: Int,
    ): Candidate? {
        val baseline = project(state, target, horizon)
        val imminent = project(state, target, min(horizon, eta + 24))
        val committedFriendly = state.planets.mapNotNull { it.transporter }.filter {
            it.owner == player && it.destinationIndex == target.id
        }.sumOf { it.nShips }

        // Friendly-to-friendly moves are only useful as rescues of a planet forecast to fall.
        val rescue = target.owner == player && (baseline.owner != player || imminent.owner != player)
        if (target.owner == player && !rescue) return null

        // Find the least force that produces friendly control at the strategic horizon.
        val full = Arrival(eta, player, capacity)
        if (project(state, target, horizon, full).owner != player) {
            if (!form.coordinatedAttacks) return null
            if (target.owner != player.opponent()) return null
            // Permit the first leg of a coordinated attack. The following ticks see this
            // committed fleet and can complete the attack from another ready source.
            val coordinated = project(
                state, target, horizon, Arrival(eta, player, combinedCapacity)
            )
            if (coordinated.owner != player) return null
            val afterDamage = project(state, target, horizon, full)
            val damage = utility(afterDamage) - utility(baseline)
            val score = (damage - capacity + target.growthRate * 45.0) / (capacity + 3.0) -
                eta * form.distanceTax * 0.35 +
                form.focusBonus * committedFriendly / (target.nShips + 4.0)
            if (score <= 0.0) return null
            return Candidate(score, Action(player, source.id, target.id, capacity))
        }

        var low = 0.0
        var high = capacity
        repeat(18) {
            val ships = (low + high) / 2.0
            val result = project(state, target, horizon, Arrival(eta, player, ships))
            if (result.owner == player && result.ships > 0.15) high = ships else low = ships
        }

        val strongestCounter = if (form.counterWeight > 0.0 && target.owner != player) {
            state.planets.filter {
                it.owner == player.opponent() && it.transporter == null &&
                    travelTicks(it, target) <= eta + 28
            }.maxOfOrNull { max(0.0, it.nShips - 0.35) } ?: 0.0
        } else 0.0
        val safety = 0.55 + target.growthRate * form.safetyTicks +
            form.counterWeight * strongestCounter
        if (form.counterWeight > 0.0 && high + safety > capacity && !rescue) return null
        val amount = min(capacity, high + safety)
        if (amount <= 0.5) return null

        val after = project(state, target, horizon, Arrival(eta, player, amount))
        if (after.owner != player) return null

        val baseUtility = utility(baseline)
        val afterUtility = utility(after)
        var net = afterUtility - baseUtility - amount

        // Ownership value is already represented by future production in the projection. These
        // terms encode tempo, denial, and uncertainty outside the finite planning horizon.
        net *= when (target.owner) {
            Player.Neutral -> form.neutralBias
            player.opponent() -> form.enemyBias
            Player.Player1, Player.Player2 -> 1.0
        }
        if (rescue) net += 8.0 + 2.0 * target.growthRate * (horizon - eta)
        if (target.owner == player.opponent()) net += target.growthRate * 34.0
        net -= eta * form.distanceTax

        // Prefer efficient actions and break near-ties toward high-growth, short routes.
        val efficiency = net / (amount + 3.0)
        val score = efficiency + target.growthRate * 0.22 - eta * 0.0004 +
            form.focusBonus * committedFriendly / (target.nShips + 4.0)
        val dispatchAmount = if (form.fullPayload) capacity else amount
        return Candidate(score, Action(player, source.id, target.id, dispatchAmount))
    }

    private fun utility(projection: Projection): Double = when (projection.owner) {
        player -> projection.ships
        player.opponent() -> -projection.ships
        else -> 0.0
    }

    /** Exact one-planet event projection for all fleets already visible plus one candidate fleet. */
    private fun project(
        state: GameState,
        planet: Planet,
        horizon: Int,
        extra: Arrival? = null,
        initialShips: Double = planet.nShips,
    ): Projection = projectMany(state, planet, horizon, listOfNotNull(extra), initialShips)

    private fun projectMany(
        state: GameState,
        planet: Planet,
        horizon: Int,
        extras: List<Arrival>,
        initialShips: Double = planet.nShips,
    ): Projection {
        var owner = planet.owner
        var ships = initialShips
        var now = 0
        val events = arrivalsFor(state, planet.id).toMutableList()
        events.addAll(extras.filter { it.tick <= horizon })
        events.sortBy { it.tick }

        var index = 0
        while (index < events.size) {
            val tick = events[index].tick
            if (tick > horizon) break
            if (owner != Player.Neutral) ships += planet.growthRate * (tick - now)
            now = tick

            var p1 = 0.0
            var p2 = 0.0
            while (index < events.size && events[index].tick == tick) {
                val event = events[index++]
                if (event.owner == Player.Player1) p1 += event.ships
                if (event.owner == Player.Player2) p2 += event.ships
            }

            if (owner == Player.Neutral) {
                val balance = p1 - p2
                ships -= kotlin.math.abs(balance)
                if (ships < 0.0) {
                    owner = if (balance > 0.0) Player.Player1 else Player.Player2
                    ships = -ships
                }
            } else {
                val own = if (owner == Player.Player1) p1 else p2
                val hostile = if (owner == Player.Player1) p2 else p1
                ships += own - hostile
                if (ships < 0.0) {
                    owner = owner.opponent()
                    ships = -ships
                }
            }
        }

        if (owner != Player.Neutral) ships += planet.growthRate * (horizon - now)
        return Projection(owner, ships)
    }

    private fun arrivalsFor(state: GameState, destinationId: Int): List<Arrival> =
        state.planets.mapNotNull { source ->
            val fleet = source.transporter ?: return@mapNotNull null
            if (fleet.destinationIndex != destinationId) return@mapNotNull null
            Arrival(arrivalTicks(fleet, state.planets[destinationId]), fleet.owner, fleet.nShips)
        }

    private fun travelTicks(source: Planet, target: Planet): Int {
        val effective = max(0.0, source.position.distance(target.position) - target.radius)
        return max(1, ceil(effective / params.transporterSpeed).toInt() + 1)
    }

    private fun arrivalTicks(fleet: Transporter, target: Planet): Int {
        val effective = max(0.0, fleet.s.distance(target.position) - target.radius)
        return max(1, ceil(effective / params.transporterSpeed).toInt() + 1)
    }
}
