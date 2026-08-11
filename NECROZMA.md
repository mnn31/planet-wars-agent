# NECROZMA — building our own anti-1

**Workstream:** adversarial. Build an agent that weaponises the defects shared by the *whole*
Planet Wars CoG field, the way `anti-1` appears to have been built from the 2025 field.

**Notebook discipline.** This file is Necrozma's notebook only. `EXPERIMENTS.md` belongs to the
main lineage (Wolfe's Incineroar workstream) and is never written to from here. Code lives in
`ours/sparring/necrozma/` plus additions under `ours/sparring/`; `ours/RheaAgent.kt`,
`ours/FastSim.kt`, `ours/RunExp.kt` and `ours/server/` are read-only for this workstream.

**Measurement protocol (fixed for the whole session).** Another agent is running experiments on
this machine, so every number below is taken with `fixed=<N>` rollout mode (iteration-capped,
load-immune) and harness concurrency `conc <= 5`. Wall-clock budgets are never used as an
independent variable. Mirrored seeded pairs via `ours.harness.MatchRunner.playPair`; Wilson 95%
CIs on every cell; screen on one seed, confirm on a virgin seed.

---

## 0. Engine ground truth

Everything in the defect taxonomy is measured against this. Sources: `ForwardModel.kt`,
`GameState.kt`, `GameStateFactory.kt`, `GameParamGenerator.kt`, and `ours/FastSim.kt` (which
replays the reference arithmetic bit-exactly, so it is the arbiter).

### 0.1 The launch lock

```kotlin
if (source.transporter == null && source.owner == player && source.nShips >= action.numShips)
```

A planet has **at most one transporter in flight**. Launching locks that planet — it cannot
launch again, defensively or offensively, until the fleet lands. Combined with **one action per
player per tick**, a player's action bandwidth is hard-capped and every launch is a commitment of
a scarce resource, not just of ships. This is the single most under-modelled mechanic in the
field.

### 0.2 Arrival, and the exact ETA

`updateTransporters` tests arrival **before** advancing the transporter:

```kotlin
if (transporter.s.distance(destinationPlanet.position) < destinationPlanet.radius) { arrive }
else { transporter.s += transporter.v }
```

Let `d` = centre-to-centre distance, `r` = **target** radius, `v` = `transporterSpeed`. Ticks
elapsed from the launch tick to the tick the ships resolve:

```
k_true = floor((d - r) / v) + 2
```

`FastSim.arriveTicks` stores `k_true - 1` (the number of `tRemain` decrements) and computes it by
literally replaying the reference loop, so it is exact including floating-point.

Two facts the field mostly misses:

- **the target radius is subtracted, not the source's.** `radius = growthRate * 200` and league
  `growthRate ∈ [0.05, 0.2]`, so `r ∈ [10, 40]`, while `v ∈ [2.0, 5.0]` is drawn per game.
  `r / v` therefore ranges to **20 ticks**. The radius correction is *largest for exactly the
  planets worth fighting over*, because radius is a monotone function of growth rate.
- the defender grows on **every one of those `k_true` ticks**, including the resolution tick
  (`updatePlayerPlanet` adds `growthRate` first, then applies pending).

### 0.3 Combat resolution

Neutral (`updateNeutralPlanet`) — **neutrals do not grow**:
```
nShips -= |p1in - p2in| ; if (nShips < 0) { owner = sign(p1in - p2in); nShips = -nShips }
```
so capturing a neutral holding `N` needs **strictly more than `N`**; `N + 1` works and `N` exactly
leaves it neutral with 0 ships.

Owned (`updatePlayerPlanet`):
```
nShips += growthRate
nShips += ownIncoming - opponentIncoming
if (nShips < 0) { owner = opponent; nShips = -nShips }
```

Consequences that matter for exploitation:

1. **Same-tick arrivals cancel 1:1 before ownership is tested.** A defensive reinforcement that
   lands on the *same tick* as an attack is worth exactly as much as a defender already sitting
   on the planet — no more, no less. Landing one tick late is worth nothing at all if the planet
   flipped; landing one tick early is worth full value plus one tick of growth.
2. **A failed attack is not free for the defender**: it still deletes its own size from the
   garrison. This is why "attrition looks like progress" to a linear objective.
3. **Ownership flips leave the *surplus* as the new garrison.** A fleet of `X` onto a neutral
   holding `G` leaves `X - G` — the attacker pays `G` ships to open the planet up, and whoever
   arrives next only has to beat `X - G`. This is the field's most consistently exploitable
   pattern (our own E5).

### 0.4 Scoring and the clock

`ForwardModel.getShips` sums **garrisons only**. `maxTicks = 2000`, terminal when
`gameTick > maxTicks` *or* a player owns no planets.

- **in-transit ships score zero.** A launch that lands after tick 2000 is a pure, total loss of
  those ships.
- elimination is a terminal condition and in practice *the* win condition: EXPERIMENTS.md 24.2b
  measured 0 of 30 games reaching the clock, mean length ~630 ticks. An agent optimising margin
  rather than sign is optimising the wrong thing (this is the finding behind Masked Royal's
  `evalSquash`).

### 0.5 Map generation

`GameStateFactory` builds one half-map and **point-reflects it**: `(x, y) -> (W - x, H - y)`.
Maps are exactly symmetric, players start with mirrored holdings, and `numPlanets ∈ [10, 30]`
even, `initialNeutralRatio ∈ [0.25, 0.35]`. So there is no map-side asymmetry to exploit — every
edge has to come from policy.

---

## 1. Prior evidence that constrains the design (the Contrarian's opening statement)

This project is the second adversarial program in this repo. The first one, **AntiCat**
(EXPERIMENTS.md §17, §19, §23.6), was built the obvious way and it **failed three times**. Its
results are the null hypothesis Necrozma has to beat, and they are quoted here in full because
every exploit proposed below has to argue against them.

AntiCat had white-box knowledge of our own agent and implemented five reasoned counter-exploits
(E1 favourable interception, E2 attack upgrading against reinforcement, E3 prefer locked-out
targets, E4 payback gate, E5 delayed neutral snipe), layered on a *peer-strength* RHEA base at an
identical rollout budget so that any edge was attributable to counter-knowledge alone.

| AntiCat configuration | win rate vs Incineroar | Wilson 95% CI |
|---|---|---|
| control — no counter-knowledge (a mirror) | 41.7% | [24.5%, 61.2%] |
| E1 only — favourable interception | 41.7% | [24.5%, 61.2%] |
| E2 only — attack upgrading | **33.3%** | [18.0%, 53.3%] |
| E4 only — payback gate | 41.7% | [24.5%, 61.2%] |
| all four together | **20.8%** | [9.2%, 40.5%] |
| **`sizeFloor` base, no overrides at all** | **75.0%** *SIG* | [55.1%, 88.0%] |

Round 3, rebuilt against Incineroar-Z on a virgin seed, found nothing significant at all
(54.2% control, 41.7% E1, 45.8% E5).

**The three lessons, stated as constraints on Necrozma:**

- **L1 — counter-rules bolted onto a strong search lose, monotonically.** Zero overrides 41.7%,
  one override 33–42%, four overrides 20.8%. Each override replaces a move chosen by a
  1200-rollout search with a move chosen by a one-ply rule. *Necrozma must contain no override
  layer.*
- **L2 — the leverage is in the objective and the action encoding, not in the policy that
  consults them.** The only change that ever produced a significant edge was `sizeFloor`, a fix
  to what fleet sizes the search could *express*. Likewise `evalSquash` (Masked Royal, +69.5%
  over Z) was a change to what the objective *prices*. *Necrozma's exploits must be expressed as
  action-generation and evaluation, not as rules.*
- **L3 — a pessimistic opponent model inside rollouts is catastrophic** (§4): simulating a
  reactive defender scores **18.8%**, simulating nothing scores **71.3%**, perfectly monotone
  across five models, and §4.1 showed *none* of the gain is from the cheaper rollouts. The
  mechanism is that a competent simulated opponent answers every plan, so every candidate scores
  the same mediocre value and the search landscape goes flat. *Necrozma may not "fix" the passive
  opponent assumption by simulating a strong opponent.* Any opponent modelling must preserve the
  ranking between our candidate plans.

L3 is the sharpest constraint and it is worth stating what it does **not** forbid. It is evidence
against simulating a *strong, symmetric* opponent. It is not evidence against simulating a
*specific, weak, field-shaped* opponent — the field's actual policies are much closer to `none`
than to `defend`, and a rollout opponent that reproduces the field's own defects would keep the
landscape's gradient while making our plans robust to what the field actually does. That is a
hypothesis, flagged as such, and §4 of this notebook is where it gets tested rather than asserted.

---

## 2. Baselines to beat (Tier 1 target line)

From `app/results/tournament/tournament.md` (master seed 20260804, 25 pairs = 50 games per
matchup, all search agents at `fixed=1200`). Tier 1 requires **exceeding** these.

| Field agent | Incineroar-Z win rate | headroom |
|---|---|---|
| TitansHeuristic | 100.0% | none — can only match |
| EgoRoi | 100.0% | none — can only match |
| GreedyHeuristicAgent | 100.0% | none — can only match |
| PassivePuncher | 100.0% | none — can only match |
| GalacticArmada | 96.0% | 4 points |
| PlanetWarriorV2 | 94.0% | 6 points |
| **Sebba14Champion** | **88.0%** | **12 points — the binding constraint** |

So Tier 1 is really one question: **can Necrozma beat Sebba14Champion by more than 88%?**
Everything else is a sweep that must be held. Relevant context for how hard that is: Incineroar
(not Z) manages only 60.0% against Sebba14Champion, and Torracat 66.0%.

Tier 2 target: CI-significant h2h win vs `RheaAgent.incineroar()` at `fixed=1200`, n >= 100
mirrored, virgin seed. For calibration, Incineroar-Z beats Incineroar 78% in the tournament and
84.5% at the dedicated gate.

---

## 3. The field dossier

Twelve public repos cloned read-only and read in full (`gh repo clone`, no writes, no comments).
Where a repo's competition entry point disagrees with the agent people assume it submits, that is
recorded — it happened three times and it changes who is actually in the league.

### 3.0 What actually ships, per repo

| Repo | Entry point resolves to | Notes |
|---|---|---|
| `ammarlakho/planet-wars-rts` | `StrategicHeuristicAgent` | `MCTSAgent`, `MinimaxAgent` present but **dead code**, wired to nothing |
| `Priwinn/planet-wars-rts` | `TorchAgentGNN` (GATv2 + 64-candidate 1-ply OSLA) | **`models/` is gitignored and empty** — a clean clone cannot build the container |
| `josephsarafidis/planet-wars-rts-submition` | `GNNAgent` (sniper + MaskablePPO) | the NEWER of the two (2026-06-28); 31 MB real checkpoint, loads `strict=True` |
| `josephsarafidis/planet-wars-submission` | `EventDrivenAllPlanetsGNNAgent` | the OLDER (2026-06-18); checkpoints are **133-byte Git-LFS pointer stubs** |
| `Sebba14/planet-wars-az-agent` | `az.agents.ChampionAgent` | rollout-MCTS; the `az.net` ONNX path is compiled but **there is no model file** — priors are uniform |
| `Surikkat/compet_2026_AAMAS` | `MyGreedyHeuristicAgent` | an abandoned DQN sits unused beside it |
| `shawnyan-01/EvoHAgent` | `EvoHAgent` (hardcoded in the server) | 4 of its 5 policies are dead; only `policy5` runs |
| `Enerian-LZT/planet-wars-rts` | **stock `GreedyHeuristicAgent`** | its `IntelligentAgent` is referenced only from local test harnesses; the Docker jar's manifest main-class is an unmodified upstream **stub server that plays no game** |
| `melihuustun/PWCompPlanetWarriorsV2`, `Swxzxey/PWCompPlanetWarriorsMCTSV2`, `Roch-16/planet-wars-rts`, `likang03/planet-wars-rts` | see 3.7 | |

**Correction to the brief:** `Enerian-LZT/planet-wars-rts` contains **one** `IntelligentAgent` (390
lines, single squashed commit, `git rev-list --all --count == 1`) and **no `HybridSmart`** — a
grep for `HybridSmart|IntelligentAgentV[0-9]` across the entire cloned field returns zero hits.
There is no 32-version evolutionary record in this repo.

### 3.1 `ammarlakho` — StrategicHeuristicAgent (TeamTitans lineage, CoG/GECCO/AAMAS winner family)

- **Policy.** Pure greedy 1-ply, `O(|src| x |tgt|)` sweep, argmax, one launch. No search, no
  forward model, no rollout. Falls through to a "defensive" transfer only when no attack passes.
- **Opponent assumption.** *None whatsoever.* Enemy transporters in flight are never read.
- **Sizing.** `neutral -> nShips + 1.0`; `enemy -> nShips + 1.0 + growthRate * travelTime`.
  Gate: `source.nShips < required * 1.1 || source.nShips - required < 5.0` -> skip. So a **hard
  5-ship garrison** stays home and a source that is only marginally strong enough refuses to act.
- **Defence.** Effectively none, and *inverted*: it drains the **weakest** owned planet to feed
  the **strongest** (`weakestPlanet.nShips / 2` -> `mostValuablePlanet`). Zero threat detection.
  It actively makes its own frontier more capturable. (The `max(1.0, growthRate)` normaliser in
  `findWeakestPlanet` is dead — `growthRate <= 0.2 < 1.0` always — so it is plain `min by nShips`.)
- **ETA.** `distance / transporterSpeed`. No radius, no floor, no `+2`. Error
  `= r/v - ~1.5` ticks, **+0.5 to +18.5 ticks, always an over-estimate**.
- **Endgame.** **Absent.** `maxTicks` and `gameTick` appear nowhere in the file. It will launch a
  full fleet at tick 1999 into a score of zero.
- **Cooldowns.** None beyond the engine lock.
- **Determinism.** Fully deterministic; strict `>` ties resolve to lowest planet index.
- **Extra bug.** It never nets its own in-flight fleets against a target, so successive sources
  on successive ticks each recompute the same `nShips + 1` and pile onto the same planet.

### 3.2 `Priwinn` — TorchAgentGNN (rank 4, the strongest GNN)

- **Policy.** GATv2 actor-critic (2 layers, 4 heads, 128 hidden), PPO-trained, wrapped in a
  **64-candidate one-step lookahead**: sample `topk_k` actions from the policy at temperature 2.0,
  advance each by exactly **one** real forward-model tick, pick `argmax V(s')`.
- **Opponent assumption.** `_get_opponent_action` returns `Action.do_nothing()` — `opponent_policy`
  is never set. The opponent is a null agent inside the lookahead. Its training curriculum
  (`passive, random, careful_random, greedy, better_greedy, galactic`) contains **no searching
  opponent**.
- **Sizing.** `num_ships = ratio * source.n_ships` with `ratio ∈ (0,1)` open, from a sigmoid-
  transformed distribution. **No `+1`, no floor, no minimum, no garrison, no capture-sufficiency
  rule at all.** Capturing a neutral requires strictly more than `N`; a continuous fraction with
  no knowledge of that requirement produces systematic near-misses that shave a neutral and leave
  it open.
- **Defence.** No explicit logic. Reinforcement is only reachable because `target_mask == "all"`.
- **ETA.** The endgame gate uses `(dist - r) / v` — radius correct, but `+2` missing, so it
  **under-estimates by 1-2 ticks** and approves a narrow window of launches that land after 2000.
- **Endgame.** `use_tick = False`: the network never sees the clock. Trained with `gamma = 0.999`
  (~1000-tick horizon) on `score_delta`. It plays tick 1990 exactly like tick 100.
- **Anti-idle bias.** `noop_penalty = 0.05` is subtracted from every no-op candidate in the Q
  comparison, so it launches something almost every tick.
- **Determinism.** Stochastic, temperature 2.0 on both source and target, unseeded. Note the
  interaction: T = 2.0 flattens the proposal to nearly uniform over legal sources, so the
  effective policy is *critic-greedy over 64 near-random legal moves* rather than the trained actor.
- **Self-lock.** The source mask requires ownership and a free transporter but **not
  `n_ships > 0`**; combined with the anti-idle bias and an unbounded ratio, it locks its own
  planets' transporter slots on long flights carrying almost nothing.

### 3.3 `josephsarafidis` — GNNAgent, the "OPPORTUNISTIC SNIPER" (rank 5)

- **Policy.** A hand-written sniper runs **first every tick** and returns immediately whenever its
  best ROI > 1.0; the PPO net is the fallback and evaluates **exactly one** planet per tick.
- **Sizing.** `required = int(nShips + incomingEnemy + growth*eta) + 2`, with
  `minimum_safe_garrison = incomingEnemy[source] + 3`. Exactly one candidate size — the bare
  minimum. `int()` truncates before the `+2`, so the real buffer is `(1, 2]`.
- **Defence.** **None.** Targets are drawn only from non-friendly planets.
- **Self-lockout.** `if incoming_friendly_ships[target] > 0: continue` — one friendly fleet
  blacklists a target for its whole flight regardless of adequacy.
- **ETA.** `distance / speed`, **+0 to +18 ticks over-estimate**. And a second, worse bug: the
  in-flight ETA feature fed to the net is computed from the **source planet's position**, not the
  transporter's live position, so a fleet one tick from impact looks like it just launched.
- **Cooldown.** 50 ticks per planet after any net-chosen move (5 after a snipe). Combined with
  one-planet-per-tick evaluation, the net's action ceiling is about *(#planets)/50 per tick*.
- **Endgame.** None. The newer version actively **deleted** the clock signal the older one had
  (`1.0 - eta/max_ticks` became `eta/max_eta`). Its global features count in-transit ships as
  material.
- **Structural.** With no neutral bonus for enemy targets, the ROI gate `growth*5000/(req*eta) > 1`
  is essentially unreachable against a defended enemy planet — so all its offence against a
  ship-stacked opponent must come from the once-per-50-ticks net path.

### 3.4 `Sebba14` — ChampionAgent (rank 7, the best public code, and our strongest ported sparring partner)

Hyperparameters, verified in source: `budgetMs = 28` (effective 25, a 3 ms margin is reserved),
`firstMoveBudgetMs = 6`, `cPuct = 1.4`, `maxDepth = 6`, `rolloutTicks = 80`, `maxCandidates = 28`,
`fpuReduction = 0.2`, `ensureGreedy = false`, `evalPreset = "vuln"`.

- **Opponent assumption.** An explicit **deterministic self-model**: `HeuristicAgent` plays the
  opponent seat at *every* tree depth 0-5 **and** both seats for all 80 rollout ticks. Total
  horizon 86 ticks. Anything that does not play like its own greedy heuristic is systematically
  mispredicted.
- **Sizing.** Three sizes per source: `need + 1`, `2*need + 2`, and `source.nShips` (full commit,
  no reserve). `need = defendersAtArrival + 1 - myIncoming`, and `if (need > source.nShips)
  continue`.
- **One target per source.** Only the single best target per source ever becomes a candidate.
  Deny its top-scoring target and that source contributes **nothing** — no second choice is
  generated. A planet too strong for any single source is invisible to the whole action generator.
- **Defence, hard-capped at 2.** `threatened = ... .take(2)`, source = **nearest idle planet**,
  `send = shortfall + 2`. It considers in-flight enemy fleets **only as a total ship count and
  never as an arrival time**: a fleet 1 tick out and a fleet 120 ticks out are identical to it.
  The shortfall also ignores the planet's own growth during the enemy's flight.
- **ETA.** `max(1, ceil((d - r) / v))`. Radius correctly subtracted — **the most accurate model in
  the field** — but `+2` missing, so it **under-estimates by exactly 1 tick** (2 when `(d-r)/v` is
  an integer). Under-counts defenders by `growthRate * 1 ∈ [0.05, 0.2]`, inside its own buffers.
  Not practically exploitable on the attack path. Its timing blindness is elsewhere: *nothing*
  in `ActionGen`, `greedyAction` or `vulnerabilitySwing` ever asks **when** an in-flight fleet lands.
- **Endgame.** Economy decays inside the last 400 ticks (`economyCap = 400`) — partial awareness.
  But `inflightDiscount = 1.0` under the `"vuln"` preset, so **in-transit ships are counted at
  full material value at every tick including terminal**, and `vulnerabilitySwing` credits future
  growth for captures that can never land.
- **FPU swamps the signal.** Leaf values are `x/(1+|x|)` on `raw/500`, so typical sibling gaps are
  0.01-0.05 while `fpuReduction = 0.2` penalises every unvisited sibling by 0.2. A sibling only
  becomes competitive at about `N = 17` visits of the incumbent. At ~20-60 sims per move over 29
  candidates, **most candidates get 0 or 1 visits** and the agent is close to a noisy 1-ply greedy
  that plays candidate index 0.
- **Candidate index 0 is predictable.** Kotlin's `sortedByDescending` is stable and all three size
  variants of a source share the same score, and `sizes.toSortedSet()` is ascending — so root
  action 0 is always `bestNeed + 1` from the highest-scoring source.
- **Generator/evaluator mismatch.** `ActionGen` uses buffer `+1.0` and no source reserve;
  `greedyAction` (which plays out the rollouts) uses `+2.0` and a reserve. With `ensureGreedy =
  false` the rollout policy's own move is not guaranteed to be in the root candidate set.

### 3.5 `Surikkat` — MyGreedyHeuristicAgent

- **Policy.** Defence first (worst-deficit threatened planet, nearest qualifying helper), then a
  unified expand+attack argmax, then a rear-to-front reinforcement fallback.
- **Sizing bug — a guaranteed-failing launch window.** It proves sufficiency
  (`source.n_ships > ships_needed`) and then caps the fleet at `0.85 * source.n_ships`. Whenever
  `ships_needed < n_ships < ships_needed / 0.85`, i.e. a **17.6%-wide band of source strengths**,
  it launches a fleet it has already proved is too small. Same defect on the defence branch.
- **Defence is timing-blind.** `net = nShips + myIncoming - enemyIncoming` with **no arrival
  time** on either side, and **no feasibility check on the helper** — it will lock a 60-tick-away
  planet to save a planet that dies in 5.
- **Per-target lockout.** `our_targets` forbids ever stacking two fleets on one target. Prevents
  double-commit but also forbids multi-wave capture of anything big.
- **ETA.** `dist / speed`, over-estimate up to +18 ticks. Correctly omits growth for neutrals.
- **Endgame.** None; `game_tick` is never read.
- **Determinism.** Full.

### 3.6 `shawnyan-01` — EvoHAgent

- **4 of 5 policies are dead code.** Only `policy5` is dispatched, and **`policy5` targets only
  enemy planets — it never takes a neutral, ever.** Against anything that expands, it loses the
  economy outright by roughly tick 300.
- **It strip-mines its own best planet.** The source is always the **highest-growth-rate** owned
  planet, with a reserve of **0.5 ships**. That planet is pinned at 0.5-1.0 ships for the whole
  game. *Its most valuable planet can be captured with two ships.*
- **It launches known-doomed all-ins.** When `required > ships - 0.5` — i.e. when the attack
  provably cannot succeed — it sends `ships - 0.5` anyway. There is no infeasibility return.
- **Defence.** None. In-flight fleets are reduced to a single `busy[]` bit; owner, size and
  destination are all discarded.
- **Possible fatal arity bug.** `prepare_to_play_as(self, player, params)` drops the framework's
  third `opponent` argument. The Kotlin `RemoteAgent` always sends three. If the live harness uses
  the current protocol this raises, `self.player` stays `None`, and the agent **no-ops the entire
  game**.

### 3.7 `Enerian-LZT` — IntelligentAgent (probably not the submitted agent; see 3.0)

- **Opponent assumption.** `opponentModel = DoNothingAgent()`, never overridden. Every 61-step
  rollout assumes the opponent does **nothing for 60 ticks**.
- **Sizing.** Enemy targets: a flat **60% of source with zero feasibility check** — it will send 6
  ships at a planet holding 200. Neutral targets: `minOf(source*0.2, target.nShips*1.1)` — the
  **minimum**, which is almost always `0.2 * source`, i.e. *less than the neutral's garrison*.
  Per `updateNeutralPlanet` that does not capture; it grinds the neutral down and hands a cheap
  capture to whoever arrives next.
- **Defence.** None. It never notices its own planets are under attack. Its one use of transporter
  state is offensive and actually *correct*: a target with a transporter out is boosted 1.3x
  because it is locked and cannot counter-launch.
- **The critic diverges.** `criticWeights` starts at zero and is updated by
  `alpha * tdError * features` with `alpha = 0.1` and **unnormalised** `shipDiff` features of
  magnitude 1e2-1e3, applied ~80 times per tick. Textbook linear-TD divergence: within a few
  ticks the value is ±Inf/NaN, `score > bestScore` is then always false, and `bestAction` stays at
  its initialiser — **the highest raw heuristic-weight candidate**. The entire actor-critic
  apparatus reduces to `argmax(radius / dist^p)`.
- **`timeLimitMillis = 20` is declared and never referenced.** Actual cost is ~80 deep copies and
  ~4,880 forward-model steps per tick.

### 3.8 `melihuustun` / `Swxzxey` / `Roch-16` / `likang03`

`melihuustun/PWCompPlanetWarriorsV2` and `Swxzxey/PWCompPlanetWarriorsMCTSV2` are **the same team
repo, forked**: `diff -rq` over `app/src` shows exactly three differing files — the entry class and
two tuned time limits.

**`melihuustun` — PlanetWarriorV2 (RMHC, and our ported sparring partner).**
- Rolling-horizon (1+1) hill climber, `sequenceLength = 450` -> **150-tick horizon**,
  `probMutation = 0.45`, `timeLimitMillis = 20`. Seeded from a `DefensiveReactiveAgent11` rollout
  at tick 0 and re-seeded every 80 ticks.
- Opponent model `DoNothingAgent()`, never overridden — the enemy is frozen for 150 ticks.
- **Sizing has no floor at all:** `shipsToSend = source.nShips * numShips` where `numShips` is a
  raw evolved float in `[0,1)` and `MIN_ACTION_SHIPS_EPS = 0.0`. A gene of 0.004 launches ~0 ships
  and **locks the source's transporter for the entire flight**.
- Its forward model is a verbatim copy of upstream `ForwardModel` plus a growth-rate getter, so
  its **simulation is bit-exact** — the only agent in the field of which that is true — and
  `scoreDifference()` sums planet ships only, so **in-transit ships are correctly worth zero**.
  It also probes an all-`doNothing` plan from tick ~1900. *This is the field's best endgame.*
- **Gene semantics are unstable across ticks:** `myPlanets` is refiltered every tick, so any
  launch, arrival or capture reindexes the list and every downstream gene in the shifted plan now
  points at a different planet. The shift buffer carries almost no information beyond one tick and
  the search degrades toward a fresh ~30-40-sample random search over a 450-dim space.

**`Swxzxey` — MCTSAgentV2. The agent is effectively a uniform random move generator.**
`treePolicy` returns `expand(current)` whenever the root has any untried action, and the root has
~180 candidates while 25 ms buys roughly 10-25 iterations. So **`expand` is called on the root
every iteration, no root child is ever revisited, every root child ends at `visits == 1`**, and
`children.maxByOrNull { it.visits }` on an all-ties `LinkedHashMap` returns the first inserted
child — which `expand` chose uniformly at random. The rollout values are computed, backed up, and
never read. It also has **no defensive move in its action space at all** (own planets are excluded
from targets).

**`Roch-16` — ChocoAgent. Despite the package name there is no constraint programming**: no
Choco-solver dependency, no CP model. Plain UCT, irace-tuned.
- **The largest arithmetic error in the field:** `expectedDefense = target.nShips +
  target.growthRate * distance` — **distance in pixels used directly as a tick count**, i.e. an
  implicit `transporterSpeed == 1.0`. Growth-during-flight is overestimated by a factor of
  `speed ∈ [2, 5]`.
- **Its evaluation pays for launching, unconditionally.** `getResult` counts in-transit ships as
  material *and* adds `earlyTransitWeight (1.1226) * (myTransit - oppTransit)`. Moving ships
  planet -> transit leaves `shipDiff` unchanged and adds `1.1226 * nShips` for free. Capturing a
  planet is worth about 8. Launching 100 ships is worth 112. **The objective is ~14x more
  motivated to throw ships into space than to capture anything** — and with an effective horizon
  of ~33 ticks against real flight times of 20-150, most fleets never land inside its own search.
- Defence splits the deficit across multiple defenders as separate candidate actions, but **only
  one action per player per tick can execute**, so whichever partial the tree picks is
  insufficient by construction. No ETA comparison anywhere.
- Its irace tuning ran against only `CarefulRandomAgent` and `GreedyHeuristicAgent`.

**`likang03` — GeneticAgent. No genetic algorithm at runtime** — the name refers to ten
offline-tuned constants. Pure 1-ply deterministic greedy over a forecaster.
- **The most accurate ETA in the entire field:**
  `int(max(0, d - dest.radius) / speed) + 1`, applied identically to new launches and to in-flight
  transporters from their live position `t.s`. Self-consistent, so its residual error cancels.
- **Its forecaster does not merge same-tick arrivals** — it applies `ships -= abs(fleet)`
  sequentially in sorted order instead of netting both sides first. A neutral with 10 receiving 8
  from each side truly survives at 10 and stays neutral; likang forecasts it captured with 6.
- **The headline defect: it goes passive.** `value = gain - dist_cost - exposure_penalty * send`
  penalises fleet size while the reward does not scale, so its maximum attackable garrison is
  ~47 ships at growth 0.05, ~157 at 0.10, ~378 at 0.20. Planets accumulate `growthRate * t`, so by
  roughly **tick 400-900 every enemy planet exceeds its threshold and it stops attacking**; the
  defence branch goes negative past `send ≈ 500` and it stops defending too.
- Defence deficit is `final_ships` at **tick 2000**, i.e. it includes up to ~1900 ticks of enemy
  growth after the capture — systematically **10-100x over-sized reinforcement** — and
  `arrival_tick` is computed but **never compared against the threat's arrival**.
- It does have a genuine endgame guard: `if arrival_tick >= max_ticks: return 0`.

**All four assume a completely passive opponent.** None of them simulates a single enemy order.

### 3.9 THE COMMON DEFECT TAXONOMY

Ranked by **prevalence** (how many independent agents share it) x **exploitability**. The count
is over the eleven distinct shipped policies read above, plus the two agents already ported into
`ours/sparring/` whose originals are in this list.

| # | Defect | Agents sharing it | Exploitability | Mechanism |
|---|---|---|---|---|
| **D1** | **No endgame / in-transit ships mis-scored** | ammarlakho, Priwinn, sarafidis (both), Sebba14 (partial), Surikkat, shawnyan, Enerian — **effectively all** | **HIGH** | `getShips` counts garrisons only. Every one of these launches into the void near tick 2000, and several (Sebba14 `inflightDiscount=1.0`, sarafidis globals, ammarlakho's MCTS `0.8`) *credit* airborne ships as material |
| **D2** | **`d/v` ETA, target radius not subtracted** | ammarlakho, sarafidis (both), Surikkat, shawnyan, Enerian, GalacticArmada, EgoRoi — **8** | MEDIUM | over-estimates flight time by `r/v - ~1.5`, i.e. **up to +18 ticks**, and the error is *largest on the highest-growth planets* because `r = growthRate * 200` |
| **D3** | **Passive / fixed opponent inside any lookahead** | ammarlakho (none at all), Priwinn (null agent), sarafidis (none), Sebba14 (deterministic self-model), Enerian (`DoNothingAgent`), likang, PWv2 — **all that look ahead at all** | MEDIUM | but see the Contrarian case below — this is the one everybody names and the one we have direct evidence *not* to attack head-on |
| **D4** | **No defensive/reinforcement move, or a hard cap** | sarafidis (none), Priwinn (none), shawnyan (none), Enerian (none), ammarlakho (inverted), Sebba14 (**cap 2**), GalacticArmada (weakest planet only) | **HIGH** | a planet they cannot save is a planet they lose for free |
| **D5** | **Threat detection is in-flight-only and time-blind** | Sebba14, Surikkat, GalacticArmada, Rhea-family reinforce | **HIGH** | latent threats are invisible until launch, and once visible the response is sized without asking whether it *arrives in time*. Same-tick arrivals cancel 1:1, so one tick late is worth zero |
| **D6** | **Min-sized attacks with no reinforcement allowance** | ammarlakho (`+1`), sarafidis (`int(...)+2`), Sebba14 (`need+1` is candidate 0), Surikkat, shawnyan (`+0.5`) | MEDIUM | the classic. But see the Contrarian case — our own E2 measured **-8 points** |
| **D7** | **Self-imposed lockouts and cooldowns** | sarafidis (50-tick cooldown + friendly-inbound blacklist), Surikkat (`our_targets`), Enerian (neutral throttle 1-in-5), Priwinn (`topk_k` collapse) | MEDIUM | a feint at a planet locks them out of contesting it for the whole flight |
| **D8** | **Neutral-capture surplus not modelled** | everyone | **HIGH** | a fleet of `X` onto a neutral holding `G` leaves `X - G`. Nobody projects it, so a planet they are about to "win" is priced at `G` when it is really worth `X - G` |
| **D9** | **Source reserves / feasibility gates that refuse to act** | ammarlakho (5-ship garrison + 1.1x), Surikkat (0.85 cap), Sebba14 (`need > nShips` -> skip), sarafidis (`+3` garrison) | MEDIUM | strength thresholds create *sanctuary*: park a garrison just above their gate and you are invisible to their attack generator |
| **D10** | **Determinism** | ammarlakho, sarafidis, Surikkat, shawnyan, Enerian, Sebba14 (algorithmically), GalacticArmada (nearly) | LOW-MED | their move is computable from any state you can force; but exploiting it requires modelling them, which D3's contrarian case warns against |
| **D11** | **One target per source** | Sebba14, ammarlakho (per tick), shawnyan | MEDIUM | denying one target silences a whole source |
| **D12** | **Operational fragility** | Priwinn (empty `models/`, `topk_k -> 1` permanent, `extra='forbid'`), sarafidis-old (LFS stubs), shawnyan (arity), Enerian (stub main-class) | n/a | not exploitable *in game*, but it means several nominal rivals may not be running the agent anyone thinks they are |

### 3.10 Internal adversarial review — the Contrarian case, defect by defect

The AntiCat program (§1) is the standing refutation of the obvious reading of this table. For each
exploit the taxonomy suggests, the Contrarian case and the mechanism evidence for why Necrozma's
version differs:

**Exploit A — bait the min-sized attack (D6).** *Proposal:* leave a planet at a garrison that
triggers their `need + 1` sizing, then land a reinforcement on the arrival tick and destroy the
fleet.
**Contrarian:** this is literally AntiCat's E1 (favourable interception) and E2 (attack
upgrading). E1 measured **41.7%** — identical to the no-counter-knowledge control — and E2
measured **33.3%**, i.e. *worse than doing nothing*. Round 3 on a virgin seed put E1 at 41.7%
again. Two independent rounds, both null-to-negative.
**Why Necrozma differs, and it is a narrow difference:** AntiCat expressed this as an **override**
that replaced a searched move with a one-ply rule. Necrozma expresses only the *estimator* —
"what will actually be on that planet when my fleet lands, given everything in flight" — and lets
the search decide what to do about it. The exploit is never *chosen*; it is a consequence of the
search having a correct number. **This is a genuinely weaker claim than "bait works" and it should
be reported as such.**

**Exploit B — punish the `d/v` ETA error (D2).** *Proposal:* time defences to land exactly when
their miscalculated fleets arrive.
**Contrarian:** the error is a *conservative over-estimate* in every agent that has it. They
over-provision growth compensation by at most `18 ticks x 0.2 = 3.6` ships. That is a rounding
error against garrisons of tens to hundreds, and it makes their attacks **safer**, not weaker. The
sign matters and it is the unhelpful one. Sebba14, the only opponent with real headroom in the
Tier-1 table, has the *most accurate* ETA of anyone (-1 tick).
**Mechanism evidence for why anything survives:** the exploitable half is not their attack sizing,
it is their *defensive timing*. Sebba14, Surikkat and GalacticArmada all size a reinforcement
without asking whether it lands before the attack. That is a **different defect** (D5), it is not
a rounding error — it is the difference between a planet held and a planet lost — and it is
attacked by our own defence being timed correctly, which needs no model of them at all.

**Exploit C — deliberately expose planets to trigger launches, then punish (D6/D7).**
**Contrarian:** every version of this in AntiCat was negative, and there is a second, deeper
problem specific to Necrozma's architecture. Baiting requires the search to *predict a response*,
and EXPERIMENTS.md §4 measured that simulating a responding opponent inside the rollout is worth
**-52 points** across five models with a perfectly monotone ordering. We cannot simulate the bait
paying off without paying that price. **This exploit is not expressible under our own measured
constraints and Necrozma does not attempt it.** Recorded here as explicitly abandoned.

**Exploit D — the neutral surplus (D8).** *Proposal:* let them pay `G` for a neutral, then take
the `X - G` that is left.
**Contrarian:** this is AntiCat's E5. It measured **62.5%** when bolted onto a `sizeFloor` base
that alone measured 75.0% — i.e. adding it **cost 12.5 points** — and 45.8% against Incineroar-Z
on a virgin seed.
**Why Necrozma differs:** again, E5 was an override that *forced* the delayed snipe. Necrozma's
version is not a policy at all: the projection simply reports the post-capture garrison as the
target's defence, which makes the retake *cheap in the search's own arithmetic*. The search takes
it when it is worth taking and ignores it otherwise. The distinction between "a rule that fires"
and "a number that is correct" is the entire hypothesis of this project, and §5 is where it either
survives measurement or does not.

**Exploit E — attack their defenceless side (D4).**
**Contrarian:** nothing to contradict here, but nothing *adversarial* either — "attack the planets
they cannot save" is just good play, and Incineroar-Z already does it at 88-100% against the
ported field. It cannot be the source of a Tier-1 margin on its own.

**The honest prior, stated before the measurements in §5.** Of the five exploits the taxonomy
suggests, two (A, D) have already been measured negative in their override form and are being
retried only in a strictly weaker estimator form; one (C) is ruled out by our own opponent-model
result; one (B) has the wrong sign on the half everyone talks about; and one (E) is not
adversarial at all. **A null result is the single most likely outcome of this project**, and the
prior from AntiCat is that whatever positive result appears will turn out to be an accuracy fix
rather than a counter-strategy.

---

## 4. Necrozma — the design

`ours/sparring/necrozma/NecrozmaAgent.kt`. A (1+1) rolling-horizon evolutionary search over
`ours.FastSim`, written from scratch rather than wrapping `RheaAgent` **because L1 forbids an
override layer**: to express an exploit inside action generation and evaluation you have to own
those two functions, and wrapping a search can only ever add a layer on top of it.

Its **baseline configuration is a faithful restatement of Masked Royal** (horizon 42, tail 160,
`discount = 0.93`, `evalSquash = 1000`, `planetWeight = 10`, `transitWeight = 0.85`,
`growthFactor = 1.0`, `evalPeriod = 10`, elimination bonus 1e5, `oppModel = none`, target-relative
fleet sizing with a size floor). That is deliberate: every Necrozma-specific flag is then ablated
against a *known-good* starting point, so a positive cell is evidence about the flag and not about
tuning luck. `NecrozmaAgent.control()` is exactly that configuration with every flag off.

### 4.1 N2 — exact in-flight defence projection (the flagship; defects D2, D5, D8, and half of D1)

Every agent in the field, **and our own lineage**, estimates a target's defence with a closed form:

| | estimator |
|---|---|
| ammarlakho, Surikkat, sarafidis, GalacticArmada, EgoRoi | `nShips + growthRate * (d / v)` |
| Sebba14 | `nShips + growthRate * max(1, ceil((d - r)/v))` |
| Roch-16 | `nShips + growthRate * d` *(pixels as ticks)* |
| `RheaAgent.selectTargets` (ours) | `nShips + growthRate * arriveTicks` |

All of them share the same structural blind spot: **they extrapolate the planet's current garrison
and ignore every transporter already in the air.** Necrozma instead *rolls the target planet
forward*, tick-exactly, through all currently-visible in-flight fleets, using `FastSim.arriveTicks`
(which replays the reference movement loop bit-exactly), resolving ownership flips on the way, and
applying growth on every step in the correct order (growth first, then arrivals — `updatePlayerPlanet`).

The walk is O(number of inbound fleets), not O(ticks): between events only growth accrues, so it
jumps event to event. The fleets resolving at *exactly* our arrival step are deliberately **not**
resolved, and are returned separately as `projOther`, because they net simultaneously with ours —
resolving them sequentially instead of simultaneously gives a different answer whenever a flip
occurs, and that difference is precisely the neutral-surplus case.

This single estimator subsumes four separate "exploits" without any of them being a rule:

- **the ETA error (D2)** — exact by construction, radius and the `+2` included;
- **the neutral surplus (D8)** — a neutral about to be taken by an enemy fleet of `X` holding `G`
  is priced at its post-capture garrison `X - G`, not at `G`. Their capture *creates* a cheap
  target and Necrozma's arithmetic simply sees it;
- **double-commit (our own §16.7: 51 ships and seven launch slots onto a planet one fleet of four
  would have taken)** — our own inbound fleets reduce the requirement, and a target we already
  take returns `need <= 0` and is dropped;
- **walking into a reinforcement (D5, mirrored)** — their inbound fleets raise it.

Note carefully what this is *not*. It is not a prediction of what the opponent will do. It is an
exact reading of what has **already been committed** and is physically in the air. That
distinction is what keeps it out of L3's blast radius.

### 4.2 N2b — timed defence (defect D5)

The engine detail that makes this matter: same-tick arrivals cancel 1:1 **before** the ownership
test, so a defensive fleet landing on the same step as the attack is worth exactly its size, and
one landing a single step later is worth **nothing** if the planet flipped.

Sebba14 sizes defence as `shortfall + 2` from the *nearest idle planet* with no arrival check.
Surikkat picks `best_helper` by minimum distance among those with enough ships, with no arrival
check. GalacticArmada estimates arrival from nearby enemies only, defaulting to 10 ticks. likang
computes `arrival_tick` and then never compares it to the threat. `RheaAgent.reinforceTarget`
computes the deficit as `inc - (ships + growth * ourEta)` — using *our* travel time as though the
enemy fleet arrives when we do.

Necrozma's version: find the **first step at which the planet is actually projected to be lost**,
skip the target entirely if `ourArrival > lossStep` (the slot is worth more than a fleet thrown
away — our own §16.2), and size against the exact projected deficit at that step.

Again: accuracy, not counter-knowledge. It needs no model of the opponent, only of the fleets
already committed.

### 4.3 N1 — union source selection (defect D9)

`RheaAgent.selectSources` ranks candidate sources by **garrison size** and keeps the top 4. A small
frontier planet holding 6 ships that can take a neutral in five ticks is invisible while four fat
rear planets are considered. `srcMode = "union"` splits the slots between top-by-garrison and
top-by-frontier-proximity (`garrison / distance to nearest non-owned planet`).

### 4.4 N3 — launch-slot pricing (defect D6 + engine §0.1)

A planet with a transporter in flight cannot launch again, and a player gets one action per tick.
Launch slots are the real scarce resource — our own forensics measured us slot-locked on **72% of
all ticks**. Nothing in the field prices them; every field objective is linear in material and
growth, and Roch-16's actively pays a *bonus* for having ships in the air. `slotW` subtracts
`slotW * (our locked planets - their locked planets)` from the evaluation.

Caveat stated up front: with `oppModel = none` the opponent never launches inside a rollout, so
the opponent half of this term only decays and carries little signal. In practice this is a price
on **our own** launch discipline, and it should be read that way.

### 4.5 N4 — evacuation (defect D4, mirrored)

The field has no evacuation move at all. When one of our planets is projected to fall, launching
its garrison to a planet that is not projected to fall converts ships that would be captured into
ships that survive. Available as an alternative decode under the reinforce symbol.

### 4.6 What was deliberately NOT built

- **No override layer of any kind** (L1).
- **No opponent policy inside the rollout** (L3) — `oppModel` is not even a parameter.
- **No bait behaviour**, because baiting requires simulating a response and §4 of EXPERIMENTS.md
  prices that at up to −52 points. Exploit C above is recorded as abandoned, not as untested.
- **No cross-game opponent fingerprinting.** `SessionAdaptiveAgent` measured 52.1% vs 50.0% and
  was not shipped by the main lineage; nothing here suggests a better version.

---

## 5. Measurements

All cells: mirrored seeded game-pairs via `ours.harness.MatchRunner.playPair`, `fixed=1200`
rollout/simulation budget on **both** sides (load-immune, and the same budget the main lineage's
tournament used), `conc = 4`, Wilson 95% CIs. Runs are driven from a frozen jar snapshot
(`necrosnap/necro02.jar`) so that editing source during a long run cannot swap bytecode under a
live JVM.

### 5.1 First: is the flagship estimator actually exact? — **yes, to 2e-13 ships**

`ours/sparring/necrozma/VerifyProjection.kt` is a differential test of §4.1's central claim
against the engine itself. It generates random league maps, churns them forward 140 ticks with
random launches on both sides so a realistic tangle of fleets is in the air, and then for every
legal `(source, target)` pair asks the agent for `need` and **binary-searches the engine's own
smallest capturing fleet** to 60 bits, comparing the two.

```
(source,target) pairs checked                : 55
  of which the target had in-flight traffic  : 31
`need` was NOT enough to capture             : 0
projected defence off the engine threshold by > 1e-06 : 0
worst |projectedDefence - engineThreshold|   : 2.096e-13 ships
RESULT: EXACT (green)
```

The residual 2e-13 is a floating-point accumulation artifact and nothing else: the projection
computes growth as one multiply (`growthRate x ticks`) while the engine performs `ticks` separate
additions. It is nine orders of magnitude below the `+1.0` capture margin.

This matters for how the rest of this section should be read. **Whatever the win rates say, the
estimator is not broken** — so a null result below is a statement about the *value* of exact
defence projection, not about a buggy implementation of it. That is a much more useful null than
the usual kind.


*(section 5 tables are appended below as each block completes)*

### 5.2 TIER 2 GATE — h2h vs `RheaAgent.incineroar()` — **PASSED**

`h2h 25 "necro:fixed=1200" "incineroar:fixed=1200"`, `fixed=1200` both sides, run as two
independent blocks of 25 mirrored pairs on two master seeds, **neither of which was used by any
screen** in this notebook or in EXPERIMENTS.md.

| Block | seed | W-L-D | Necrozma win rate | Wilson 95% CI | seat P1 / P2 | CI excludes 50%? |
|---|---|---|---|---|---|---|
| A | 771001 | 45-5-0 | **90.0%** | [78.6%, 95.7%] | 88% / 92% | **yes** |
| B | 771005 | 43-7-0 | **86.0%** | [73.8%, 93.0%] | 80% / 92% | **yes** |
| **pooled** | — | **88-12-0** | **88.0%** | **[80.2%, 93.0%]** | — | **yes** |

**100 mirrored games, 88.0%, lower CI bound 30 points clear of 50%, both blocks individually
significant, both seats above 50% in both blocks, zero exceptions.** Tier 2 is met on its stated
terms (CI-significant, `fixed=1200`, n >= 100, virgin seeds).

The number needs its calibration stated honestly, though, and the calibration is not flattering.
Necrozma's *baseline* is a Masked Royal restatement, and Masked Royal beats Incineroar **96.7%**
(EXPERIMENTS.md 24.7) on the main lineage's own instrument. Incineroar-Z beats Incineroar 84.5%.
So 88.0% places Necrozma **between Incineroar-Z and Masked Royal, and below the configuration it
was built to restate.** Tier 2 is passed by a search that is, at best, at parity with what the
main lineage already ships — the gate is a check that Necrozma is a serious agent, not evidence
that the taxonomy work bought anything.

### 5.3 TIER 1 — the full ported field

`field 10 "necro:fixed=1200"`, seed 900001, 10 mirrored pairs = 20 games per matchup, `fixed=1200`
for every search agent on both sides. The comparison column is Incineroar-Z's win rate from
`app/results/tournament/tournament.md` (seed 20260804, 25 pairs = 50 games per matchup, same
`fixed=1200` budget).

| Field agent | **Necrozma** | Wilson 95% CI | Incineroar-Z | delta |
|---|---:|---|---:|---:|
| TitansHeuristic | **100.0%** | [83.9%, 100%] | 100.0% | 0 (ceiling) |
| GalacticArmada | **100.0%** | [83.9%, 100%] | 96.0% | **+4.0** |
| Sebba14Champion | **85.0%** | [64.0%, 94.8%] | 88.0% | **−3.0** |
| PlanetWarriorV2 | **100.0%** | [83.9%, 100%] | 94.0% | **+6.0** |
| EgoRoi | **100.0%** | [83.9%, 100%] | 100.0% | 0 (ceiling) |
| GreedyHeuristicAgent | **100.0%** | [83.9%, 100%] | 100.0% | 0 (ceiling) |
| PassivePuncher | **100.0%** | [83.9%, 100%] | 100.0% | 0 (ceiling) |

**Necrozma sweeps six of the seven ported field agents 20-0 and loses three games to
Sebba14Champion.** It exceeds Incineroar-Z on the two matchups where Incineroar-Z had headroom
(GalacticArmada +4, PlanetWarriorV2 +6) and is at the ceiling everywhere else.

**Tier 1 as literally specified is NOT met**, and the reason is the one matchup that was always
going to decide it: Sebba14Champion, where Necrozma's 85.0% sits 3 points below Incineroar-Z's
88.0%. At n = 20 the CI is [64.0%, 94.8%] and cannot separate 85% from 88% — this is a
measurement that has not been made yet rather than a defeat. §5.4 runs it deeper on a second seed.

Timing note for the record: worst single move 297 ms at `fixed=1200`, which is an iteration budget
and not a clock. Under the league's 200 ms wall-clock budget the search would simply do fewer
rollouts; no configuration here is a submission candidate as-is.

### 5.4 TIER 1, the binding constraint — Sebba14Champion, run deep on a second seed

`h2h 25 "necro:fixed=1200" "sebba14:fixed=1200"`, master seed **900002**.

| Block | seed | W-L-D | Necrozma win rate | Wilson 95% CI | seat P1 / P2 |
|---|---|---|---|---|---|
| A (from §5.3) | 900001 | 17-3-0 | 85.0% | [64.0%, 94.8%] | 90% / 80% |
| B | 900002 | **47-3-0** | **94.0%** | [83.8%, 97.9%] | 92% / 96% |
| **pooled** | — | **64-6-0** | **91.4%** | **[82.5%, 96.0%]** | — |
| *Incineroar-Z, same opponent, same budget* | 20260804 | 44-6-0 | *88.0%* | *[76.2%, 94.4%]* | — |

**Necrozma's point estimate exceeds Incineroar-Z on every one of the seven ported field agents**
(four at the 100% ceiling, GalacticArmada +4.0, PlanetWarriorV2 +6.0, Sebba14Champion +3.4).

**But the Sebba14 improvement is not statistically separated.** A two-proportion test on
64/70 versus 44/50 gives `z = 0.617`, two-sided `p = 0.54`, and the two Wilson intervals overlap
across almost their whole length. The two seed blocks also disagree by 9 points (85.0% then 94.0%),
which is exactly the spread this notebook's ancestor kept getting burned by (EXPERIMENTS.md 11.3,
21.3, 23.7 — three separate screens that evaporated on a virgin seed).

**Verdict on Tier 1: met on point estimates, NOT met as a statistically demonstrated result.** The
only two matchups where Incineroar-Z left any headroom at all were swept 20-0, which is the
strongest part of the claim; the matchup that actually discriminates cannot be separated at
n = 70 and would need several hundred games to settle. Four of the seven matchups are at a ceiling
where "exceeding" is arithmetically impossible, so the specification as written was never fully
achievable against this particular field.

### 5.5 ATTRIBUTION — is any of that from the taxonomy work? **No.**

The same field run, same seed, same budget, with **every Necrozma flag turned off** —
i.e. the search alone, a Masked Royal restatement.

| Field agent | Necrozma (all flags on) | Control (all flags off) | delta from the flags |
|---|---:|---:|---:|
| TitansHeuristic | 100.0% | 100.0% | 0 |
| GalacticArmada | 100.0% | 95.0% | **+5.0** |
| Sebba14Champion | 85.0% | **90.0%** | **−5.0** |
| PlanetWarriorV2 | 100.0% | 100.0% | 0 |
| EgoRoi | 100.0% | 100.0% | 0 |
| GreedyHeuristicAgent | 100.0% | 100.0% | 0 |
| PassivePuncher | 100.0% | 100.0% | 0 |
| **total over all 140 games** | **137-3** | **137-3** | **0** |

On identical seeds the flags win one game against GalacticArmada and lose one against
Sebba14Champion. **Net effect on the field: zero.** Five of the seven matchups are at a ceiling
where the flags cannot show anything at all, and the two that are not cancel.

So the correct reading of §5.3 and §5.4 is: **Necrozma's field results are the search's results.**
Exact in-flight defence projection, timed defence, union source selection and the rest contributed
nothing measurable against this field. The margin over Incineroar-Z on GalacticArmada and
PlanetWarriorV2 is attributable to the baseline being a Masked-Royal-class configuration rather
than an Incineroar-Z-class one — that is, to `evalSquash`, which the main lineage already owns.

### 5.6 Flag ablation, peer versus peer

`sweep 8 <control> <cells>`, seed 900003, 8 mirrored pairs = 16 games per cell, `fixed=1200` both
sides. This is the sharper instrument: against a peer opponent there is no ceiling to hide behind.
Win rate is the CELL's, so anything above 50% is the flag earning its place.

| Cell | W-L | win rate vs control | Wilson 95% CI |
|---|---|---:|---|
| **control mirrored against itself** (instrument calibration) | 8-8 | **50.0%** | [28.0%, 72.0%] |
| `project` — exact in-flight defence projection | 11-5 | **68.8%** | [44.4%, 85.8%] |
| `project` + `timedDefence` | 11-5 | **68.8%** | [44.4%, 85.8%] |
| `project` + `timedDefence` + `srcMode=union` | 6-10 | **37.5%** | [18.5%, 61.4%] |

The mirror lands on exactly 50.0%, which is the calibration this instrument needs.

Three readings, in order of confidence:

1. **`srcMode=union` costs 31 points** and is dropped. Widening source selection dilutes the
   ranked list the genome indexes into — gene value 0 no longer means "the fattest planet" — so
   every gene's meaning shifts and the shift buffer carries less information across ticks. This is
   L1's pattern showing up in a place I did not expect it: more machinery in the action generator,
   not fewer, made the search worse.
2. **`timedDefence` adds exactly nothing on top of `project`** — the same 11-5, cell for cell. The
   arrival-gated reinforcement fires rarely enough that at n = 16 it is invisible. It is not
   harmful, but there is no evidence for it either.
3. **`project` screens at 68.8%** — the point estimate is 19 points above the mirror, but the CI
   runs from 44.4% to 85.8% and **does not exclude 50%**. This is a screen, not a result. Three
   times in this notebook's ancestor a promising screen evaporated on a virgin seed
   (EXPERIMENTS.md 11.3, 21.3, 23.7), so §5.7 confirms it before anything is claimed.

### 5.7 CONFIRMATION — exact in-flight defence projection, virgin seed — **PASSED, +22 points**

`h2h 25 "necro:fixed=1200,project=true,timedDef=false" "necro:fixed=1200,project=false,timedDef=false"`,
**virgin master seed 660017** (used by no screen anywhere in this notebook), 25 mirrored pairs =
50 games, `fixed=1200` both sides. The two agents are the same search, the same evaluation, the
same genome encoding and the same rollout budget; they differ **only** in how the defence of a
candidate target is estimated.

| | W-L-D | `project` win rate | Wilson 95% CI | seat P1 / P2 | CI excludes 50%? |
|---|---|---|---|---|---|
| screen (seed 900003, n = 16) | 11-5-0 | 68.8% | [44.4%, 85.8%] | 75% / 63% | no |
| **confirmation (seed 660017, n = 50)** | **36-14-0** | **72.0%** | **[58.3%, 82.5%]** | 68% / 76% | **yes** |

**This is the one real result of the project.** Replacing
`nShips + growthRate * travelTicks` with a tick-exact roll-forward through every transporter
already in the air is worth **+22 points head to head** against an otherwise identical
Masked-Royal-class search. Both seats are above 50%, the screen and the confirmation agree to
within 3 points, and §5.1 independently verifies that the estimator is exact to 2e-13 ships.

**And note what it is not.** It is not a counter-strategy, it contains no model of the opponent,
and it fires identically against every rival. It is an accuracy fix to what the search is allowed
to know — precisely the shape AntiCat's three null rounds predicted the answer would take, and the
same family as `sizeFloor` (+70 points) and `evalSquash` (+69.5 points), which are the only two
other changes in this repo's history to have cleared a gate.

**The tension with §5.5 is the interesting part, and it resolves cleanly.** Against the ported
field the flags measured a net zero; peer versus peer the same flag is worth 22 points. There is
no contradiction: five of the seven field matchups are at a 100% ceiling, so the field simply has
no dynamic range left to register an improvement in. **The field is not a sensitive enough
instrument to measure the thing this project set out to build.** Any future adversarial work in
this repo should screen peer-versus-peer first and treat the field sweep purely as a
no-regression check.

### 5.8 TIER 3 — vs `RheaAgent.incineroarZ()` and vs `RheaAgent.maskedRoyal()`

Virgin master seeds 771002 and 771003, 20 mirrored pairs = 40 games each, `fixed=1200` both sides.

| Opponent | W-L-D | Necrozma win rate | Wilson 95% CI | seat P1 / P2 | CI excludes 50%? |
|---|---|---|---|---|---|
| `RheaAgent.incineroarZ()` | **33-7-0** | **82.5%** | **[68.1%, 91.3%]** | 80% / 85% | **yes** |
| `RheaAgent.maskedRoyal()` | 20-20-0 | **50.0%** | [35.2%, 64.8%] | 50% / 50% | no |

**Tier 3 is met against Incineroar-Z and not against Masked Royal**, and the pair of numbers
together is more informative than either alone.

The Incineroar-Z result is real but it is **not** evidence for the taxonomy. Necrozma's baseline
carries `evalSquash`, which Incineroar-Z does not, and Masked Royal — which is Incineroar-Z plus
exactly that one change — already beats Incineroar-Z 69.5% on the main lineage's own gate.
Necrozma's 82.5% is what a squashed objective plus a better defence estimator buys over an
unsquashed one. Anyone reading 82.5% as "the counter-agent beat the champion" would be reading it
wrong.

The Masked Royal result is the one that pins everything down: **20-20, seat split 50/50.** At
n = 40 the CI is [35.2%, 64.8%], so this establishes *indistinguishability*, not exact parity —
Masked Royal could plausibly still be a few points ahead. What it does rule out is Necrozma being
meaningfully better than the configuration its baseline was written to restate.

Putting §5.6-§5.8 together gives a clean accounting, and it is slightly humbling:

- my from-scratch restatement of the Masked Royal search is **weaker** than the real thing (it
  reaches 88.0% against Incineroar where Masked Royal reaches 96.7%);
- `project` is worth **+22 points** peer-versus-peer against that restatement (§5.7, significant);
- the two roughly cancel, landing Necrozma at 50.0% against Masked Royal (n = 40, so "roughly"
  is doing real work in that sentence).

**The implication for the main lineage is an inference, and must be flagged as one.** If `project`
is worth +22 against a search that is somewhat weaker than Masked Royal, applying it to the *real*
Masked Royal should push above it. That test requires editing `ours/RheaAgent.kt`, which this
workstream is not permitted to do, so it has **not been run**. It is the single highest-value
follow-up and it belongs to Wolfe.

---

## 6. VERDICT — which tier was reached

| Tier | Requirement | Result | Verdict |
|---|---|---|---|
| **1** | beat every ported field agent by margins exceeding Incineroar-Z | point estimates exceed or match on all 7 (four at the 100% ceiling; GalacticArmada +4.0, PlanetWarriorV2 +6.0, Sebba14Champion +3.4 pooled over 70 games) — but the Sebba14 delta is `p = 0.54`, not separated | **PARTIAL** |
| **2** | CI-significant h2h win vs `incineroar()`, `fixed=1200`, n >= 100, virgin seed | **88.0%** [80.2%, 93.0%], **n = 100** over two virgin seeds (90.0% / 86.0%), both blocks individually significant | **MET** |
| **3** | CI-significant vs `incineroarZ()` **or** `maskedRoyal()` | **82.5%** [68.1%, 91.3%] vs Incineroar-Z, n = 40, seed 771002 — significant. **50.0%** vs Masked Royal | **MET vs Z, not vs Masked Royal** |

### 6.1 The finding, stated plainly

**One thing worked, and it is not a counter-strategy.**

Exact in-flight defence projection — rolling a candidate target forward tick-by-tick through every
transporter already in the air instead of extrapolating its current garrison — is worth **+22
points head to head** (72.0%, CI [58.3%, 82.5%], virgin seed, n = 50), and the estimator is
verified exact to 2e-13 ships against the engine itself.

Everything designed *as* counter-play produced nothing:

- `srcMode = union`, motivated by the field's source-reserve gates, **cost 31 points**;
- `timedDefence`, motivated by the field's universally time-blind reinforcement, measured
  **exactly zero** on top of `project`;
- the bait-and-punish family was **not built at all**, because it requires simulating an opponent
  response and this repo has already measured that at up to −52 points;
- and against the ported field the entire flag set is worth **net zero**, because the search
  already sweeps six of seven matchups.

That is the third independent confirmation in this repository of the same law. AntiCat found it
across three rounds; `sizeFloor` and `evalSquash` are the only two changes ever to clear a gate,
and both are corrections to what the search may express or price. **On this game, adversarial
design does not pay; arithmetic does.** The one useful thing the field dossier produced was not an
exploit — it was the observation that *every* agent in the field, ours included, estimates target
defence the same wrong way, which is what pointed at the estimator in the first place.

### 6.2 What would change the answer

- The field is at a ceiling and cannot measure this class of change (§5.7). Screen peer-versus-peer.
- `project` costs about 3x per rollout in the current implementation. At equal wall-clock rather
  than equal rollouts the +22 could shrink or vanish; **that has not been measured** and it is the
  first thing that should be, since the league runs on a clock.
- The Sebba14 matchup is the only field cell with real discriminating power and it needs several
  hundred games, not seventy.

---

## 7. LEAKS FOR WOLFE

Everything below is for the main lineage, extracted from the field analysis rather than from
Necrozma's own results. Ordered by expected value to Incineroar-Z / Masked Royal.

### 7.1 Defects the field has that WE STILL SHARE

These are the ones that matter most, because they are not hypothetical — they are in
`ours/RheaAgent.kt` today and they are the same shape as the field's.

**(a) `selectTargets` ignores every transporter already in the air.**
```kotlin
var defence = if (o == NEUTRAL) s.ships[j] else s.ships[j] + s.growth[j] * ticks
```
This is structurally the same estimator as ammarlakho's, Surikkat's and Sebba14's — extrapolate
the current garrison, ignore what is already committed. Consequences we have already measured
under other names:
- §16.7's "51 ships and seven launch slots onto a planet one fleet of four would have taken" is
  exactly this: our own in-flight fleets do not reduce the requirement.
- The **neutral surplus** (a fleet of `X` onto a neutral holding `G` leaves `X - G`) is invisible
  to it, so a planet the opponent has just paid to open up is priced at its pre-capture garrison.
- Attacking into an inbound enemy reinforcement is priced as though the reinforcement did not exist.

The `targetInflight` flag was tried and measured negative twice — **but `targetInflight` is a crude
additive hack** (`defence += inflightOpp[j]` regardless of *when* those fleets land, plus a
skip-if-covered rule). It adds a fleet that arrives 100 ticks after us to our defence estimate. An
exact projection is a different object from that hack, and the negative result on the hack is not
evidence against the projection.

**This is now measured, and it is the main deliverable of this workstream.** Same search, same
evaluation, same encoding, same rollout budget, differing *only* in the defence estimator:

| | W-L-D | win rate | Wilson 95% CI |
|---|---|---|---|
| screen (seed 900003, n = 16) | 11-5-0 | 68.8% | [44.4%, 85.8%] |
| **confirmation (virgin seed 660017, n = 50)** | **36-14-0** | **72.0%** *SIG* | **[58.3%, 82.5%]** |

**+22 points head to head**, both seats above 50% (68%/76%), and the estimator is independently
verified exact to 2e-13 ships against the engine (`ours/sparring/necrozma/VerifyProjection.kt`,
55 source-target pairs, 31 of them with in-flight traffic, engine threshold binary-searched to 60
bits). `NecrozmaAgent.project()` is ~60 lines and is the reference implementation; the sign
convention for same-tick arrivals is the one subtle part and is documented in the source.

**One inference and one caveat, both important.** Necrozma's from-scratch restatement of the
Masked Royal search is *weaker* than the real one (88.0% vs Incineroar where Masked Royal manages
96.7%), and adding `project` brings it to exactly 50.0% against Masked Royal over 40 games. If the
+22 transfers, applying `project` to the real thing should push above it — **but that test needs
`ours/RheaAgent.kt` edited, which this workstream cannot do, so it has not been run.** The caveat:
`project` costs roughly 3x per rollout as implemented here, and every number above is at *equal
rollouts*, not equal wall-clock. On a clock the gain could shrink. Both of those are cheap to
settle inside the main lineage and neither has been settled here.

**(b) `reinforceTarget` uses OUR travel time as if it were THEIR arrival time.**
```kotlin
val eta = s.arriveTicks[base + j]
val deficit = inc - (s.ships[j] + s.growth[j] * eta)
```
`inc` is the total of all enemy fleets inbound to `j`, netted with no reference to when any of them
lands, and the growth term uses *our* flight time. If their fleet lands in 3 ticks and ours needs
40, we launch anyway and the ships arrive at a planet that changed hands 37 ticks earlier. Since
same-tick arrivals cancel 1:1 and one tick late is worth zero, this is a slot **and** a fleet
thrown away. The fix is the `firstLossStep` + `ourArrival <= lossStep` gate in
`NecrozmaAgent.reinforceTarget`, and it needs no opponent model.

**(c) `selectSources` ranks by garrison only**, top 4. Frontier planets that are small but
tactically decisive are outside the action space entirely. Cheap to test as a union with a
frontier ranking.

**(d) The launch slot is not priced anywhere in the objective.** We measured ourselves slot-locked
on **72.7% of ticks** (§16.6) and yet `FastSim.evaluate` charges nothing for occupying one. A
failed attack costs us its ships *and* a slot; the objective only sees the ships.

### 7.1a-bis CONVERGENCE — Wolfe has independently arrived at the same change

Noticed while checking workstream boundaries at the end of this session: `ours/RheaAgent.kt` in
the working tree now carries an uncommitted `projectDefence: Boolean = false` parameter and a
`wolfesIncineroar` preset documented as *"Masked Royal plus exactly one change: `projectDefence`
= true, i.e. a target's ..."*. That is the same change as Necrozma's `project`, reached
independently and in parallel.

**This makes the §5.7 result external validation rather than a proposal.** Two separately written
implementations, on two different search codebases, measured on different seeds with different
opponents, and Necrozma's is a confirmed **+22 points on a virgin seed (72.0%, CI [58.3%, 82.5%],
n = 50)** with the estimator independently verified exact to 2e-13 ships against the engine. If
Wolfe's own gate on `wolfesIncineroar` comes in positive, these are two independent positives on
the same mechanism, which is a far stronger position than either alone.

Two things Necrozma can hand over that a same-codebase A/B will not surface on its own:

1. **The differential test.** `ours/sparring/necrozma/VerifyProjection.kt` binary-searches the
   engine's own capture threshold to 60 bits and compares it to the estimator over every legal
   (source, target) pair on churned random maps. It is ~150 lines, runs in seconds, and it caught a
   real sign bug in Necrozma's own implementation before any match was played. **Point it at
   `RheaAgent.projectDefence` before trusting a win rate** — the same-tick netting sign is the easy
   thing to get wrong, and it is silent: a wrong sign does not crash, it just quietly makes the
   estimator worse than the thing it replaced.
2. **The one subtlety.** Fleets resolving at *exactly* our arrival step must NOT be resolved
   sequentially — they net simultaneously with the fleet being sized, and resolving them in order
   gives a different answer whenever a flip occurs. That case is exactly the neutral-surplus
   pattern, i.e. the case the change is most valuable for. See `NecrozmaAgent.project()`'s
   `projOther`.

**Caveat that applies to both implementations equally:** every number here is at equal *rollouts*,
not equal wall-clock, and the projection costs roughly 3x per rollout as Necrozma implements it.
The league runs on a clock. Neither workstream has measured this at equal wall-clock yet.

### 7.1b The measurement lesson, which may be worth more than the patch

**The ported field is no longer a sensitive instrument for the main lineage.** Necrozma sweeps six
of the seven ported agents 20-0, and Incineroar-Z is at 94-100% on five of them. The full Necrozma
flag set measured **net zero across the entire field** while the same flags were worth +22 points
peer-versus-peer. A change that is genuinely worth 22 points is invisible in a field sweep.

Concretely: treat the gauntlet/tournament as a **no-regression check only**, and screen every
candidate head-to-head against the current champion. That is already what EXPERIMENTS.md's gates
do — this is confirmation from an independent direction that the gauntlet's 96.3% -> 100.0% style
of measurement has no discriminating power left.

### 7.2 Exploit-resistant patterns (what to keep doing)

- **`oppModel = none` is not a weakness relative to this field — it is the field's own posture,
  taken deliberately.** Every rival that looks ahead at all assumes a passive opponent:
  ammarlakho (no model at all), Priwinn (`Action.do_nothing()`), sarafidis (none),
  Enerian (`DoNothingAgent`), melihuustun (`DoNothingAgent`), Swxzxey (`DoNothingAgent`),
  Roch-16 (`Action.doNothing()` behind a comment claiming random). Sebba14 is the only one that
  simulates anything, and it simulates a deterministic copy of itself. Nobody in the public field
  can punish us for it, and §4's measurement says fixing it would cost us up to 52 points.
- **Randomising among near-equal moves is worth more than it looks.** Seven of the eleven shipped
  policies are fully deterministic, and two more (Sebba14, GalacticArmada) are algorithmically
  deterministic. `anti-1`, if it is genuinely counter-engineered, feeds on exactly that. Our
  seeded-RNG search is already non-deterministic at the macro level; **do not "fix" that**.
- **`landsInTime` is a real edge.** Almost nobody has an endgame guard: ammarlakho, sarafidis
  (both), Surikkat, shawnyan, Enerian and Sebba14 all launch into the void. Only melihuustun and
  likang03 guard it. Keep it, and note it is worth little in practice because games end by
  elimination around tick 630 — which is itself the argument for `evalSquash` and the elimination
  bonus.

### 7.3 Eval ideas worth a cell in the main lineage's sweep

1. **Exact projected defence in `selectTargets`** (7.1a). **Measured at +22 points, confirmed on a
   virgin seed.** Do this one. It is an accuracy fix of the same family as `sizeFloor` and
   `evalSquash`, which are the only two changes that have ever cleared a gate in this repo.
2. **Arrival-gated reinforcement** (7.1b). Necrozma measured this at **exactly zero** on top of
   `project` (11-5 with and without, cell for cell, n = 16) — so it is not harmful but there is no
   evidence for it. Low priority, and if tried it should be tried alone rather than stacked.
3. **Launch-slot price** `-slotW * (locked planets)` in the evaluation (7.1d). Untested here —
   compute ran out before its cell. Still worth a screen; it prices the resource the forensics say
   we are short of on 72.7% of ticks.
4. **Evacuation as a decode option** — untested here. No field agent has it, and it is a pure
   conversion of ships that would be captured into ships that survive.
5. **Do NOT widen source selection.** Necrozma's `srcMode = union` (top-k by garrison unioned with
   top-k by frontier proximity) **cost 31 points** (37.5%, n = 16). The mechanism is worth knowing
   because it applies to any change to `selectSources`: the genome indexes into a *ranked list*, so
   changing the ranking changes what every gene means, and the shift buffer stops carrying
   information across ticks. Any future change to source selection has to keep rank 0 stable.

### 7.4 Intelligence that changes the competitive picture

- **Several nominal rivals may not be running the agent anyone thinks they are.**
  `Enerian-LZT`'s competition entry serves the stock `GreedyHeuristicAgent`, and its Docker jar's
  manifest main-class is an unmodified upstream **stub server that plays no game**. `Roch-16` has
  the same unmodified `Main-Class = client_server.MultiRTSServer` while its Dockerfile runs
  `java -jar app.jar` — the league client connects to `/ws`, which that stub does not serve.
  `Priwinn`'s `models/` directory is gitignored and contains no checkpoint, so a clean clone
  cannot build its container. `josephsarafidis`' older submission ships 133-byte Git-LFS pointer
  stubs instead of weights.
- **Sebba14 (rank 7) is much weaker than its architecture suggests.** `fpuReduction = 0.2` against
  leaf-value sibling gaps of 0.01-0.05 means a sibling needs ~17 visits of the incumbent before it
  competes, while 25 ms buys roughly 20-60 sims over 29 candidates. **Most root candidates get 0 or
  1 visits.** Its ONNX prior path is compiled but there is no model file, so priors are uniform and
  PUCT provides no move ordering at all. It is close to a noisy 1-ply greedy that plays candidate
  index 0 — and candidate index 0 is deterministic and computable: `bestNeed + 1` from the
  highest-scoring source.
- **`Swxzxey`'s MCTS returns a uniformly random legal move.** Its `treePolicy` expands the root on
  every iteration, so no root child is ever revisited, all end at `visits == 1`, and
  `maxByOrNull` on an all-ties `LinkedHashMap` returns the first-inserted child — which was chosen
  at random. The rollout values are computed, backed up and never read.
- **`Roch-16`'s objective pays ~1.12 points per ship for having ships in the air**, unconditionally,
  while a planet capture is worth ~8. Launching 100 ships scores 112. It is roughly 14x more
  motivated to throw ships into space than to capture anything.
- **`likang03` goes passive.** Its `exposure_penalty * send` term caps the garrison it will ever
  attack at ~47/157/378 ships for growth 0.05/0.10/0.20. Planets accumulate `growthRate * t`, so by
  tick 400-900 it stops attacking, and its defence branch goes negative past `send ~ 500` so it
  stops defending too.
- **`shawnyan-01` pins its own highest-growth planet at 0.5-1.0 ships for the whole game** (source
  is always the max-growth planet, reserve is 0.5) and **never targets a neutral**.
- **The TeamTitans public heuristic drains its weakest planet to feed its strongest** — its
  "defensive" branch is an anti-defence.

---

## 8. Reproduction

Code (this workstream only — no framework or main-lineage file was modified):

| Path | What |
|---|---|
| `app/src/main/kotlin/ours/sparring/necrozma/NecrozmaAgent.kt` | the agent; every Necrozma feature is a constructor flag and `NecrozmaAgent.control()` turns them all off |
| `app/src/main/kotlin/ours/sparring/necrozma/VerifyProjection.kt` | the differential test of §5.1 |
| `app/src/main/kotlin/ours/sparring/necrozma/RunNecro.kt` | the experiment driver (`field` / `h2h` / `sweep`) |
| `necrosnap/run.sh`, `necrosnap/necro02.jar` | frozen jar snapshot runner, so editing source cannot swap bytecode under a live run |
| `necrosnap/plan*.sh`, `necrosnap/out/` | the exact commands and raw output for every table above |

```
# the differential test (seconds)
java -cp necrosnap/necro02.jar ours.sparring.necrozma.VerifyProjectionKt

# the result that matters (~50 min on an idle machine)
necrosnap/run.sh necrosnap/necro02.jar 4 660017 h2h 25 \
  "necro:fixed=1200,project=true,timedDef=false" \
  "necro:fixed=1200,project=false,timedDef=false"
```

Every match in §5 used `fixed=<N>` iteration budgets rather than wall-clock, and `conc <= 5`,
because a higher-priority workstream shared this machine throughout. Load averages of 30-77 were
observed during the runs; none of the reported numbers depend on wall-clock timing.

---

## 13. Field addendum: ISILab-agent (Roch-16), archived 2026-08-11

First new entrant since 2026-06-28. Public fork of the official repo, so the full source was
readable. Archived locally in case it is taken private:

| Artifact | Path |
|---|---|
| Working clone | `../rival-archive/isilab-Roch-16` |
| Full bundle (all refs, 250 commits) | `../rival-archive/isilab-Roch-16-full.bundle` |
| Upstream | `https://github.com/Roch-16/planet-wars-rts` |

**Identity.** GitHub `Roch-16`, display name "Choco", commits from `achocobarbel@gmail.com`,
Windows dev box (`.bat` tooling), all comments in Spanish. Their other repos are Spanish-language
undergraduate coursework (mobile dev, procedural generation, late 2025). No "ISILab" institution
could be confirmed by search. Read: one student submitting under a lab banner, not a funded team.

**Algorithm.** MCTS with UCT, progressive bias, and a dynamic exploration constant that shrinks
with game progress and with the current lead. Tree skeleton credited in-source to
`cucer-castellano/monte-carlo-tree-search`. 14 parameters tuned by irace (`maxExperiments = 500`).

**Submission history.** Issues #129/#132/#133/#134 (May), then #177-#180 today - four duplicates of
one entry, YAML format fumbled three times. The board carries `isilab-agent-c615ae7`
(= `AgentV2_Competition`, 2026-05-14) at mu 21.926 over 4920 games, rank 30/49. Today's resubmission
is commit `24952be`.

**What changed between the ranked commit and today's (the entire diff):**

```
maxIterations  200 -> 120        # search cut ~40%
timeBudgetMs    25 -> 15
+ cachedActions                  # memoise the rollout action list
- return actions.shuffled()      # now returns unshuffled; the shuffled() call
+ actions.shuffled(); return actions   # is left as a dead statement
```

Both commits today are titled for timing ("Time Action Optimization", "Action Time and Win rate
acceptable"). They resolved the 40 ms admission timeout by *searching less*. Section 6 of
EXPERIMENTS.md resolved the same wall by detecting the regime and searching *more* once admitted
(30 ms qualifier / 150 ms league).

**Defects visible in source, against our own gated findings:**

| Their code | Our result |
|---|---|
| `expectedDefense = target.nShips + growthRate * distance` - ignores fleets already in flight | `projectDefence` (exact in-flight arrival projection) gated |
| `actions.shuffled().take(24)` when the action set is larger - the best move can vanish | we never truncate the action set randomly |
| unbounded linear eval (`shipDiff + growth + transit + territory`) | `evalSquash = 1000` (tanh win-probability) gated |
| `timeBudgetMs = 15`, hard `maxIterations = 120` ceiling | 150 ms league budget, no iteration cap |
| opponent simulated as `Action.doNothing()` | **agrees with us** - `opp=none`; independent arrival at "arithmetic beats mind-games" |

**Assessment.** The ranked version sits 17.4 mu below Wolfe's. The resubmission searches strictly
less than the version that scored 21.9. No response is warranted unless it lands near 37; if it
does, run it through the gauntlet directly rather than reasoning from source.

---

## 14. Repository visibility census, 2026-08-11

Every `repo_url` on the submissions ledger (180 issues, 24 distinct repos) checked for visibility.
The finding: the serious entries are closed, the weak ones are open, and `anti-1` is unreadable.

| Rank | Agent | Owner | Identity | Repo | Visible |
|---|---|---|---|---|---|
| 4 | anti-1 | daniel-geerdink | Daniel Geerdink, Pretoria ZA | `planet-wars-rts-research` | private |
| 5 | anti-0 | daniel-geerdink | same | same | private |
| 6 | teamtitansagentv3 | ammarlakho | Ammar Lakho + Abuzar Rasool (Aqarios), Frankfurt | `abuzar-rasool/planet-wars-rts` | private |
| 7 | egocentric-gnn-master | josephsarafidis | - | `planet-wars-rts-submition` | **public** |
| 9 | nanaboshi08281 | YuriCat | Katsuki Ohto, JP (also `TsuneMicroRTS`) | `PlanetWarsSubmission` | private |
| 11 | gnn_cont999_128_top64 | Priwinn | - | `planet-wars-private` | private |
| 12 | sebba14-v2 | Sebba14 | - (repo name implies AlphaZero) | `planet-wars-az-agent` | **public** |
| 21,35,38,42 | galacticarmada etc. | nikivanstein | Niki van Stein, Leiden (LLaMEA) | `planet-wars-rts-python` | private |
| 22 | planetwarriors-agent-v2-1 | melihuustun | - | `PWCompPlanetWarriorsV2` | **public** |
| 23 | genetic_v1 | likang03 | - | `planet-wars-rts` | **public** |
| 24,32,40 | adversarial-dba, greedy baselines | SimonLucas | organiser | `planet-wars-private-trials` | private |
| 29,31 | planet-warriors-mcts-v2 | Swxzxey | - | `PWCompPlanetWarriorsMCTSV2` | **public** |
| 30 | isilab-agent | Roch-16 | "Choco", ES-language student | `planet-wars-rts` | **public** |
| 33-37,45,46 | gnn_d3wg/d5wg family | Priwinn | - | `Priwinn/planet-wars-rts` | **public** |
| 41,43 | ease_agent_00x | wikkiw | TBU-AILab, Tomas Bata Univ., CZ | `TBU-AILab/ease_planetwars` | private |
| 44 | intelligentagent | Enerian-LZT | - | `planet-wars-rts` | **public** |
| 1,2,3 | ours | mnn31 | - | `mnn31/planet-wars-agent` | private (SimonLucas: read) |

Two observations worth keeping:

- **Priwinn split deliberately.** Their weak GNN agents (ranks 33-37) sit in a public repo; the
  stronger `gnn_cont999_*` family (ranks 11,17,18,19) sits in one named `planet-wars-private`.
  Somebody reached the same conclusion we did, mid-competition.
- **Teamtitans left an ancestor exposed.** The ranked v3 is private, but `ammarlakho/planet-wars-rts`
  is a public June-2025 fork - the 2025-era lineage of the defending champions.

anti-1 cannot be read. Our model of it stays behavioural: it beats the field 80-97%, it now trails
Wolfe's by 3.1 mu, and section 5 established that purpose-built counter-play does not transfer.

**Archive.** `../rival-archive/` holds a working clone plus a self-contained `git bundle` for all
eight readable rivals (434 MB total; the two GNN repos carry trained weights). A bundle restores
offline with `git clone <file>.bundle <dir>`, so these survive any rival going private later.

| Bundle | Covers |
|---|---|
| `josephsarafidis_planet-wars-rts-submition.bundle` | rank 7, 27, 28, 39 |
| `Priwinn_planet-wars-rts.bundle` | ranks 33-37, 45, 46 (public GNN lineage) |
| `Sebba14_planet-wars-az-agent.bundle` | ranks 12, 20 |
| `Swxzxey_PWCompPlanetWarriorsMCTSV2.bundle` | ranks 29, 31 |
| `melihuustun_PWCompPlanetWarriorsV2.bundle` | rank 22 |
| `likang03_planet-wars-rts.bundle` | rank 23 |
| `ammarlakho_planet-wars-rts.bundle` | teamtitans 2025 ancestor |
| `isilab-Roch-16-full.bundle` | rank 30 (see section 13) |
