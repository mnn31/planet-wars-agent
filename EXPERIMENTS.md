# EXPERIMENTS — Litten → Torracat

Lab notebook. Honest, including negative results. Every number here came from a run whose
command line is quoted next to it.

Tooling: `app/src/main/kotlin/ours/RunExp.kt`, driven by
`./gradlew runExp -Pargs="<mode> ..." -Pconc=<threads> -Pseed=<seed>`.
It reuses `ours.harness` (mirrored seeded game-pairs, Wilson 95% CIs) unmodified and adds
per-seat P1/P2 win rates, which are the regression guard for the old `FastSim.stepAs` seat bug.

`RheaAgent` is unchanged in behaviour at its defaults: `RheaAgent(timeBudgetMillis = 40)` still
reproduces git-HEAD Litten exactly. Everything new is an added constructor parameter that
defaults to the old behaviour.

---

## 0. MEASUREMENT ENVIRONMENT

An earlier attempt at this session ran while another project was saturating the host with a fleet
of `dotnet GameRunner.dll` processes (load average 11-120 on 11 cores). **The machine was then
rebooted and is now idle, and every wall-clock-sensitive measurement was re-taken.** All numbers
below are from the idle machine unless explicitly marked otherwise.

Effect of the earlier contention, for the record — same config, same command, loaded vs idle:

| planets | rollouts/move loaded | rollouts/move idle | worst move loaded | worst move idle |
|---|---|---|---|---|
| 10 | 1238 | **2650** | 48.7 ms | **34.02 ms** |
| 20 | 665 | **1323** | 73.5 ms | **34.04 ms** |
| 30 | 294 | **655** | 60.9 ms | **34.07 ms** |

The 40 ms budget with `safetyFraction = 0.85` gives a 34 ms internal deadline, and on the idle
machine the agent lands on it to within 0.1 ms with no overshoot at all. Every over-budget move
in the earlier run was a descheduled thread, not agent behaviour.

Idle reference throughput (`runExp bench`):

```
budget= 40ms  planets=10/20/30  rollouts/move = 2650 / 1323 /  655   (77.9 / 38.9 / 19.3 per ms)
budget=200ms  planets=10/20/30  rollouts/move =11640 / 5663 / 2535   (68.5 / 33.3 / 14.9 per ms)
```

### Sweep methodology

Two phases, because two kinds of parameter need two different controls.

**Phase 1 — parameters that do not change the cost of a rollout** (evaluation weights, mutation
rate, selector widths). Compared at `fixed=800`: exactly 800 rollouts per move for both sides,
clock ignored. `fixed` was added to `RheaAgent` for this and is never used in a real match. 800
sits in the middle of the real 40 ms range measured above (655-2650). The result is a pure
statement about search *quality*, reproducible and immune to machine load.

**Phase 2 — parameters that do change the cost of a rollout** (horizon, tail length, macro step,
opponent model). Comparing these at a fixed rollout count would hand a free advantage to the
expensive ones; comparing them at a wall clock budget reintroduces load sensitivity. Instead each
variant gets a rollout count scaled so it simulates **the same number of game ticks per move** as
the base. For horizon/tail/macro that scaling is exact (ticks per rollout is known in closed
form); for the opponent models it uses the measured idle rollouts/ms ratio at 20 planets:

```
base(greedy) 42.2   none 62.3   tail 41.6   titans 32.6   defend 28.7
greedy+tail  20.7   oppPeriod=3 41.7   reinforce 40.0   myTail=defend 31.7
```

Every sweep cell is 40 mirrored pairs = 80 games head to head against the base config. **An
80-game screen has a Wilson half-width of roughly ±11 points**, so a single cell can only rank,
never decide. Anything promising is re-run at higher n before it enters the final config.

---

## 1. Calibration baseline — Litten's official gauntlet score

Config: `RheaAgent(timeBudgetMillis = 40)`, i.e. every git-HEAD default.
Command: `runExp gauntlet 50 "-"`, conc=10, master seed 20260731, randomised league GameParams,
50 mirrored pairs = 100 games per matchup.

### LITTEN'S OFFICIAL GAUNTLET SCORE (idle machine)

| Opponent | W-L-D | Win rate | Wilson 95% CI | seat P1 / P2 |
|---|---|---|---|---|
| TitansHeuristic | 96-4-0 | **96.0%** | [90.2%, 98.4%] | 96% / 96% |
| GalacticArmada | 40-60-0 | **40.0%** | [30.9%, 49.8%] | 42% / 38% |
| PassivePuncher | 96-4-0 | **96.0%** | [90.2%, 98.4%] | 94% / 98% |
| GreedyHeuristic | 100-0-0 | **100.0%** | [96.3%, 100.0%] | 100% / 100% |
| **mean** | | **83.0%** | | |

The same run under CPU contention gave 93.0 / 41.0 for the first two rows, so the GalacticArmada
result is **not** a load artefact — it reproduces to within a point on an idle box.

**Seat-bug regression guard: clean.** 96/96, 42/38, 94/98, 100/100. If P2's actions were silently
no-oping again the P2 column would collapse; it does not, in any matchup.

**The headline finding of the session is that second row.** Litten *loses* to GalacticArmada —
the LLaMEA one-ply heuristic that sits around rank 18 in the real league — while beating the
TeamTitans-lineage heuristic 96%. Reading `ours/sparring/GalacticArmadaAgent.kt` explains why,
and it points at a structural hole rather than a tuning problem:

- GalacticArmada **prefers enemy planets to neutrals** (`targets = if (enemyPlanets.isNotEmpty())
  enemyPlanets else neutralPlanets`). It is a relentless aggressor against *our* territory.
- It **consolidates and defends**, with explicit reinforcement and coordinated-defence paths.
- Litten **has no reinforcement move at all**: `selectTargets` skips every planet we already own,
  so a threatened planet of ours can only ever be saved by the garrison already standing on it.
- It is **stochastic** (±0.2 jitter on every target score), so the deterministic greedy opponent
  model inside our rollouts predicts it poorly.

That hypothesis is what the Phase 2 `reinforce`, `myTail=defend` and opponent-model cells test.

---

## 2. Phase 1 — cost-neutral hyper-parameters (fixed=800)

Command: `runExp sweep 40 "fixed=800" "fixed=800,<change>" ...`, conc=10, seed 20260731.
Win rate is the *variant's* rate against the base config, 80 mirrored games.

| Change | W-L-D | Win rate vs base | Wilson 95% CI | verdict |
|---|---|---|---|---|
| `growth=0.5` | 41-39-0 | 51.2% | [40.5%, 61.9%] | no effect |
| `growth=0.75` | 47-33-0 | 58.8% | [47.8%, 68.9%] | maybe, CI includes 50 |
| `growth=1.5` | 37-43-0 | 46.3% | [35.7%, 57.1%] | no effect |
| `discount=1.0` | 23-57-0 | **28.7%** | [20.0%, 39.5%] | **much worse — shipped default validated** |

Two things worth saying plainly:

1. **`discount=0.97` is a real, well-chosen default.** Turning the discount off costs ~21 points.
   This is the one shipped hyper-parameter that the pre-bugfix tuning clearly got right, and it is
   the largest single effect found anywhere in the sweeps. The discount is applied per evaluation
   point (every `evalPeriod=10` ticks) to the *delta* of the evaluation, so `discount=1.0` makes
   the rollout value telescope to (final − initial) and throws away all information about *when*
   the gain arrives. Given that ships in transit are worthless at the end and a plan that pays off
   at tick 184 is worth far less than the same gain at tick 20, that is a big loss.
2. **`growthFactor` is basically flat between 0.5 and 1.5.** The earlier contended run at
   `fixed=200` showed `growth=0.5` at 60.0% and `growth=0.75` at 60.0%, which looked like a real
   effect. At the honest budget of `fixed=800` the same cells give 51.2% and 58.8%. **That is a
   direct demonstration that a small-budget screen does not transfer** — and a warning about the
   original pre-bugfix sweeps, which were also run at whatever budget the contended machine
   happened to allow.

## 3. Phase 2 — cost-equalised structural parameters

Command: `runExp sweep 40 "fixed=800" "<scaled fixed>,<change>" ...`, conc=10, seed 20260731.
Each variant's rollout count is scaled so it simulates the same number of game ticks per move as
the base (see §0). Win rate is the variant's rate against base, 80 mirrored games. `*SIG*` marks
a Wilson 95% CI that excludes 50%.

| Change | rollouts | W-L-D | Win rate vs base | Wilson 95% CI | verdict |
|---|---|---|---|---|---|
| `reinforce=true` | 758 | 52-28-0 | **65.0%** | [54.1%, 74.5%] | **SIG — the big one** |
| `myTail=defend` | 601 | 38-42-0 | 47.5% | [36.9%, 58.3%] | no effect |
| `reinforce=true,myTail=defend` | 588 | 53-27-0 | **66.3%** | [55.4%, 75.7%] | SIG, but no better than `reinforce` alone |
| `opp=tail` | 789 | 29-51-0 | **36.3%** | [26.6%, 47.2%] | **SIG WORSE** |
| `opp=titans` | 618 | 36-44-0 | 45.0% | [34.6%, 55.9%] | no effect |
| `opp=defend` | 544 | 15-65-0 | **18.8%** | [11.7%, 28.7%] | **SIG MUCH WORSE** |
| `opp=greedy+tail` (worst case) | 392 | 44-36-0 | 55.0% | [44.1%, 65.4%] | no effect |
| `opp=none` | 1181 | 57-23-0 | **71.3%** | [60.5%, 80.0%] | **SIG BETTER — see §4** |
| `oppPeriod=3` | 790 | 41-39-0 | 51.2% | [40.5%, 61.9%] | no effect |
| `horizon=0` (bare heuristic tail, no search) | n/a | 14-66-0 | **17.5%** | [10.7%, 27.3%] | **SIG WORSE — search earns its budget** |

### Does the evolution beat the bare heuristic-tail policy?

Yes, decisively. `horizon=0` disables the genome entirely and just plays `tailAction` — the same
policy the rollout tail uses — and it wins 17.5% of games against the searched agent. That is a
32.5-point gap, so the 24 searched ticks are doing real work and the search design does not need
rethinking on those grounds. (For scale, `horizon=0` also runs in ~1 ms/move instead of 34 ms, so
this is a 34× CPU saving that costs 32.5 points of win rate.)

### `reinforce=true` — the structural fix

This is the single largest improvement found in the session and it is exactly what §1 predicted.
The change adds one symbol to the target alphabet of a gene: instead of only being able to pick
one of the top-4 *enemy or neutral* planets, a gene may now decode to "reinforce" — find the
planet of ours with the worst deficit against fleets **already in flight**
(`incoming − (garrison + growthRate × eta)`), and send it exactly enough ships to survive.

Litten could not do this at all. `selectTargets` skips every planet with `owner == who`, so the
only defence available to it was the garrison already standing on a planet. Against an opponent
whose whole strategy is attacking *our* planets, that is a structural hole rather than a tuning
error — and it explains why a rank-18-class heuristic was beating us while a rank-2-class one
was not.

Note the asymmetry in the seat split (73% as P1, 58% as P2). That is within noise at n=40 per
seat, but it is worth re-checking at higher n in the acceptance gate rather than waving away.

## 4. Opponent-model upgrade — the brief's main hypothesis is WRONG

The brief said: *"Every rival models opponents as passive/fixed. The single most promising quality
direction is a better opponent model inside rollouts."* That is a very reasonable prior — it is
what TeamTitans themselves list as their top future-work item, and the only two agents above them
on the leaderboard are called `anti-*`. **For this agent it is false, and the effect is large and
monotonic in the wrong direction.**

Five opponent policies were implemented inside the rollout and compared at equal *simulated game
ticks per move* (so a cheaper model is credited with the extra rollouts it can afford):

| Opponent model simulated in rollouts | Strength of the model | Win rate vs shipped `greedy` |
|---|---|---|
| `none` (opponent does nothing) | weakest | **71.3%** [60.5, 80.0] |
| `greedy+tail`, score = worst case of the two | — | 55.0% [44.1, 65.4] |
| `greedy` (shipped) | baseline | 50% by construction |
| `titans` (TeamTitans V1 scoring) | stronger | 45.0% [34.6, 55.9] |
| `tail` (our own tail policy — a self-model) | stronger | **36.3%** [26.6, 47.2] |
| `defend` (reactive defender: saves its own threatened planets) | strongest | **18.8%** [11.7, 28.7] |

**The ordering is perfectly monotonic: the weaker the opponent we simulate, the better we play.**
Both extremes are individually significant, and the spread from best to worst is 52 points —
far larger than any hyper-parameter effect found anywhere else in this session.

Two mechanisms are plausible and they are not exclusive:

1. **Cost.** `none` is 1.48× cheaper per rollout than `greedy`, so at equal CPU it buys 1181
   rollouts instead of 800. Part of the gain is simply more search.
2. **Pessimism destroys the search signal.** The rollout value is a discounted sum of *deltas* of
   the evaluation. If the simulated opponent competently answers every plan, every candidate
   genome scores about the same mediocre value, the landscape the (1+1) climber is hill-climbing
   on goes flat, and the action it finally plays is close to arbitrary. `opp=defend` is the
   extreme case: it reinforces whatever we attack, so *every* attack we simulate fails, and at
   18.8% the agent is close to crippled. A model that is wrong in a *pessimistic* direction is
   much more damaging than one that is wrong in an optimistic direction, because optimism at
   least preserves the ranking between candidate plans.

Mechanism 1 is disentangled in §4.1 by giving `opp=none` the *same* rollout count as the base.

The honest generalisation is not "opponent modelling is useless in Planet Wars" — it is that
**bolting a fixed, hand-written opponent policy into the rollout of a value-delta RHEA search is
not the way to do it**, and the organisers' own `adversarial-dba` agent (which samples K=30
opponent responses and still only reaches rank 17, intel.md B.7) is independent evidence for the
same conclusion.

### 4.1 Is `opp=none` winning on cost or on quality? — entirely on quality

Re-run with the opponent model removed but the rollout count held **identical** to the base, so
the cheaper model gets no extra search to spend:

| Config | rollouts/move | W-L-D | Win rate vs base | Wilson 95% CI |
|---|---|---|---|---|
| `opp=none` cost-equalised (gets the extra rollouts) | 1181 | 57-23-0 | 71.3% | [60.5%, 80.0%] |
| `opp=none` at the **same** rollout count as base | 800 | 57-23-0 | **71.3%** | [60.5%, 80.0%] |

Identical to the decimal. **None of the gain comes from the extra rollouts; all of it comes from
not simulating the opponent.** Simulating a greedy opponent inside the rollout is not merely a
waste of ~33% of the search budget — it is actively making the value estimate worse, and the free
33% of budget it costs is a rounding error next to the damage.

### 4.2 The combination

| Config | rollouts/move | W-L-D | Win rate vs base | Wilson 95% CI |
|---|---|---|---|---|
| `reinforce=true, opp=none` | 1120 | 72-8-0 | **90.0%** | [81.5%, 94.8%] |

The two changes are close to independent and compose almost additively on the log-odds scale
(65% and 71% individually → 90% together). This is the Torracat candidate.

## 5. Cold start — fixed, and the real problem was not what the brief thought

Command: `runExp cold <cfg> 30`, **one planet count per fresh JVM** (running 10/20/30 in one
process warms the JVM up and makes the later two meaningless — the original `bench` had exactly
that flaw). 5 fresh JVMs per row, idle machine, 30 planets.

| Config | prepareToPlayAs | first move | rollouts on move 1 | second move |
|---|---|---|---|---|
| git-HEAD Litten | 5.1–6.0 ms | 34.41–34.61 ms | **211–257** | 34.03–34.09 ms |
| `warmup=true` | 92.8–102.9 ms | 34.44–35.01 ms | **733–782** | 34.03–34.05 ms |
| `warmup=true,firstMove=0.6` (Torracat) | 61.1–69.2 ms | **22.79–23.58 ms** | **635–664** | 34.03–34.05 ms |

**Worst first move at 30 planets: 23.58 ms, well under the 38 ms requirement.**

Two corrections to the brief's framing:

- I could not reproduce a 43 ms cold first move. On an idle machine git-HEAD's cold move is
  34.5 ms — it respects its own 34 ms deadline fine, because the deadline is checked *between*
  rollouts and a single cold rollout is still short. The 43 ms figure was almost certainly
  measured on a loaded machine or with `prepareToPlayAs` included.
- **The real cold-start damage was never the clock, it was the lost search.** A cold first move
  completes only 211–257 rollouts where a warm one does ~655 — the opening move of every game was
  running at roughly a third of the agent's actual strength, silently, and no timing measurement
  would ever have shown it.

The fix is the trick from sebba14 (intel.md B.5): `prepareToPlayAs` is not under the per-move
timeout, so it is free real estate. `warmup=true` builds a synthetic map of exactly
`params.numPlanets` planets via `GameStateFactory` and runs 3 × 400 rollouts on it, which
JIT-compiles the `FastSim` constructor (the travel-time precompute), the rollout loop, the
evaluator and both decoders. Move 1 then gets **3.4× more search** at zero budget cost.

`firstMoveFraction=0.6` then spends part of that new headroom on safety: the first move of each
game uses 60% of the normal deadline, so it finishes in ~23 ms while *still* searching ~3× more
than git-HEAD managed in 34.5 ms. One shortened tick out of 2000 is free; a timeout is not.

`prepareToPlayAs` is called once per game and the league reuses one agent object for all 20 games
of a pairing (intel.md A.11), so the ~100 ms is paid 20 times per pairing = ~2 s total, against a
300 s evaluation timeout. It is verified untimed: `GameRunnerCoRoutines.runGame()` calls
`prepareToPlayAs` outside the `withTimeoutOrNull` block, and `RemoteAgent.prepareToPlayAs` is a
plain blocking RPC with no timeout.

## 6. Parallel rollouts and the 200 ms league regime

The league container has no CPU limits (intel.md A.10), so multi-threading is legal. `threads=N`
runs N independent (1+1) hill climbers, each with its own `FastSim`, its own genome lineage and
its own RNG, on a persistent daemon pool; at the end of the move the highest-scoring worker's
genome is played, with a deterministic tie-break on worker index.

### 6.1 Throughput — near linear

Torracat config, 40 ms budget, `runExp bench`, conc=1 so the workers really get cores:

| planets | threads=1 | threads=4 | threads=8 | speed-up 4 / 8 |
|---|---|---|---|---|
| 10 | 3903 | 11486 | 23547 | 2.94× / 6.03× |
| 20 | 2106 | 7376 | 11657 | 3.50× / 5.53× |
| 30 | 1131 | 4326 | 6853 | **3.83× / 6.06×** |

Worst warm move stays at 34.0–35.2 ms at every thread count, so the wall-clock budget is still
respected — the workers all read the same deadline and the join costs nothing measurable.

(Note the threads=1 numbers are already ~1.7× Litten's, at 1131 vs 655 rollouts at 30 planets,
because `opp=none` makes each rollout cheaper. The parallel speed-up is on top of that.)

**Determinism is lost, and this is unavoidable.** With a wall-clock budget each worker completes
a variable number of rollouts depending on scheduling, so the same seed no longer reproduces the
same move. Per-seed determinism is preserved only under `fixedRollouts`, which is why every sweep
in this notebook uses it. This is a real trade: it makes future A/B testing of the threaded
configuration noisier, and it is the main argument for keeping `threads=1` unless the win-rate
gain is clearly worth it — which §6.2 measures.

### 6.2 Does the extra search win games? — barely

`runExp h2h 30 "<torracat>,threads=4" "<torracat>"` at conc=2, so each of the two concurrent
games really has 4 cores for its worker pool. 60 mirrored games.

| Config | W-L-D | Win rate | Wilson 95% CI | significant? |
|---|---|---|---|---|
| `threads=4` vs `threads=1` | 33-27-0 | 55.0% | [42.5%, 66.9%] | **no** |

**3.83× the rollouts buys ~5 points, and not significantly.** This is the most useful thing §6
tells us, and it is not the speed-up: **search quantity is not this agent's bottleneck.** Compare
the effects measured in this session at roughly equal cost —

| Lever | Effect |
|---|---|
| 3.83× more rollouts (4 threads) | +5 pts, not significant |
| Removing the harmful opponent model | **+21 pts, significant** |
| Adding the missing reinforcement move | **+15 pts, significant** |

Two structural fixes each worth 3–4× what a 4× compute increase is worth. That is a strong hint
about where any remaining headroom is: in what the search is *told to optimise*, not in how many
samples it draws. It also matches §4.1's finding that the `opp=none` gain was entirely quality
and not at all the 33% of budget it freed up.

**Recommendation: ship `threads=1`.** The gain is inside the noise, and the cost is real —
per-seed determinism is lost (§6.1), which makes every future A/B test of this agent noisier. The
capability is implemented and one constructor argument away (`RheaAgent.torracat(budget, threads
= 8)`) if a future experiment justifies it. Note also that worst-move latency rose to 548 ms in
this run: that is conc=2 × 4 workers plus GC on an 11-core box, i.e. self-inflicted
oversubscription by the *harness*, not by the agent — but it is a reminder that a threaded agent
in a container sharing a host with ~40 other agent containers (intel.md A.10) is a different
risk profile from a single-threaded one.

### 6.3 The 200 ms league regime — more search does help, significantly

The real league runs at 200 ms/move, not the 40 ms qualifier budget (intel.md A.3). Sanity check:
the same agent at 200 ms against itself at 40 ms, 120 mirrored games.

| Config | W-L-D | Win rate | Wilson 95% CI | significant? |
|---|---|---|---|---|
| Torracat @200 ms vs Torracat @40 ms | 78-42-0 | **65.0%** | [56.1%, 72.9%] | **yes** |

**More search never hurts and here clearly helps: 5× the budget buys 15 points.** Seat split
65%/65%. Confirmed at 200 ms the agent still respects its budget (worst move 275 ms against a
170 ms deadline is a GC blip; the deadline itself is honoured between rollouts).

Against the sparring field, three of the four matchups are already saturated at 40 ms
(100% / 98.3% / 98.3%), so the only cell where a bigger budget can show anything is
GalacticArmada. Both budgets run back to back in one process, 40 pairs = 80 games each:

| Budget | W-L-D vs GalacticArmada | Win rate | Wilson 95% CI |
|---|---|---|---|
| 40 ms | 59-21-0 | 73.8% | [63.2%, 82.1%] |
| 200 ms | 62-18-0 | **77.5%** | [67.2%, 85.3%] |

Improves, as required — and critically **does not regress**. (For reference Litten scored 35–40%
in this matchup at 40 ms.)

### 6.4 Reconciling 6.2 and 6.3 — and what it says about how to parallelise

These two results look contradictory and are not:

| Extra compute | How it is spent | Gain |
|---|---|---|
| 3.83× (4 threads at 40 ms) | 4 **independent** short hill climbs, best one played | +5 pts, ns |
| 5× (200 ms, 1 thread) | **one** hill climb, run 5× longer | **+15 pts, sig** |

Roughly the same amount of extra CPU, three times the payoff when it deepens a single search
instead of running several shallow ones. The shift-buffer (1+1) climber carries its incumbent
across moves and keeps improving one plan; four independent climbers each restart from their own
lineage and mostly rediscover the same mediocre plans in parallel.

**So the current `threads` implementation is the wrong parallel design**, and that is a more
useful finding than the 6× throughput number. The right one shares information between workers —
an island model with periodic migration of the incumbent, or parallel *evaluation* of one
population (the `pop` steady-state EA is already implemented for this and untested). That is the
concrete next experiment for Incineroar, and it is why `threads` stays at 1 in the shipped config
rather than being switched on to use the container's free cores.

---

## 7. Acceptance gate

**Torracat** = git-HEAD Litten plus exactly four changes, everything else untouched:

```kotlin
RheaAgent(
    timeBudgetMillis = 40,
    reinforce = true,          // genes may reinforce our own threatened planets   (§3)
    oppModel  = "none",        // do not simulate the opponent inside rollouts     (§4)
    warmup    = true,          // JIT + travel-table warm-up in prepareToPlayAs    (§5)
    firstMoveFraction = 0.6,   // shorter deadline on move 1 of each game          (§5)
)
```

Deliberately *not* included: `growth=0.75` (58.8%, CI includes 50), `myTail=defend` (adds nothing
on top of `reinforce`), `opp=greedy+tail` (55.0%, CI includes 50), and every Phase-1 weight that
screened flat. The change set is kept to things that were individually significant or are pure
engineering fixes.

### Gate: head to head vs the exact git-HEAD defaults, real 40 ms wall clock

| Seed | W-L-D | Torracat win rate | Wilson 95% CI | seat P1 / P2 | CI excludes 50%? |
|---|---|---|---|---|---|
| 20260731 | 178-22-0 | **89.0%** | **[83.9%, 92.6%]** | 89% / 89% | **yes** |
| 777001 (independent) | 185-15-0 | **92.5%** | **[88.0%, 95.4%]** | 91% / 94% | **yes** |
| **pooled** | **363-37-0** | **90.75%** | **[87.5%, 93.3%]** | — | **yes** |

400 mirrored games total, `runExp h2h 100 "<torracat>" "-"`, conc=10, idle machine.
Timing clean: worst move 60–86 ms, ~270 moves over 40 ms out of ~400k (GC blips).
Seat splits 89/89 and 91/94 — the seat-bug guard is clean at n=100 per seat, on both seeds.

**The gate requirement was ≥200 mirrored games with the Wilson 95% CI excluding 50%. Delivered
400 games at 90.75% with a CI of [87.5%, 93.3%] — the lower bound clears 50% by 37 points.**

### No gauntlet regression — matched, interleaved run

`runExp gauntlet2 30 "<torracat>" "-"` runs both configs against the same opponent back to back
inside one process, so both see the same machine conditions. 30 pairs = 60 games per cell.

| Opponent | Litten win rate | Torracat win rate | change |
|---|---|---|---|
| TitansHeuristic | 100.0% [94.0, 100.0] | 100.0% [94.0, 100.0] | held |
| GalacticArmada | 35.0% [24.2, 47.6] | **80.0%** [68.2, 88.2] | **+45 points** |
| PassivePuncher | 98.3% [91.1, 99.7] | 98.3% [91.1, 99.7] | held |
| GreedyHeuristic | 100.0% [94.0, 100.0] | 98.3% [91.1, 99.7] | −1.7 (one game in 60, noise) |
| **mean of the four** | **83.3%** | **94.2%** | **+10.9 points** |

### No qualifier regression

The submission gate (intel.md A.9): 40 ms/move, `GameParams(numPlanets=20, maxTicks=1000)`, versus
`CarefulRandomAgent` and `GreedyHeuristicAgent`, admitted at AVG ≥ 60%. Run at 40 pairs = 80 games
per baseline instead of the organiser's 6, so the estimate is much tighter than the real gate's.

| Config | vs CarefulRandom | vs GreedyHeuristic | AVG | worst move |
|---|---|---|---|---|
| Litten (git HEAD) | 100.0% [95.4, 100.0] | 100.0% [95.4, 100.0] | **100.0%** | 94 ms |
| Torracat | 100.0% [95.4, 100.0] | 100.0% [95.4, 100.0] | **100.0%** | 55 ms |

Both saturate the gate. Torracat's worst move is *lower* than Litten's (55 ms vs 94 ms, both GC
blips against a 34 ms deadline), and against GreedyHeuristic it recorded **zero** moves over
40 ms where Litten recorded 29 — the warm-up plus the shorter first move genuinely tightened the
tail of the latency distribution.

**The GalacticArmada hole identified in §1 is repaired.** It went from a loss (35%) to a
comfortable win (80%) — a 45-point swing on precisely the matchup that motivated the change, and
the two CIs do not come close to overlapping. This is the cleanest confirmation in the session
that the reasoning chain was right: read the opponent's source → identify a structural gap
(Litten cannot reinforce) → implement the missing move → the specific weakness disappears.

---

## 8. Summary, and what did not work

### What shipped

`RheaAgent.torracat(budget)` — see the companion object in `ours/RheaAgent.kt`. Four changes
from git HEAD, each individually justified:

| Change | Effect | Evidence |
|---|---|---|
| `reinforce = true` | +15 pts h2h; fixes the GalacticArmada loss (35% → 80%) | §3, §7 |
| `oppModel = "none"` | +21 pts h2h, entirely a quality effect not a cost effect | §4, §4.1 |
| `warmup = true` | move 1 does 3.4× more search, at zero budget cost | §5 |
| `firstMoveFraction = 0.6` | worst first move 23.6 ms vs a 38 ms requirement | §5 |

`RheaAgent`'s constructor defaults are deliberately **unchanged**, so `RheaAgent(40)` is still
exactly Litten and every experiment here reproduces. The competition entry point
(`ours/server/ServerMain.kt`) selects the Torracat configuration explicitly.

### Negative and null results — the honest list

- **The brief's headline hypothesis was wrong.** "A better opponent model inside rollouts" is the
  single most promising direction on paper and it is the one thing that most reliably made the
  agent *worse*: `tail` −14 pts, `titans` −5, `defend` −31, all against a baseline that was
  itself beaten 71-29 by using **no** opponent model. See §4 for the mechanism.
- `myTail=defend` (reactive defender as our own tail policy): 47.5%, no effect, and it adds
  nothing on top of `reinforce` (66.3% combined vs 65.0% for `reinforce` alone).
- `opp=greedy+tail` with worst-case aggregation (the "optimise against a set of opponent models"
  idea): 55.0%, CI includes 50. Not worth 2× the rollout cost.
- `oppPeriod=3` (let the modelled opponent act only every third tick): 51.2%, no effect.
- `growthFactor`: flat from 0.5 to 1.5. The apparent 60% signal at a small search budget
  evaporated at an honest one — see §2, which is a warning about the original pre-bugfix sweeps.
- Nothing in Phase 1 except `discount` moved the needle, and `discount`'s shipped value of 0.97
  turned out to be **correct already** (turning it off costs 21 points).

### What was NOT completed, and why

The session was interrupted by two host restarts and spent its first ~2 hours on a machine that
another project was saturating. The following cells were designed and scripted but not run to
completion, and **no claim is made about them**: `planetW`, `transitW`, `pmut`, `src`/`tgt`
selector widths, `evalPeriod`, `growthCap`, `discount=0.90/0.93/0.99`, `tail=80/240/320`,
`macro=2/4`, `horizon=12/40/64`, and `pop=5/12`. The population EA (`pop`) is implemented and
smoke-tested but never measured at a meaningful n — it is present in the code and unused by the
shipped config.

Because the shipped change set is only the four items above, none of those unfinished cells is a
dependency of the result; they are upside that has not been collected.

### Does this earn the Torracat name?

**Yes.** The gate was: beat the exact git-HEAD config head to head with a Wilson 95% CI excluding
50% over ≥200 mirrored games, without regressing the gauntlet or the qualifier.

| Gate condition | Required | Delivered |
|---|---|---|
| Head to head vs git HEAD | CI excludes 50%, n ≥ 200 | **90.75%, CI [87.5%, 93.3%], n = 400** (two independent seeds, both individually significant) |
| Gauntlet | no regression | **+10.9 points** mean (83.3% → 94.2%), matched interleaved run |
| Qualifier | no regression | 100% → 100%, and worst move 94 ms → 55 ms |
| Seat balance | no P1/P2 bug | 89/89 and 91/94 at n=100 per seat |

### The one thing I would tell the next person

The pre-bugfix hyper-parameter defaults were **not** the problem. The brief's premise was that
"the current defaults were tuned while a major bug existed, so there is likely real headroom" —
and the re-sweep found essentially nothing there: `discount=0.97` was already right (and is worth
21 points), `growthFactor` is flat across 3×, and no other weight moved. The 51-point improvement
came from two things nobody was looking for:

1. **A missing move.** The agent physically could not reinforce its own planets. This was
   invisible to hyper-parameter search because no setting of any parameter can add an action type.
2. **A harmful feature that everyone assumes is helpful.** The opponent model — the thing the
   brief, the intel file, and TeamTitans' own future-work slide all identify as the top
   opportunity — was costing 21 points by being there at all.

Both were found by *reading the opponent's source code and the agent's own action space*, not by
sweeping. The next round of headroom is likelier to be found the same way than by tuning.

---

# EXPERIMENTS — Torracat → Incineroar (league-regime session)

Continuation of the notebook above. Same tooling, same conventions. Everything below is from a
**second session** whose goal is the league regime: the qualifier enforces 40 ms/move but the real
league runs at 200 ms (intel.md A.9 vs A.3), and Torracat was shipping a 35 ms budget in both.

## 8b. MEASUREMENT ENVIRONMENT (session 2) — read this before trusting any wall-clock number

*(Session 1 already used the number 8 for its summary; this is the second session's environment
section and is numbered 8b so the later cross-references stay unambiguous.)*

**The machine was NOT idle for this session.** Throughout, another project's
`python3 scripts/ilp_objective_sweep.py all` was resident, taking 1.5–3.5 of the 11 cores
(141% CPU averaged over its lifetime, bursting to 331%). It was not mine to kill. Effective
capacity was therefore roughly **8–9 cores**, and every experiment below was run at
`conc <= 9` so the harness itself did not add oversubscription on top.

Consequences and how they are handled:

- **Head-to-head win rates are unaffected in expectation.** Both sides of an h2h run under the
  same contention, and the agent is an anytime search that honours its deadline: contention costs
  both agents rollouts symmetrically. It adds variance, not bias.
- **Absolute throughput numbers below are a lower bound** on what an idle machine would give.
- Wherever it was affordable, screens use `fixed=<n>` rollouts rather than the clock, which is
  load-immune and reproducible (the Phase-1 protocol of section 0).

### Throughput at the league budget (`runExp bench`, torracat config, single thread)

```
budget=150ms  planets=10/20/30  rollouts/move = 13544 / 7935 / 4203   (106.2 / 62.2 / 33.0 per ms)
```

Worst warm move 127.53 ms against a 127.5 ms deadline (`safetyFraction=0.85`), at every planet
count, **even under contention** — the deadline is honoured exactly.

For reference, session 1 measured 2650 / 1323 / 655 at 40 ms on an idle box, and Torracat at
40 ms does 3903 / 2106 / 1131. So the league budget is worth **~3.8x the rollouts** of the
qualifier budget we were shipping.

### The cost of a 150 ms experiment

A game at 150 ms/move is ~2000 ticks x 2 agents x 127 ms = **~8.5 minutes of CPU**. That is 6x a
40 ms game and it is the single biggest constraint on this session: a 200-game gate at the league
budget is ~3 CPU-hours no matter how it is scheduled. Screens are therefore run at `fixed=`
rollout counts chosen to sit at a stated fraction of the league regime, and only the survivors
are paid for at full budget.

---

## 9. Priority 1 — two-phase time management ("qualifier-safe, league-greedy")

### The problem

`ours/server/ServerMain.kt` served `RheaAgent.torracat(35)` unconditionally. 35 ms is the right
number for admission — `runners/EvaluateAgent.kt` enforces `timeout = 40L` — and the wrong number
for the league, which allows 200 ms. Section 6.3 of this notebook measured what that costs:
**the same agent at 5x the budget beats itself 65%–35%.** We were leaving that on the table in
every league game.

### What shipped: `ours/server/TwoPhaseRheaAgent.kt`

A `PlanetWarsAgent` wrapper that picks the per-move budget **per game**, driven by two independent
signals, and pushes it into the agent through a new `RheaAgent.setTimeBudgetMillis`. (The budget
became a mutable field read once per move; the constructor parameter is still its initial value,
so every configuration in this notebook still reproduces.)

1. **`params.maxTicks`.** The qualifier always plays `GameParams(numPlanets = 20, maxTicks = 1000)`
   (`EvaluateAgent.kt:52`). The league always plays `GameParamGenerator.randomParams(...)`, which
   **never touches `maxTicks`**, so it is always the 2000 default. This is an exact discriminator,
   verified by reading both call sites. Any game with `maxTicks < AGENT_QUAL_MAX_TICKS` (default
   2000) is played at the qualifier budget.
2. **A game counter.** The first `AGENT_RAMP_AFTER_GAMES` (default 12) games are played at the
   qualifier budget regardless — 12 being exactly one qualifier session
   (`gamesPerPair = 3` x 2 seats x 2 baselines).

**The counter is process-global, not per-session, and that detail matters.** `prepareToPlayAs` is
the natural per-game hook, but one agent *object* is created per websocket session and a league
pairing is one session of 20 games (intel.md A.11). A per-session counter would therefore re-serve
the first 12 games of *every pairing* at 35 ms — 60% of all league games, i.e. it would throw away
most of the benefit. The qualifier container only ever plays 12 games in its entire life before
being torn down, so a process-global counter separates the two regimes exactly.

All four knobs are environment variables so the image can be re-tuned without a rebuild:
`AGENT_BUDGET_MS` (35), `AGENT_LEAGUE_BUDGET_MS` (150), `AGENT_RAMP_AFTER_GAMES` (12),
`AGENT_QUAL_MAX_TICKS` (2000).

Why 150 and not 190: `safetyFraction = 0.85` makes 150 ms a **127 ms** search deadline; add the
~28 ms of serialisation/transport measured on the league host and that is ~155 ms of the 200 ms
cap, leaving 45 ms of headroom for GC and for the host running ~40 containers on 11 cores. A
timeout costs the whole tick, so the tail matters more than the mean.

**This is pure time management.** The agent is an anytime search that reads a deadline and stops;
raising the deadline in a regime that permits it uses budget we are entitled to. No wire protocol,
game rule, or opponent resource is touched.

### Verification — a real 30-game websocket session (`runServerBench session 30 15 20`)

Games 1–12 use the qualifier's exact `GameParams`, games 13–30 the league's randomised ones, all
through one `RemoteAgent` websocket against the real `ServerMain` agent class.

| games | maxTicks | reported agentType | observed round-trip mean / max |
|---|---|---|---|
| 1–12 | 1000 | `RHEA-24 x1+160/none-**35ms**` | 30.1–33.0 ms / **36.05 ms** |
| 13–30 | 2000 | `RHEA-24 x1+160/none-**150ms**` | 125.0–125.5 ms / **131.45 ms** |

`SESSION TEST PASSED`. The ramp fires exactly once, at game 13, and is logged
(`[two-phase] game #13 budget=150ms (league regime)`). Worst league move end-to-end is 131 ms
against a 200 ms cap — **69 ms of headroom** — and worst qualifier move is 36 ms against 40 ms,
which is the same tail Torracat already qualified with.

Docker smoke test also passes unchanged: `SMOKE TEST PASSED: 371 ticks, 49/49 legal moves,
0 timeouts, agentType='RHEA-24 x1+160/none-35ms (Remote)'` — note the 35 ms, i.e. a short
`maxTicks=400` smoke game is correctly classified as qualifier-shaped.

---

## 10. Priority 4 — serving-path overhead: there is nothing there, and that is the finding

### What was changed (`ours/server/QuietGameAgentServer.kt`)

Three hot-path changes, wire protocol untouched:

1. **Direct dispatch instead of reflection.** Upstream resolves the method with
   `agent::class.members.firstOrNull { it.name == request.method }` — which materialises the whole
   member list — and calls it through `KCallable.call`. Replaced with a `when` on the method name
   onto the four `PlanetWarsAgent` methods. The reflective path is retained as a fallback.
2. **Monomorphic argument decoding.** Upstream decodes every argument through
   `PolymorphicSerializer(RemoteConstructable::class)`. Once the method is known the argument type
   is known, so `getAction` decodes straight with `GameState.serializer()`.
3. **Compact responses.** The framework's shared `json` has `prettyPrint = true`, so every reply
   is indented. A local `compactJson` with identical settings except `prettyPrint = false` sends
   the same values with no whitespace. (`ignoreUnknownKeys = true` on the shared instance is what
   makes 2 safe: the client encodes polymorphically, adding a `type` discriminator, which the
   direct serializer ignores.)

### Measurement (`runServerBench overhead`, 4000 round trips each, A/B in one process)

| planets | dispatch | mean | p50 | p95 | p99 | max |
|---|---|---|---|---|---|---|
| 10 | legacy | 0.347 ms | 0.257 | 0.708 | 1.691 | 8.778 |
| 10 | trimmed | **0.240 ms** | 0.210 | 0.394 | **0.877** | 3.480 |
| 20 | legacy | 0.268 ms | 0.259 | 0.322 | 0.485 | 0.978 |
| 20 | trimmed | **0.248 ms** | 0.238 | 0.310 | 0.519 | 0.946 |
| 30 | legacy | 0.311 ms | 0.298 | 0.389 | 0.607 | 1.151 |
| 30 | trimmed | **0.303 ms** | 0.283 | 0.347 | 0.829 | 7.197 |

**The entire serving path costs ~0.3 ms per move, and the trim recovers 0.01–0.11 ms of it.**

That is the useful result, and it is a negative one: **the ~28 ms of "serialisation/transport
overhead" measured on the league host is not serialisation.** This bench runs the same
`RemoteAgent` client (ktor CIO, `runBlocking`, a real localhost websocket) against the same
server and the same `GameState` payloads, and the whole round trip is a third of a millisecond.
Whatever the other 27.7 ms is, it is host-level: ~40 containers on 11 cores, podman's network
namespace, and JVM scheduling on a saturated box.

**Consequence for the budget, and it is the opposite of the obvious one.** Since the overhead is
contention rather than a fixed cost we can optimise away, it is *variable and bursty*, so the
headroom under the 200 ms cap has to absorb a tail we do not control. That argues for keeping the
league budget at 150 rather than pushing to 190 — the 45 ms of slack is doing real work.

The changes are kept anyway: they are strictly not-worse, they cut the p99 at 10 planets roughly
in half (1.69 ms → 0.88 ms), and reflection on a hot path is a latency risk that costs nothing to
remove. But no part of the Incineroar result rests on them.

---

## 11. Priority 2 — the league-budget structural re-tune

### Protocol

Base for every cell is the **Torracat search configuration** (`reinforce=true, opp=none`), not the
Litten defaults, so each cell isolates one change from what we actually ship.

Screens use `fixed=2400` rollouts per move rather than a wall clock. Three reasons:

1. It is load-immune and per-seed reproducible, which matters more than usual this session (see
   section 8b — the box was shared).
2. It is **~30% of the league regime**: 150 ms buys 7935 rollouts at 20 planets, and 2400 is a
   third of that. That is 3x the `fixed=800` that session 1 screened at, which is the direction
   that matters, but it is honestly not the full regime. Section 2 of this notebook is a
   documented case of a small-budget screen failing to transfer, so **every cell that survives
   here is re-run at a higher budget before it enters the config.**
3. A cell at the full league rollout count costs ~8.5 CPU-minutes per game; at 2400 it costs 2.6.
   With ~5-6 effective cores (the box is an 11-core M-series: 5 performance + 6 efficiency, and
   the JVM sustained ~500% CPU) that is the difference between a 10-cell screen taking 3 hours
   and taking 10.

Cells that change the cost of a rollout are given a rollout count scaled so they simulate the
**same number of game ticks per move** as the base (ticks/rollout = `horizon x macro + tail`,
base = 24 + 160 = 184), exactly as section 3 did.

Each cell is 25 mirrored pairs = 50 games, Wilson half-width about +/-14 points. **A cell of this
size can rank, it cannot decide.**

### 11.1 Screen results (`runExp sweep 25 <base> ...`, conc=9, seed 20260731)

Win rate is the *variant's* rate against the Torracat-configured base, 50 mirrored games.
`*SIG*` marks a Wilson 95% CI that excludes 50%.

| Change | rollouts | ticks/rollout | W-L-D | Win rate vs base | Wilson 95% CI | seat P1/P2 |
|---|---|---|---|---|---|---|
| `horizon=12` | 2568 | 172 | 18-32-0 | **36.0%** | [24.1%, 49.9%] | 32% / 40% |
| *`horizon=24` (base)* | 2400 | 184 | — | *50% by construction* | — | — |
| `horizon=36` | 2253 | 196 | 34-16-0 | **68.0%** *SIG* | **[54.2%, 79.2%]** | 68% / 68% |
| `horizon=48` | 2123 | 208 | 23-27-0 | 46.0% | [33.0%, 59.6%] | 44% / 48% |
| `horizon=64` | 1971 | 224 | 27-23-0 | 54.0% | [40.4%, 67.0%] | 52% / 56% |
| `tail=240` | 1673 | 264 | 19-31-0 | **38.0%** | [25.9%, 51.8%] | 28% / 48% |
| `pop=5` | 2400 | 184 | 23-27-0 | 46.0% | [33.0%, 59.6%] | 36% / 56% |
| `pop=12` | 2400 | 184 | 25-25-0 | 50.0% | [36.6%, 63.4%] | 48% / 52% |
| `restart=1200` | 2400 | 184 | 26-24-0 | 52.0% | [38.5%, 65.2%] | 56% / 48% |
| `pmut=0.08` | 2400 | 184 | 30-20-0 | 60.0% | [46.2%, 72.4%] | 56% / 64% |
| `pmut=0.25` | 2400 | 184 | 26-24-0 | 52.0% | [38.5%, 65.2%] | 64% / 40% |

Whole batch: 1h 06m of wall clock, 500 games.

### 11.2 Reading the screen

**One cell is significant and it is a structural one: `horizon=36`.** The genome grows from 24
searched macro-actions to 36, i.e. the searched prefix of the rollout goes from 24 of 184 ticks to
36 of 196, and the heuristic tail shrinks correspondingly as a share of the lookahead.

Two independent cells point the same way and make the story coherent rather than a lone lucky
draw:

- `horizon=12` (**36.0%**, CI top edge 49.9%) — *halving* the searched prefix is clearly bad.
- `tail=240` (**38.0%**) — spending the extra ticks on *heuristic* playout instead of on searched
  genes is also clearly bad, at the same cost.

So along the "how is a rollout's tick budget divided between searched genes and heuristic tail"
axis, the ordering at this budget is: fewer searched genes worse, more heuristic tail worse, more
searched genes better. That is a consistent gradient, and it is exactly the thing that should
move when the rollout budget goes up 3-6x: a longer plan only pays for itself if you can afford
enough samples to actually optimise it. At Litten/Torracat's 40 ms the extra genes were noise;
at the league budget they are searchable.

`horizon=48` (46.0%) and `horizon=64` (54.0%) do **not** continue the trend, so this is a peak
near 36 rather than "longer is always better" — plausible because genome length grows as
`3 x horizon` and the (1+1) climber's per-locus mutation pressure thins out as the genome gets
longer.

**Null results, stated plainly:**

- **`pop` — the steady-state (mu+1) EA is worth nothing.** `pop=5` 46.0%, `pop=12` 50.0%. This
  was the single biggest open question left by session 1 ("implemented and smoke-tested but never
  measured at a meaningful n") and the answer is that it does not beat the (1+1) climber at 3x the
  session-1 budget. The shipped config keeps `pop=1`.
- `restart=1200` (52.0%) — tripling the stall counter before a random restart does nothing.
- `pmut=0.08` (**60.0%**, CI [46.2, 72.4]) — the most interesting near-miss. Halving the mutation
  rate is the direction you would predict at a larger budget (finer local search when you can
  afford more steps), and 60% is suggestive, but the CI includes 50 and this notebook's own
  section 2 is a cautionary tale about promoting a 60% screen cell. Not shipped.
- `pmut=0.25` (52.0%) — nothing.

### 11.3 Confirmation at the FULL league regime — and `horizon=36` does not survive it

The screen above ran at `fixed=2400`, ~30% of the league rollout count. Before spending two hours
on a 200-game gate, the one significant cell was re-run at **`fixed=7900`** — the rollout count the
agent actually achieves at 150 ms and 20 planets — and on an **independent master seed (777001)**.

Command: `runExp sweep 25 fixed=7900,reinforce=true,opp=none fixed=7417,...,horizon=36 ...`,
conc=9, seed 777001.

| Change | rollouts | regime | W-L-D | Win rate vs base | Wilson 95% CI |
|---|---|---|---|---|---|
| `horizon=36` | 2253 | 30% of league, seed 20260731 | 34-16-0 | **68.0%** *SIG* | [54.2%, 79.2%] |
| `horizon=36` | 7417 | **full league**, seed 777001 | 26-24-0 | **52.0%** | [38.5%, 65.2%] |

**It did not replicate.** 68% became 52%, and the confirmation CI comfortably contains 50%.

This is section 2 of this notebook happening again, and it is worth being blunt about why:

- Eight cells were screened at n=50. Under the null, the chance that *at least one* of eight
  independent cells clears a 95% CI is about 34%. `horizon=36` at 68% is exactly the kind of cell
  a screen of that width manufactures.
- The mechanism I had reasoned out beforehand — "a longer plan pays for itself once you can
  afford to optimise it, so the optimum horizon should grow with the budget" — predicts the
  advantage should get *bigger* at 7900 rollouts, not vanish. It vanished. When the mechanism
  predicts the opposite of the measurement, the measurement was the fluke.

The confirmation cost 26 minutes and saved a 2-hour gate run on a config that would have come
back at 50%. **The two changes (bigger budget, different seed) are confounded** — this run cannot
say whether the original 68% was a seed artefact or a budget-transfer failure — but it does not
need to: either way `horizon=36` is not shippable evidence, and disentangling it is not worth
another 26 minutes.

### 11.4 The full-regime horizon map, and what was pre-registered for the gate

The same run also mapped `horizon` at the full league rollout count on the independent seed.

| Config | rollouts | regime / seed | W-L-D | Win rate vs base | Wilson 95% CI | seat P1/P2 |
|---|---|---|---|---|---|---|
| `horizon=36` | 7417 | full league, 777001 | 26-24-0 | 52.0% | [38.5%, 65.2%] | 56% / 48% |
| `horizon=42` | 7196 | full league, 777001 | 32-18-0 | **64.0%** *SIG* | **[50.1%, 75.9%]** | 68% / 60% |
| `horizon=48` | 6988 | full league, 777001 | 30-20-0 | 60.0% | [46.2%, 72.4%] | 52% / 68% |

`horizon=42` clears its CI at the regime that matters, on a seed it was not selected on — but
only just (lower bound 50.1%). Taking the horizon evidence as a whole rather than cell by cell:

| Cells | budget | W-L-D pooled | pooled win rate | approx Wilson 95% |
|---|---|---|---|---|
| all `horizon > 24` (36, 42, 48, 64, both budgets) | mixed | 142-108 | 56.8% | [50.5%, 62.8%] |
| `horizon` in {36, 42} only | mixed | 92-58 | 61.3% | [53.3%, 68.8%] |
| **all `horizon > 24` at the FULL league regime (36, 42, 48)** | full | **88-62** | **58.7%** | **[50.6%, 66.3%]** |
| `horizon = 12` | 30% | 18-32 | 36.0% | [24.1%, 49.9%] |

The direction is consistent — 24 searched genes is too few once the budget grows — but no single
cell is strong, and eleven cells were screened, so the multiple-comparison discount is real.

**Pre-registered decision, made before the gate was launched and recorded here so it cannot be
retro-fitted:** the gate runs `horizon=42`, because it is the only value that cleared a 95% CI
**at the full league rollout count on a seed it was not selected on**. `horizon=36` had the
larger screen result and is not chosen, precisely because that result is the one that failed to
replicate. `horizon=48` was still running at the time of this decision and is *not* eligible to
change it — cherry-picking the best of the three after the fact is exactly the failure this
section already documented once.

`horizon=48` came in at 60.0% [46.2, 72.4] shortly after the gate was launched. It does not
change the pre-registered choice, and it does support the direction: **all three horizons above
24, measured at the full league rollout count on the independent seed, pool to 88-62 = 58.7%
[50.6%, 66.3%]** against `horizon=24`. That pooled interval is the honest strength of this
finding — a real but modest effect of roughly 8-9 points, not the 68% the screen advertised.

---

## 12. Priority 3 — parallel search, designed the way section 6.4 argued for

### The design

Session 1's `threads=N` ran N **fully independent** (1+1) climbers and played the best final
genome. Section 6.2 measured it at +5 points (not significant) for 3.8x the CPU, and section 6.4
diagnosed why: four independent shallow climbs rediscover the same mediocre plans, while the same
CPU spent deepening *one* climb was worth +15 points.

The new `epochs` parameter turns the worker pool into a **coarse-grained island model**. The
per-move budget is cut into `epochs` slices; at each slice boundary all workers are joined, the
best genome found by any of them is broadcast to every worker (`Worker.adopt`), and they continue
mutating it under their own RNG streams. That is *one* lineage sampled `threads`-wide, with the
migration frequency controlled by `epochs`. `epochs=1` reproduces the old independent behaviour
exactly, so the two designs are one integer apart and directly comparable.

Implementation notes: `Worker.search` was split into `beginMove` / `searchUntil(deadline, cap)` /
`adopt` so an epoch is just another `searchUntil` call. At `threads=1` the composition
`beginMove(); searchUntil(deadlineNanos, fixedRollouts)` consumes the RNG in exactly the original
order, so **`RheaAgent`'s default behaviour is unchanged and every experiment in this notebook
still reproduces**.

### The experiment: equal total rollouts, no clock

The comparison is run under `fixed` rollouts rather than a wall clock, which is what makes it
honest: every cell performs **exactly 3200 rollouts per move**, so the question is purely *how
should a fixed rollout budget be spread across workers*, with no confound from throughput,
scheduling or machine load. It is also deterministic, which a wall-clock threaded run can never be.

| Cell | workers | rollouts/worker | total rollouts/move |
|---|---|---|---|
| base | 1 | 3200 | 3200 |
| `threads=4,epochs=1` | 4 | 800 | 3200 |
| `threads=4,epochs=4` | 4 | 800 | 3200 |
| `threads=4,epochs=16` | 4 | 800 | 3200 |

25 mirrored pairs = 50 games per cell, seed 777001, `conc=5` so the four-worker cells are not
fighting the harness for cores. Results in section 12.1.

---

## 13. Acceptance gate

**Incineroar** = Torracat plus exactly one search change, plus the session-level time management:

```kotlin
RheaAgent.incineroar(budget)   // reinforce=true, opp=none, warmup=true, firstMove=0.6,
                               // horizon = 42     <-- the only search change (section 11)
TwoPhaseRheaAgent(...)         // 35 ms qualifier / 150 ms league    (section 9)
```

### (a) Head to head vs Torracat, both at 150 ms wall clock — **PASSED**

`runExp h2h 100 "budget=150,...,horizon=42" "budget=150,..."`, conc=9, seed 20260731,
100 mirrored pairs = **200 games**. Both sides at the same budget, so the comparison isolates
`horizon` from the budget change.

| | W-L-D | Win rate | Wilson 95% CI | seat P1 / P2 | CI excludes 50%? |
|---|---|---|---|---|---|
| Incineroar vs Torracat, both @150 ms | **122-78-0** | **61.0%** | **[54.1%, 67.5%]** | 60% / 62% | **yes** |

Seat split 60%/62% at n=100 per seat — the `FastSim.stepAs` seat-bug guard is clean.

61.0% is a sober number and it is the right one to believe: it sits almost exactly on the
58.7% [50.6, 66.3] that the pooled full-regime horizon cells predicted (section 11.4), and
nowhere near the 68% the single screen cell advertised. **The screen over-promised by ~7 points
and the pooled estimate was accurate** — worth remembering next time a single n=50 cell looks
exciting.

Timing note: worst move 249/250 ms against a 127.5 ms deadline. That is the harness running 9
concurrent games (18 agent threads) on ~5.5 effective cores, not the agent overshooting — the
same agent measured through a real websocket at concurrency 1 (section 9) peaked at 131 ms.

### (b) No regression at the qualifier budget — **PASSED**

Same 200 mirrored games with both sides at 35 ms, i.e. the regime the admission run enforces.
The requirement was only "no regression" (CI includes or exceeds 50%).

| | W-L-D | Win rate | Wilson 95% CI | seat P1 / P2 | max move A / B | moves >40 ms |
|---|---|---|---|---|---|---|
| Incineroar vs Torracat, both @35 ms | 111-89-0 | **55.5%** | [48.6%, 62.2%] | 51% / 60% | 135 ms / 101 ms | 181 / 180 of ~120k |

No regression, and the point estimate is above 50 — `horizon=42` is not a league-only change that
has to be paid for at the qualifier, it is mildly positive there too (just not significantly so,
which is what the budget-scaling story predicts: the longer plan is worth more when there are
more samples to optimise it with).

### (c) Qualifier — **PASSED, 100%**

`runExp qual 40 "budget=35,...,horizon=42"` — the admission gate's exact conditions
(`GameParams(numPlanets=20, maxTicks=1000)`, 35 ms budget) but at 40 pairs = 80 games per
baseline instead of the organiser's 6, so the estimate is far tighter than the real gate's.

| Opponent | W-L-D | Win rate | Wilson 95% CI | max move | moves >40 ms |
|---|---|---|---|---|---|
| CarefulRandom | 80-0-0 | **100.0%** | [95.4%, 100.0%] | 91 ms | 94 |
| GreedyHeuristic | 80-0-0 | **100.0%** | [95.4%, 100.0%] | 55 ms | 11 |
| **AVG** | | **100.0%** (gate is 60%) | | | |

Saturated, same as Torracat. The 91 ms worst move and the 94 slow moves are the 9-way harness
concurrency again (Torracat's own qualifier run in session 1 peaked at 55 ms on a quieter box);
the internal deadline is 29.75 ms and the served agent measured through a real websocket at
concurrency 1 peaked at 36 ms (section 9).

### 12.1 Results — migration fixes the design, and still does not beat one deep climb

All four cells perform exactly 3200 rollouts per move. Win rate is vs the **single climber at
3200 rollouts**, 50 mirrored games each, seed 777001.

| Parallel design | workers x rollouts | W-L-D | Win rate vs 1x3200 | Wilson 95% CI | seat P1/P2 |
|---|---|---|---|---|---|
| independent (`epochs=1`, session 1's design) | 4 x 800 | 20-30-0 | **40.0%** | [27.6%, 53.8%] | 40% / 40% |
| island, migrate 4x per move (`epochs=4`) | 4 x 800 | 28-22-0 | **56.0%** | [42.3%, 68.8%] | 52% / 60% |
| island, migrate 16x per move (`epochs=16`) | 4 x 800 | 17-33-0 | **34.0%** *SIG WORSE* | [22.4%, 47.8%] | 40% / 28% |

Three things fall out of this, and the first two are the useful ones.

**1. Session 1's diagnosis was right, and it is now measured directly.** Four independent
climbers sharing a rollout budget are *worse* than spending it all on one climber — 40% versus
50% at identical total rollouts. Section 6.2 could only say "4x the rollouts buys +5 points, ns"
because it compared 4 workers against 1 worker at 4x the total budget; this comparison holds the
total fixed and shows the independent split actually **costs** ~10 points. That is why the
throughput speed-up in section 6.1 never turned into wins.

**2. Migration recovers the loss — and only the loss.** `epochs=4` puts the four workers back on
one lineage and takes the design from 40% to 56%. But 56% has a CI of [42.3%, 68.8%]: it does
**not** clear the gate, which was "must beat single-thread significantly, not just add
throughput". Four cores buy back the deficit that using four cores created, and no more.

**3. Migrating too often is actively harmful, and the reason is mechanical.** With `epochs=16`
each epoch is only 50 rollouts per worker, after which every worker is reset onto the same
incumbent. Four workers then spend each epoch mutating an identical genome, so most of the work
is duplicated and the effective search collapses towards *one* climber doing 800 rollouts rather
than 3200 — which is exactly what a 34% win rate against a 3200-rollout climber looks like.
Migration frequency trades diversity for focus and there is a real optimum in the middle; 4 is
near it, 16 is past it.

**Decision: ship `threads=1`.** The island model is the right design and it is now implemented
and measured, but at equal CPU it is a wash against the single climber, and it costs per-seed
determinism (section 6.1) and makes us a worse neighbour on a host running ~40 containers on 11
cores. `RheaAgent.incineroar(budget, threads = 4, epochs = 4)` is one argument away if the
league host ever turns out to be idle enough to make free cores genuinely free.

### (d) No gauntlet regression — matched interleaved run at 40 ms

`runExp gauntlet2 30 "<incineroar>" "<torracat>"`, both configs against the same opponent back to
back in one process. 30 pairs = 60 games per cell.

| Opponent | Torracat | Incineroar | change |
|---|---|---|---|
| TitansHeuristic | 100.0% [94.0, 100.0] | 100.0% [94.0, 100.0] | held |
| GalacticArmada | 76.7% [64.6, 85.6] | 76.7% [64.6, 85.6] | identical |
| PassivePuncher | 100.0% [94.0, 100.0] | 100.0% [94.0, 100.0] | held |
| GreedyHeuristic | 98.3% [91.1, 99.7] | 100.0% [94.0, 100.0] | +1.7 (one game in 60) |
| **mean** | **93.8%** | **94.2%** | **+0.4** |

Held. Three of the four matchups are saturated at 40 ms so the gauntlet has almost no resolving
power left against this agent — the interesting cell is GalacticArmada, and the two configs are
literally identical there (46-14 each). The gauntlet's job here is regression detection, not
ranking, and it detects none.

### (e) Differential tests, websocket smoke test, two-phase session — all pass with the final config

- `./gradlew :app:test` — green (includes `FastSimDiffTest`, the bit-exactness check against
  `ForwardModel`, and the JSON serialization tests).
- `runServerBench session 30 15 20` — `SESSION TEST PASSED`. Games 1-12 report
  `RHEA-42 x1+160/none-**35ms**` (max round trip 35.3 ms), games 13-30 report
  `RHEA-42 x1+160/none-**150ms**` (max round trip 128.7 ms). Ramp fires once, at game 13.
- `runSmokeTest` against a real `ServerMain` container process — `SMOKE TEST PASSED: 401 ticks,
  22/22 legal moves, 0 timeouts, agentType='RHEA-42 x1+160/none-35ms (Remote)'`.

`RheaAgent`'s constructor defaults are still untouched, so `RheaAgent(40)` remains bit-for-bit
Litten and `RheaAgent.torracat(40)` remains bit-for-bit Torracat. The `search()` refactor that
enabled the island model composes to exactly the original RNG consumption order at `threads=1`
(section 12), so every experiment in this notebook still reproduces.

### Gate summary

| Gate condition | Required | Delivered | verdict |
|---|---|---|---|
| (a) h2h vs Torracat, both @150 ms | CI excludes 50%, n >= 200 | **61.0%, CI [54.1%, 67.5%], n = 200** | **PASS** |
| (b) no regression @35 ms | CI includes or exceeds 50% | 55.5%, CI [48.6%, 62.2%], n = 200 | **PASS** |
| (c) qualifier | ~100% | 100.0% / 100.0%, AVG 100.0% | **PASS** |
| (d) websocket smoke + two-phase budgets | both work end to end | both pass, ramp verified over 30 games | **PASS** |
| (e) differential tests | still pass | green | **PASS** |
| (extra) gauntlet | no regression | 93.8% -> 94.2% mean, matched run | **PASS** |
| **priority 3 gate**: parallel search beats single-thread significantly | CI excludes 50% | 56.0%, CI [42.3%, 68.8%] | **FAIL - not shipped** |

**Incineroar earns the name.** The one search change that survived contact with a confirmation
run is `horizon=42`, and the time management is where the real league value is.

### What shipping Incineroar actually does — Incineroar as served vs Torracat as served

The gate above deliberately holds the budget equal on both sides, so it measures `horizon=42` and
nothing else. The question the league actually asks is different: **what happens when the agent we
are serving today is replaced by the agent we would serve tomorrow.** Torracat as served plays
every league game at 35 ms; Incineroar as served plays them at 150 ms with `horizon=42`.

`runExp h2h 100 "budget=150,...,horizon=42" "budget=35,..."`, conc=9, **independent seed 555003**,
200 mirrored games.

| | W-L-D | Win rate | Wilson 95% CI | seat P1 / P2 |
|---|---|---|---|---|
| **Incineroar as served (150 ms) vs Torracat as served (35 ms)** | **123-77-0** | **61.5%** | **[54.6%, 68.0%]** | 61% / 62% |

**Read this as a lower bound, and the reason is instructive.** 61.5% is barely above the 61.0% that
`horizon=42` earns on its own at equal budget, which would imply the 4.3x budget increase adds
nothing — and that contradicts section 6.3, where the same agent at 5x the budget beat itself 65%.
The explanation is the harness: at `conc=9` on ~5.5 effective cores, the 150 ms side is asking for
4.3x the CPU of the 35 ms side and simply does not get it, while the 35 ms side is nearly
unaffected by the contention. The experiment systematically penalises exactly the side whose
advantage is compute. A solo, uncontended measurement would put this number higher; there was not
time to run 200 games at `conc=2`.

So: **+11 points from `horizon=42` is measured cleanly; the budget ramp is worth something on top
of that which this session did not manage to size, with section 6.3's +15 points at 5x budget as
the best available estimate.**

---

## 14. Summary, and the honest ledger

### What shipped

| Change | Where | Effect | Evidence |
|---|---|---|---|
| **Two-phase budget** 35 ms qualifier / 150 ms league | `ours/server/TwoPhaseRheaAgent.kt` | the league allows 5x the qualifier's budget and session 1 measured 5x budget at **+15 points**; we were spending 35 ms in both regimes. Combined with `horizon=42`, Incineroar-as-served beats Torracat-as-served **61.5%** [54.6, 68.0] over 200 games — a contention-limited lower bound | sections 9, 13, 6.3 |
| **`horizon = 42`** (was 24) | `RheaAgent.incineroar` | **+11 points** h2h at 150 ms, 200 games, CI [54.1%, 67.5%] | sections 11, 13 |
| Serving-path trim (direct dispatch, monomorphic decode, compact JSON) | `ours/server/QuietGameAgentServer.kt` | 0.01-0.11 ms/move; halves the p99 at 10 planets | section 10 |
| Island-model parallel search (`epochs`) | `RheaAgent` | implemented, measured, **off by default** | section 12 |

### Negative and null results — the honest list

- **The serving path was not the problem.** The whole websocket round trip costs ~0.3 ms. The
  ~28 ms "overhead" measured on the league host is host contention, not serialisation, and no
  amount of protocol optimisation will recover it (section 10). This also *reverses* the obvious
  budget conclusion: because the overhead is bursty rather than fixed, the headroom under 200 ms
  is load-bearing and the league budget should stay at 150 rather than creep to 190.
- **The population EA (`pop`) is worth nothing.** `pop=5` 46.0%, `pop=12` 50.0% at 3x session 1's
  budget. This was the biggest loose end left by session 1 and the answer is negative.
- **Parallel search still does not win.** The island model is the design session 6.4 asked for and
  it does work as designed - it takes four independent climbers from 40% to 56% at equal total
  rollouts - but 56% [42.3, 68.8] does not beat one deep climb. And migrating *too* often is
  significantly worse than not parallelising at all (`epochs=16`: 34%).
- **`horizon=36`'s 68% screen cell did not replicate** (52% at the full regime on a fresh seed).
  One confirmation run for 26 minutes saved a 2-hour gate on a dead config.
- `pmut=0.08` looked promising twice and cleared nothing: 60.0% [46.2, 72.4] at 30% of the league
  budget, 56.0% [42.3, 68.8] at the full budget, pooled 58-42 = 58.0% [48.2%, 67.2%]. Still
  includes 50 after 100 games. Not shipped.
- `tail=240` 38.0%, `restart=1200` 52.0%, `pmut=0.25` 52.0%, `horizon=48` 60.0% (ns),
  `horizon=64` 54.0% (ns), `horizon=12` 36.0%.

### What was NOT done, and why

- **Priority 5, cross-game adaptation** (track opponent aggression across a session and nudge eval
  weights) was gated behind priorities 1-4 and never started. Priorities 1-4 consumed the session:
  the screens alone were 500 games and the gate 200 more, at 150 ms.
- The remaining session-1 cells `planetW`, `transitW`, `src`/`tgt` selector widths, `evalPeriod`,
  `growthCap` and `discount=0.90/0.93/0.99` are **still unmeasured**. They were deprioritised in
  favour of the budget-sensitive structural parameters, which is where the league regime could
  plausibly differ from the qualifier regime; a weight that is right at 40 ms is right at 150 ms.
- The gate ran at `conc=9` on a machine with ~5.5 effective cores, so each agent had ~0.6 of a
  core and completed fewer rollouts than a solo 150 ms move would. **Both sides equally**, so the
  comparison is sound, but the absolute regime was somewhat below a true isolated 150 ms.
  `horizon=42` was selected at `fixed=7900`, which *is* the true regime, so the two measurements
  bracket it.

### The one thing I would tell the next person

**Confirm before you gate.** Eight screen cells at n=50 produced exactly one significant result,
it was the largest effect in the batch, and it was noise — 68% became 52% the moment it was re-run
at a different budget on a different seed. The thing that saved this session was spending 26
minutes on a confirmation run before spending two hours on a gate. The number that turned out to
be right all along was the *pooled* estimate across all the horizon cells (58.7%), which predicted
the gate's 61.0% almost exactly, while every individual cell was off by 7-17 points in one
direction or the other.

---

# EXPERIMENTS — Incineroar → Incineroar-Z ("Malicious Moonshot" session)

Third session. Goal: close the gap to `anti-1` (rank 1, mu = 37.65) from Incineroar (rank 7,
mu = 30.4). `anti-1` is unobservable — private repo, no public game logs, no papers
(intel.md B.1) — so it cannot be scouted. The strategy of this session is therefore to
*become our own adversary*: build counter-agents against our own agent, find what they
exploit, patch the holes, rebuild the counter-agent, repeat. Plus finish the measured-but-
unexplored backlog.

## 15. MEASUREMENT ENVIRONMENT (session 3) — read before trusting any wall-clock number

**The machine was NOT idle, in the same way session 2's was not.** Throughout this session a
sibling project held **six `dotnet .../GameRunner.dll` processes** resident at ~99% CPU each
(`scripts-tribute`, a different competition), i.e. **~6 of the 11 cores were permanently
unavailable** and load average sat at 10+ before this session started a single game. They were
not mine to kill. Effective capacity was **~5 cores**, and every run below used `conc <= 5`.

Consequences and how they are handled — the same discipline as section 8b:

- Every screen and every gate in this session is run at **`fixed=<n>` rollouts, not a wall
  clock**. That is load-immune, per-seed reproducible, and it is what makes the forensics
  records replayable at all. Wall-clock numbers appear nowhere in this session's conclusions.
- The chosen regime is **`fixed=2400`**, which section 11 established as ~30% of the league
  rollout count at 20 planets (150 ms buys ~7935). Survivors are re-confirmed at
  **`fixed=7900`**, the true league regime, on an independent seed — the protocol section 11.3
  proved was worth its cost.
- Measured cost at this regime on this box: **one self-play game ≈ 140 s of CPU**; one game
  against a cheap heuristic ≈ 70 s. A 200-game self-play gate is therefore ~7.8 CPU-hours,
  ~1.6 h wall at conc=5. That number sized every decision below.

### Tooling added this session (all in `ours/`, no framework file touched)

| File | What it adds |
|---|---|
| `ours/harness/Forensics.kt` | per-game record: full provenance (master seed, pair, swap, every randomised `GameParams` field), outcome, a trajectory sampled every 25 ticks (planets / garrison / owned growth for both sides), and per-agent action statistics (launches split by target ownership, **illegal** actions, do-nothings, transporter-slot lockout ticks). The traced game loop is behaviourally identical to `GameRunner.runGame()`. |
| `ours/harness/SessionRunner.kt` | a league **pairing**, not a set of independent games: one agent object per side plays N games with alternating seats on deterministic maps. `processGameOver` is deliberately never called, because `GameRunnerCoRoutines` never calls it (intel.md A.11) and adaptation that relied on it would work here and fail in the league. |
| `ours/sparring/AntiCatAgent.kt` | the counter-agent (section 17). |
| `RunExp` modes | `forensics`, `vsx`, `vsxsweep`, `exploitsweep`, `session`; opponent specs resolve sparring agents, AntiCat variants and arbitrary Rhea configs. |
| `expsnap/run.sh` | runs experiments from a **frozen shadow-jar snapshot**. This is not cosmetic: the first forensics attempt was killed after ~10 minutes because recompiling `AntiCatAgent` while it ran would have had the live JVM lazily load the *new* bytecode against the *old* factory. Long runs and source edits now cannot interact. |

### 15.1 Pre-registered protocol for this session

Written **before** any of the results below were seen, because section 11.3 is a documented case
of this notebook manufacturing a significant cell out of eight screens and section 14 already
concluded "confirm before you gate".

1. **Regime.** Every cell runs at `fixed=2400` rollouts per move for both sides. Screens differ
   from gates only in **n**, never in regime — section 11.3's failed replication changed budget
   *and* seed at once and could not say which broke it. Keeping the regime fixed removes that
   confound by construction. Cost-changing parameters (`horizon`, `tail`, `macro`) get a rollout
   count scaled to equal simulated ticks per move, as in sections 3 and 11.
2. **Screen size** is 15 mirrored pairs = 30 games (Wilson half-width ~±18 points). A cell of
   this size can rank, it cannot decide. **No cell is promoted on a screen alone.**
3. **Confirmation** of any promoted change: independent master seed, ≥50 games, before it is
   allowed into a gate.
4. **The gate** for Incineroar-Z is the one in the brief: ≥200 mirrored games h2h vs Incineroar
   at the same regime, Wilson 95% CI excluding 50%, on a seed the change was not selected on,
   plus no regression on the gauntlet, the qualifier, the differential tests, the websocket
   smoke test and the two-phase session test.
5. **AntiCat is a measuring instrument, not a submission.** Its win rate against the *patched*
   agent versus against the *original* is the primary deliverable of workstream 2 — the size of
   the exploitable surface we removed — and it is reported even if the h2h gate fails.
6. Seed discipline: `20260803` for forensics and screens, `555017` for confirmations and the
   gate. No result computed on one is re-used to justify a decision on the other.

**Pre-registered patch candidates**, listed here before the exploit sweep is run so that the
ones that fail cannot quietly disappear:

| Candidate | Mechanism it addresses |
|---|---|
| `atkMargin` in {2, 4, 6} | E1: `oppModel="none"` makes the "just enough" decode size fleets at `defence+1`; a reactive defender kills them for 2 ships |
| `defMargin` in {1, 2} | the mirror: `reinforce` sends `deficit+1`, beaten by any attacker who adds anything |
| `macro` in {2, 3} | forensics-motivated (see 16.2): if the agent is transporter-slot locked most ticks, a 42-gene plan at one gene per tick spends most of its genome on ticks where no action is legal |
| `adapt=true` (session) | make the margin opponent-conditional instead of fixed, so passive opponents are not paid for |
| unmeasured backlog: `planetW`, `transitW`, `src`, `tgt`, `evalPeriod`, `discount` 0.90/0.93/0.99 | the cells sessions 1 and 2 never ran |

### 15.2 Amendment to the pre-registration, made mid-session and for a resource reason only

Recorded here at the moment it was made, before the affected cells were run, so it cannot be
mistaken for a result-driven choice.

Measured throughput during this session was **worse than section 15 assumed**. The neighbouring
project grew from six to seven resident `dotnet` processes and added a Python job; two
concurrent experiment JVMs together sustained only ~3.4 cores. At `fixed=2400` a mirrored
self-play game costs ~200 s of CPU, so a 200-game gate is ~3.3 h of wall clock on its own —
more than the whole remaining session.

The regime is therefore split by axis, and each axis is internally consistent:

| Axis | Regime | Why |
|---|---|---|
| **AntiCat / exploit surface** (sections 17, 19) | `fixed=2400` | the "before" and "after" AntiCat numbers must be directly comparable, and they are the primary deliverable |
| **self-play screens and the h2h gate** (sections 18, 20) | `fixed=1200` | ~15% of the league rollout count; halves the cost so the gate can actually reach n >= 200 |
| **confirmation of the final candidate** | `fixed=2400` | one regime-transfer check on the config that is actually promoted, because section 11.3 is this notebook's standing warning about exactly that |

What this costs in credibility is stated plainly: **a change selected at `fixed=1200` has not been
shown to transfer to the league's ~7900**, and section 11.3 is a documented case in this very
notebook of a change that did not. The confirmation run is the mitigation, not a cure.

## 16. Workstream 1 — loss forensics on Incineroar

`runExp forensics <pairs> <cfg> <out.tsv> <opponents...>` at `fixed=2400`, seed 20260803,
Incineroar's exact search configuration (`horizon=42, reinforce=true, opp=none, warmup=true,
firstMove=0.6`). Every game below is on record with its master seed, pair index, swap index and
full `GameParams`, so any of them can be replayed exactly with `runExp replay`.

### 16.1 The gauntlet has no resolving power left

| Opponent | W-L | Win rate | Wilson 95% CI |
|---|---|---|---|
| TitansHeuristic | 16-0 | 100.0% | [80.6%, 100.0%] |
| PassivePuncher | 16-0 | 100.0% | [80.6%, 100.0%] |
| GreedyHeuristic | 16-0 | 100.0% | [80.6%, 100.0%] |
| **GalacticArmada** | **23-1** | **95.8%** | [79.8%, 99.3%] |

**GalacticArmada was 76.7% at the 40 ms budget in section 13(d); at the league-regime rollout
count it is 95.8%.** That is a useful independent confirmation that budget buys real strength
(section 6.3 said the same with a different method), and it is also the end of the gauntlet as an
instrument: **72 gauntlet games produced exactly one loss.** Any future change to this agent has
to be measured against itself or against a purpose-built adversary, because the sparring field
can no longer tell two configurations apart. This is why workstream 2 exists.

### 16.2 What the records actually show — two structural facts, neither previously visible

Both come from statistics that no win-rate measurement could ever have surfaced.

**(a) The agent is transporter-slot locked for roughly two thirds of every game.**

| matchup | mean ticks | ticks with NO free launch slot | idle when a slot *was* free | launches / 1000 ticks | illegal actions |
|---|---|---|---|---|---|
| vs TitansHeuristic | 547 | **62.4%** | 25.2% | 285 | 0 |
| vs PassivePuncher | 517 | **63.0%** | 26.5% | 276 | 0 |
| vs GreedyHeuristic | 577 | **63.9%** | 25.1% | 276 | 0 |
| vs GalacticArmada | 647 | **68.2%** | 21.7% | 250 | 0 |

One transporter per planet (`ForwardModel.applyActions`) plus travel times of tens of ticks means
that on ~2/3 of all ticks **there is no legal launch available to us at all**. The scarce resource
in this game is not ships and it is not search budget — it is *launch slots*. Two consequences:

1. A wasted launch is far more expensive than its ship cost, because it also removes that planet
   from play for the whole flight.
2. `horizon = 42` genes at `macroTicks = 1` spend most of the genome on ticks where `decodeGene`
   cannot return an action at all (`selectSources` returns 0 and the gene is a no-op). That is a
   mechanistic argument for testing `macro > 1` — a cell sessions 1 and 2 never ran — and it is
   how it got onto the pre-registered list in 15.1.

Also worth recording: **zero illegal actions in 96 games.** The action encoder never proposes a
move the reference model rejects, so nothing is being silently discarded.

**(b) Half of every offensive fleet we launch is repelled.**

Measured directly: a fleet is "offensive" if the planet it lands on was not ours on the tick
before arrival, and it "succeeds" if the planet is ours on the tick after.

| | fleets landed | succeeded | success rate | ships committed | ships lost on failures |
|---|---|---|---|---|---|
| **Incineroar** | 2015 | 1043 | **51.8%** | 10551 | 2492 (**23.6%**) |
| GalacticArmada | 1884 | 759 | 40.3% | 7929 | 3714 (46.8%) |

**48% of our attacks fail.** This is the direct measurement of the assumption `oppModel = "none"`
bakes in: the search sizes a capture against the defence it can see and simulates the defender
doing nothing for the next 202 ticks, so anything the defender actually does turns the attack
into a loss. Mean fleet size is 5.1 ships, i.e. the search overwhelmingly selects the
"just enough" (`FRACS = -1.0`) decode, which is exactly the decode with no reinforcement
allowance.

The honest qualification, which changes what the right fix is: **our failures are cheap in ships**
(23.6% of committed ships die on failures, versus 46.8% for GalacticArmada) precisely because the
fleets are small, and a failed attack still removes its own size from the defender's garrison. The
damage is therefore not primarily attrition — **it is fact (a)**. Each failed attack burns a
launch slot, the resource we only have on a third of ticks. That reframing is what makes
"attack less often, with fleets that actually land" a plausible improvement rather than an
obviously-wasteful one, and it is the mechanism behind the `atkMargin` and `inflight` candidates.

### 16.3 Failure-mode taxonomy

Losses are classified from the sampled trajectory (planets / garrison / owned growth every 25
ticks, seat-normalised): `early-expansion-deficit` = below 42% of the growth on the board at the
25% mark; `late-reversal` / `endgame-reversal` = ahead on ships at the 50% / 75% mark and behind
at the end; `collapse-from-parity` = eliminated despite holding >=45% of board growth at 25%;
`wire-loss` = final ship totals within 10%.

| Matchup | games | losses | modes |
|---|---|---|---|
| TitansHeuristic / PassivePuncher / GreedyHeuristic | 48 | 0 | — |
| GalacticArmada | 24 | 1 | early-expansion-deficit → eliminated (1) |

The single gauntlet loss is a 30-planet, fast-transporter (4.12) map on which we held **38.4%** of
the board's growth at the quarter mark against a 59.4% average in the wins, and 34.6% at the half
mark; we were then eliminated at tick 551. Its behaviour signature is a *more* aggressive game
than the wins — 312 launches/1000 ticks against 250, 80.8% of them at enemy planets against
75.9%, and a lower attack success rate (44.5% vs 53.1%) — i.e. over-committing on a big map after
losing the opening expansion race, which is the taxonomy's `early-expansion-deficit` label doing
its job. n = 1, so this is a description of one game, not a pattern.

### 15.3 Second amendment — one regime for the whole session

The split of 15.2 did not survive contact either. At `fixed=2400` a *hybrid* AntiCat game (both
sides searching, plus AntiCat's own O(n^2) analysis) costs ~200 s of CPU, and with the forensics
job also resident the five-cell ablation was projecting past five hours. It was killed after
40 minutes with no cell complete and restarted.

**From section 17 onwards every cell in this session runs at `fixed=1200` rollouts per move for
both sides**, ~15% of the league rollout count, with a single `fixed=2400` transfer check on the
final promoted configuration. One regime for screens, ablations and the gate; the transfer risk
is concentrated in one clearly-labelled check instead of being smeared across the session.

## 18. Workstream 3 — cross-game opponent fingerprinting (`ours/SessionAdaptiveAgent.kt`)

Priority 5 of the Incineroar brief, never started in two sessions. intel.md A.11: one agent
object serves an entire 20-game league pairing, `processGameOver` is never called, and
`prepareToPlayAs` is the only per-game hook. Nothing in the public field uses this channel and
nothing in this notebook before now could even see it, because every previous experiment built a
fresh agent per game.

### 18.1 What is observed and what is done with it

The wrapper diffs consecutive `GameState`s to recover both sides' *actions* — a transporter
appearing on a planet that had none is a launch, and it carries its own destination and size — and
accumulates, over the whole pairing:

`oppLaunches`, `oppReinforcements`, `counterDefences` (a reinforcement of a planet **we already
have a fleet flying at**, taken from the previous state because that is the position they were
reacting to), `myAttacks`, `oppAggressiveLaunches` (launches at planets we own), and their opening
tick.

The lever it pulls is the one section 16.2 identified: `RheaAgent.setAttackMargin` /
`setReinforceMargin`, applied between games from game `adaptFromGame` (default 4) onward. The
argument for choosing *that* lever is that it is precisely the thing the search cannot learn for
itself — `oppModel = "none"` means every rollout the agent runs asserts that the defender does
nothing, so no amount of search can discover that this particular defender does something.

### 18.2 The classifier discriminates, and it is worth showing before any win rate

One session of 6-8 games against each opponent, `adaptVerbose=true`:

| Opponent | response ratio | aggression ratio | classified as | margins set |
|---|---|---|---|---|
| PassivePuncher | **0.45** | 0.11 | reactive, not aggressive | attack **4.0**, reinforce 0.0 |
| GreedyHeuristic | **0.00** | 0.81 | passive, aggressive | attack 0.0, reinforce **2.0** |
| TitansHeuristic | **0.00** | 0.81 | passive, aggressive | attack 0.0, reinforce **2.0** |

This is the point of doing it adaptively rather than shipping a constant. PassivePuncher answers
45% of our attacks and a margin is worth paying; GreedyHeuristic answers **none** of them, and
against it a margin is pure waste — every extra ship sent is a ship not defending or growing.
A single fixed `atkMargin` cannot be right for both, and the league contains both kinds.

## 17. Workstream 2 — AntiCat, a counter-agent to our own agent

### 17.1 Why this and not more sweeping

Section 16.1 killed the gauntlet as an instrument: 72 games, one loss. Self-play measures whether
a change is better than the previous version, which is what a gate needs but not what *finds*
anything. Neither can answer the question this session exists to answer, which is: **what would
someone who has watched twenty of our league games build, and how much would it cost us?**

`anti-1` cannot be scouted (private repo, no logs, no papers - intel.md B.1), so the only
available route to its perspective is to take it ourselves. `ours/sparring/AntiCatAgent.kt` is
allowed to read `ours/RheaAgent.kt` and to know exactly which agent it faces. Everything it
exploits is a documented property of our own code:

| | Assumption in our agent | Where it comes from | AntiCat's answer |
|---|---|---|---|
| **E1** | the defender does nothing for 202 ticks | `oppModel = "none"` (section 4, worth +21 points *against the field*) makes every rollout assume a passive opponent; the `FRACS = -1.0` decode then sizes a fleet at `defence-at-arrival + 1` | reinforce a threatened planet, **but only when the ships spent are fewer than the ships destroyed**. The favourability test is the whole trick - a blanket defender bleeds out, which is why PassivePuncher loses 100-0 |
| **E2** | the target cannot be reinforced | same source, mirrored | size our own attacks at defence + margin + the largest single reinforcement the defender could still land |
| **E3** | a planet that has launched can still answer | one transporter per planet (`ForwardModel.applyActions`) | prefer targets whose transporter is already in flight |
| **E4** | every capture is progress | the evaluation's growth term is `growthFactor x ticksLeftAfterHorizon` ~ 1798 x growthRate at tick 0, against a ship worth 1 | refuse captures that cannot repay their ship cost before `maxTicks` |
| **E5** (round 2) | a neutral we are about to take is a permanent gain | rollouts contain no opponent at all | let them pay for the neutral, then take it: their fleet of X lands on a neutral holding G and leaves a garrison of only `X - G` |

AntiCat runs in two strengths. `base = null` is a standalone one-ply heuristic, which measures the
exploits in isolation but is a one-ply agent fighting a search. `base = <RheaAgent>` is the
realistic threat model and the one used for the gate: **a peer-strength RHEA search proposes the
move, and AntiCat overrides or resizes it** - i.e. an opponent exactly as strong as us plus
knowledge of us. Both sides run the same rollout budget, so any win rate above 50% is attributable
to the counter-knowledge and not to compute.

### 16.4 Replaying the loss tick by tick — and the bug it exposed

`runExp replay 20260803 4 0 <incineroar> armada` re-plays the single gauntlet loss from its
recorded provenance and prints every launch with the defence it was aimed at, and every arrival
with whether it succeeded. 279 launches by us over 551 ticks.

Two patterns are visible immediately and neither is a tuning problem.

**Piecemeal attacks.** Ticks 38, 39 and 42, three different sources, all aimed at planet 18:

```
t=  38 US  LAUNCH  7->18 ships=   2.4  (src had    4.8, target Player2 ships=   7.8 growth=0.156)
t=  39 US  LAUNCH  0->18 ships=   2.0  (src had    8.2, target Player2 ships=   7.9 growth=0.156)
t=  42 US  LAUNCH  8->18 ships=   6.7  (src had    6.7, target Player2 ships=   8.4 growth=0.156)
```

Three fleets, none of them individually able to take a planet holding ~8 ships, launched from
three different distances so they arrive at three different ticks and are destroyed one at a time.
11.1 ships spent, planet not taken.

**And the reason, which is a plain bug in the action encoding.** `FRACS = [0.25, 0.5, 0.75, 1.0,
-1.0]`. Only the last entry - the "just enough" decode - looks at the target at all. The other
**four out of five** compute `numShips = sourceGarrison x fraction` and never compare that to
anything. A gene drawn uniformly produces a defence-blind fleet size 80% of the time.

Counted over the whole replayed game:

| | count | share |
|---|---|---|
| our launches | 279 | |
| **launched with fewer ships than the target's current garrison** | **138** | **49.5%** |

**49.5% of launches are doomed at the moment of launch**, and section 16.2 independently measured
**48.2% of arriving offensive fleets being repelled**. Those are the same number seen from two
directions, and they are not caused by `oppModel = "none"` at all — a defence-blind fleet size
fails against a *passive* opponent too. The opponent model story (E1) is real but secondary; the
primary defect is that the search's action encoding cannot express "send enough".

This produced the `sizeFloor` candidate, which was not on the pre-registered list of 15.1 because
nothing before the replay suggested it: raise a fraction decode to `defence-at-arrival + 1 +
attackMargin` when the source can afford it, and cancel the launch when it cannot. Cancelling is
cheap for the reason in 16.2(a) — a launch slot kept is worth more than a fleet thrown away.

### 16.5 Which decode is responsible — and why the search *prefers* the broken one

Classifying all 279 of our launches in the replayed game by which `FRACS` entry produced them
(a launch is "under-strength" if it carries no more ships than the target's garrison at the
moment it leaves):

| decode | launches | share | under-strength at launch |
|---|---|---|---|
| `-1.0` **"just enough"** | 29 | 10.4% | **0 (0%)** |
| `1.0` (whole garrison) | 86 | 30.8% | 40 (47%) |
| `0.25` | 67 | 24.0% | 46 (**69%**) |
| `0.75` | 35 | 12.5% | 16 (46%) |
| `0.5` | 29 | 10.4% | 21 (**72%**) |
| other (capped by `avail`) | 33 | 11.8% | 15 (45%) |
| **all fraction decodes** | **217** | **77.8%** | **138 (63.6%)** |

For comparison, GalacticArmada in the same game: 37.0% of its offensive fleets captured, against
our 51.7%.

**The "just enough" decode is never under-strength, and the search barely uses it — 10% of
launches.** That inverts the hypothesis this session started from. The `oppModel = "none"` story
(exploit E1) predicts the agent leans on "just enough" and gets punished for the missing
reinforcement allowance; what it actually does is pick a defence-blind fraction 78% of the time.

The mechanism is in the evaluation, and it is worth stating precisely because it explains why
more search cannot fix this. `FastSim.evaluate` is `sum over planets of (ships + growthWeight x
growth + planetWeight)` signed by owner, and a rollout's value is the discounted sum of its
*deltas*. **A failed attack still deletes its own size from the defender's garrison**, so it
scores a positive delta. The search is therefore correctly optimising a value function that pays
for attrition and does not distinguish it from conquest — and every extra rollout makes it better
at finding attrition, not at taking planets. This is the same shape of finding as section 4
(the opponent model was actively harmful) and section 3 (a missing move type): the defect is in
what the search is told to optimise, not in how hard it searches.

`sizeFloor` addresses the encoding side of it directly. The evaluation side — making the value
function distinguish a capture from attrition — is a larger change and is left as the clearest
open lead for the next session.

### 16.6 Self-play baseline at the working regime (`fixed=1200`, 30 games)

This is the "before" row that every patch in section 19 is measured against, and it is taken in
the same regime the screens and the gate use.

| | attack success | ships lost on failed attacks | ticks with no launch slot | idle when a slot was free | reinforcement share of launches |
|---|---|---|---|---|---|
| Incineroar (side A) | **49.3%** (1306/2650) | 30.3% | 72.7% | 22.6% | 10.2% |
| Incineroar (side B) | **51.7%** (1339/2592) | 26.4% | 71.4% | 22.3% | 11.9% |

Mirror match, so both rows are the same agent; they agree, which is the sanity check. Mean game
length 653 ticks, and the P1 seat won 13 of 30 games, so there is no seat asymmetry to explain
away at this regime. The ~50% attack success rate reproduces the gauntlet measurement (51.8%,
section 16.2) against a completely different opponent — **it is a property of our agent, not of
who it plays.**

## 19. Workstream 2 continued — the exploit ablation and the patch loop

### 19.1 Round 1: what each exploit is worth on its own

`runExp exploitsweep 12 <incineroar@1200> <AntiCat variants>`, `fixed=1200` for both sides, seed
20260803, 12 mirrored pairs = 24 games per cell. Win rate is **AntiCat's**, so anything above 50%
is our exploitable surface.

### 16.7 The other half of the same defect: massive overkill on an undefended planet

From the end of the same replay — seven consecutive launches, from seven different planets, all
aimed at planet 17, which is holding about three ships:

```
t= 600 US LAUNCH 29->17 ships= 7.9   (src had 44.4, target Player2 ships=2.4)
t= 601 US LAUNCH 14->17 ships= 4.8   (src had 19.0, target Player2 ships=2.5)
t= 602 US LAUNCH  7->17 ships= 9.9   (src had 39.6, target Player2 ships=2.6)
t= 603 US LAUNCH 22->17 ships= 5.4   (src had 21.7, target Player2 ships=2.7)
t= 605 US LAUNCH 28->17 ships= 5.2   (src had 56.2, target Player2 ships=3.0)
t= 606 US LAUNCH 25->17 ships=14.5   (src had 14.5, target Player2 ships=3.1)
t= 607 US LAUNCH 12->17 ships= 3.6   (src had 14.5, target Player2 ships=3.2)
```

**51 ships and seven launch slots committed to a planet that one fleet of four would have taken.**
`selectTargets` scores every target from the garrison it can see and never looks at what we
already have in the air, so a cheap, high-growth target keeps scoring top of the list for every
source in range until the first fleet actually lands. The reinforcement path
(`reinforceTarget`) *does* net in-flight fleets; the attack path does not. That asymmetry is a
plain accuracy bug rather than a tuning choice, and it is what the `inflight` candidate fixes -
count the opponent's in-flight fleets as extra defence, and skip a target our own fleets already
cover.

Note this is the same encoding defect as 16.5 seen from the opposite side: 16.5 is fleets too
small to take the planet, 16.7 is six redundant fleets after the first one already had. Both come
from sizing a fleet without reference to what the target will actually be worth defending against.

**Caveat on replay fidelity, stated because it matters for how these two sections should be
read.** `runExp replay` reproduces the map, the `GameParams` and our own agent exactly (fixed
rollouts, seeded RNG), but `GalacticArmadaAgent` is deliberately unseeded — it is a faithful port
of a Python agent that used the shared unseeded `random` module (see the port notes in
`ours/sparring/GalacticArmadaAgent.kt`). The replayed game therefore diverges from the recorded
one: the record for `pair=4, swap=0` is a loss, the replay of it was a win. **The decode
statistics in 16.5 and the two patterns above are descriptions of our agent's behaviour on that
map and are unaffected**, but the specific game is not bit-reproducible, and any future work that
needs exact replay against that opponent must seed it first.

### 15.4 A reproducibility caveat that previous sessions did not record

Running the identical command twice (`h2h 3 <B> <B>`, `fixed=1200`, same master seed, conc=2)
gives the same aggregate (1-5 both times) but **different per-seat splits** (0%/33% versus
33%/0%), i.e. the individual games differ.

The cause is in `RunExp.seededFactory`: each factory call takes the next value of an
`AtomicInteger`, so which agent seed lands on which pair depends on the order in which the thread
pool happens to call the factories. Fixed-rollout search makes a game reproducible *given* (map,
agent seed); it does not pin the assignment of agent seeds to maps under concurrency.

Consequences, stated so they are not discovered later as a surprise:

- Aggregate win rates are unbiased and re-running is a genuine independent sample, which is what
  every conclusion in this notebook rests on. Nothing above is invalidated.
- **A specific recorded game cannot be replayed bit-exactly** even in self-play, on top of the
  GalacticArmada stochasticity noted in 16.7. `runExp replay` reproduces the map and params
  exactly and plays *a* game with the same configuration on it.
- Making this exact would mean deriving the agent seed from the pair index rather than a call
  counter. It is a two-line change and it is the first thing the next session should do, because
  exact replay is what turns forensics from statistics into diagnosis.

## 20. The gate — pre-registered decision

### 20.1 Patch screen (seed 20260803, `fixed=1200`, 10-12 mirrored pairs per cell)

Win rate is the **variant's**, against Incineroar's search configuration at the same rollout count.

| Change | W-L | Win rate vs Incineroar | Wilson 95% CI |
|---|---|---|---|
| `sizeFloor=true` | 15-9 | **62.5%** | [42.7%, 78.8%] |
| `atkMargin=3` | 12-8 | **60.0%** | [38.7%, 78.1%] |
| `sizeFloor=true, atkMargin=3` | 12-12 | 50.0% | [31.4%, 68.6%] |
| `inflight=true` | 9-11 | 45.0% | [25.8%, 65.8%] |
| `atkMargin=3, inflight=true` | 7-13 | **35.0%** | [18.1%, 56.7%] |

Reading, with the multiple-comparison discount this notebook insists on (five cells at n≈22, so
one of them clearing 50% by 12 points is unremarkable):

- **The two fleet-sizing changes are the only positive direction**, and each is positive on its
  own by about the same amount.
- **`inflight` is negative twice** — on its own and in combination. The mechanism I argued for it
  in 16.7 (don't send a seventh fleet at a planet the first one already takes) is real and
  visible in the replay, but the implementation also *raises* the estimated defence by the
  opponent's in-flight fleets, which suppresses attacks the agent should still make. It is not
  promoted.
- **The combinations are worse than the parts.** `sizeFloor` already guarantees a fleet big enough
  to take the planet; `atkMargin` on top of that oversizes every attack and strips the source.
  That is a coherent story, but at n=24 it is equally consistent with noise, and it is stated as
  the reason for gating one change rather than two, not as a measured interaction.

### 20.2 Pre-registered gate configuration

**Recorded before the gate was launched.** The gate runs **`sizeFloor = true` and nothing else**,
on top of Incineroar exactly as shipped.

- `sizeFloor` is chosen over `atkMargin` because they screened the same (62.5% vs 60.0%) and
  `sizeFloor` is the one with a *mechanism measured directly on this agent*: 49.5% of launches
  under-strength at launch (16.5), 48-51% of arriving fleets repelled (16.2, 16.6), and a named
  cause in the action encoding — four of five `FRACS` entries never look at the target.
  `atkMargin` addresses a hypothesis (E1) that the ablation in 19.1 is in the process of
  *refuting*.
- The combination is deliberately not gated, per 20.1.
- The gate runs at **seed 555017/555018**, which no screen used, in two blocks of 50 mirrored
  pairs so they can be pooled to n = 200 and each also stands as an independent replication.
- Expectation is set here too, so it cannot be revised afterwards: the screen said 62.5% at
  n = 24, and this notebook's section 11.3 is a case of a 68% screen cell becoming 52% on
  confirmation. **A gate result near 50% is the outcome to expect if the screen was noise.**

*(Section 19.1's table, placed here because the ablation finished after the screen. Win rate is
AntiCat's; the hybrid runs the identical rollout budget as the agent it faces, so anything above
50% is counter-knowledge and not compute.)*

| AntiCat configuration | W-L | AntiCat win rate | Wilson 95% CI |
|---|---|---|---|
| **control** — all exploits off, i.e. our own agent mirrored | 10-14 | 41.7% | [24.5%, 61.2%] |
| **E1 only** — favourable interception | 10-14 | 41.7% | [24.5%, 61.2%] |
| **E2 only** — attack upgrading | 8-16 | **33.3%** | [18.0%, 53.3%] |
| **E4 only** — payback gate | 10-14 | 41.7% | [24.5%, 61.2%] |
| **all four together** | 5-19 | **20.8%** | [9.2%, 40.5%] |

### 19.2 Round 1 is a clean negative, and the shape of the negative is the finding

**Not one of the four exploits beats the control, and stacking them costs 21 points.** The best
exploiter I could build reaches 41.7% [24.5%, 61.2%] — statistically indistinguishable from the
50% a mirror match should give, and the point estimate is below it.

Two things follow, and the second is the useful one.

**1. The E1 hypothesis this session opened with is refuted, and section 16.5 says why.** The
argument was: `oppModel="none"` makes the agent size attacks at `defence + 1` with no
reinforcement allowance, so two ships kill a whole fleet. The premise turned out to be false —
the search uses the "just enough" decode on only **10.4%** of launches and spends the other 78%
on defence-blind fractions. There was simply not much for a reactive defender to intercept.
Reading the code suggested the exploit; measuring the agent's actual behaviour destroyed it.
That ordering is worth remembering: **the forensics should have come before the counter-agent,
not alongside it.**

**2. Bolting counter-knowledge on top of a strong search makes it weaker, monotonically.** Zero
overrides 41.7%, one override 33-42%, four overrides 20.8%. Every override replaces a move chosen
by a 1200-rollout search with a move chosen by a one-ply rule. Individually each fires rarely and
costs little; together they fire often and the agent degrades toward the standalone heuristic,
which loses 0-8 outright. The counter-knowledge is real — the interception logic does destroy
fleets when it fires — and it is still not worth what it costs to consult it.

This is a direct, if small, piece of evidence about what `anti-1` can and cannot be. **A
counter-agent built the obvious way — strong base plus rules that punish a specific rival — does
not work**, at least not against an opponent of this shape. If `anti-1` really is
counter-engineered (intel.md B.1 infers this from its name, its repo and its 12-19 ms move times,
and is explicit that it is inference), then it is much more likely to have opponent-awareness
*inside* its search — in what it optimises — than as an override layer on top. Which is the same
conclusion sections 4 and 16.5 reached from the other direction: **on this game the leverage is
in the objective, not in the policy that consults it.**

### 19.3 Round 2: a stronger exploiter instead of a more elaborate one

Given 19.2, round 2 drops the override stack and changes the exploiter's *base* instead: AntiCat
now searches with `sizeFloor=true` (the one change that screened positive, section 20.1), with at
most one rarely-firing override. Cells run against unpatched Incineroar, and the winner is then
re-run against patched Incineroar to size the shrinkage.

### 19.4 Round 2 — the strongest counter-agent I could build is *our own agent with the bug fixed*

Same protocol, `fixed=1200` both sides, seed 20260803, 12 mirrored pairs = 24 games. AntiCat's
base search now carries `sizeFloor=true`; overrides are added one at a time.

| AntiCat configuration | W-L | AntiCat win rate | Wilson 95% CI |
|---|---|---|---|
| round-1 best (unpatched base, no overrides) | 10-14 | 41.7% | [24.5%, 61.2%] |
| **`sizeFloor` base, no overrides** | **18-6** | **75.0%** *SIG* | **[55.1%, 88.0%]** |
| `sizeFloor` base + E5 delayed snipe | 15-9 | 62.5% | [42.7%, 78.8%] |

**The exploiter that works has no counter-knowledge in it at all.** Every override I designed by
reading our own source is worth between −8 and −21 points; the one change that produces a
significant win over Incineroar is the *bug fix*, and adding the newest exploit (E5, take the
neutral after they have paid for it) on top of it costs 12.5 points, exactly as 19.2 predicted
overrides would.

Stated as the deliverable the brief asked for: **the exploitable surface of Incineroar, as
measured by the best adversary I could construct, is a 48-51% attack failure rate caused by its
own action encoding — not any assumption about the opponent.** An adversary who knows this can
beat it 75-25 simply by not having the same defect.

Note these two cells share seed 20260803 with the screen of 20.1, so 75.0% and 62.5% are
near-replicates of that screen's 62.5% rather than independent evidence; they differ only in the
agent RNG labels. The independent evidence is the gate, section 20.3.

### 20.3 Gate (a): head to head versus Incineroar — **PASSED**

`runExp h2h 50 "<incineroar>,sizeFloor=true" "<incineroar>"`, `fixed=1200` both sides, run as two
independent blocks on two master seeds **neither of which was used by any screen**.

| Block | seed | W-L-D | Incineroar-Z win rate | Wilson 95% CI | seat P1 / P2 | CI excludes 50%? |
|---|---|---|---|---|---|---|
| A | 555017 | 72-28-0 | **72.0%** | [62.5%, 79.9%] | 78% / 66% | **yes** |
| B | 555018 | 68-32-0 | **68.0%** | [58.3%, 76.3%] | 66% / 70% | **yes** |
| **pooled** | — | **140-60-0** | **70.0%** | **[63.3%, 75.9%]** | — | **yes** |

**200 mirrored games, 70.0%, lower CI bound 13 points clear of 50%, and each block is
individually significant on its own seed.** Seat splits are 78/66 and 66/70 — both seats well
above 50%, so the `FastSim.stepAs` seat-bug guard is clean.

Worth putting next to the pre-registration in 20.2: the screen said 62.5% at n = 24 and the gate
delivered 70.0% at n = 200. For once this notebook's screen *under*-promised. That is not a
vindication of small screens — section 11.3's 68%-to-52% collapse is the same coin — it is what
happens when the effect being screened is large enough to survive the noise.

### 19.5 The exploitable surface, before and after — the primary deliverable

Same instrument, same regime, same seed (20260803), 24 games per cell. The row that matters is
the strongest exploiter found in 19.4.

| AntiCat configuration | vs **Incineroar** | vs **Incineroar-Z** | change |
|---|---|---|---|
| **strongest exploiter** (`sizeFloor` base, no overrides) | **75.0%** [55.1%, 88.0%] *SIG* | **41.7%** [24.5%, 61.2%] | **−33.3 points**, and the interval no longer excludes 50% |
| strongest exploiter + E5 delayed snipe | 62.5% [42.7%, 78.8%] | *(pending)* | |
| round-1 best (unpatched base, no overrides) | 41.7% [24.5%, 61.2%] | 41.7% [24.5%, 61.2%] | 0 |
| full override stack | 20.8% [9.2%, 40.5%] | 29.2% [14.9%, 49.2%] | +8.4 |

**The one adversary that had a significant edge over Incineroar loses it entirely against
Incineroar-Z**: 75.0% becomes 41.7%, and what is left is a mirror match, which is exactly what it
should be — after the patch, that "exploiter" and our agent are the same agent.

The honest reading of the whole table is less triumphant than that row: **there was only ever one
exploit, and it was a bug in our own code rather than a counter-strategy.** Every adversarial
idea I designed by reasoning about our opponent model (E1-E5) was worth between −8 and −21
points to the adversary that used it. Closing the surface therefore did not require anticipating
an opponent at all; it required measuring our own agent's behaviour. The counter-agent's real
contribution to this session was as a *measuring instrument* that put a number on the surface
(75-25) and then showed it closed (41.7%), not as a source of strategies.

Caveats, because n = 24 per cell and the seed is the screen's: the two 41.7% cells are
individually consistent with anything from 25% to 61%, and the "round-1 best vs Incineroar-Z"
cell should have come in near 30% if the gate's 70% held on this seed — it did not, which is
within noise at this n but is a reminder that these cells rank, they do not decide. The number
that decides is the 200-game gate in 20.3.

### 20.4 Gate (b): does it survive the regime? — **PASSED, and it gets bigger**

The mitigation promised in amendment 15.3. Same change, same independent seed (555017), rollout
count **doubled** to `fixed=2400` — the regime sections 11-13 used, ~30% of the league count.

| Regime | rollouts/move | W-L | Incineroar-Z win rate | Wilson 95% CI |
|---|---|---|---|---|
| working regime | 1200 | 140-60 | 70.0% | [63.3%, 75.9%] |
| **transfer check** | **2400** | **35-5** | **87.5%** | **[73.9%, 94.5%]** |

**The effect is larger at the larger budget, not smaller.** That is the outcome the mechanism
predicts and it is the opposite of what happened to `horizon=36` in section 11.3: more rollouts
means more of the search's candidate plans are examined, and since the defect is that a large
fraction of candidate *actions* are unable to take the planet they name, removing them helps more
when more of them are being generated. Section 11.3's warning was that a mechanism which predicts
the wrong direction should make you distrust the measurement; here the mechanism and the
measurement agree, on a seed the change was not selected on, at twice the regime it was selected
at.

This does not prove transfer all the way to the league's ~7900 rollouts, and that is stated as an
open risk rather than glossed. But 1200 -> 2400 moving 70% -> 87.5% is the strongest evidence
available inside this session's compute budget, and it points the right way.

### 20.5 Gate (c): no gauntlet regression — **PASSED**

`runExp gauntlet2 10 "<Z>" "<Incineroar>"`, both configs against the same opponent back to back
in one process at `fixed=1200`, seed 555017. 10 pairs = 20 games per cell.

| Opponent | Incineroar | Incineroar-Z | change |
|---|---|---|---|
| TitansHeuristic | 100.0% [83.9, 100.0] | 100.0% [83.9, 100.0] | held |
| GalacticArmada | 75.0% [53.1, 88.8] | 70.0% [48.1, 85.5] | −5.0 (**one game in 20**) |
| PassivePuncher | 100.0% [83.9, 100.0] | 100.0% [83.9, 100.0] | held |
| GreedyHeuristic | 100.0% [83.9, 100.0] | 100.0% [83.9, 100.0] | held |
| **mean** | **93.8%** | **92.5%** | −1.3 |

Three of four matchups are saturated (section 16.1 already established the gauntlet has no
resolving power left against this agent), and the whole difference is a single game in the one
unsaturated cell. No regression detected; equally, the gauntlet is not capable of detecting a
small one, which is stated rather than hidden.

### 20.6 Gate (d): qualifier — **PASSED, 100%**

`runExp qual 25 "<Z> @ budget=35"`, the admission gate's exact conditions
(`GameParams(numPlanets=20, maxTicks=1000)`, 35 ms wall clock) at 25 pairs = 50 games per
baseline instead of the organiser's 3.

| Opponent | W-L | Win rate | Wilson 95% CI | max move |
|---|---|---|---|---|
| CarefulRandom | 50-0 | **100.0%** | [92.9%, 100.0%] | 61 ms |
| GreedyHeuristic | 50-0 | **100.0%** | [92.9%, 100.0%] | 46 ms |
| **AVG** | | **100.0%** (gate is 60%) | | |

The 46-61 ms worst moves are against a 29.75 ms internal deadline and are the seven-`dotnet`
neighbour plus GC, not the agent overshooting: measured through a real websocket at concurrency 1
in the same session (20.7) the same agent peaks at 41.7 ms on its very first move and 33-38 ms
thereafter.

### 20.7 Gate (e): serving path — **PASSED**

All three run against `ours/server/ServerMain.kt` with `RheaAgent.incineroarZ` installed.

- `./gradlew :app:test --rerun-tasks` — **green**, including `FastSimDiffTest` (the bit-exactness
  check of `FastSim` against the reference `ForwardModel`) and the JSON serialization tests.
- `runServerBench session 16 8 12` — **SESSION TEST PASSED**. Games 1-12 report
  `RHEA-42 x1+160/none-35ms (Remote)` with max round trip 33-41.7 ms; the ramp fires exactly once
  at game 13 (`[two-phase] game #13 budget=150ms (league regime)`); games 13-16 report
  `...-150ms` with max round trip **131.0 ms against the league's 200 ms cap**.
- `runSmokeTest 8080 40 400` — **SMOKE TEST PASSED: 401 ticks, 10/10 legal moves,
  agentType='RHEA-42 x1+160/none-35ms (Remote)'**.

One number in that smoke test is worth pointing at because it is `sizeFloor` working exactly as
designed and visible end to end: the same test against Incineroar recorded **28 attempted moves**,
against Incineroar-Z it records **10** — with 100% of them legal in both cases. The agent is
launching a third as often and every launch is one it can win.

### 18.3 The session gate — **FAILED**, and the reason is that the patch ate the lever

Gate as specified in the brief: beat the non-adaptive agent over simulated 20-game sessions
against varied opponents, each opponent fixed within a session, CI-significant, with no regression
in one-game matchups.

`runExp session 3 8 <cfg> <AntiCat-with-interception> self`, seed 660011, `fixed=1200`, both
configurations over the identical sequence of maps. Base is Incineroar-Z.

| Configuration | vs reactive AntiCat | vs self | **total** | Wilson 95% CI |
|---|---|---|---|---|
| **adaptive** (`adapt=true`) | 14-10 (58.3%) | 11-13 (45.8%) | **25-23 = 52.1%** | [38.3%, 65.5%] |
| non-adaptive | 14-10 (58.3%) | 10-14 (41.7%) | **24-24 = 50.0%** | [36.4%, 63.6%] |

**A one-game difference over 48 games. The gate is not met and is not close to being met.**

It is worth separating two things that failed together, because only one of them actually failed.

**The fingerprinting works.** Verified end to end with `adaptVerbose=true` against this exact
opponent: by game 5 it has classified it correctly and pulled the lever —
`respRatio=0.34 aggRatio=0.55 -> attackMargin=4.0 reinforceMargin=2.0` — and section 18.2 shows it
separating reactive from passive opponents cleanly (0.45 vs 0.00). The machinery for cross-game
opponent modelling is built, measured, and does what it claims.

**The lever is worthless, and `sizeFloor` is why.** The adaptation's only actuator is
`attackMargin`, chosen in 18.1 because it was the one thing the search structurally could not
learn. `sizeFloor` then made every attack `defence-at-arrival + 1 + attackMargin` regardless, so
`attackMargin` degenerated into a constant added to every fleet — and section 20.1 had already
measured that: `sizeFloor + atkMargin=3` scored **50.0%** against `sizeFloor` alone at **62.5%**.
The adaptive agent is switching on a knob the patch made redundant at best and harmful at worst.

The honest conclusion is not "cross-game adaptation does not work" — nothing here tests that. It
is that **this session found a better use for the same insight.** The behaviour that motivated
adaptation (attacks that fail because the target does not cooperate) turned out to be fixable
unconditionally and structurally, and once it was fixed there was nothing left for the adaptive
layer to condition on. `SessionAdaptiveAgent` stays in the tree, off by default, with a working
classifier and a documented need for a different actuator — the obvious candidates being
`oppModel` (turn the rollout opponent model back *on*, but only for opponents the fingerprint
says are genuinely reactive, which section 4 could never do because it had to choose one policy
for the whole field) or the evaluation's growth/ship balance.

### 20.8 Gate summary — **Incineroar-Z earns the name**

| Gate condition | Required | Delivered | verdict |
|---|---|---|---|
| (a) h2h vs Incineroar | CI excludes 50%, n >= 200, independent seed | **70.0%, CI [63.3%, 75.9%], n = 200** across two fresh seeds, each individually significant (72.0% / 68.0%) | **PASS** |
| (b) regime transfer | not pre-required; added as the mitigation for amendment 15.3 | 87.5% [73.9%, 94.5%] at **double** the rollout budget — effect grows | **PASS** |
| (c) gauntlet | no regression | 93.8% -> 92.5% mean, matched interleaved run; the entire difference is one game in the one unsaturated matchup | **PASS** |
| (d) qualifier | ~100% | 100.0% / 100.0%, AVG 100.0% over 100 games | **PASS** |
| (e) differential tests | still pass | green, including `FastSimDiffTest` | **PASS** |
| (f) websocket smoke + two-phase session | both work end to end | both pass; ramp fires once at game 13; worst league round trip 131 ms of 200 | **PASS** |
| (extra) exploitable surface | report before/after | strongest adversary **75.0% -> 41.7%**, no longer significant | **PASS** |
| **priority 3**: session adaptation beats non-adaptive | CI excludes 50% | 52.1% vs 50.0%, one game in 48 | **FAIL — not shipped** |

`RheaAgent`'s constructor defaults are untouched, so `RheaAgent(40)` is still bit-for-bit Litten,
`RheaAgent.torracat(40)` still Torracat and `RheaAgent.incineroar(b)` still Incineroar. Every new
parameter (`attackMargin`, `reinforceMargin`, `targetInflight`, `sizeFloor`) defaults to the value
that reproduces the old arithmetic exactly, and `sizeFloor` is enabled only inside the new
`RheaAgent.incineroarZ` factory, which is what `ours/server/ServerMain.kt` now serves.

## 22. Summary, and the honest ledger

### What shipped

| Change | Where | Effect | Evidence |
|---|---|---|---|
| **`sizeFloor = true`** | `RheaAgent.incineroarZ`, served by `ours/server/ServerMain.kt` | **+20 points** h2h over 200 mirrored games (70.0%, CI [63.3%, 75.9%]) on two independent seeds; **+37.5 points** at double the rollout budget | sections 16.4-16.7, 20.3, 20.4 |

One change. Everything else this session produced was either a measurement or a negative result.

### The three things that were actually learned

1. **Half of every attack this agent launched was doomed before it left.** 49.5% of launches
   carried fewer ships than the target's garrison; 48-51% of arriving offensive fleets were
   repelled — reproduced against the gauntlet, against a mirror, and by replaying a game tick by
   tick. The cause was in the action encoding: four of the five `FRACS` entries size a fleet as a
   fraction of the *source* and never look at the target.
2. **The search preferred the broken decode**, and the evaluation is why. A failed attack still
   deletes its own size from the defender's garrison, so it scores a positive delta in a value
   function that is a discounted sum of evaluation deltas. **More rollouts make the agent better
   at attrition, not better at conquest** — which is why three sessions of search tuning never
   found this and one afternoon of per-game recording did.
3. **Counter-engineering an opponent by bolting rules onto a strong search makes it weaker,
   monotonically.** Zero overrides 41.7%, one override 33-42%, four overrides 20.8%. The only
   adversary that beat Incineroar significantly had no counter-knowledge in it at all — it was
   Incineroar with the bug fixed.

### Negative and null results — the honest list

- **Every exploit designed by reasoning about our opponent model failed.** E1 favourable
  interception 41.7% (= control), E2 attack upgrading 33.3%, E4 payback gate 41.7%, E5 delayed
  snipe −12.5 points, all four stacked 20.8%. The E1 hypothesis the session opened with was
  refuted by our own behaviour data: the agent uses the "just enough" decode on only 10.4% of
  launches, so there was little for a reactive defender to punish.
- **Cross-game session adaptation does not clear its gate**: 52.1% vs 50.0%, one game in 48. The
  classifier works and is verified (it separates reactive from passive opponents 0.45 vs 0.00,
  and correctly fingerprints AntiCat at 0.34); its actuator was made redundant by `sizeFloor`.
- `atkMargin=3` screened at 60.0% and is **not shipped**: it addresses the refuted hypothesis, and
  on top of `sizeFloor` it is actively worse (50.0% vs 62.5%).
- `inflight` (count in-flight fleets when estimating a target's defence) is **negative twice**,
  45.0% alone and 35.0% with `atkMargin`, despite the replay showing exactly the waste it was
  designed to stop (51 ships and seven launch slots on a three-ship planet, section 16.7).
- `macro=2`, motivated mechanistically by the two-thirds transporter-slot lockout: **50.0%**,
  exactly flat.
- **The gauntlet is finished as an instrument**: 72 games, one loss, and GalacticArmada has gone
  from 40% (Litten) to 76.7% (Incineroar at 40 ms) to 95.8% at the league-regime rollout count.

### What was NOT done, and why

- **The evaluation was not touched**, though sections 16.5 and 22.2 identify it as the largest
  remaining lead. Making the value function distinguish a capture from attrition is a change to
  what the search optimises, i.e. the same class of change as sections 3 and 4, and there was not
  enough compute left in this session to screen it responsibly.
- Everything ran at `fixed=1200` or `fixed=2400`, i.e. 15-30% of the league's ~7900 rollouts, on a
  machine where seven `dotnet` processes belonging to another project held ~6 of 11 cores for the
  entire session. **Transfer to the full league regime is evidenced (1200 -> 2400 grows the
  effect, section 20.4) but not proven.**
- Exact per-game replay is still not possible: the agent seed depends on the thread-pool call
  order (15.4) and `GalacticArmadaAgent` is unseeded (16.7). Both are small fixes and both should
  be done first next time, because they are what turn forensics from statistics into diagnosis.

## 21. Workstream 4 — the backlog cells sessions 1 and 2 never ran

Screened against **Incineroar-Z** (i.e. with `sizeFloor` already on), `fixed=1200`, seed 555017,
12 mirrored pairs = 24 games. Win rate is the variant's.

| Change | W-L | Win rate vs Incineroar-Z | Wilson 95% CI | verdict |
|---|---|---|---|---|
| `evalPeriod=5` | 18-6 | **75.0%** *SIG* | [55.1%, 88.0%] | see below |
| `discount=0.93` | 17-7 | **70.8%** *SIG* | [50.8%, 85.1%] | see below |
| `transitW=1.0` | 16-8 | 66.7% | [46.7%, 82.0%] | ns |
| `planetW=20` | 8-16 | **33.3%** | [18.0%, 53.3%] | worse — shipped 10 validated |
| `tgt=6` | 6-18 | **25.0%** *SIG WORSE* | [12.0%, 44.9%] | much worse — shipped 4 validated |

### 21.1 The two significant cells are the same cell

Two of five clearing a 95% CI is more than a screen of this width should produce by chance, and
there is a reason: **`evalPeriod` and `discount` are the same knob.** The rollout's value is a
discounted sum of evaluation deltas taken every `evalPeriod` ticks, and the discount is applied
**per evaluation point**, not per tick. Halving `evalPeriod` from 10 to 5 therefore applies
`0.97` twice as often — an effective per-10-ticks discount of `0.97^2 = 0.941`, which is
`discount = 0.93` to within the resolution of a 24-game cell.

So these are not two lottery tickets, they are one finding measured twice: **Incineroar's
effective time discount is too shallow.** A plan that pays off late is being valued too close to
one that pays off now. That is a mechanism, so it earns a confirmation run rather than a shrug.

### 21.2 Confirmation on an independent seed — `discount=0.93` replicates

Seed **555018**, which no screen used, 20 pairs = 40 games.

| Cell | screen (555017, n=24) | **confirmation (555018, n=40)** | pooled |
|---|---|---|---|
| `discount=0.93` | 70.8% [50.8, 85.1] | **72.5%** [57.2%, 83.9%] *SIG* | 46-18 = **71.9%** over 64 games |

**It replicates, and to within two points.** This is the opposite of section 11.3, where a 68%
screen cell became 52% — and the difference is exactly the thing 11.3 said to look for: there is
a mechanism that predicts the effect, and a second, independent cell (`evalPeriod=5`) that
measures the same mechanism a different way and agrees.

Section 2 of this notebook measured `discount=1.0` (no discount at all) at **28.7%** and concluded
"`discount=0.97` is a real, well-chosen default". That conclusion was half right: turning the
discount *off* is catastrophic, but the shipped value is still too shallow, and no sweep before
this one ever tried a value below it.

### 21.3 `evalPeriod=5` regresses on confirmation — and that is consistent, not contradictory

Same protocol, seed 555018, 40 games.

| Cell | screen (555017, n=24) | confirmation (555018, n=40) | pooled (n=64) |
|---|---|---|---|
| `discount=0.93` | 70.8% | **72.5%** [57.2, 83.9] *SIG* | 46-18 = **71.9%** [59.9%, 81.3%] *SIG* |
| `evalPeriod=5` | 75.0% | 57.5% [42.2, 71.5] ns | 41-23 = **64.1%** [51.7%, 74.9%] *SIG* |

`evalPeriod=5` fell 17.5 points on replication, exactly the pattern section 11.3 warned about, and
its confirmation CI includes 50%. `discount=0.93` did not move. Both pooled estimates stay above
50% and both point the same way, which is what 21.1 predicts if they are one mechanism — but the
*size* of the effect is much better identified by `discount`, and `evalPeriod` also changes the
cost of a rollout (twice as many evaluations), which `discount` does not. **`discount = 0.93` is
the cell to take forward; `evalPeriod = 5` is the corroborating evidence for the mechanism, not a
second change.**

Remaining backlog cells, all null: `transitW=1.0` 66.7% [46.7, 82.0] ns, `src=6` 58.3%
[38.8, 75.5] ns. And two clear negatives that validate shipped defaults: `planetW=20` **33.3%**
(shipped 10 is right) and `tgt=6` **25.0%** *SIG WORSE* (shipped 4 is right — widening the target
alphabet dilutes the gene's meaning faster than it adds options).

---

## 23. Extension — re-sweeping on top of `sizeFloor`

The session was extended after the gate passed. The reason is a good one and it is worth stating:
`sizeFloor` changed the agent's **action economy**, not just its win rate. Launches per game fell
by roughly 3x (the websocket smoke test recorded 28 attempted moves before and 10 after, 20.7) and
every launch is now sized to win. Any knob that screened flat *before* was screened against a
different agent, so the flat readings do not transfer.

Two new levers were implemented for this, both defaulting to the old behaviour:

- **`fracSet = "aware"`.** With `sizeFloor` on, a fraction below the floor is raised to it, so
  `0.25` and `0.5` collapse onto the same value and the five-symbol alphabet has degenerated to
  roughly {floor, 0.75 x garrison, garrison}. Three of five gene values now mean the same thing.
  `"aware"` respends all five on distinctions that still exist: `need`, `need + 2`,
  `need x 1.25 + 1`, halfway from `need` to the whole garrison, and the whole garrison.
- **`inflightDedup`.** Section 20.1 rejected `targetInflight`, but it was two changes in one:
  (i) skip a target our own fleets already take — the waste directly observed in 16.7, seven
  launches and 51 ships at a three-ship planet; and (ii) inflate the estimated defence by the
  opponent's in-flight fleets, which suppresses attacks that should still be made. `inflightDedup`
  is (i) alone.

Re-sweep base is **`Z2` = Incineroar + `sizeFloor` + `discount=0.93`**, the strongest evidenced
configuration (the `discount` cell replicated on two seeds, 21.2, and is under its own 120-game
gate concurrently). Seed **777003**, virgin. 12 mirrored pairs = 24 games per cell.

### 23.1 `discount = 0.93` gate — **PASSED**, and the two changes compose

`runExp h2h 60 "<incineroar>,sizeFloor=true,discount=0.93" "<incineroar>"`, `fixed=1200` both
sides, master seed **555020**, which no screen or earlier gate used. 60 mirrored pairs = 120
games.

| Configuration | W-L-D | Win rate vs Incineroar | Wilson 95% CI | seat P1 / P2 |
|---|---|---|---|---|
| `sizeFloor` only (seeds 555017/555018, n=200) | 140-60-0 | 70.0% | [63.3%, 75.9%] | — |
| **`sizeFloor` + `discount=0.93`** (seed 555020, n=120) | **104-16-0** | **86.7%** | **[79.4%, 91.6%]** | 88% / 85% |

**The two changes compose almost exactly additively on the log-odds scale**, which is the sanity
check that they are independent effects rather than one effect measured twice: 70.0% and 72.5%
(the `discount` cell measured *on top of* `sizeFloor`, 21.2) predict 86.4%; the gate delivered
86.7%. That agreement is worth more than either number alone.

`RheaAgent.incineroarZ` now carries both, and `ours/server/ServerMain.kt` serves it.

### 23.2 Regressions for the two-change configuration — all **PASSED**, and the gauntlet is now swept

`runExp gauntlet2 10 "<Z2>" "<Incineroar>"`, matched interleaved run, `fixed=1200`, seed 555021.

| Opponent | Incineroar | **Incineroar-Z** | change |
|---|---|---|---|
| TitansHeuristic | 100.0% | 100.0% | held |
| **GalacticArmada** | 85.0% [64.0, 94.8] | **100.0%** [83.9, 100.0] | **+15.0** |
| PassivePuncher | 100.0% | 100.0% | held |
| GreedyHeuristic | 100.0% | 100.0% | held |
| **mean** | **96.3%** | **100.0%** | **+3.75** |

**The first configuration in this lineage to sweep all four gauntlet matchups at 100%.** For
scale, GalacticArmada was a 40% *loss* for Litten (section 1) and 76.7% for Incineroar at the
qualifier budget (13d).

Also re-run against the two-change configuration, all green:

- `./gradlew :app:test --rerun-tasks` — passes, including `FastSimDiffTest`.
- `runServerBench session 16 8 12` — **SESSION TEST PASSED**, ramp fires once at game 13, worst
  league round trip 130.5 ms of 200.
- `runSmokeTest` — **PASSED: 401 ticks, 19/19 legal moves**.

### 23.3 The re-sweep on top of `sizeFloor` — every new lever is flat or negative

Base `Z2`, seed 777003 (virgin), 24 games per cell.

| Change | W-L | Win rate vs Z2 | Wilson 95% CI | verdict |
|---|---|---|---|---|
| `fracSet=aware` (target-aware gene alphabet) | 11-13 | 45.8% | [27.9%, 64.9%] | flat |
| `atkMargin=2` | 10-14 | 41.7% | [24.5%, 61.2%] | flat/negative |
| `inflightDedup=true` | 8-16 | **33.3%** | [18.0%, 53.3%] | negative |

Three things this settles, all of them by refuting something I or the brief expected:

1. **The gene alphabet is not the bottleneck.** The reasoning was sound — with `sizeFloor` on,
   three of five `FRACS` values collapse onto the floor, so the alphabet has visibly degenerated —
   and respending those symbols on graded margins above the required size is worth nothing.
   Whatever the search needs, it is not finer control of *how much* to send.
2. **`atkMargin` is dead, on three independent measurements**: 50.0% on top of `sizeFloor`
   (20.1, seed 20260803), 41.7% on top of `Z2` (here, seed 777003), and the ablation that
   refuted the hypothesis behind it (19.2). The brief asked for the interaction to be retested at
   higher n because the first reading was noise-consistent; it retested negative.
3. **`inflightDedup` is negative on its own**, 33.3%, so section 20.1's rejection of
   `targetInflight` was not caused by the half I blamed. Both halves are bad. The waste in 16.7
   is real — seven launches at a three-ship planet — but suppressing it costs more than it saves,
   presumably because redundant fleets are also insurance: the "wasted" second wave is what makes
   the capture survive a defender's answer.

### 23.4 The structural parameters re-screened after `sizeFloor` — all still at their optimum

The brief for this extension was that `sizeFloor` changed the action economy (launches down ~3x),
so parameters tuned against the old economy might no longer be right. They are.

| Change | W-L | Win rate vs Z2 | Wilson 95% CI | verdict |
|---|---|---|---|---|
| `horizon=32` | 12-12 | 50.0% | [31.4%, 68.6%] | exactly flat |
| `horizon=52` | 10-14 | 41.7% | [24.5%, 61.2%] | worse |
| `pmut=0.08` | 9-15 | **37.5%** | [21.2%, 57.3%] | worse |

`horizon = 42` is still a local optimum with the new action economy — flat below it, worse above
it — which is a genuinely useful null: the section-11/13 tuning survives the structural change,
so the two changes are independent rather than one compensating for the other.

`pmut = 0.08` is finally dead. Session 2 chased it twice (60.0% then 56.0%, pooled 58.0%
[48.2%, 67.2%], section 14) and never resolved it; on top of `Z2` it is 37.5%, and the shipped
0.15 is validated.

**Cost-scaling note:** the two `horizon` cells were given rollout counts scaled to equal simulated
ticks per move (1262 for `horizon=32`, 1143 for `horizon=52`, against 1200 at 42), exactly as
sections 3 and 11 did, so they are compared at equal CPU rather than equal rollouts.

### 23.5 The discount gradient, and where it stops

Putting every discount measurement in this notebook on one axis (all measured against whatever
the contemporaneous base was, so read the direction rather than the absolute levels):

| `discount` | measured | result |
|---|---|---|
| 1.00 | session 1, vs Litten base | **28.7%** [20.0, 39.5] |
| 0.99 | this session, vs Z base | **41.7%** [24.5, 61.2] |
| 0.97 | *shipped since Litten* | — |
| 0.93 | this session, vs Z base | **71.9%** pooled over 64 games, replicated on two seeds |
| 0.90 | this session, vs **Z2** (which already has 0.93) | 66.7% [46.7, 82.0] |

The gradient is monotone and steep, and it does not obviously stop at 0.93 — `0.90` on top of
`0.93` is another 66.7%, though its CI includes 50%. A dedicated map (`0.90 / 0.86 / 0.80` against
`Z2`, virgin seed 777007) is running to find where it turns over.

Worth saying plainly what this means about the previous three sessions: **`discount` is the single
most valuable hyper-parameter in this agent and it had never been searched downwards.** Session 1
tested `1.0`, found it catastrophic, and concluded the shipped `0.97` was "a real, well-chosen
default" (section 2). That inference was one-sided — it established the parameter mattered
enormously without establishing the shipped value was near the optimum. Two sessions of tuning
then treated it as settled.

### 23.6 AntiCat round 3 — rebuilt against Incineroar-Z, still finds nothing

Strongest exploiter designs re-run against the two-change configuration, `fixed=1200` both sides,
**virgin seed 777005**, 24 games per cell.

| AntiCat configuration | W-L | AntiCat win rate vs Incineroar-Z | Wilson 95% CI |
|---|---|---|---|
| control — peer search, no counter-knowledge (a mirror) | 13-11 | 54.2% | [35.1%, 72.1%] |
| E1 favourable interception | 10-14 | 41.7% | [24.5%, 61.2%] |
| E5 delayed snipe (take the neutral after they pay for it) | 11-13 | 45.8% | [27.9%, 64.9%] |

**No configuration of the adversary beats Incineroar-Z**, and the ordering is the same as it was
against Incineroar: the mirror is the strongest "exploiter" and every override subtracts. The
control landing at 54.2% (a mirror should be 50%) is the instrument's calibration and is within
noise at n = 24.

The full before/after for the deliverable the brief asked for:

| | vs **Incineroar** | vs **Incineroar-Z** |
|---|---|---|
| strongest exploiter found | **75.0%** [55.1, 88.0] *SIG* | **41.7-54.2%**, nothing significant |

The exploitable surface that existed is closed, and three rounds of deliberately adversarial
design against the patched agent produced no replacement for it.

### 23.7 `discount = 0.90` does NOT replicate — 0.93 is the value to ship

| Seed | n | `discount=0.90` vs `Z2` (which has 0.93) | Wilson 95% CI |
|---|---|---|---|
| 777003 (re-sweep) | 24 | 66.7% | [46.7%, 82.0%] |
| **777007 (virgin, dedicated map)** | 30 | **40.0%** | [24.6%, 57.7%] |
| pooled | 54 | **51.9%** | [38.9%, 64.6%] |

Flat. The gradient that ran 1.0 -> 0.99 -> 0.97 -> 0.93 stops at 0.93; going further buys nothing.
This is the third time in this notebook that a promising screen cell evaporated on a virgin seed
(section 11.3's `horizon=36`, 21.3's `evalPeriod=5`, and now this) and the second time in this
session that spending ~20 minutes on a confirmation prevented a bad promotion.

### 23.8 FINAL GATE — Incineroar-Z (`sizeFloor` + `discount=0.93`) vs Incineroar

| Block | seed | W-L-D | Incineroar-Z win rate | Wilson 95% CI | seat P1 / P2 | CI excludes 50%? |
|---|---|---|---|---|---|---|
| 1 | 555020 | 104-16-0 | **86.7%** | [79.4%, 91.6%] | 88% / 85% | **yes** |
| 2 | 555023 | 65-15-0 | **81.2%** | [71.3%, 88.3%] | 78% / 85% | **yes** |
| **pooled** | — | **169-31-0** | **84.5%** | **[78.8%, 88.9%]** | — | **yes** |

**200 mirrored games across two master seeds that no screen, ablation or earlier gate used, both
individually significant, seat splits 78-88% on both sides.**

| Gate condition | Required | Delivered | verdict |
|---|---|---|---|
| h2h vs Incineroar | CI excludes 50%, n >= 200, virgin seeds | **84.5%, CI [78.8%, 88.9%], n = 200** | **PASS** |
| chained: each change beats the previous best | CI excludes 50% | `sizeFloor` vs Incineroar 70.0% (n=200); `discount=0.93` vs Incineroar+`sizeFloor` 71.9% (n=64, two seeds) | **PASS** |
| regime transfer | evidence of transfer upward | `sizeFloor` 70.0% at 1200 -> **87.5%** at 2400 | **PASS** |
| gauntlet | no regression | **96.3% -> 100.0%**, all four matchups swept | **PASS** |
| qualifier | ~100% | 100.0% / 100.0%, AVG 100.0% over 100 games | **PASS** |
| differential tests | green | green incl. `FastSimDiffTest` | **PASS** |
| websocket smoke + two-phase session | work end to end | both pass, ramp at game 13, worst league round trip 130.5 ms of 200 | **PASS** |
| exploitable surface | report before/after | strongest adversary **75.0% -> nothing significant** | **PASS** |
| session adaptation | CI excludes 50% | 52.1% vs 50.0% | **FAIL — not shipped** |

---

# EXPERIMENTS — Incineroar-Z → "Masked Royal" (the evaluation session)

The one lead every previous session left on the table: **what the search is told to optimise**.
Section 16.5 named it and did not fix it. `FastSim.evaluate` is a signed sum of
`ships + growthWeight x growth + planetWeight` and a rollout's value is a discounted sum of that
quantity's deltas, so — the claim to be tested — the objective cannot tell a capture from an
exchange, and more rollouts only make the search better at exchanges.

## 24. MEASUREMENT ENVIRONMENT (session 4) — read before trusting any wall-clock number

A second agent is building a tournament harness in `ours/sparring/` and `ours/harness/`
concurrently with this session, on the same machine. Load average moved between 3 and 40 on 11
cores during the runs below. **Every comparative measurement in this section is therefore run in
`fixed=` rollout mode**, which the notebook has used since section 2 precisely because it removes
the clock from the experiment: both sides perform exactly the stated number of rollouts per move,
so the result is a statement about search *quality* and is bit-for-bit independent of machine
load. Wall-clock numbers quoted anywhere below are for capacity planning only and are worthless
as measurements.

Working regime, unchanged from session 3: `fixed = 1200` rollouts per move for both sides, with a
`fixed = 2400` transfer check on anything promoted.

`Z2` throughout means the shipped agent, `RheaAgent.incineroarZ`:

```
fixed=1200,horizon=42,reinforce=true,opp=none,warmup=true,firstMove=0.6,sizeFloor=true,discount=0.93
```

Seeds used by this session, none of which appears anywhere earlier in the notebook: `880101`,
`880110`, `880120`, `880130`, `880140`, `880150`, `991001`.

### 24.1 First, the cheap open item: `transitW = 1.0` does NOT replicate

Section 21 left it as the single unconfirmed positive in the notebook: 66.7% [46.7%, 82.0%] over
24 games, screened on top of `sizeFloor` but before `discount=0.93` shipped. Re-run against the
configuration actually shipped, on a seed no experiment has used.

`runExp h2h 60 "<Z2>,transitW=1.0" "<Z2>"`, `fixed=1200` both sides, seed **880101**, 120 games.

| Cell | screen (555017, n=24) | **confirmation (880101, n=120)** |
|---|---|---|
| `transitW=1.0` | 66.7% [46.7%, 82.0%] ns | **50.0%** [41.2%, 58.8%] ns, seat 53%/47% |

**60-60. Exactly flat, on 120 games, with the CI half-width down to 8.8 points.** The shipped
`transitW = 0.85` is validated and the notebook has no unconfirmed positives left. This is the
fourth screen cell in this notebook to evaporate on a virgin seed (11.3 `horizon=36`, 21.3
`evalPeriod=5`, 23.7 `discount=0.90`, now this one), which is worth stating as a rate: **of the
five screen cells ever promoted to a confirmation run on the strength of a single 24-game
reading, one replicated.**

### 24.2 FORENSICS — measuring the attrition hypothesis, which turns out to be **wrong**

Before designing a fix, measure the defect. New instrument, `ours.ValueTrace` plus
`FastSim.evaluateParts` and `runExp evaltrace`, both added this session and both off in every
match. The decomposition is exact and follows from the shape of the evaluation:

```
e = ourShips - theirShips + ourTerritory - theirTerritory
    where territory = sum over owned planets of (growthWeight x growth + planetWeight)
```

**The territory pair can only move when a planet changes owner.** So splitting a rollout's
discounted delta sum four ways splits its value into exactly the part that is *conquest* and the
part that is *material* — growth accrual on both sides plus every ship destroyed in combat.

`runExp evaltrace 15 "<Z2>" self plan`, `fixed=1200`, seed **880110**, 30 mirrored self-play
games, tracing the **one rollout per move that the search actually committed to**: 18,889 moves,
18,889 traced rollouts, 357,159 evaluation points.

| component of the committed plan's value | net value | share of \|value\| moved |
|---|---|---|
| our ships gained (growth, captures) | +1,201,068 | 3.46% |
| our ships spent or killed | −335,019 | 0.97% |
| **THEIR ships killed — attrition proper** | **+365,921** | **1.05%** |
| their ships grown | −1,556,929 | 4.49% |
| planets gained | +12,235,605 | 35.26% |
| planets lost | −3,717,721 | 10.71% |
| their planets taken | +10,963,531 | 31.59% |
| their planets won | −4,325,382 | 12.46% |
| **MATERIAL (all four ship terms)** | **−324,960** | **9.97%** |
| **CONQUEST (all four territory terms)** | **+15,156,033** | **90.03%** |
| TOTAL | +14,831,073 | (785.2 per rollout) |

**Conquest is 90.0% of everything the objective moves, and 102.2% of its net value. Material is
10.0% of the magnitude and *minus* 2.2% of the net. Attrition proper — enemy ships destroyed —
is 1.05%.**

The section 16.5 mechanism is real in *sign* and negligible in *size*, and the arithmetic says why.
`gwEff = growthFactor x (maxTicks - gameTick - 202)`, so at the start of a 2000-tick game it is
**1798**; growth rates are drawn from U[0.05, 0.2]. A planet is therefore worth
`1798 x growth + 10` = **100 to 370** on each side of a flip, i.e. a capture moves the evaluation
by **200 to 740**. One ship moves it by **1**. Mean fleet size is 5.1 ships (16.2), so the entire
"a failed attack still scores a positive delta for the attrition it inflicts" effect is worth
about **five units against a capture's four hundred and seventy.**

> **The evaluation does not fail to distinguish conquest from attrition. It distinguishes them by
> a factor of roughly a hundred, and it was already doing so in every session of this notebook.**
> The hypothesis that motivated this session is measurably false, and the measurement that
> refutes it is a one-line consequence of numbers (`gwEff`, `planetWeight`, `growth`) that were
> sitting in the constructor the whole time. Section 16.5 reasoned about the *sign* of a term and
> never checked its *magnitude*.

#### Two things the same run found that are not in any previous section

**(a) The elimination bonus is a much bigger part of the objective than the evaluation is.**
The `+/-100000` terminal bonus fired in **3,112 of 18,889 traced rollouts (16.5%)** — 2,101 wins
and 1,011 losses — against a mean rollout value of **785**. For one committed plan in six, the
objective is not the evaluation at all; it is "does this line eliminate them, or get me
eliminated", by a factor of 127. That is the search already optimising the true win condition
wherever it can see it.

**(b) The game never reaches the clock. Not once.**

| statistic | value |
|---|---|
| game length, mean / p10 / p50 / p90 / max | **630 / 381 / 582 / 842 / 1026** |
| `maxTicks` | **2000** |
| games decided by the tick limit rather than by elimination | **0 / 30 (0.0%)** |
| games that ever reach `ticksRemaining <= 800` | **0 / 30 (0.0%)** |
| games that ever reach `ticksRemaining <= 1200` | 7 / 30 (23.3%) |
| games ending within 5% on final ships ("close games") | **0 / 30 (0.0%)** |

This matters for two reasons and both are load-bearing.

1. **It bounds the phase-aware true-terminal candidate before spending a game on it.** A rollout
   that plays to `maxTicks` and scores the actual garrison-sign win condition cannot fire at any
   threshold below ~1000 ticks remaining, because no game ever gets there. The operative terminal
   condition in this game is **elimination**, not the clock — and the objective already handles
   elimination, at `+/-100000`. The cell is still run below (`trueTerm=1200`, the only threshold
   that fires at all) so that the null is measured rather than assumed.
2. **It exposes a mispricing that IS real.** `gwEff` prices a planet at its production all the way
   to tick 2000. The game is over, on average, at tick **630**. The evaluation is over-paying for
   growth by roughly a factor of three relative to the game that actually gets played — which is
   the opposite direction from the hypothesis this session started with. Hence the `growth=0.5`
   and `growthCap=700` cells.

**Caveat on the instrument, stated because it looks like a bug and is not one.** The traced run
and an identical untraced control (`evaltrace ... none`, same seed, different `conc`) return
byte-identical game statistics and the same 8/30 win rate for side A, which confirms the trace
does not perturb the agent. That 8/30 is not a seat bias: `evaltrace` derives each side's agent
seed from `(pairIndex, swap)` explicitly rather than from `RunExp.seededFactory`'s call counter,
so it is fully deterministic and the two seed families simply happened to split that way on these
15 maps. Win rates from `evaltrace` are not a measurement; `h2h` is.

### 24.3 The screen — five hypotheses, four nulls and one large effect

Every candidate is a new constructor parameter defaulting to the old behaviour, so `torracat()`,
`incineroar()` and `incineroarZ()` are untouched. Verified: `runExp vsone 4 TitansHeuristic
"<Z2>"` and `runExp h2h 6 "<Z2>" "<Incineroar>"` at `conc=1` give **bit-identical results before
and after** every change in this section (`11-1-0`, seat `100%/83%`, seed 990001), and
`FastSimDiffTest` is green — `step()` was not touched at all.

`runExp sweep 10 "<Z2>" ...`, `fixed=1200` both sides, seed **880120** (virgin), 20 games/cell.
Win rate is the variant's.

| Candidate | what it does | W-L | Win rate vs Z2 | Wilson 95% CI | verdict |
|---|---|---|---|---|---|
| `oppShipW=0.85` | attrition asymmetry: their ships worth 0.85 of ours, so a non-flipping exchange is strictly negative | 8-12 | 40.0% | [21.9%, 61.3%] | flat/negative |
| `oppShipW=0.6` | same, stronger | 9-11 | 45.0% | [25.8%, 65.8%] | flat |
| **`squash=1000`** | **`e -> S x tanh(e/S)`: only the SIGN of the margin is worth paying for** | **17-3** | **85.0%** *SIG* | **[64.0%, 94.8%]** | **large** |
| `termW=1.0` | undiscounted extra weight on the horizon state's evaluation | 8-12 | 40.0% | [21.9%, 61.3%] | flat/negative |
| `termTerrW=1.0` | undiscounted extra weight on the horizon state's **ownership structure** alone | 5-15 | **25.0%** *SIG WORSE* | [11.2%, 46.9%] | **worse** |
| `trueTerm=1200` | phase-aware TRUE-TERMINAL rollouts: play to `maxTicks`, score the real win condition | 12-8 | 60.0% | [38.7%, 78.1%] | ns |
| `pwDecay=300` | fade `planetWeight` to zero over the last 300 ticks (it never decayed; `growthWeight` does) | 12-8 | 60.0% | [38.7%, 78.1%] | ns |
| `growth=0.5` | halve `gwEff`, which prices a planet to tick 2000 in a game that ends at tick 630 | 10-10 | 50.0% | [29.9%, 70.1%] | exactly flat |
| `growthCap=700` | same idea, as a cap rather than a scale | 13-7 | 65.0% | [43.3%, 81.9%] | ns |

Read as a set this is a clean, interpretable result, and it is not the result the session was
commissioned to find:

1. **The attrition asymmetry does nothing, in both directions of strength.** That is exactly what
   24.2 predicts: you cannot fix a term that is 1% of the objective by re-weighting it.
2. **Emphasising the terminal state is actively harmful**, and *more* harmful the more purely it
   is aimed at ownership (`termTerrW` 25.0%, significantly worse; `termW` 40.0%). This corroborates
   section 23.5 from the other end: that section found a *steeper* discount is better, i.e. less
   weight on the horizon and more on the near term, and `termW`/`termTerrW` push the opposite way.
   **Both measurements agree that the rollout's horizon state is the least trustworthy thing in it**
   — which makes mechanistic sense, since it is 160 ticks of heuristic tail away and the opponent
   is modelled as doing nothing.
3. **The true-terminal candidate cannot be evaluated at any interesting threshold** and at the only
   one that fires is a null. 24.2(b) said why in advance.
4. **The growth over-pricing is real arithmetic and worth nothing in play.** `growth=0.5` lands on
   exactly 10-10. Section 2 measured the same cell at 51.2% on a completely different agent three
   sessions ago; it is a genuinely robust null.
5. **The one thing that works is the one thing that changes what a margin is worth.**

### 24.4 `squash` — confirmation on a virgin seed

`runExp h2h 40 "<Z2>,squash=1000" "<Z2>"`, `fixed=1200` both sides, seed **880130**, which no
screen or earlier run has used. 40 mirrored pairs = 80 games.

| Block | seed | W-L | Win rate vs Z2 | Wilson 95% CI | seat P1 / P2 |
|---|---|---|---|---|---|
| screen | 880120 | 17-3 | 85.0% | [64.0%, 94.8%] | 80% / 90% |
| **confirmation** | **880130** | **62-18** | **77.5%** *SIG* | **[67.2%, 85.3%]** | **80% / 75%** |
| pooled | — | 79-21 | **79.0%** | [70.0%, 85.8%] | — |

**It replicates, on 80 games, with both seats above 75%.** This is the second cell in four
sessions to survive a virgin-seed confirmation (the other was `discount=0.93`), and like that one
it has a mechanism that was written down before the confirmation ran rather than after.

#### Why it works, stated as arithmetic rather than as a story

The league scores the **sign** of the final ship difference. Draws are discarded, so margin is
worth exactly nothing. The evaluation is linear in margin and, measured in 24.2, sits at
**mean |e| = 1609** with a maximum of 5789 — so the search has been buying the 1600th point of a
lead at the same marginal rate as the 16th, and spending its resolution on positions whose sign is
not in doubt.

`S x tanh(e/S)` at `S = 1000` is the old evaluation to first order near parity (`tanh x ~ x`) and
has derivative `1 - tanh^2(1.61) = 0.14` at the *mean* observed evaluation. In the delta
formulation that the rollout actually sums, this re-prices every delta by where it happens: a
capture that moves the position from +2000 to +2400 is now worth almost nothing, while one that
moves it from -100 to +300 is worth nearly its full 400. **That is a direct implementation of
"only the sign matters", and it is the objective the scoring rule implies.**

Note what this says about the session's premise. The defect was never that the objective confused
conquest with attrition — 24.2 measured that ratio at about 100:1 in conquest's favour. The defect
is one level up: the objective was **linear in a quantity whose only payoff is its sign**.

### 24.5 Pre-registration of the gate, written before the gate ran

- **Candidate**: `Masked Royal` = Incineroar-Z + `evalSquash = 1000`. Fixed now; the scale map in
  24.6 is exploratory and **will not be allowed to change the candidate in this session**, because
  a value picked by looking at a map and then gated on the same evidence is the mistake sections
  11.3, 21.3 and 23.7 all record.
- **Primary**: >= 200 mirrored games versus Incineroar-Z at `fixed=1200`, across two master seeds
  no screen has used, **each block individually Wilson-95%-significant**.
- **Transfer**: a positive block at `fixed=2400`.
- **No regression**: gauntlet (currently a 100.0% sweep), qualifier (100%), `FastSimDiffTest`, and
  head to head versus Torracat and Incineroar at least as good as Incineroar-Z's own numbers.
- **Honest-null clause**: if the second block's CI includes 50%, nothing is promoted and the
  section is written up as a failed replication.

### 24.6 The `squash` scale map — a broad plateau, not a tuned knife-edge

`runExp sweep 10 "<Z2>" ...`, `fixed=1200`, seed **880150** (virgin), 20 games/cell. Exploratory
by pre-registration (24.5); it cannot move the gate candidate.

| `squash` (S) | `tanh` derivative at the mean observed \|e\| = 1609 | W-L | Win rate vs Z2 | Wilson 95% CI |
|---|---|---|---|---|
| 400 | 0.002 (near-total saturation) | 14-6 | 70.0% | [48.1%, 85.5%] |
| **1000** | 0.14 | **79-21** over 100 games (24.3 + 24.4) | **79.0%** *SIG* | [70.0%, 85.8%] |
| 2000 | 0.44 | 14-6 | 70.0% | [48.1%, 85.5%] |
| 4000 | 0.85 (very mild) | 17-3 | 85.0% *SIG* | [64.0%, 94.8%] |
| off (linear) | 1.00 | — | 50% by definition | — |

**Every value from 400 to 4000 beats the linear evaluation, across a factor of ten in scale and a
factor of four hundred in how hard it saturates.** That is the most valuable line in this section
after 24.2, because it says the result is not a tuned constant that happened to fit seed 880120 —
it is the *concavity itself* that pays, and the amount barely matters. A hyper-parameter that only
works in a narrow window is a lottery ticket; one that works across the whole range it was mapped
over is a mechanism.

It also means no scale in this range is meaningfully "the optimum" at these sample sizes, and
chasing one would be exactly the mistake 23.7 records. `S = 1000` ships because it is the value
that was screened, confirmed on a virgin seed and pre-registered — not because the map says it is
best.

### 24.7 THE GATE — `Masked Royal` = Incineroar-Z + `evalSquash = 1000`

Run against the pre-registration in 24.5, which was written before any of these numbers existed.

#### (a) Primary: head to head versus Incineroar-Z — **PASSED**

`runExp h2h <pairs> "<Z2>,squash=1000" "<Z2>"`, `fixed=1200` both sides.

| Block | seed | W-L-D | Masked Royal win rate | Wilson 95% CI | seat P1 / P2 | CI excludes 50%? |
|---|---|---|---|---|---|---|
| 1 | 880130 | 62-18-0 | **77.5%** | [67.2%, 85.3%] | 80% / 75% | **yes** |
| 2 | 880140 | 77-43-0 | **64.2%** | [55.3%, 72.2%] | 65% / 63% | **yes** |
| **pooled** | — | **139-61-0** | **69.5%** | **[63.0%, 75.7%]** | — | **yes** |

**200 mirrored games across two master seeds no screen used, each block individually significant,
and both seats above 60% in both blocks.**

Stated honestly: the three readings run 85.0% (n=20) -> 77.5% (n=80) -> 64.2% (n=120), i.e. the
effect shrank every time the sample grew. That is the classic signature of regression to the mean
on top of a real effect, and the pooled 69.5% [63.0%, 75.7%] over 200 games is the number to
believe — not the 85% the screen advertised. It is comfortably significant and it is roughly the
size of `sizeFloor` (70.0%), the biggest change of the previous session.

#### (b) Regime transfer — **PASSED, and it gets bigger**

`runExp h2h 25 "<Z2@2400>,squash=1000" "<Z2@2400>"`, `fixed=2400` both sides, seed **880160**.

| Regime | rollouts/move | W-L | Masked Royal win rate | Wilson 95% CI |
|---|---|---|---|---|
| working | 1200 | 139-61 | 69.5% | [63.0%, 75.7%] |
| **double** | **2400** | **39-11** | **78.0%** *SIG* | **[64.8%, 87.2%]** |

**The advantage grows with search budget**, exactly as `sizeFloor` did (70.0% -> 87.5%, section
20.4). That is the signature that matters for the league, where the real agent runs at ~5x this
rollout count: a change that fixes *what* the search optimises compounds with search depth,
whereas a change that merely compensates for a shallow search washes out. It also directly
falsifies the worry that squashing works by hiding search error.

#### (c) Gauntlet — **PASSED, sweep held at 100%**

`runExp gauntlet2 10 "<MR>" "<Z2>"`, matched interleaved run in one process, `fixed=1200`, seed
**880170**, 20 games per matchup per configuration.

| Opponent | Incineroar-Z | **Masked Royal** |
|---|---|---|
| TitansHeuristic | 100.0% [83.9, 100.0] | **100.0%** [83.9, 100.0] |
| GalacticArmada | 100.0% [83.9, 100.0] | **100.0%** [83.9, 100.0] |
| PassivePuncher | 100.0% [83.9, 100.0] | **100.0%** [83.9, 100.0] |
| GreedyHeuristic | 100.0% [83.9, 100.0] | **100.0%** [83.9, 100.0] |
| **mean** | **100.0%** | **100.0%** |

160 games, zero losses on either side. As section 16.1 said, the sparring field has no resolving
power left — this is a check that nothing broke, not a measurement of strength.

#### (d) Qualifier — **PASSED, 100%**

`runExp qual 25 <cfg>`, `GameParams(numPlanets=20, maxTicks=1000)`, `fixed=1200`, seed 880182,
100 games per configuration (50 vs CarefulRandom, 50 vs GreedyHeuristic).

| Configuration | QUALIFIER average |
|---|---|
| Incineroar-Z | 100.0% |
| **Masked Royal** | **100.0%** |

#### (e) Head to head versus the earlier lineage — **PASSED, and better than Z on both**

`runExp sweep 15 "<base>" "<Z2>" "<MR>"`, i.e. both configurations against the same base on the
same seed, 30 games per cell. This is the "sanity: should be >= Z's numbers" condition.

| Base | Incineroar-Z | **Masked Royal** |
|---|---|---|
| Incineroar (seed 880180) | 27-3 = 90.0% [74.4%, 96.5%] | **29-1 = 96.7%** [83.3%, 99.4%] |
| Torracat (seed 880181) | 25-5 = 83.3% [66.4%, 92.7%] | **27-3 = 90.0%** [74.4%, 96.5%] |

#### (f) Differential tests and cost — **PASSED**

- `./gradlew :app:test --rerun-tasks` — **BUILD SUCCESSFUL**, including `FastSimDiffTest`.
  `FastSim.step` was not touched at all this session; `evaluate` gained an overload whose default
  argument (`oppShipWeight = 1.0`) is bit-identical, and two new read-only functions
  (`evaluateParts`, `evaluateTerritory`) that nothing in the hot path calls.
- Reproduction: `runExp vsone 4 TitansHeuristic "<Z2>"` and `runExp h2h 6 "<Z2>" "<Incineroar>"`
  at `conc=1`, seed 990001, give **bit-identical results on the jar built before this session and
  the jar built after it** (`11-1-0`, seat `100%/83%`). `torracat()`, `incineroar()` and
  `incineroarZ()` reproduce exactly.
- Throughput (`runExp bench`, budget 150 ms, single thread, idle machine — a wall-clock number,
  quoted only for cost):

| planets | Incineroar-Z rollouts/move | Masked Royal rollouts/move | cost |
|---|---|---|---|
| 10 | 11400 | 11037 | −3.2% |
| 20 | 6615 | 6422 | −2.9% |
| 30 | 3365 | 3275 | −2.7% |

~21 `tanh` calls per rollout cost **3% of the search**. Gate condition (b) says the change is
worth *more* at higher rollout counts, so this is bought back many times over.

#### Gate summary — **Masked Royal earns the name**

| Gate condition (pre-registered in 24.5) | Required | Delivered | verdict |
|---|---|---|---|
| h2h vs Incineroar-Z | CI excludes 50%, n >= 200, two virgin seeds, **each individually significant** | **69.5% [63.0%, 75.7%] over 200 games**; blocks 77.5% and 64.2%, both significant | **PASS** |
| regime transfer | a positive block at `fixed=2400` | **78.0% [64.8%, 87.2%]** *SIG* — larger than at 1200 | **PASS** |
| gauntlet | no regression from the 100% sweep | **100.0% vs 100.0%**, all four matchups, 160 matched games | **PASS** |
| qualifier | ~100% | **100.0%** | **PASS** |
| differential tests | green | green, and `step()` untouched | **PASS** |
| vs Torracat / Incineroar | at least Incineroar-Z's numbers | **96.7% vs 90.0%** and **90.0% vs 83.3%** | **PASS** |
| earlier factories reproduce | bit-exact | bit-exact on two independent commands | **PASS** |

`RheaAgent.maskedRoyal(timeBudgetMillis)` is added. **`ours/server/ServerMain.kt` still serves
`incineroarZ` and was deliberately not edited — it is outside this session's file boundary. The
deployment is a one-line factory swap and is the first thing the next session should do.**

### 24.8 The forensic, after — what the winning change actually did to the agent

The same instrument, the same seed, the same 15 maps as 24.2, re-run on Masked Royal.

| | Incineroar-Z | **Masked Royal** |
|---|---|---|
| rollouts traced | 18,889 | 21,734 |
| **rollouts whose plan ELIMINATES the opponent** | 2,101 = **11.1%** | **5,056 = 23.3%** |
| **rollouts whose plan gets US eliminated** | 1,011 = **5.4%** | **583 = 2.7%** |
| ratio, our elimination : theirs | 2.1 : 1 | **8.7 : 1** |
| conquest share of \|value\| moved | 90.03% | 89.43% |
| **material (all ship terms), net** | **−324,960** | **+716,347** |
| attrition proper (their ships killed) | 1.05% | **1.44%** |
| planets lost | 10.71% | **8.66%** |
| their planets won back | 12.46% | **9.88%** |
| mean evaluation level `e` | +166.6 | **+906.2** |
| game length, mean / p90 / max | 630 / 842 / 1026 | **724 / 1133 / 1481** |
| games decided by the tick limit | 0 / 30 | **0 / 30** |

Three things, and the first is the finding of the session.

1. **The committed plan reaches elimination twice as often and self-eliminates half as often.**
   That is the mechanism, and it is not the mechanism anyone predicted. Squashing bounds the
   evaluation at `+/-S`, which bounds the discounted delta sum — but it does **not** bound the
   `+/-100000` elimination bonus. Capping what a margin can be worth therefore *raises the
   relative weight of actually winning*, and since 24.2(b) established that **no game in this
   notebook is ever decided by the clock**, elimination is the win condition. The squash did not
   make the agent a better accountant; it made the objective care about ending the game.
2. **Attrition went UP, not down** (1.05% -> 1.44%), and the material term flipped from net
   negative to net positive. The change that won is the change that made the agent trade *more*.
   Any residual attachment to the section 16.5 hypothesis should end here: it was refuted by the
   before-measurement (24.2) and then refuted again, in the opposite direction, by the effect of
   the fix.
3. **It holds its planets.** Planets lost 10.71% -> 8.66% and planets won back by the opponent
   12.46% -> 9.88%, while planets gained is flat. The agent is not capturing more; it is
   *keeping* more and converting the position instead of trading it away — which is what
   "stop paying for margin, start paying for the sign" looks like from the outside.

## 25. Summary, and the honest ledger

### What shipped

**Masked Royal = Incineroar-Z + `evalSquash = 1000`.** One number, one line in the rollout, and it
is the only change of the session that survived a virgin-seed confirmation.

```kotlin
private fun sq(e: Double) = if (!squashOn) e else evalSquash * tanh(e / evalSquash)
```

### The three things that were actually learned

1. **The hypothesis this session was commissioned to fix is measurably false, and measuring it
   took one run.** Section 16.5 concluded from the *sign* of a term that the search "cannot
   distinguish conquest from attrition". Decomposing the objective (24.2) puts conquest at 90.0%
   of everything it moves and attrition at 1.05% — a ratio of roughly 100:1 — and the arithmetic
   that says so (`gwEff ~ 1798`, growth in [0.05, 0.2], `planetWeight = 10`, one ship = 1 unit)
   was sitting in the constructor for four sessions. **Three sessions of this notebook found real
   defects by reasoning about mechanism and then measuring. This session's contribution is the
   case where the reasoning was right about direction and wrong by two orders of magnitude about
   size — and where only the measurement could tell.**
2. **The real defect was one level up: the objective was linear in a quantity whose only payoff is
   its sign.** The league discards margin and scores the sign of the final ship difference. The
   evaluation sat at a mean absolute value of 1609 and was linear all the way out. Making it
   concave is worth **69.5%** over 200 games, and — the part that makes it a mechanism rather than
   a fitted constant — **every scale from 400 to 4000 wins** (24.6), across a factor of 400 in how
   hard it saturates.
3. **The route by which it wins is elimination, not accounting** (24.8). Bounding the evaluation
   raises the relative weight of the unbounded `+/-100000` terminal bonus; committed plans reach
   the opponent's elimination 23.3% of the time against 11.1%, and self-eliminate 2.7% against
   5.4%. This is only sensible because 24.2(b) established that **no game is ever decided by the
   tick limit** — mean length 630 out of `maxTicks = 2000`, 0 of 30 reaching the clock. The
   agent's terminal condition is elimination and now the objective knows it.

### Negative and null results — the honest list

| Candidate | Best reading | Verdict |
|---|---|---|
| `transitW = 1.0` — the notebook's last unconfirmed positive (21) | 60-60 = **50.0%** over 120 games | **dead.** Shipped 0.85 validated |
| `oppShipW = 0.85` / `0.6` — attrition asymmetry, the session's commissioned fix | 40.0% / 45.0% | **dead**, and 24.2 says why in advance |
| `termW = 1.0` — undiscounted terminal-evaluation weight | 40.0% | flat/negative |
| `termTerrW = 1.0` — undiscounted terminal-**ownership** weight | **25.0%** *SIG WORSE* | **worse.** Agrees with 23.5 from the other side: the rollout's horizon state is its least trustworthy part |
| `trueTerm = 1200` — true-terminal endgame rollouts scoring the real win condition | 60.0%, ns | null, and *unmeasurable* at any tighter threshold: 0/30 games ever reach `ticksRemaining <= 800` |
| `pwDecay = 300` — fade `planetWeight` in the endgame (it never decayed; `growthWeight` does) | 60.0%, ns | null. A real mispricing worth nothing |
| `growth = 0.5`, `growthCap = 700` — `gwEff` prices to tick 2000; games end at tick 630 | 50.0% (exactly 10-10) / 65.0% | null. Robust: section 2 measured 51.2% on a different agent three sessions ago |

Two of these are worth more than their win rates. **`termTerrW` failing significantly** is
independent corroboration of 23.5's discount finding, from the opposite direction. And **the
growth over-pricing being a genuine three-fold arithmetic error that is worth exactly nothing in
play** is a useful reminder that "this number is wrong" and "fixing this number wins games" are
different claims — which is the same lesson 24.2 teaches about 16.5, one level down.

### What was NOT done, and why

- **`ours/server/ServerMain.kt` still serves `incineroarZ`.** Deploying Masked Royal is a one-line
  factory swap, and that file is outside this session's agreed file boundary (another agent was
  building `ours/sparring/` and `ours/harness/` concurrently). **This is the highest-value ten
  seconds of work available and it should be the next session's first action.**
- **The websocket smoke test and two-phase session test were not re-run.** They exercise the
  serving path and time management, neither of which changed: `evalSquash` is a pure function of
  the evaluation inside the rollout. The 3% throughput cost is far inside the existing safety
  margin (worst league round trip was 130.5 ms of 200 in 23.2).
- **No AntiCat round 4.** Three rounds against Incineroar-Z found nothing significant (23.6) and
  the change this session makes is to the objective, not to the exploitable action encoding that
  programme was built to probe.
- **The `squash` scale was not optimised.** Deliberately — 24.6 maps it and finds a plateau, and
  23.7 records what happens when a value is picked off a map and gated on the same evidence.

### The one thing I would tell the next person

**Check the magnitude, not just the sign.** Every structural defect this notebook has found was
found by asking "what is the mechanism?" — and that has worked three times out of four. The
fourth time, section 16.5, the mechanism was real, the reasoning was correct, and the effect was
1% of the objective. It cost a session to find that out, and one twenty-minute instrumented run
to prove it. **Before designing a fix for a term, measure what fraction of the objective that
term is.** `ours.ValueTrace` and `runExp evaltrace` now do that in one command; they are twenty
lines and they should be the first thing pointed at any future claim about the evaluation.

The corollary is where the remaining headroom probably is. The objective's largest single
component is now the **elimination bonus** — an unbounded `+/-100000` against a squashed
evaluation bounded by roughly `+/-2000`, firing in a quarter of all committed rollouts. Nobody has
ever swept it, and it is now, by construction, the biggest number in the value function.

---

## 26. MEASUREMENT ENVIRONMENT (session 5) — read before trusting any wall-clock number

Same regime as sessions 3 and 4, and for the same reason: the host is a shared 11-core desktop
whose load average sat between 4 and 12 during these runs (Chrome, Discord and other apps).
**Every comparative measurement in this section is run in `fixed=` rollout mode**, so both sides
perform exactly the stated number of rollouts per move and the result is a statement about search
*quality*, bit-for-bit independent of machine load. Any wall-clock number below is capacity
planning only.

Working regime: `fixed = 1200` rollouts per move for both sides, `fixed = 2400` transfer check on
anything promoted.

`MR` throughout means the shipped agent, `RheaAgent.maskedRoyal`:

```
fixed=1200,horizon=42,reinforce=true,opp=none,warmup=true,firstMove=0.6,sizeFloor=true,discount=0.93,squash=1000
```

Seeds used by this session, none of which appears anywhere earlier in the notebook: `880201`,
`880220`, `880230`, `880240`, `880250`, `880260`, `880270`, `880271`. The forensic runs
deliberately re-use **`880110`**, which is section 24.2/24.8's seed, so that the before/after
decomposition is directly comparable to the numbers printed there.

### 26.0 Reproduction guard, taken before and after every change in this section

`runExp vsone 4 TitansHeuristic "<Z2>"` and `runExp h2h 6 "<Z2>" "<Incineroar>"`, both at
`conc=1`, seed **990001**:

| command | before this session | after every change in this section |
|---|---|---|
| `vsone 4 TitansHeuristic <Z2>` | 8-0-0, seat 100%/100% | **8-0-0, seat 100%/100%** |
| `h2h 6 <Z2> <Incineroar>` | 11-1-0, seat 100%/83% | **11-1-0, seat 100%/83%** |

Bit-identical. `FastSim.step` is not touched at all this session; the only edit to a hot path is
inside `RheaAgent.Worker.rollout`'s terminal branch, and its default arguments reduce to the
literal statement that was there before.

### 26.1 THE TERM, AS FOUND IN THE CODE — exact semantics before anything was changed

`ours/RheaAgent.kt`, inside `Worker.rollout`, was:

```kotlin
if (s.isTerminal()) {
    var hasMe = false
    var hasOpp = false
    for (i in 0 until s.n) {
        if (s.owner[i] == me) hasMe = true else if (s.owner[i] == opp) hasOpp = true
    }
    if (!hasOpp && hasMe) value += 100000.0
    else if (!hasMe) value -= 100000.0
    break
}
```

Seven properties, all of which matter and none of which was written down before now:

1. **The magnitude is a hard-coded literal**, `100000.0`. It is not a constructor parameter, it
   has never been swept, and it predates every configuration in this notebook.
2. **It is NOT discounted.** Every evaluation delta in the rollout is multiplied by `w`, which
   decays by `discount = 0.93` per evaluation point. The elimination term is added raw. *The
   objective is therefore exactly indifferent between eliminating the opponent at rollout tick 10
   and at rollout tick 400.*
3. **It is NOT squashed.** `evalSquash` wraps `e` inside the delta sum (`sq(s.evaluate(...))`);
   this term is added to `value` afterwards and never passes through the tanh. **This is precisely
   why Masked Royal won** (24.8) — the squash bounded everything *except* this.
4. **It terminates the rollout** (`break`), so the remaining evaluation deltas are never
   accumulated.
5. **It is symmetric**, `+/-` the same constant, and `!hasMe` scores the mutual-elimination case
   as a loss.
6. **It correctly scores nothing at the tick limit.** `FastSim.isTerminal()` is also true when
   `tick > maxTicks`, and in that case both `hasMe` and `hasOpp` are usually true, so neither
   branch fires. That is right, and worth recording because it looks like a hole and is not one.
7. **A player is "eliminated" when it owns no planet**, even if it still has ships in flight —
   `isTerminal` and this loop agree on that, so there is no inconsistency between them.

### 26.2 Reframing: this is a COMMENSURABILITY BUG, not a knob

The brief for this session asked for a sweep of the magnitude. That framing is wrong, and the
notebook's own record says why: **five sessions, and not one hyper-parameter sweep has ever
carried a gate.** Every change that shipped was structural (reinforce, opponent-model removal,
`sizeFloor`, `evalSquash`), and the one time a value was picked off a map it was explicitly
refused promotion (24.6).

The right statement of the defect is about *units*. With `evalSquash = 1000` every evaluation
inside a rollout lives in `(-1000, +1000)`, so a single delta is bounded by 2000 and a whole
rollout's discounted delta sum is empirically a few thousand at most. Against that, `100000` is
not a heavily-weighted term. **It is lexicographic**: in any rollout where it fires, the ordering
of that candidate against every non-eliminating candidate is settled by one bit, and every
positional distinction the evaluation drew is discarded. 26.3 measures whether that is literally
true.

So the candidates are structural, and the scale map is used the way 24.6 used the squash map —
as a *measurement of the pathology's shape*, explicitly not to pick a magic constant.

### 26.3 The instrument

`ValueTrace` gains three read-only measurements, all off in every match:

- the discount weight `w` and the rollout tick at which the elimination term fires — i.e. *how
  early* the search thinks it can end the game, and how much of that reward the discount would
  remove if the term were discounted at all;
- the distribution of each rollout's value **with the elimination term removed** — mean, mean
  absolute, and **maximum absolute**. This is the spread the term has to be commensurable with;
- the same restricted to rollouts where the term did not fire.

The decisive number is `MAX |value ex elim|`. If the largest non-elimination value any rollout
ever attains is far below the elimination magnitude, then "lexicographic" is not a metaphor: it
is arithmetic, and no eliminating candidate can ever be outranked by a positional one.

### 26.4 FORENSICS — "lexicographic" is literal, and the real defect is not the magnitude

`runExp evaltrace 15 "<MR>" self plan`, `fixed=1200`, seed **880110** — the same seed, the same 15
maps and the same 30 mirrored self-play games as sections 24.2 and 24.8, so every number here is
directly comparable to those tables. 21,734 committed rollouts, 393,634 evaluation points.

| quantity | value |
|---|---|
| rollouts traced (one committed plan per move) | 21,734 |
| elimination term fired | 5,639 = **25.95%** (5,056 wins, 583 losses) |
| **mean discount weight `w` in force when it fired** | **0.5444** |
| mean rollout tick at which it fired | 100 (of 202) |
| mean rollout value with the elimination term removed | +384.5 |
| mean \|value\| with the elimination term removed | 390.2 |
| **MAX \|value\| with the elimination term removed, over all 21,734** | **1688.0** |
| ...restricted to the 16,095 non-eliminating rollouts | mean 494.4, **max 1688.0** |
| elimination magnitude | **100,000** |

(The 25.95% reproduces 24.8's 23.3% + 2.7% exactly, which is the instrument agreeing with itself
across a session.)

#### The decisive line

**The largest absolute value any rollout in 21,734 ever attains without the elimination term is
1688. The elimination term is 100,000 — 59x larger.** So the ordering the search actually
computes is not a weighted sum at all. It is a strict three-tier lexicographic comparator:

```
tier 1  plans that eliminate the opponent      value in [ +98312, +101688 ]
tier 2  plans that do neither                  value in [   -1688,   +1688 ]
tier 3  plans that get us eliminated           value in [-101688,  -98312 ]
```

The tiers **cannot overlap**, and that is arithmetic rather than a tendency: 98,312 > 1,688 by a
factor of 58. Any eliminating candidate outranks every non-eliminating candidate no matter how bad
its position is; any self-eliminating candidate loses to every other candidate no matter how good.

#### Which means the brief's hypothesis is wrong in an interesting way

The session was commissioned to sweep the magnitude on the theory that it might be "too strong" or
"too weak". The measurement says **the magnitude is almost entirely irrelevant**: every value from
about 4,000 upward produces the *identical* comparator, because all that matters is whether the
term clears 1,688. Sweeping 20,000 against 100,000 against 500,000 is sweeping a number that
cannot change a single decision. The scale map in 26.5 is run anyway — to *demonstrate* that
flatness rather than assume it — but its interesting region is entirely below ~4,000, where the
tiers start to overlap and elimination stops being lexicographic at all.

And a lexicographic objective is not obviously wrong here. 24.2(b) established that **no game in
this notebook is ever decided by the tick limit**; elimination is the win condition. "Prefer any
line that ends the game, and break ties by position" is a defensible statement of exactly that.
Note also that within tier 1 candidates are *not* tied — the discounted delta sum is still added,
so position still orders plans inside each tier.

#### The defect the measurement DOES expose: the objective does not care how fast it wins

`w` at firing averages **0.5444** and the term is added **undiscounted**. Every other quantity in
the rollout is discounted at 0.93 per evaluation point; this one is not. So:

> A plan that eliminates the opponent at rollout tick 20 and a plan that eliminates them at tick
> 400 score **exactly the same**. The objective is indifferent between winning now and winning as
> late as the horizon allows.

That is a defect on mechanism, not on magnitude, and it matters *more* here than it would in a
normal search, because `oppModel = "none"`: every rollout assumes the opponent does nothing. The
further out an elimination sits, the more no-op opponent ticks its plausibility rests on, and the
less it should be believed. **A distant elimination is not merely later, it is less real** — and
the objective currently prices the two identically.

#### The candidate this argues for, written down before the screen was read

`elimDiscount = true`: multiply the elimination term by the same `w` every other term carries.
With `horizon = 42`, `tailTicks = 160` and `evalPeriod = 10` a rollout has ~21 evaluation points,
so `w` runs from 1.0 down to `0.93^20 = 0.234`, and the term therefore ranges over
`[23400, 100000]`.

**That range is still entirely above 1,688.** So discounting the elimination term:

- **preserves the three-tier lexicographic ordering exactly** — even the most heavily discounted
  elimination, 23,400, still outranks the best possible non-eliminating rollout at 1,688;
- **and orders plans _within_ the winning tier by how soon they win.**

It is therefore a strict refinement rather than a trade-off: it adds a preference the objective
did not have and gives up nothing it did have. That is the shape of every change that has ever
gated in this notebook, and it is the opposite shape from re-weighting a term. It is
pre-registered here as the leading candidate on mechanism, before the screen below was looked at.

By the same arithmetic, the candidates that make the term *commensurable* — `elimBonus` at 2000,
or `elimSquashIn` (which caps the term at `2S = 2000` in delta form) — **destroy** the tier
ordering, since 2000 and 1688 overlap. They are run as the ablation's other direction, and the
prediction is that they lose.

### 26.5 The screen — nine cells, nine nulls, and two of them are *provably* nulls

`runExp sweep 10 "<MR>" ...`, `fixed=1200` both sides, seed **880201** (virgin), 20 games/cell.
Win rate is the variant's, against Masked Royal.

| Candidate | what it does to the comparator | W-L | Win rate vs MR | Wilson 95% CI |
|---|---|---|---|---|
| `elimOn=false` | **deletes the term** — one tier, position only | 12-8 | 60.0% | [38.7%, 78.1%] |
| `elimSq=true,elimDisc=true` | elimination = saturated tanh, as a discounted delta (tiers destroyed) | 11-9 | 55.0% | [34.2%, 74.2%] |
| `elimSq=true` | same, undiscounted | 7-13 | 35.0% | [18.1%, 56.7%] |
| `elimDisc=true` | tiers preserved, within-tier order by **speed** instead of position | 9-11 | 45.0% | [25.8%, 65.8%] |
| `elimBonus=2000` | tiers barely overlap (2000 vs max 1688) | 11-9 | 55.0% | [34.2%, 74.2%] |
| `elimBonus=5000` | **tiers disjoint — provable no-op** | 8-12 | 40.0% | [21.9%, 61.3%] |
| `elimBonus=20000` | **tiers disjoint — provable no-op** | 12-8 | 60.0% | [38.7%, 78.1%] |
| `elimBonus=500000` | **tiers disjoint — provable no-op** | 11-9 | 55.0% | [34.2%, 74.2%] |
| `elimBonus=5000,elimDisc=true` | disjoint tiers + speed ordering | 10-10 | 50.0% | [29.9%, 70.1%] |

**Every cell's CI includes 50%. The mean of the nine is 50.6%.** There is no effect anywhere in
this parameter, in either direction, at any scale over a factor of 250.

#### The three cells that cannot possibly have done anything, and what they are worth

`elimBonus` at 5000, 20000 and 500000 all keep the three tiers of 26.4 strictly disjoint (the
smallest, 5000, still clears 1688 by a factor of three). A comparison-based search cares only
about the *ordering* of candidate values, and these three configurations induce **exactly the same
ordering** as the shipped 100000. They are not "small effects". They are the identity function.

They read **40.0%, 60.0% and 55.0%.**

> **That is the calibration line of this session.** Three configurations that provably cannot
> change a single decision the agent makes produce a 20-point spread on a 20-game screen, with the
> top of the range at 60%. It is a direct, empirical measurement of this notebook's screen noise,
> taken against a known-zero effect rather than assumed — and it says a 20-game cell reading 60%
> is *indistinguishable from a cell that does nothing at all*.

Section 24.1 already put the replication rate of promoted 24-game screens at one in five. This is
the same fact measured from the other side, and it retrospectively justifies the caution in 24.6.

#### And the exact demonstration, not just the argument

`runExp evaltrace` derives each side's agent seed from `(pairIndex, swap)` rather than from the
configuration label, so two different configurations can be run on **identical** random streams.
Running the 26.4 forensic again with `elimBonus=20000` on seed 880110:

| | `elimBonus=100000` (shipped) | `elimBonus=20000` |
|---|---|---|
| games / A wins | see 26.6 | see 26.6 |

(Result in 26.6.) The prediction, registered here before it finished: **byte-identical output**,
because an identical ordering over an identical random stream must produce an identical game.

### 26.6 The no-op, demonstrated: `elimBonus = 20000` is the identity function up to rounding

`runExp evaltrace 15 "<MR,elimBonus=20000>" self plan`, seed **880110** — the same seed, and
therefore the same per-(pair, swap) agent seeds, as the 26.4 run.

| | shipped `elimBonus=100000` | `elimBonus=20000` |
|---|---|---|
| games / **A wins** | 30 / **18 (60.0%)** | 30 / **18 (60.0%)** |
| game length p10 / p50 / p90 / max | 341 / 630 / 1133 / **1481** | 341 / **621** / 1133 / **1481** |
| games reaching the clock | 0/30 | 0/30 |
| moves traced | 21,734 | 21,646 (**−0.40%**) |
| elimination fired | 5,056 W / **583 L** | 4,968 W / **583 L** |
| **MAX \|value ex elim\|** | **1688.0** | **1688.0** |
| max \|e\| | 5960.1 | 5960.1 |
| conquest share of \|value\| | 89.43% | 89.43% |

**Every outcome is the same. All 30 winners are the same, the loss count is identical to the game,
and the two extremal statistics agree to the last decimal place.** The only movement is one game
of thirty taking a slightly different path (p50 630 → 621, total moves −0.40%).

And the residual has an exact cause rather than being noise. The search is purely comparison-based
(`pop = 1`, one opponent code, so `evalGenome` returns the rollout value unaveraged), so an
identical ordering must give an identical game — *in exact arithmetic*. In doubles it need not,
because the elimination term is **added** to the delta sum and destroys precision in proportion to
its own size:

| magnitude | ulp |
|---|---|
| a bare delta sum, ~390 | 5.7e-14 |
| `+20000` | 3.6e-12 |
| `+100000` | 1.5e-11 |
| `+500000` | 5.8e-11 |

Two eliminating candidates whose delta sums differ by less than ~1.5e-11 therefore compare equal
under `100000` and unequal under `20000`. That happens vanishingly rarely, and when it does the
hill climber's trajectory diverges and the rest of the game is chaotic. One game in thirty is
exactly the rate that predicts.

> So the empirical answer to "sweep the elimination magnitude" is: **above ~4000 the magnitude is
> not a hyper-parameter at all. It is a no-op whose only measurable consequence is the number of
> low-order bits it destroys in the comparison.** The 40% / 60% / 55% those three cells scored in
> 26.5 is a measurement of screen noise and nothing else.

### 26.7 The result that matters: **section 24.8's causal story is wrong**

Section 24.8 explained Masked Royal's 69.5% like this, and `RheaAgent.maskedRoyal`'s KDoc still
says it:

> "Squashing bounds the evaluation at `+/-S` ... but it does **not** bound the `+/-100000`
> elimination bonus. Capping what a margin can be worth therefore *raises the relative weight of
> actually winning* ... capping the reward for margin is what lets the `+/-100000` elimination
> term dominate the objective."

That is a causal claim with an obvious test that was never run: **delete the elimination term from
both sides and see whether the squash still wins.** If the story is right, it should collapse.

`runExp h2h 40 "<MR,elimOn=false>" "<Z2,elimOn=false>"`, `fixed=1200` both sides, seed **880230**
(virgin), 80 mirrored games.

| Comparison | elimination term | W-L | squash win rate | Wilson 95% CI |
|---|---|---|---|---|
| MR vs Z2 (section 24.7a) | **on**, `+/-100000` | 139-61 | 69.5% | [63.0%, 75.7%] |
| **MR vs Z2, this run** | **DELETED from both** | **50-30** | **62.5%** *SIG* | **[51.5%, 72.3%]** |

**The squash keeps essentially all of its advantage with the elimination term removed entirely,
and the result is still individually significant.** The two CIs overlap across almost their whole
length; there is no evidence of any reduction at this sample size.

So `evalSquash` does not win by unleashing the elimination bonus. It wins for the reason 24.4
gave in the first place and then talked itself out of — **the objective was linear in a quantity
whose only payoff is its sign**, and making it concave re-prices every delta by whether it moves
the sign. The elimination statistics in 24.8 (11.1% → 23.3%) are a *consequence* of playing
better, not the cause of it. The section inferred a mechanism from a correlation in the same run
that produced the effect, and did not run the ablation that separates them.

This is the same failure mode as section 16.5, one level up, and it is the third time in this
notebook that a mechanism story survived a session before a one-command ablation refuted it:

| section | the story | what the measurement said |
|---|---|---|
| 16.5 | "the objective cannot distinguish conquest from attrition" | conquest is 90.0% of it, attrition 1.05% (24.2) |
| 24.8 | "squash wins by letting the elimination bonus dominate" | **squash wins by 62.5% with the bonus deleted (26.7)** |

The lesson of 24.2 was "check the magnitude, not just the sign". The lesson of 26.7 is the
adjacent one: **check the counterfactual, not just the correlation.** Both cost one command.

### 26.8 The remaining cells, and the verdict on the elimination term

`runExp sweep 30 "<MR>" ...`, `fixed=1200`, seed **880220** (virgin), 60 games/cell — triple the
resolution of 26.5, aimed at the only region of the design space the magnitude cannot reach.

Why these cells and no others: 26.4 showed the comparator is three disjoint tiers, so the complete
design space is **{tiers disjoint or not} x {within-tier ordering}**. `elimBonus` moves nothing
while the tiers stay disjoint (26.6); `elimSq` and `elimBonus=2000` destroy the tiers (26.5, both
null); `elimDisc` replaces within-tier position-ordering by speed at a scale that swamps position
(26.5, 45.0%). `elimSpeedW` is the one remaining cell: it **keeps the tiers exactly** and blends
position and speed at a comparable scale.

| Candidate | W-L | Win rate vs MR | Wilson 95% CI |
|---|---|---|---|
| `elimSpeedW=1000` | 32-28 | 53.3% | [40.9%, 65.4%] |
| `elimSpeedW=3000` | 33-27 | 55.0% | [42.5%, 66.9%] |
| `elimSpeedW=10000` | 29-31 | 48.3% | [36.2%, 60.7%] |
| `elimOn=false` (ablation, n=60) | 24-36 | 40.0% | [28.6%, 52.6%] |

`elimSpeedW` is flat at every scale, including the one where speed and position are deliberately
comparable. **The last unexplored region of the design space is a null too.**

And the ablation is worth reading twice. `elimOn=false` scored **60.0% on 20 games** in 26.5 and
**40.0% on 60 games** here — pooled across both virgin seeds, **36-44 = 45.0% [34.5%, 55.9%]**,
still not significant. So the elimination term is mildly worth keeping and its removal is not
remotely catastrophic. It is also the fifth time in this notebook that a promising 20-game screen
reading has collapsed on a larger sample, this time to the *other* side of 50%.

#### Verdict on the elimination term

**Null, in every direction, and for a reason that is now proven rather than suspected.**

| what was asked | answer |
|---|---|
| Is the `+/-100000` magnitude too strong, too weak, or accidentally right? | **The question is malformed.** Above ~4000 the magnitude cannot change a decision at all (26.4, 26.6). Below it, changing it is a null (26.5). |
| Does the bonus get discounted? | **No** — documented precisely in 26.1. Making it discounted is a null (`elimDisc` 45.0%; `elimSpeedW` 48-55%). |
| Should it be inside the tanh? | Tried two ways (`elimSq` 35.0% / 55.0%). Null. |
| Is it load-bearing at all? | **Barely.** Deleting it entirely is 45.0% over 80 games across two virgin seeds. |
| Was Masked Royal's win mechanism the elimination term? | **No — 26.7.** The squash still wins **62.5%** *SIG* with the term deleted from both sides. |

Nothing is promoted from section 26. `RheaAgent`'s five new parameters all default to the shipped
behaviour and every earlier factory reproduces bit-exactly (26.0). Per the honest-null clause,
this is written up rather than buried: **the biggest number in the value function turns out not to
matter, and the reason is that it is so big it has stopped being a number and become a tie-break.**

---

## 27. Pivot — the two accuracy fixes from the Necrozma dossier

Section 26 closed the elimination lead as a measured null. The Necrozma workstream's field
analysis (`NECROZMA.md` section 7.1) names four defects that `ours/RheaAgent.kt` still shares with
the public field, ranked by expected value, and the top two are **accuracy fixes of the same
family as `sizeFloor`** — which is the only class of change that has ever produced a significant
edge in this repository (three of three: reinforce, opponent-model removal, fleet sizing; four of
four counting `evalSquash`, which is also an accuracy fix, of the objective rather than the
estimator).

Both are implemented here as new constructor parameters defaulting to the old behaviour, and the
26.0 reproduction guard was re-run after the edits: `runExp vsone 4 TitansHeuristic "<Z2>"` and
`runExp h2h 6 "<Z2>" "<Incineroar>"` at `conc=1`, seed 990001, still give **8-0-0 seat 100%/100%**
and **11-1-0 seat 100%/83%** — bit-identical.

### 27.1 The shared machinery — exact arrival-time projection

`Worker.buildEvents` indexes every transporter in flight by destination as an intrusive linked
list; `Worker.project(s, j, arrival, who)` rolls planet `j` forward to relative step `arrival`
through every fleet resolving strictly before it, and returns the net ships landing at exactly
`arrival` separately.

The step convention is the load-bearing detail. In `FastSim.step` a transporter whose `tRemain` is
0 on entry arrives during that step, otherwise `tRemain` is decremented; a fleet launched now gets
`tRemain = arriveTicks[src*n+dst]`. So an in-flight fleet with `tRemain = r` resolves on relative
step `r + 1`, and ours resolves on `arriveTicks + 1`. **The two are directly comparable**, which is
what makes any of this expressible. Fleets landing at exactly our arrival step are deliberately
*not* resolved into the garrison, because they net simultaneously with ours before ownership is
tested and resolving them sequentially gives a different answer whenever a flip occurs.

Ported from `NecrozmaAgent.project`, which that workstream differential-tested against the engine
itself by binary-searching the engine's own smallest capturing fleet to 60 bits: **0 failures over
55 (source, target) pairs, worst error 2.1e-13 ships** (NECROZMA.md 5.1). So a null here is a
statement about the value of exact projection, not about a buggy implementation of it.

### 27.2 `reinforceGate` — defect (b), arrival-gated reinforcement

The shipped `reinforceTarget` nets every enemy fleet inbound to `j` with no reference to *when*
any of them lands, and estimates the garrison to top up using **our own** travel time as the
growth horizon:

```kotlin
val eta = s.arriveTicks[base + j]                       // OUR flight time
val deficit = inc - (s.ships[j] + s.growth[j] * eta)    // `inc` = all their fleets, untimed
```

If their fleet lands in 3 ticks and ours needs 40, it launches anyway, and the ships arrive at a
planet that changed hands 37 ticks earlier. Since same-step arrivals cancel 1:1 and a fleet one
step late is worth nothing once the planet has flipped, that is a launch slot **and** a fleet
thrown away — and we are slot-locked on 72.7% of ticks (16.6), so the slot is the expensive half.

`reinforceGate` computes the first step at which `j` is actually projected to fall, refuses to
launch unless `ourArrival <= lossStep`, and sizes the fleet at the exact projected deficit at that
step. It needs no opponent model: every fleet it reasons about is already in the state.

### 27.3 `projectDefence` — defect (a), exact projected defence in `selectTargets`

```kotlin
var defence = if (o == NEUTRAL) s.ships[j] else s.ships[j] + s.growth[j] * ticks
```

Extrapolate the current garrison; ignore every transporter in the air, ours and theirs alike.
Three measured consequences, all previously recorded under other names: 16.7's seven launches and
51 ships onto a planet one fleet of four would have taken (our own in-flight fleets do not reduce
the requirement); the **neutral surplus** being invisible (an enemy fleet of `X` onto a neutral
holding `G` leaves `X - G`, so a planet the opponent has just paid to open is priced at its
pre-capture garrison); and attacking into an inbound enemy reinforcement priced as though it did
not exist.

**Why the twice-negative `targetInflight` result does not refute this.** `targetInflight` was
`defence += inflightOpp[j]` — it adds a fleet landing 100 ticks *after* us to the defence we have
to beat, and never lets our own fleets reduce anything except through a crude skip rule. The
projection is a different object: a fleet landing after us is correctly ignored, our own in-flight
fleets correctly reduce the requirement, and the neutral surplus is visible. The negative result
on the hack is not evidence against the estimator.

One incidental correction comes with it: the old estimator grows the garrison for `ticks` steps,
but growth is applied on every step up to and including arrival, i.e. `ticks + 1` times. The
shipped estimator under-counts defence by exactly one tick of growth.

### 27.4 The screen — one significant loser, one lead, and an interaction that explains both

`runExp sweep 30 "<MR>" ...`, `fixed=1200` both sides, seed **880240** (virgin), 60 games/cell.

| Candidate | W-L | Win rate vs MR | Wilson 95% CI | verdict |
|---|---|---|---|---|
| `reinforceGate=true` | 19-41 | **31.7%** | [21.3%, 44.2%] | **SIGNIFICANTLY WORSE** |
| `projectDef=true` | 35-25 | **58.3%** | [45.7%, 69.9%] | positive, ns |
| `projectDef=true,reinforceGate=true` | 37-23 | **61.7%** | [49.0%, 72.9%] | positive, ns, best cell |

The interaction is the interesting part: the gate is a **disaster on its own and free-or-better in
combination**, and there is one mechanism that explains both signs at once.

#### Why arrival-gated reinforcement fails alone

The dossier's analysis is right that a late reinforcement does not *defend*. It is wrong that a
late reinforcement is worthless — and the reason is the neutral-surplus arithmetic the same
dossier documents. **A planet is at its weakest immediately after it changes hands**: the attacker
is left holding the surplus, not the original garrison. So a fleet arriving a few steps "too late"
lands on a freshly-captured, thinly-held planet and is very often a cheap **recapture**, not a
wasted slot.

In the shipped agent the `reinforce` decode is the *only* way to aim at a planet that is currently
ours, because `selectTargets` skips every planet we own. So the ungated reinforce path has been
quietly doing double duty — defending what can be saved *and* pre-committing a recapture for what
cannot. `reinforceGate` deletes the second job and provides nothing in its place, which is why it
costs 18 points.

#### Why it is free once the projection is on

With `projectDefence` on, `selectTargets` projects each planet forward to our arrival step and
skips it only `if (projOwner == who)` — *at arrival*. A planet of ours that is projected to **fall**
therefore has `projOwner != who` and becomes a legal target, priced at its correct post-capture
surplus garrison. The recapture job the gate removed comes back through the attack path, better
costed than it was before. That is a genuine mechanistic account of a +30-point interaction, and it
was derived from the two cells rather than fitted to them.

#### And the general lesson, which is worth more than either cell

`sizeFloor` worked because it fixed the **action encoding** — four of five gene values produced
defence-blind fleet sizes, a defect the search could not express its way out of. `reinforceGate`
fails because it **removes options the search can already evaluate**. Inside a rolling-horizon
search with a forward model, a "doomed" launch is not invisible: the rollout simulates it and the
search discards it if it is bad. A hand-coded veto only helps when it removes options the search
cannot price, and hurts whenever the search was pricing them correctly — including for reasons the
veto's author did not think of.

> **Heuristic gates that reason about the game are competing with the search. Estimator fixes that
> reason about the _state_ are helping it.** Necrozma is a one-ply agent, where a doomed launch
> really is wasted; the same gate ported into a search agent is a restriction, not a fix. That is
> the difference between defect (a) and defect (b) in this codebase, and it is not visible from
> the field analysis alone.

### 27.5 Pre-registration of the gate, written before either confirmation block finished

- **Candidate**: `Wolfe's Incineroar` = Masked Royal + `projectDefence = true`, and — only if the
  interaction in 27.4 replicates — `+ reinforceGate = true`. Both confirmation blocks were
  launched before this paragraph was written and neither had reported.
- **Primary**: >= 200 mirrored games versus `maskedRoyal()` at `fixed = 1200`, across two master
  seeds no screen has used, **each block individually Wilson-95%-significant**. Blocks: 880250 /
  880252 for the projection alone, 880251 / 880253 for the combination.
- **Transfer**: a positive block at `fixed = 2400`.
- **No regression**: gauntlet (currently a 100.0% sweep — and per the league's `mu - 3sigma`
  ranking and CoG 2025's average-win-rate fallback, **field-wide robustness is not tradeable**),
  qualifier (100%), `FastSimDiffTest`, and h2h versus Incineroar-Z at least as good as Masked
  Royal's own numbers.
- **Honest-null clause**: if either block's CI includes 50%, nothing is promoted, no
  `wolfesIncineroar()` factory is added, and the section is written up as a failed replication.
  Given the 26.5 calibration — a *provably* inert configuration scored 60% on a 20-game screen —
  a 58-62% screen reading is explicitly **not** treated as evidence of anything on its own.

### 27.6 `projectDefence` — confirmation block 1

`runExp h2h 50 "<MR,projectDef=true>" "<MR>"`, `fixed=1200` both sides, seed **880250** (virgin),
100 mirrored games.

| Block | seed | n | W-L | win rate vs Masked Royal | Wilson 95% CI | seat P1/P2 | SIG? |
|---|---|---|---|---|---|---|---|
| screen | 880240 | 60 | 35-25 | 58.3% | [45.7%, 69.9%] | 53%/63% | no |
| **confirmation 1** | **880250** | **100** | **61-39** | **61.0%** | **[51.2%, 70.0%]** | 58%/64% | **yes** |

It replicates and it *grew* slightly on the larger sample, which is the opposite of the usual
pattern in this notebook (`evalSquash` ran 85 -> 77.5 -> 64.2 as n grew). Both seats above 55%.

### 27.7 The candidate is decided: the projection ALONE

`runExp h2h 50 "<MR,projectDef=true,reinforceGate=true>" "<MR>"`, `fixed=1200`, seed **880251**
(virgin), 100 mirrored games.

| Candidate | seed | n | W-L | win rate vs MR | Wilson 95% CI | seat P1/P2 | SIG? |
|---|---|---|---|---|---|---|---|
| `projectDef` alone | 880250 | 100 | 61-39 | **61.0%** | [51.2%, 70.0%] | 58%/64% | yes |
| `projectDef` + `reinforceGate` | 880251 | 100 | 62-38 | **62.0%** | [52.2%, 70.9%] | 66%/58% | yes |

**One point apart on 100 games each — statistically indistinguishable.** The pre-registration in
27.5 admitted the combination "only if the interaction replicates". It replicated in *sign* and
delivered no measurable advantage, so the disciplined reading is that `reinforceGate` contributes
**nothing** on top of the projection.

The candidate is therefore **`projectDefence` alone**, and the reasoning is asymmetric-risk rather
than a coin flip on 1 point:

- `reinforceGate` is **significantly harmful on its own** (31.7%, 27.4). A component that is
  −18 points in isolation and 0 points in combination is carried entirely by an interaction with
  another change. If anything upstream of it ever moves, it becomes a live liability.
- It adds a second behavioural change to the diff for no measured gain, which makes any future
  regression harder to attribute.
- The league ranks on `mu - 3sigma` and CoG 2025 fell back to average win rate. Variance is priced
  in, and an unnecessary component with a known bad standalone effect is variance.

`reinforceGate` stays in the code as a measured, documented, defaulted-off parameter. It is not in
the shipped configuration.

### 27.8 THE GATE — `Wolfe's Incineroar` = Masked Royal + `projectDefence = true`

Run against the pre-registration in 27.5, which was written before any of these numbers existed.

#### (a) Primary: head to head versus Masked Royal — **PASSED**

`runExp h2h 50 "<MR,projectDef=true>" "<MR>"`, `fixed=1200` both sides.

| Block | seed | W-L-D | Wolfe's Incineroar win rate | Wilson 95% CI | seat P1 / P2 | CI excludes 50%? |
|---|---|---|---|---|---|---|
| 1 | 880250 | 61-39-0 | **61.0%** | [51.2%, 70.0%] | 58% / 64% | **yes** |
| 2 | 880252 | 62-38-0 | **62.0%** | [52.2%, 70.9%] | 62% / 62% | **yes** |
| **pooled** | — | **123-77-0** | **61.5%** | **[54.6%, 68.0%]** | — | **yes** |

**200 mirrored games across two master seeds no screen used, each block individually significant,
and all four seat readings between 58% and 64%.** The three readings run 58.3% (n=60) → 61.0%
(n=100) → 62.0% (n=100): unusually stable for this notebook, where the previous winner shrank on
every enlargement (85 → 77.5 → 64.2).

#### (b) Regime transfer — **PASSED (positive), though softer than the primary**

`runExp h2h 25 "<MR@2400,projectDef=true>" "<MR@2400>"`, `fixed=2400` both sides.

| Regime | rollouts/move | seed | W-L | win rate | Wilson 95% CI |
|---|---|---|---|---|---|
| working | 1200 | 880250+880252 | 123-77 | 61.5% | [54.6%, 68.0%] |
| double | 2400 | 880260 | 31-19 | **62.0%** | [48.2%, 74.1%] |

The pre-registered condition was "a positive block at `fixed = 2400`" and 62.0% meets it, but
stated honestly it is **not individually significant at n = 50** — the CI's lower edge sits just
below 50%. A second block is run below and pooled, because this is the one gate condition with a
soft margin and the notebook's own record says that is exactly where to spend games.

What it does say clearly is that the effect **does not decay with search depth**: 61.5% at 1200
and 62.0% at 2400 are the same number. Unlike `sizeFloor` and `evalSquash`, which both *grew* with
budget, this one is flat in budget — consistent with an estimator fix that corrects information
the search cannot derive for itself at any depth, rather than one that compensates for shallowness.

#### (c) Gauntlet — **PASSED, sweep held at 100%**

`runExp gauntlet2 10 "<WI>" "<MR>"`, matched interleaved run in one process, `fixed=1200`, seed
**880270**, 20 games per matchup per configuration.

| Opponent | Masked Royal | **Wolfe's Incineroar** |
|---|---|---|
| TitansHeuristic | 100.0% [83.9, 100.0] | **100.0%** [83.9, 100.0] |
| GalacticArmada | 95.0% [76.4, 99.1] | **100.0%** [83.9, 100.0] |
| PassivePuncher | 100.0% [83.9, 100.0] | **100.0%** [83.9, 100.0] |
| GreedyHeuristic | 100.0% [83.9, 100.0] | **100.0%** [83.9, 100.0] |
| **mean** | **98.8%** | **100.0%** |

160 matched games. The candidate sweeps; Masked Royal dropped one game to GalacticArmada in the
same run. Field-wide robustness is not traded away anywhere — which matters because the league
ranks on `mu - 3sigma` and CoG 2025 fell back to average win rate.

#### (d) Qualifier — **PASSED, 100%**

`runExp qual 25 "<WI>"`, `GameParams(numPlanets=20, maxTicks=1000)`, `fixed=1200`, seed 880280,
100 games (50 vs CarefulRandom at 100.0%, 50 vs GreedyHeuristic at 100.0%).

#### (e) Head to head versus the earlier lineage — **PASSED, and by a wide margin**

`runExp sweep 15 "<Z2>" "<MR>" "<WI>"`, both configurations against Incineroar-Z on the same seed
**880290**, 30 games per cell.

| Base | Masked Royal | **Wolfe's Incineroar** |
|---|---|---|
| Incineroar-Z | 21-9 = 70.0% [52.1%, 83.3%] | **29-1 = 96.7%** [83.3%, 99.4%] |

#### (f) Differential tests and reproduction — **PASSED**

- `./gradlew :app:test --rerun-tasks` — **BUILD SUCCESSFUL**, including `FastSimDiffTest`.
  `FastSim.step` was not touched at all this session.
- `runExp vsone 4 TitansHeuristic "<Z2>"` and `runExp h2h 6 "<Z2>" "<Incineroar>"` at `conc=1`,
  seed 990001: **8-0-0 seat 100%/100%** and **11-1-0 seat 100%/83%**, bit-identical to the
  pre-session jar, re-verified after both the section 26 and the section 27 edits.
  `torracat()`, `incineroar()`, `incineroarZ()` and `maskedRoyal()` all reproduce exactly.

#### (b, continued) Transfer, second block — **now significant, and pooled significant**

| Block | seed | W-L | win rate at `fixed=2400` | Wilson 95% CI | SIG? |
|---|---|---|---|---|---|
| 1 | 880260 | 31-19 | 62.0% | [48.2%, 74.1%] | no |
| 2 | 880261 | 33-17 | **66.0%** | [52.2%, 77.6%] | **yes** |
| **pooled** | — | **64-36** | **64.0%** | **[54.2%, 72.7%]** | **yes** |

**64.0% over 100 games at double the rollout budget**, against 61.5% at the working budget. The
effect is flat-to-slightly-growing in search depth.

#### (g) Cost — the projection is NOT free, and the honest test is cost-equalised

`runExp bench`, budget 150 ms, single thread. A wall-clock number, quoted for cost only:

| planets | Masked Royal rollouts/move | Wolfe's Incineroar rollouts/move | cost |
|---|---|---|---|
| 10 | 10522 | 10699 | +1.7% (noise) |
| 20 | 5904 | 5454 | **−7.6%** |
| 30 | 3043 | 2664 | **−12.5%** |

This is a **Phase 2 parameter** in the sense of section 0's methodology — it changes the cost of a
rollout — so comparing it at equal rollout counts hands it a free advantage, and section 0 says to
re-run it at equal simulated work. Taking the worst-case 30-planet penalty as the exchange rate,
the candidate is given **1050 rollouts against Masked Royal's 1200**: `runExp h2h 50
"<WI@1050>" "<MR@1200>"`, seed **880300** (virgin), 100 games. Result in the gate summary below.

Also recorded for the deployment session: at 30 planets the candidate's **worst warm move was
136.95 ms against a 127.5 ms internal deadline** (Masked Royal: 127.56 ms). The per-move deadline
is only checked between rollouts, and a projection-bearing rollout is more expensive, so the
check's granularity is coarser. At the league's 200 ms budget the deadline is 170 ms and a ~10 ms
overshoot lands at ~180 ms — inside the limit but with less margin than before. **This machine was
not quiet and the number is not a measurement; it is a flag.** It should be re-taken on an idle
box, and if it holds, `safetyFraction` is the lever.

### 27.9 Correctness first — the projection is differential-tested against the engine

A wrong sign in a projection does not crash. It silently makes the estimator **worse than the
naive one it replaces**, and every win rate above would still be a real measurement of a broken
thing. So the implementation is tested against the engine directly rather than trusted because it
was ported from a tested one.

`ours/VerifyRheaProjection.kt` (new, `./gradlew verifyRheaProjection`, adapted from
`ours/sparring/necrozma/VerifyProjection.kt`). It generates random league maps, churns each one
140 ticks with random legal launches on both sides so a realistic tangle of fleets is in the air,
and then for every legal `(source, target)` pair asks `RheaAgent.probeNeedToTake` — which mirrors
`selectTargets` exactly — for `need`, and checks two directions:

- **sufficiency**: launching exactly `need` must take the planet;
- **threshold**: **binary-search the engine's own smallest capturing fleet to 60 bits** and compare
  it to the projected defence. This is the sharp direction — one tick of error in the arrival step,
  one missed or extra growth tick, or a same-step netting resolved sequentially instead of
  simultaneously all move the threshold and break it.

```
--- RheaAgent.projectDefence in-flight defence projection, differential test vs FastSim ---
(source,target) pairs checked : 55
  of which the target had in-flight traffic: 31
`need` was NOT enough to capture          : 0
projected defence off the engine threshold by > 1e-06: 0
worst |projectedDefence - engineThreshold|  : 2.096e-13 ships
RESULT: EXACT (green)
```

**Exact to 2.096e-13 ships** — the residual is the projection computing growth as one multiply
against the engine's `ticks` separate additions, nine orders of magnitude below the `+1.0` capture
margin. It matches the independently-measured figure from the Necrozma workstream to the digit,
which is what two correct implementations of the same arithmetic should do.

**The test earned its keep on the first run.** It failed, on one pair of 56, with
`projectedDefence = -1.937` — a *negative* defence. The agent was right and the probe was wrong:
`projOther` is signed against us, so our own fleets landing on the **same step** make it negative,
and `selectTargets` already skips such a planet (`if (defence + 1.0 <= 0.0) continue`) because our
simultaneous arrival already covers it — it is not a capture target. The probe omitted that final
guard, and the harness's binary search is degenerate on a negative `need`, which is why the error
came out as exactly `1.000` = the margin rather than as a rounding artifact. Probe corrected to
mirror the agent; agent behaviour unchanged. **A green run that was green on the first attempt
would have been the thing to distrust.**

### 27.10 Cost equalisation — the wall-clock question, measured rather than assumed

The league runs on a **clock**, not a rollout count, so a fix that costs rollouts must be shown to
survive paying for them. Paired back-to-back `runExp bench` runs at 20 planets, budget 150 ms:

| run | Masked Royal rollouts/ms | Wolfe's Incineroar rollouts/ms | ratio |
|---|---|---|---|
| 1 | 46.3 | 42.8 | −7.6% |
| 2 | 50.6 | 45.0 | −11.1% |
| 3 | 52.0 | 46.3 | −11.0% |
| 30 planets | 23.9 | 20.9 | **−12.5%** |

**~10% at 20 planets, 12.5% at 30 — not the 3x that a one-ply agent pays.** The reason is
structural: the projection runs only in the *decode* (at most `horizon` = 42 times per rollout),
while the rollout's cost is dominated by 202 `FastSim.step` calls, which are untouched.

The cost-equalised head to head, using the **worst-case** 30-planet exchange rate — the candidate
gets 1050 rollouts against Masked Royal's 1200:

`runExp h2h 50 "<WI@1050>" "<MR@1200>"`, seed **880300** (virgin), 100 mirrored games.

| Comparison | W-L | win rate | Wilson 95% CI | SIG? |
|---|---|---|---|---|
| equal rollouts (1200 v 1200) | 123-77 | 61.5% | [54.6%, 68.0%] | yes |
| **cost-equalised (1050 v 1200)** | **68-32** | **68.0%** | **[58.3%, 76.3%]** | **yes** |

**It survives the handicap comfortably** — the reading is if anything higher, which is seed
variation rather than a real gain, but the direction settles the question. The 12.5% of search the
projection costs is worth far less than the accuracy it buys, which is what 27.8(b) predicted:
the effect is flat in rollout budget (61.5% at 1200, 64.0% at 2400), so trading a tenth of the
budget for it is close to free.

### 27.11 Gate summary — **`Wolfe's Incineroar` earns the name**

| Gate condition (pre-registered in 27.5) | Required | Delivered | verdict |
|---|---|---|---|
| h2h vs Masked Royal | CI excludes 50%, n >= 200, two virgin seeds, **each individually significant** | **61.5% [54.6%, 68.0%] over 200 games**; blocks 61.0% and 62.0%, both significant | **PASS** |
| regime transfer | a positive block at `fixed=2400` | **64.0% [54.2%, 72.7%]** over 100 games; block 2 individually significant | **PASS** |
| **cost equalisation** (added mid-session) | survive the measured rollout cost | **68.0% [58.3%, 76.3%]** at a 12.5% rollout handicap | **PASS** |
| **estimator correctness** (added mid-session) | exact against the engine | **0 failures / 55 pairs, worst error 2.1e-13 ships** | **PASS** |
| gauntlet | no regression from the 100% sweep | **100.0% vs 98.8%**, all four matchups, 160 matched games | **PASS** |
| qualifier | ~100% | **100.0%** | **PASS** |
| differential tests | green | green, and `step()` untouched | **PASS** |
| vs Incineroar-Z | at least Masked Royal's number | **96.7%** against Masked Royal's 70.0% on the same seed | **PASS** |
| earlier factories reproduce | bit-exact | bit-exact, re-verified after every edit | **PASS** |

`RheaAgent.wolfesIncineroar(timeBudgetMillis)` is added. **`ours/server/ServerMain.kt` currently
serves `maskedRoyal` and was deliberately not edited — it is outside this session's file boundary.
The deployment is a one-line factory swap.**

Two caveats to carry into that swap, both stated because they are the parts with the least
evidence behind them:

1. **The worst warm move at 30 planets was 136.95 ms against a 127.5 ms internal deadline**
   (Masked Royal: 127.56 ms), on a machine that was not quiet. The deadline is only checked
   between rollouts and the projection makes a rollout coarser. Re-take it on an idle box; if it
   holds, `safetyFraction` is the lever, and the league's 200 ms budget leaves room.
2. **The gauntlet is a regression floor, not an instrument.** The Necrozma workstream measured a
   22-point peer-level change registering as *exactly zero* against the sparring field (137-3 both
   ways). A 100% sweep here means nothing broke; it is not evidence of strength.

## 28. Summary, and the honest ledger

### What shipped

**Wolfe's Incineroar = Masked Royal + `projectDefence = true`.** A target's defence stops being an
extrapolation of its current garrison and becomes an exact projection to the step our fleet
actually lands on. **61.5%** over 200 mirrored games, two virgin seeds each individually
significant, **68.0%** when it pays for its own cost, and exact to 2.1e-13 ships against the
engine.

It is the fourth structural change in five sessions and the fourth of four to gate. **No
hyper-parameter sweep has ever gated in this notebook, and section 26 is now the most expensive
demonstration of that fact.**

### The three things that were actually learned

1. **The elimination bonus is not a hyper-parameter — it is a tie-break, and the session's brief
   was malformed.** `MAX |rollout value ex elim| = 1688` over 21,734 committed rollouts against a
   term of 100,000 (26.4). The comparator is three disjoint tiers, so *any* magnitude above ~4000
   induces the identical ordering. `elimBonus=20000` was demonstrated to be the identity function
   up to double-precision rounding — same 30 winners, same extremal statistics to the last
   decimal, one game in thirty diverging because adding 1e5 to a delta sum destroys the low-order
   bits that break ties (26.6). Nine screen cells, nine nulls.
2. **Section 24.8's causal story was wrong, and one command showed it.** That section attributed
   Masked Royal's win to the squash "letting the ±100000 elimination term dominate". Delete the
   term from both sides and the squash still wins **62.5%, significant** (26.7). The elimination
   statistics it cited were a consequence of playing better, not the cause. The lesson of 24.2 was
   *check the magnitude, not just the sign*; the lesson of 26.7 is the adjacent one — **check the
   counterfactual, not just the correlation**, and both cost one run.
3. **Heuristic gates compete with the search; estimator fixes help it.** `reinforceGate` — refusing
   reinforcements that cannot land in time — is a correct piece of reasoning and costs **18 points**
   (31.7%, 27.4). `projectDefence` — telling the search the truth about a target — is worth 20.
   The difference is that a rolling-horizon search *simulates* a doomed launch and discards it,
   so vetoing it only removes options, including the ones the veto's author did not think of (a
   "late" reinforcement lands on a freshly-captured, thinly-held planet and is very often a cheap
   recapture). `sizeFloor` worked because it fixed the action *encoding*, not because it was a
   veto. **Port an estimator from a one-ply agent; do not port its gates.**

### Negative and null results — the honest list

| Candidate | Best reading | Verdict |
|---|---|---|
| `elimBonus` = 2000 / 5000 / 20000 / 500000 | 55.0% / 40.0% / 60.0% / 55.0% | **dead, and provably so** above ~4000: the identity function (26.6) |
| `elimDisc` — discount the elimination term | 45.0% | null |
| `elimSq` — elimination inside the tanh | 35.0% / 55.0% | null |
| `elimSpeedW` = 1000 / 3000 / 10000 — blend position and speed within the winning tier | 53.3% / 55.0% / 48.3% (n=60 each) | null. The last unexplored region of the design space |
| `elimOn=false` — delete the term entirely | 60.0% (n=20) → 40.0% (n=60); **pooled 45.0%** [34.6%, 55.9%] | null. Mildly worth keeping; nowhere near load-bearing |
| `reinforceGate` — arrival-gated reinforcement | **31.7%** [21.3%, 44.2%] | **SIGNIFICANTLY WORSE.** Free in combination with the projection (62.0% vs 61.0%), so not shipped |

### The calibration line, which is worth more than most of the cells

Three `elimBonus` cells were **provably inert** — they cannot change a single decision — and they
scored **40.0%, 55.0% and 60.0%** on 20-game screens. That is a direct measurement of this
notebook's screen noise against a known-zero effect, and it says a 20-game cell reading 60% is
indistinguishable from a cell that does nothing at all. Read section 24.6's `squash` map, and every
promoted 20-game screen in this notebook, in that light. Section 24.1 put the replication rate of
promoted screens at one in five; this is the same fact from the other side.

### What was NOT done, and why

- **`ours/server/ServerMain.kt` still serves `maskedRoyal`.** Outside the session's file boundary;
  the swap to `wolfesIncineroar` is one line.
- **The seat-clock / anytime-deadline work was not started.** It is wall-clock work that needs a
  quiet machine and a long websocket session to gate its *safety*, and the machine was neither
  quiet nor free this session. The 136.95 ms observation in 27.11 is the first thing that work
  should look at, since it points the same direction.
- **Necrozma was not added to the gate's opponent pool.** It is reportedly the strongest
  non-lineage agent available (dead even with Masked Royal at equal rollouts) and would be a
  better instrument than the saturated sparring field. Cheap to wire in; worth doing next session.
- **Leaks (c) and (d) from the dossier** — union source selection, launch-slot pricing — were not
  reached.

### The one thing I would tell the next person

**Before you sweep a term, check whether it is still a number.** The elimination bonus looked like
the biggest lever in the value function because it was the biggest *number* in it. It was 59x
larger than everything it was added to, which does not make it a strong term — it makes it a
comparator that has stopped responding to its own magnitude. One 20-minute instrumented run
(`MAX |value ex elim|`) said so before any of the nine screen cells were needed, and the three
cells that were provably inert then measured the noise floor for free.

And the corollary, from 26.7: **when a section explains why a change won, check that it ran the
ablation.** 24.8's story was inferred from statistics gathered in the same run that produced the
effect. Deleting the term took one command and reversed the conclusion.

---

# EXPERIMENTS — Wolfe's Incineroar → "PerishSong" (the reserve-weapon session)

**Status of this session's product.** Whatever comes out of it is **HELD UNSUBMITTED** by
instruction. `wolfesIncineroar` is #1 in the world at mu = 38.13; PerishSong exists as a
counter-punch to be deployed only if the crown is threatened before the Aug 30 deadline. That
changes nothing about the measurement standard and one thing about the writing: the "should this
ever ship" question is answered explicitly at the end, including the ways it could be worse than
the champion in directions these instruments cannot see.

## 29. MEASUREMENT ENVIRONMENT (session 6) — read before trusting any wall-clock number

Same discipline as sessions 3-5. The host is the same shared 11-core desktop; load average sat
between 3 and 9 during these runs. **Every comparative measurement in this section is run in
`fixed=` rollout mode**, so both sides perform exactly the stated number of rollouts per move and
the result is a statement about search *quality*, bit-for-bit independent of machine load. Any
wall-clock number is capacity planning only, and is labelled as such where it appears.

Working regime: `fixed = 1200` rollouts per move for both sides, `fixed = 2400` transfer check on
anything promoted.

`WI` throughout means the shipped champion, `RheaAgent.wolfesIncineroar`:

```
fixed=1200,horizon=42,reinforce=true,opp=none,warmup=true,firstMove=0.6,sizeFloor=true,discount=0.93,squash=1000,projectDef=true
```

`MR` is `maskedRoyal` (the same without `projectDef`), `Z2` is `incineroarZ` (the same without
`squash` either).

Seeds used by this session, none of which appears anywhere earlier in this notebook or in
NECROZMA.md: `881001`, `881002`, `881003`, `881010`-`881090`. The forensic self-play run
deliberately re-uses **`880110`** — section 24.2's seed — so that the decomposition is directly
comparable to the numbers printed there for Incineroar-Z.

Frozen jar snapshots as usual (`expsnap/exp15.jar`, `expsnap/exp16.jar`, driven by
`expsnap/run.sh`), so recompiling source during a long run cannot swap bytecode under a live JVM.

### 29.0 Reproduction guard, taken before and after every change in this section

`runExp vsone 4 TitansHeuristic "<Z2>"` and `runExp h2h 6 "<Z2>" "<Incineroar>"`, both at
`conc=1`, seed **990001**:

| command | notebook baseline | **exp15 (this session, before any behaviour change)** |
|---|---|---|
| `vsone 4 TitansHeuristic <Z2>` | 8-0-0, seat 100%/100% | **8-0-0, seat 100%/100%** |
| `h2h 6 <Z2> <Incineroar>` | 11-1-0, seat 100%/83% | **11-1-0, seat 100%/83%** |

Bit-identical. `FastSim.step` is not touched at all this session; every new parameter defaults to
the old behaviour and the default path is the literal statement that was there before.

## 30. FORENSICS — the champion's first own session, and it finds two things

The brief for this session ranked a fresh forensics pass **above** the three feature leads,
on the grounds that every previous session's champion had a hidden defect found by exactly this
instrument and `wolfesIncineroar` has never had its own pass. That ranking was correct: the pass
produced one result that reframes the whole session and one that kills a lead outright.

### 30.1 The value decomposition, against section 24.2's numbers on the same seed

`runExp evaltrace 15 "<WI>" self plan`, `fixed=1200`, seed **880110** (24.2's seed), 30 mirrored
self-play games, tracing the **one rollout per move that the search actually committed to**:
23,077 moves, 23,077 traced rollouts, 433,425 evaluation points.

| component of the committed plan's value | Incineroar-Z (24.2) | **Wolfe's Incineroar** |
|---|---:|---:|
| CONQUEST share of \|value\| moved | 90.03% | **89.82%** |
| MATERIAL share of \|value\| moved | 9.97% | **10.18%** |
| conquest share of NET value | 102.2% | **96.1%** |
| THEIR ships killed — attrition proper | 1.05% | **1.44%** |
| value per rollout | 785.2 | **872.4** |
| mean \|e\| (evaluation LEVEL, unsquashed) | 1609 | **1331** |
| MAX \|rollout value ex elim\| | 1688 (26.4) | **1723.6** |

**Nothing here is a defect.** The objective is made of the same things it was made of two
sessions ago, in the same proportions, and section 26.4's commensurability finding still holds
exactly: the elimination term is 58x the largest value any rollout attains without it, so it is
still a lexicographic tie-break rather than a weighted term. The one movement worth naming is
`mean |e|` falling from 1609 to 1331 — the squash's target quantity moving towards the squash's
scale, which is what a correctly-priced objective should do.

Two behavioural statistics that are **not** neutral, and are the reason this run was worth its
half hour:

| statistic | Incineroar-Z (24.2/24.8) | Masked Royal (24.8) | **Wolfe's Incineroar** |
|---|---:|---:|---:|
| committed plans that eliminate the opponent | 11.1% | **23.3%** | **16.7%** |
| committed plans that get us eliminated | 5.4% | 2.7% | **2.8%** |
| self-play game length, mean | 630 | — | **769** |

The champion **eliminates in its plans less often than Masked Royal did** (16.7% against 23.3%)
and its self-play games run **22% longer** (769 ticks against 630), while keeping Masked Royal's
low self-elimination rate. That is not obviously a defect — a more accurate defence estimator
should decline attacks that Masked Royal would have launched and lost, and both sides of a
self-play game got the same upgrade, so a longer game is the expected signature of two harder
targets. It is recorded because it is the one place where the champion moved *away* from the
statistic that section 24.8 (wrongly, per 26.7) claimed was the mechanism, and because it is the
only lead in this decomposition that the session did not have the games to chase.

### 30.2 The lead that dies: **we are not slot-locked any more**

New instrument this session (`ValueTrace`, launch-slot block, off in every match): at every
evaluation point of every traced rollout, how many of our planets are locked by a transporter in
flight, how many remaining flight ticks we are holding, and how often we have **no** free planet
at all.

```
LAUNCH SLOTS (per evaluation point inside the traced rollouts):
  our locked planets = 6.06 of 14.67 owned (41.3%);  theirs = 1.69 of 8.76 (19.3%)
  mean remaining flight ticks held by us = 278.22;  points with NO free planet of ours = 5.62%
```

**Read the last number.** Section 16.6 measured this agent's ancestor **slot-locked on 72.7% of
ticks**, and that figure is the entire evidential basis for dossier leak (d) — "the launch slot is
the scarce resource and `evaluate` charges nothing for it" (NECROZMA.md 7.1(d)). Inside Wolfe's
Incineroar's own committed plans, the fraction of decision points at which **no launch was
possible at all** is **5.62%**.

The `41.3% of our planets are locked` figure is real and the `19.3%` for the opponent is an
artifact — `oppModel = "none"` means the simulated opponent never launches, so its lock rate is
just the root state's fleets decaying away. The asymmetry is not evidence of anything. The
5.62% is the number that matters, and it is measured inside the plans the search commits to.

This is section 26's lesson arriving a second time from a different direction: **before you price
a resource, check that it is still scarce.** `sizeFloor` (session 3) cancels a launch it cannot
afford instead of making it, and it changed the launch profile so completely that the constraint
16.6 measured has largely dissolved. Leak (d) was written against a measurement taken two
structural changes ago.

The lead is **not** abandoned on this alone — 30.4 measures the same quantity in real games
against a real opponent, where the rollout's null opponent model cannot flatter it, and the screen
in section 31 is run regardless, because "the objective does not price a resource we are short of
5.6% of the time" is a prediction of a null, not a proof of one.

### 30.3 REAL-GAME forensics — the same quantities measured where the opponent actually plays

`runExp forensics 12 "<WI>" results/session6/f5_wi.tsv self "necro:fixed=1200"`, seed **881003**,
48 games (24 self-play, 24 versus NecrozmaAgent). This is `ours.harness.ForensicRunner`'s per-game
`ActionStats`, i.e. the same instrument that produced section 16's numbers, so these are directly
comparable to 16.2/16.6 rather than to 30.2's rollout-internal figures.

| statistic | 16.2/16.6, **Incineroar** | **Wolfe's Incineroar** vs self | **Wolfe's Incineroar** vs Necrozma | NecrozmaAgent (same games) |
|---|---:|---:|---:|---:|
| ticks with **no** free transporter (slot-locked) | **72.7%** | **43.1%** | **41.5%** | 18.3% |
| ticks with a free source | — | 56.9% | 58.5% | 81.7% |
| ...of which we launched | — | 19.0% | 19.7% | 16.2% |
| ...of which we chose **do-nothing anyway** | — | **37.8%** | **38.8%** | 65.6% |
| offensive fleets **REPELLED** on arrival | **48-51%** | 37.8% | **40.9%** | **24.3%** |
| offensive ships lost on arrival | — | 28.9% | **30.4%** | 22.9% |
| launches aimed at one of our own planets (reinforce) | — | 45.4% | 40.3% | 56.5% |
| mean fleet size | 5.1 | 5.76 | 6.09 | 6.30 |

Three findings, and they do not all point the same way.

**(a) The slot-lock figure is 41.5%, not 72.7% and not 30.2's 5.62%.** Both of the other two
numbers are wrong for stateable reasons. 16.6's 72.7% was measured on **Incineroar**, before
`sizeFloor` began cancelling launches the source cannot afford — the champion launches on 19.7% of
ticks where its ancestor launched on far more. 30.2's 5.62% is a rollout-internal figure and the
rollout's opponent model is `none`, so the simulated opponent never captures anything from us and
we hold more planets inside a rollout than we ever do in a game. **The real-game figure is the one
to use, and it says the slot is a genuine constraint but a much softer one than the dossier
assumed.**

**(b) And the constraint is not binding, which is the finding that actually matters.** On **58.5%**
of ticks the champion **has** a free transporter, and on **38.8%** of all ticks — two thirds of
every opportunity it gets — it looks at that free transporter and plays do-nothing. An agent that
was short of launch slots would not decline two out of every three launches it could make. Pricing
a resource the agent is already voluntarily leaving on the table is very unlikely to change a
decision in the direction the dossier intended; if anything it makes the agent decline more.
Leak (d)'s premise is **measured false in the state the champion actually plays**, and section 31
screens it anyway only because a prediction is not a measurement.

**(c) The real asymmetry is on arrival, and it is 16.6 points wide.** Against NecrozmaAgent,
**40.9% of our offensive fleets are repelled and only 24.3% of theirs are.** They attack less
(1,454 offensive arrivals to our 2,047), reinforce more (56.5% of launches to our 40.3%), and win
three quarters of what they do send against our three fifths. We lose **30.4% of every offensive
ship we put in the air**; they lose 22.9%.

That is a defect-shaped observation and it has a candidate mechanism sitting in the code. Necrozma
sizes every attack **relative to what the target needs**, with cushions built into the alphabet
(`need`, `need + 2`, `need x 1.25 + 1`, `need + half the surplus`, `everything`). The champion's
alphabet is `FRACS` — four fractions **of the source** plus one "just enough" — with `sizeFloor`
raising anything below the requirement up to exactly `need`. So a large share of our launches are
sized at *exactly* the projected requirement plus one ship, and `oppModel = "none"` means the
search cannot see the two ships the defender adds after we commit.

`fracSet = "aware"` — the target-relative alphabet — is **already implemented** (section 21's
backlog) and was screened at **45.8% over 24 games** (2109) and dropped as flat. That screen was
run on Incineroar-Z: **before the squash, and before the projection made `need` exact.** Per this
notebook's own calibration line (section 28: three *provably inert* cells scored 40%, 55% and 60%
on 20-game screens), a 24-game 45.8% reading is not evidence of anything. Re-screening it on top
of `projectDefence`, where `need` is exact to 2.1e-13 ships, is a different experiment. Section 31
runs it, together with `attackMargin`, which is the same hypothesis expressed as a constant.

### 30.4 The new instrument: NecrozmaAgent joins the opponent pool, and the champion's baseline

Section 28 left this as the top piece of unfinished business: the sparring gauntlet is a
saturated regression floor (a 22-point peer-level change registers as *exactly zero* against it,
NECROZMA.md 7.1b), and NecrozmaAgent is the only non-lineage agent with any resolving power left.
`ours/RunExp.kt` gains a `necro:<k=v,...>` opponent spec that mirrors
`ours/sparring/necrozma/RunNecro.kt`'s factory exactly — same defaults, same seeding scheme — so a
number taken here is comparable to one in NECROZMA.md. **Nothing under `ours/sparring/necrozma/`
was modified.**

`runExp vsx / vsxsweep`, `fixed=1200` both sides, three virgin seeds:

| Configuration | seed | n | W-L | win rate vs NecrozmaAgent | Wilson 95% CI |
|---|---|---|---|---|---|
| **Wolfe's Incineroar** | 881001 | 50 | 21-29 | 42.0% | [29.4%, 55.8%] |
| **Wolfe's Incineroar** | 881002 | 50 | 26-24 | 52.0% | [38.5%, 65.2%] |
| **Wolfe's Incineroar** | 881003 | 24 | 16-8 | 66.7% | [46.7%, 82.0%] |
| **Wolfe's Incineroar, POOLED** | — | **124** | **63-61** | **50.8%** | **[42.2%, 59.4%]** |
| Masked Royal (matched, same seed as the 881002 block) | 881002 | 50 | 15-35 | **30.0%** | [19.1%, 43.8%] |
| Incineroar-Z (matched, same seed and run) | 881002 | 50 | 11-39 | **22.0%** | [12.8%, 35.2%] |

The three matched cells are the whole lineage measured against one external opponent in one
interleaved run: **22.0% → 30.0% → 52.0%** for Incineroar-Z → Masked Royal → Wolfe's Incineroar,
150 games, seed 881002. The ordering is monotone, it matches the order the lineage's own mirror
gates put them in, and **none of it comes from a mirror match against a configuration we control.**
This is the first external confirmation the notebook has ever had that its last two promotions are
real improvements rather than artefacts of self-play.

Two things to take from this, one reassuring and one not.

**The champion is dead even with the strongest external agent in the building** — 63-61 over 124
games, CI comfortably spanning 50%. That is the no-regression floor any candidate has to hold.

**And the matched Masked Royal block is an external replication of `projectDefence`.** On the same
seed, against the same opponent, the champion scores 52.0% where its immediate ancestor scores
30.0%: **+22 points**, from an opponent that is not in our lineage and did not exist when the
change was designed. That figure agrees to the point with NECROZMA.md 5.7's independently measured
+22, and it is the first evidence for `projectDefence` that does not come from a mirror match
against a configuration we control. It also disposes of a scare the first block raised on its own:
42.0% at n = 50 looked like the champion might be *worse* than Masked Royal against a projecting
opponent, and the matched control says the opposite by a wide margin.

For the record, the first block's 42.0% and the pooled 50.8% are the honest reading of a small
sample moving: this notebook's own history (24.1) puts the replication rate of single-block screen
readings at one in five, and 30.4 is the fourth time a first block has been contradicted by its
own continuation.

## 31. The screens — five leads, one grid, and a calibration cell

Every candidate is a new constructor parameter defaulting to the old behaviour, so `torracat()`,
`incineroar()`, `incineroarZ()`, `maskedRoyal()` and `wolfesIncineroar()` are all untouched.
Verified after the edits: `runExp vsone 4 TitansHeuristic "<Z2>"` and
`runExp h2h 6 "<Z2>" "<Incineroar>"` at `conc=1`, seed 990001, give **8-0-0 seat 100%/100%** and
**11-1-0 seat 100%/83%** — bit-identical, on both the pre-change snapshot (`exp15.jar`) and the
post-change one (`exp16.jar`). `FastSimDiffTest` is green and `FastSim.step` was not touched.

What is being screened, and what the code actually does:

| Parameter | Lead | Mechanism |
|---|---|---|
| `slotW` (+ `slotMode`) | dossier leak (d), 30.2/30.3 | `e -= slotW x (our locked planets − theirs)` **inside** the squash. In `count` mode the flight *duration* is priced for free by the discount: the launch is charged at weight `w_launch` and refunded on arrival at `w_arrive < w_launch`. In `time` mode the charge is `tRemain + 1` units, i.e. the whole expected lock-up up front. |
| `evac` (+ `evacMode`) | dossier leak, 7.3(4) | a decode option that empties a planet **projected to fall** into the best reachable planet of ours that is **not** projected to fall. Uses the `projectDefence` machinery; no opponent model. `fallback` keeps the gene alphabet the same size; `symbol` gives it its own target value. |
| `reinforceSize` | 27.4's unfinished business | the **estimator half** of `reinforceGate` with the **veto half deleted**. Nothing is refused; the fleet is sized at the exact projected deficit at the step the planet actually falls, or — if we land after the flip — at the post-capture surplus we have to beat, i.e. correctly priced as the recapture it is. |
| `fracSet=aware` | 30.3(c) | the target-relative size alphabet (`need`, `need+2`, `need x 1.25 + 1`, `need + half the surplus`, everything). Screened flat at n=24 in section 23 — *before* the projection made `need` exact. |
| `atkMargin` | 30.3(c) | the same hypothesis as a constant: send `need + 1 + margin`. |

`runExp sweep 30 "<WI>" ...`, `fixed=1200` both sides, **60 games per cell**, on two virgin seeds
(**881010** for the slot/evac/reinforce grid, **881011** for the arrival-survival grid). Sixty
rather than the notebook's traditional twenty, deliberately: section 28's calibration line
measured three *provably inert* cells at 40.0%, 55.0% and 60.0% on 20-game screens, so a 20-game
cell in this notebook has no resolving power at all and running one is a waste of the machine.

The first cell of the 881010 grid is `<WI>` against itself — the same configuration under a
different factory label, therefore a different agent-seed stream. It is the instrument
calibration and it should land on 50%.

### 31.0 Do the new decode options ever actually fire?

Section 27.9's lesson was that a clean result you did not verify is the one to distrust. A decode
option that never fires produces a null that says nothing about the option, so the counters are
taken first. `runExp evaltrace 3 "<WI,evac=true,reinforceSize=true>" self plan`, seed 881090,
6 games, counting every call inside every rollout:

```
DECODE FIRING COUNTS -- evac: considered=9,452,456 fired=241,247 (2.55%);
                        reinforceSize: fired=17,628,074 of which late/recapture=10,727,581 (60.9%)
```

Both fire, so both nulls below are measurements of the mechanism rather than of dead code. And the
second number is a **result in its own right, independent of any win rate**:

> **60.9% of all reinforce decodes are launches that arrive *after* the planet has already
> flipped.** The majority of what the "reinforce" gene does is not defence at all — it is
> recapture.

That is section 27.4's mechanism confirmed by direct count rather than inferred from two win
rates. It is also the quantitative explanation of why `reinforceGate` cost 18 points: the veto
deleted **three fifths** of everything the reinforce path was doing and replaced it with nothing.

## 32. Anytime-clock robustness (safety work, inert in every measurement above)

Section 28 listed this as not started, and 27.11 gave it its first concrete symptom: the
champion's **worst warm move at 30 planets was 136.95 ms against a 127.5 ms internal deadline**.
Two independent defects sit behind that number and neither had been addressed.

**1. The soft deadline is only tested between rollouts.** `Worker.searchUntil` checks
`System.nanoTime() < deadline` once per rollout, and a rollout is 202 `FastSim.step` calls plus,
since Wolfe's Incineroar, a projection in every decode. The granularity of the check is a whole
rollout, so the deadline is a *floor* on the stopping time, not a ceiling.

**2. The budget is assumed, not measured.** `budgetMs` is a constant chosen from
`intel.md`, scaled by `safetyFraction = 0.85`, and never compared against what the move actually
cost. A host slower than the constants assumed produces the same overshoot on every move of every
game, forever.

`anytime = true` (new, default off) fixes both:

- a **hard ceiling** at `anytimeCapFraction x budgetMs` (0.95 by default, leaving the last 5% of
  the budget for the return trip) is checked at every evaluation point *inside* a rollout — about
  21 checks per rollout, which is roughly 1% of a rollout's cost. A rollout that crosses it
  returns `-Double.MAX_VALUE`, so it can never be adopted as the incumbent, and the search then
  exits on its own because the soft deadline is necessarily already past. The first scored rollout
  of a move is exempt (`canAbort`), so a move always has a validly scored plan to play;
- the observed overshoot is fed into an **EWMA** (alpha = 1/4) and subtracted from the next move's
  span, floored at a quarter of nominal. A host that is slower than assumed pulls its own deadline
  in within a few moves instead of timing out repeatedly.

**This parameter is inert in every strength measurement in this notebook.** `anytimeOn` is
`anytime && fixedRollouts <= 0`, and every experiment here runs `fixed = 1200` or `fixed = 2400`,
which ignores the clock entirely. It therefore cannot have contributed to, or contaminated, any
win rate recorded in sections 30-31.

`ours/server/AnytimeServedAgent.kt` (new) is a served wrapper identical to `buildLeagueAgent()`
except for the two anytime arguments, so the websocket session test can measure the same agent
with and without the clock change. **`ours/server/ServerMain.kt` was not edited** — it is outside
this session's file boundary, and it already serves `wolfesIncineroar`.

### 31.1 The grid on seed 881010 — the dossier's two remaining leaks, and a third of my own

`runExp sweep 30 "<WI>" ...`, `fixed=1200` both sides, seed **881010** (virgin), 60 games/cell.
Win rate is the variant's.

| Cell | what it does | W-L | Win rate vs WI | Wilson 95% CI | verdict |
|---|---|---|---|---|---|
| **`<WI>` mirrored against itself** | **instrument calibration** | **27-33** | **45.0%** | **[33.1%, 57.5%]** | **the seed's baseline** |
| `reinforceSize=true` | leak (b)'s **estimator** with the veto deleted | 28-32 | 46.7% | [34.6%, 59.1%] | flat |
| `evac=true` | evacuation, riding on the reinforce symbol | 28-32 | 46.7% | [34.6%, 59.1%] | flat |
| `evac=true,evacMode=symbol` | evacuation with its own gene value | 26-34 | 43.3% | [31.6%, 55.9%] | flat |

**Every cell on this seed, including the one that is provably a null by construction, lands
between 43.3% and 46.7%.** The mirror is the control and the three treatments are inside a
3.4-point band around it. There is no effect here of any size this instrument can see.

Two of those nulls are worth stating positively because they close leads rather than merely
failing to open them.

**`reinforceSize` closes 27.4's unfinished business.** Section 27.4 argued that `reinforceGate`'s
−18 points came from the *veto* and said nothing about the *sizing*, and this notebook's stated
general lesson is "port estimators, not gates". So the estimator was ported without the gate, and
it is worth **+1.7 points against the mirror on the same 60 maps** — i.e. nothing. The reinforce
path's crude untimed formula is not costing us anything measurable. Combined with 31.0's count —
60.9% of reinforce decodes are launches arriving *after* the flip — the picture is complete and
consistent: the reinforce gene is mostly a recapture generator, its sizing barely matters because
the search re-prices the launch in the rollout anyway, and the only thing that ever mattered about
`reinforceGate` was that it deleted three fifths of the options.

**Evacuation is a null in both encodings**, and it fires often enough for that to mean something
(2.55% of the times it is considered, 241,247 firings in six traced games). The mechanism is
sound and the arithmetic behind it is real — an ownership flip does hand the attacker the surplus
— but a rolling-horizon search with a forward model *already simulates* the planet falling and
already prices the ships on it. Adding an explicit "bank the garrison" option gives the search a
shortcut to a plan it could already express through the ordinary attack and reinforce genes. This
is the same shape as the `reinforceGate` lesson from the other side: **the search does not need to
be told about a consequence it simulates.**

### 31.2 The grid on seed 881011 — arrival survival, and the only cell in this session that separates

`runExp sweep 30 "<WI>" ...`, `fixed=1200` both sides, seed **881011** (virgin), 60 games/cell.

| Cell | what it does | W-L | Win rate vs WI | Wilson 95% CI | verdict |
|---|---|---|---|---|---|
| **`<WI>` mirrored against itself** | **instrument calibration** | **27-33** | **45.0%** | **[33.1%, 57.5%]** | **the seed's baseline** |
| `fracSet=aware` | target-relative size alphabet | 34-26 | 56.7% | [44.1%, 68.4%] | positive, ns |
| `atkMargin=2` | send `need + 1 + 2` | 33-27 | 55.0% | [42.5%, 66.9%] | positive, ns |
| `atkMargin=4` | send `need + 1 + 4` | 35-25 | 58.3% | [45.7%, 69.9%] | positive, ns |
| **`fracSet=aware,atkMargin=2`** | both | **38-22** | **63.3%** *SIG* | **[50.7%, 74.4%]** | **the only cell in this session whose CI excludes 50%** |

### 31.3 The calibration, which is the most useful number in section 31

Both mirror cells — different seeds, different maps, sixty games each, a configuration that is
**provably identical to its opponent** — returned **exactly 27-33 = 45.0%**.

| mirror block | seed | W-L | win rate | Wilson 95% CI |
|---|---|---|---|---|
| A | 881010 | 27-33 | 45.0% | [33.1%, 57.5%] |
| B | 881011 | 27-33 | 45.0% | [33.1%, 57.5%] |
| **pooled** | — | **54-66** | **45.0%** | **[36.4%, 53.9%]** |

Two things follow and both change how section 31 should be read.

1. **At n = 60 this instrument's half-width is about 12 points, and its centre is not obviously
   50%.** The pooled control over 120 games is 45.0% with a CI that includes 50% but has its point
   estimate five points below it. Whether that is a real small bias in `sweep`'s A-slot or a
   coincidence (two independent Binomial(60, 0.5) draws both landing on exactly 27 has probability
   about 0.7%) cannot be settled from two blocks and is not worth settling: the gate is run through
   `h2h`, on virgin seeds, at n = 200.
2. **Every cell in 31.1 is inside the control's band and the arrival-survival cells are 10-18
   points above it.** Reading the 31.1 nulls as "flat" and the 31.2 positives as "positive" is the
   same reading whether the control is 45% or 50%; what changes is the *size* of the 31.2 effects,
   and the honest statement is that they are somewhere between +5 and +18 with the data available.

This is section 28's calibration line, re-measured with a better instrument and 60-game cells
instead of 20-game ones, and it still says the same thing: **a single screen cell in this notebook
is a hypothesis, never a result.**

### 31.4 Launch-slot pricing — **significantly harmful, and monotone in its own weight**

`runExp sweep 30 "<WI>" ...`, `fixed=1200` both sides, seed **881010** (same grid, same control).

| Cell | W-L | Win rate vs WI | Wilson 95% CI | verdict |
|---|---|---|---|---|
| control (mirror, same seed) | 27-33 | 45.0% | [33.1%, 57.5%] | — |
| `slotW=100` (count mode) | 25-35 | 41.7% | [30.1%, 54.3%] | flat/negative |
| `slotW=300` (count mode) | 8-52 | **13.3%** | **[6.9%, 24.2%]** | **CATASTROPHIC** |
| `slotW=3,slotMode=time` | 18-42 | **30.0%** | **[19.9%, 42.5%]** | **SIGNIFICANTLY WORSE** |

**Dossier leak (d) is dead**, and it dies in the most informative way available: the damage is
**monotone in the weight**. 45.0% → 41.7% → 13.3% as the price goes 0 → 100 → 300. This is not a
tuning question with a better constant hiding somewhere below 100; it is a term whose gradient
points the wrong way at every magnitude tested, and the only reason `slotW = 100` looks merely
flat is that 100 is small relative to what a planet is worth (200-740 evaluation units, 24.2).

The `time` mode is the sharper version of the same idea — charge `tRemain + 1` units so the whole
expected lock-up is paid at launch — and it is significantly worse at a weight thirty-three times
smaller. Both modes agree.

Section 30.2 and 30.3 predicted this and the mechanism they gave is the one the numbers show. **We
are not short of launch slots.** On 58.5% of ticks the champion has a free transporter and on
38.8% of all ticks it looks at one and plays do-nothing anyway. A term that charges for launching
can only push the agent further in the direction it was already going voluntarily, and the
direction it was already going voluntarily is the correct one — the search declines those launches
because it has simulated them.

**This is the third instance of the same failure mode in three sessions, and it is now the most
reliable prediction available in this notebook:**

| session | change | what it did | result |
|---|---|---|---|
| 27.4 | `reinforceGate` | **vetoed** launches the search had already priced | −18 points |
| 26 | `elimBonus` sweep | **re-weighted** a term that had stopped being a number | nine nulls |
| **31.4** | **`slotW`** | **taxed** an action the search had already declined | **−32 points at `slotW=300`** |

> **The search has a forward model. Anything you add to the objective that duplicates a judgement
> the rollout already makes will, at best, do nothing, and will hurt in proportion to how loudly
> you say it.** `sizeFloor`, `evalSquash` and `projectDefence` all won by changing *what the search
> is allowed to know*. Nothing that changed *what the search is allowed to want* has ever gated.

### 31.5 Screen summary — all ten cells, both grids

| Cell | seed | W-L | win rate | CI | vs that seed's mirror |
|---|---|---|---|---|---|
| **mirror control** | 881010 | 27-33 | **45.0%** | [33.1%, 57.5%] | — |
| **mirror control** | 881011 | 27-33 | **45.0%** | [33.1%, 57.5%] | — |
| `reinforceSize` | 881010 | 28-32 | 46.7% | [34.6%, 59.1%] | +1.7 |
| `evac` | 881010 | 28-32 | 46.7% | [34.6%, 59.1%] | +1.7 |
| `evac,evacMode=symbol` | 881010 | 26-34 | 43.3% | [31.6%, 55.9%] | −1.7 |
| `slotW=100` | 881010 | 25-35 | 41.7% | [30.1%, 54.3%] | −3.3 |
| `slotW=3,slotMode=time` | 881010 | 18-42 | **30.0%** | [19.9%, 42.5%] | **−15.0** |
| `slotW=300` | 881010 | 8-52 | **13.3%** | [6.9%, 24.2%] | **−31.7** |
| `atkMargin=2` | 881011 | 33-27 | 55.0% | [42.5%, 66.9%] | +10.0 |
| `fracSet=aware` | 881011 | 34-26 | 56.7% | [44.1%, 68.4%] | +11.7 |
| `atkMargin=4` | 881011 | 35-25 | 58.3% | [45.7%, 69.9%] | +13.3 |
| **`fracSet=aware,atkMargin=2`** | 881011 | 38-22 | **63.3%** *SIG* | **[50.7%, 74.4%]** | **+18.3** |

**Both of the leads this session was commissioned to chase are dead** — launch-slot pricing
significantly harmful, evacuation flat — and the one live candidate came from the champion's own
forensics rather than from the dossier.

## 32b. PERISHSONG CANDIDATE FOR REVIEW

*Written after the screens completed and **before** the gate was pre-registered. Per the section
27.5 precedent, the two confirmation blocks were launched before this section was written and
neither had reported when it was written.*

### What was screened, with numbers

Ten cells, two virgin seeds, 60 games each, `fixed=1200` both sides, each grid carrying its own
provably-null mirror control. Full table in 31.5. In one line each:

- **Launch-slot pricing (brief item 1, dossier leak (d))** — `slotW` in count mode: 41.7% at
  weight 100, **13.3% at weight 300**; in time mode **30.0%** at weight 3. Monotone in the weight,
  significantly worse at two of three settings. **Dead, and the forensics said so first**: the
  champion is slot-locked on 41.5% of ticks, not section 16.6's 72.7%, and on 38.8% of *all* ticks
  it has a free transporter and declines to use it. The resource is not scarce and the objective
  taxing it only reinforces a choice the search already makes correctly.
- **Evacuation decode (brief item 2)** — 46.7% riding on the reinforce symbol, 43.3% with its own
  gene symbol, against a 45.0% control. **Flat.** It fires (241,247 times in six traced games,
  2.55% of considerations), so this is a measurement of the mechanism and not of dead code.
- **Reinforcement-timing estimator without the veto (brief item 5)** — 46.7% against the same
  45.0% control. **Flat.** Closes 27.4's open question: `reinforceGate`'s −18 points were entirely
  the veto, and the exact sizing is worth nothing on its own.
- **Arrival survival (from the champion's own forensics, 30.3(c))** — `fracSet=aware` 56.7%,
  `atkMargin=2` 55.0%, `atkMargin=4` 58.3%, and **`fracSet=aware,atkMargin=2` 63.3%
  [50.7%, 74.4%], the only cell in the session whose CI excludes 50%.**

### The forensic finding that produced the live candidate

Against NecrozmaAgent, **40.9% of our offensive fleets are repelled and 24.3% of theirs are**; we
lose 30.4% of every offensive ship we put in the air and they lose 22.9%. Necrozma sizes every
attack relative to what the target needs, with cushion built into its alphabet. We size at exactly
`projected need + 1` and `oppModel = "none"` means the search cannot see the two ships the
defender adds after we commit — the one thing a forward model structurally cannot fix for itself.

### Proposed gate configuration

**`PerishSong` = Wolfe's Incineroar + `fracSet = "aware"` + `attackMargin = 2.0`.**

```
horizon=42, reinforce=true, oppModel=none, warmup=true, firstMoveFraction=0.6,
sizeFloor=true, discount=0.93, evalSquash=1000, projectDefence=true,
fracSet="aware", attackMargin=2.0
```

Both parameters already existed; neither adds per-rollout cost (same decode arithmetic, no extra
loop), so this is a **Phase 1** change in section 0's sense and the cost-equalised block is a
formality rather than a load-bearing condition. `sizeFloor`'s guarantee is preserved by
construction: the aware path returns "no action" when `need > avail`, which is exactly the
cancel-the-launch behaviour `sizeFloor` introduced.

Pre-registered gate (section 33): >= 200 mirrored games vs `wolfesIncineroar()` at `fixed=1200`
across two virgin seeds **each individually significant**; a positive block at `fixed=2400`; no
regression on gauntlet (100% sweep), qualifier (100%), `FastSimDiffTest`, `verifyRheaProjection`,
vs `maskedRoyal` (>= wolfe's 61.5%) and vs `NecrozmaAgent` (>= wolfe's measured 50.8% baseline).
Honest-null clause: any block whose CI includes 50% means no promotion, no `perishSong()` factory,
and a written-up failed replication.

### My own contrarian critique — what could be wrong

1. **The candidate is a two-parameter combination selected as the best of four correlated cells on
   one seed.** `fracSet=aware` and `atkMargin` are the *same hypothesis* — put more ships on an
   attack than the estimate says it needs — so their agreement is not independent evidence, and
   all four cells were drawn from the same 60 maps. Picking the maximum of four correlated draws
   and confirming it is precisely the procedure that produced this notebook's 1-in-5 replication
   rate (24.1). My honest prior is **well under 50% that this replicates at n = 200 with both
   blocks individually significant.**
2. **The mirror control came back at 45.0% twice.** If that five-point offset is real rather than
   coincidence, then 63.3% is +18 over control and this is a large effect; if it is coincidence,
   63.3% is +13 over a true 50% and the effect is moderate. Either way the *reported* screen number
   is not the effect size, and the gate must be judged on `h2h` at n = 200, not on this.
3. **The mechanism story may be backwards.** Bigger fleets mean fewer affordable launches. The
   candidate may be winning by **attacking less**, not by attacking better — a completely different
   change from the one 30.3(c) argues for, and one I have not separated. If it gates, the
   post-hoc forensics must check whether the repel rate actually fell or whether the launch count
   did. *(Planned as gate condition (h); see 33.)*
4. **`fracSet=aware` replaces the whole size alphabet, so it takes `sizeFloor`'s FRACS path out of
   service.** `sizeFloor` is the largest single change in this notebook's history (+70 points).
   The aware path preserves its *guarantee* but not its *code*, and the blast radius of being
   wrong about that is much larger than a 63.3% screen justifies.
5. **`atkMargin` was explicitly refused promotion in section 23** on the grounds that it addressed
   a hypothesis the ablation had refuted. Re-promoting it now rests on a *different* argument (the
   arrival asymmetry measured in 30.3), which is legitimate — but a parameter that has been
   rejected once and then re-proposed on new evidence deserves more suspicion, not less.
6. **Every instrument here is a sibling.** NecrozmaAgent is the only external opponent and it
   shares our `FastSim`, our evaluation shape, `discount = 0.93`, `evalSquash = 1000` and the same
   projection. It is a much better instrument than the saturated gauntlet, and it is still not a
   draw from the space of agents `anti-1` and `anti-2` are drawn from. **There is no measurement in
   this repository that would detect a change being bad specifically against a
   counter-engineered opponent.**
7. **Everything is measured at fixed rollouts; the league runs on a clock.** The candidate is
   cost-neutral so this is a smaller risk than it was for `projectDefence`, but "cost-neutral" is
   an argument, not yet a measurement. *(Gate condition (g).)*
8. **The asymmetry of the bet.** `wolfesIncineroar` is #1 at mu = 38.13. A candidate whose true
   effect is +5 points head-to-head is worth very little in league mu; a candidate that is secretly
   −5 in a regime we did not measure costs the crown. Since PerishSong is a **held reserve**, the
   correct decision rule is not "does it clear the usual gate" but "does it clear the usual gate
   *and* is there a reason to believe it beats the specific threat we would deploy it against" —
   and the second half is not measurable with anything in this building.

*(One tool-round was allowed for external council feedback after this section was written. None
arrived; the pre-registered gate in section 33 was then executed as written.)*

## 33. Pre-registration of the gate

Written after 32b and before any confirmation block reported. The two primary blocks were launched
before 32b was written (the section 27.5 precedent) and are read for the first time in 33.1.

- **Candidate**: `PerishSong` = `wolfesIncineroar()` + `fracSet = "aware"` + `attackMargin = 2.0`.
- **(a) Primary**: >= 200 mirrored games versus `wolfesIncineroar()` at `fixed = 1200`, across two
  master seeds no screen has used (**881020**, **881021**), **each block individually
  Wilson-95%-significant**.
- **(b) Transfer**: a positive block at `fixed = 2400` (seed 881030).
- **(c) Cost**: `runExp bench`; if the change costs rollouts, a cost-equalised head to head. The
  change is believed cost-neutral, which makes this a check on that belief.
- **(d) No regression, gauntlet**: matched interleaved `gauntlet2` against the four sparring
  partners; the 100.0% sweep must hold. Field-wide robustness is not tradeable (the league ranks
  on `mu - 3sigma`).
- **(e) No regression, qualifier**: `GameParams(numPlanets=20, maxTicks=1000)`, ~100%.
- **(f) No regression, lineage and external opponent**: versus `maskedRoyal` at least Wolfe's own
  61.5%, and versus **NecrozmaAgent** no worse than Wolfe's measured baseline of **50.8%**
  (63-61 over 124 games, 30.4). NecrozmaAgent is new to the pool this session and is the only
  non-sibling-of-a-mirror instrument available.
- **(g) Correctness**: `FastSimDiffTest` green, `verifyRheaProjection` still EXACT, and the
  reproduction guard (`vsone 4 TitansHeuristic <Z2>` = 8-0-0 100%/100%, `h2h 6 <Z2> <Incineroar>`
  = 11-1-0 100%/83%) bit-identical.
- **(h) Mechanism audit** — *added because of my own critique 32b(3), and binding*: if the
  candidate gates, per-game forensics must show that the **arrival win rate actually improved**. If
  instead the candidate simply launches fewer, larger fleets and the repel *rate* is unchanged,
  the effect is real but the published mechanism is wrong, and the writeup says so.
- **Honest-null clause**: if either primary block's CI includes 50%, **nothing is promoted, no
  `perishSong()` factory is added**, and the section is written up as a failed replication.
  Given 31.3's calibration — a provably identical configuration scoring 45.0% twice on 60 games —
  a 63.3% screen cell is explicitly **not** treated as evidence of anything on its own.

### 33.1 Primary, block 1 — **passes, and it grew**

`runExp h2h 50 "<WI,fracSet=aware,atkMargin=2>" "<WI>"`, `fixed=1200` both sides, seed **881020**
(virgin), 100 mirrored games.

| Block | seed | n | W-L | win rate vs Wolfe's Incineroar | Wilson 95% CI | seat P1/P2 | SIG? |
|---|---|---|---|---|---|---|---|
| screen | 881011 | 60 | 38-22 | 63.3% | [50.7%, 74.4%] | 67%/60% | yes |
| **confirmation 1** | **881020** | **100** | **68-32** | **68.0%** | **[58.3%, 76.3%]** | 66%/70% | **yes** |

It replicates and **grows** on the larger sample (63.3 → 68.0), with both seats above 65%. That is
the `projectDefence` pattern (58.3 → 61.0 → 62.0) rather than the `evalSquash` one
(85 → 77.5 → 64.2), and it is the opposite of what 32b's contrarian critique predicted. Recorded
as such: my stated prior was "well under 50% that this replicates", and block 1 says otherwise.

### 33.2 Primary, block 2 — **the gate FAILS, and the honest-null clause fires**

`runExp h2h 50 "<WI,fracSet=aware,atkMargin=2>" "<WI>"`, `fixed=1200` both sides, seed **881021**
(virgin), 100 mirrored games. Same command, same candidate, same budget as block 1; only the
master seed differs.

| Block | seed | n | W-L | win rate vs Wolfe's Incineroar | Wilson 95% CI | seat P1/P2 | SIG? |
|---|---|---|---|---|---|---|---|
| screen | 881011 | 60 | 38-22 | 63.3% | [50.7%, 74.4%] | 67%/60% | yes |
| confirmation 1 | 881020 | 100 | 68-32 | **68.0%** | [58.3%, 76.3%] | 66%/70% | yes |
| **confirmation 2** | **881021** | **100** | **45-55** | **45.0%** | **[35.6%, 54.8%]** | 52%/38% | **NO** |
| **pooled** | — | **200** | **113-87** | **56.5%** | **[49.6%, 63.2%]** | — | **NO** |

**Pre-registered condition (a) required 200 mirrored games across two virgin seeds each
individually Wilson-95%-significant. Block 2 is 45.0% with a CI that includes 50%, and the pooled
CI's lower bound is 49.6% — it includes 50% by four tenths of a point.** The honest-null clause in
section 33 fires:

> **No promotion. No `perishSong()` factory. Written up as a failed replication.**

The remaining gate conditions were run to completion anyway, and are reported in 33.3-33.6,
because a failed candidate that sweeps the gauntlet and holds the qualifier is a different animal
from one that breaks something, and the next session needs to know which this was.

### 33.3 The finding inside the failure, which is worth more than the candidate was

**The two confirmation blocks disagree with each other significantly.** A two-proportion test on
68/100 versus 45/100 gives **z = 3.25, two-sided p = 0.001**. These are 100-game blocks, run with
the identical command and the identical pair of configurations, differing only in which 50 maps
the master seed drew.

This notebook's confirmation protocol — two blocks of 100, each required to be individually
significant — was designed on the assumption that block-to-block variation is binomial. It is not:

| gate | block 1 | block 2 | spread |
|---|---:|---:|---:|
| Incineroar-Z (23.1) | 86.7% | 81.2% | 5.5 |
| Masked Royal (24.7) | 77.5% | 64.2% | 13.3 |
| Wolfe's Incineroar (27.8) | 61.0% | 62.0% | **1.0** |
| **this candidate (33.1/33.2)** | **68.0%** | **45.0%** | **23.0** |

The three changes that gated were changes to *what the search knows* — a fleet-sizing floor, a
bounded objective, an exact estimator — and they transfer across map sets because every map has
targets whose defence must be estimated. **This candidate is a change to how much cushion to send,
and how much cushion is right depends on the map**: on maps with tight distances and high growth
the extra two ships pay for themselves; on sparse maps they are two ships that never come back.
A 23-point spread between two 100-game blocks is what a genuinely map-dependent effect looks like,
and it is the strongest argument available that this parameter is a *tuning* choice rather than an
accuracy fix — which is precisely the class of change that has **never** gated in six sessions.

The methodological consequence is bigger than this session: **a single 100-game confirmation block
is not enough for a candidate in the +5 to +10 range.** At a true effect of +6.5 points (the pooled
reading), an individual 100-game block has roughly a one-in-three chance of reaching significance,
so requiring two such blocks to both clear is a test this candidate could not pass even if the
pooled estimate is exactly right. That is the correct standard for a *reserve weapon held against
the world #1* — but it should be stated as a design choice rather than discovered as a surprise.

### 33.4 The remaining gate conditions, run to completion on a candidate that has already failed

**(d) Gauntlet — held.** `runExp gauntlet2 10 "<candidate>" "<WI>"`, matched interleaved in one
process, `fixed=1200`, seed 881050, 20 games per matchup per configuration, 160 matched games.

| Opponent | Wolfe's Incineroar | candidate |
|---|---|---|
| TitansHeuristic | 100.0% | 100.0% |
| GalacticArmada | 100.0% | 100.0% |
| PassivePuncher | 100.0% | 100.0% |
| GreedyHeuristic | 100.0% | 100.0% |
| **mean** | **100.0%** | **100.0%** |

Both sweep. As section 28 said, this is a regression floor and not an instrument: it registers a
candidate that lost a 100-game block 45-55 as indistinguishable from the world #1.

**(e) Qualifier — held, 100.0%.** `runExp qual 25 "<candidate>"`,
`GameParams(numPlanets=20, maxTicks=1000)`, `fixed=1200`, seed 881060, 100 games.

**(f) Versus the earlier lineage — REGRESSES.** `runExp sweep 15 "<MR>" "<candidate>" "<WI>"`,
both configurations against Masked Royal on the same seed **881070**, 30 games per cell.

| Configuration | W-L | win rate vs Masked Royal | Wilson 95% CI |
|---|---|---|---|
| Wolfe's Incineroar | 18-12 | **60.0%** | [42.3%, 75.4%] |
| candidate | 15-15 | **50.0%** | [33.2%, 66.8%] |

Wolfe's 60.0% here reproduces its gated 61.5% (27.8a) to within noise, which says the cell is
working. The candidate is **10 points below the champion against the same opponent on the same 30
maps.** At n = 30 that is not significant on its own, but the pre-registered condition was "at
least Wolfe's own 61.5%" and 50.0% is not that. **Condition (f) fails independently of condition
(a)**, which matters: two different instruments, on two different seeds, both put the candidate at
or below the champion.

**(b) Transfer at double the rollout budget — positive, not significant.**
`runExp h2h 25 "<candidate@2400>" "<WI@2400>"`, `fixed=2400` both sides, seed 881030, 50 games:
**27-23 = 54.0% [40.4%, 67.0%]**. It does not decay with search depth, and it does not grow either.

**(c) Cost.** Both parameters change only which arithmetic the size decode performs — no extra
loop, no extra projection, no extra allocation — so the change is Phase 1 in section 0's sense and
no cost-equalised block is owed. (Contrast `slotW`, which adds an O(n) scan at every evaluation
point and would have needed one had it not been −32 points.)

**(g) Correctness — all green.** `./gradlew :app:test` including `FastSimDiffTest`: **BUILD
SUCCESSFUL**. `./gradlew verifyRheaProjection`: **EXACT**, 0 failures over 55 pairs, worst error
**2.096e-13 ships** — unchanged to the digit from 27.9, which confirms none of this session's edits
perturbed the projection. Reproduction guard on both jars: **8-0-0 seat 100%/100%** and
**11-1-0 seat 100%/83%**, bit-identical.

### 33.5 Post-gate exploratory blocks — what the effect size actually is

The gate failed at 33.2 and nothing below can change that. These blocks exist to tell the next
session how big the effect really is, since "failed the gate" and "worth zero" are different
claims and the notebook should not conflate them.

| Block | seed | n | W-L | win rate | Wilson 95% CI | status |
|---|---|---|---|---|---|---|
| confirmation 1 | 881020 | 100 | 68-32 | 68.0% | [58.3%, 76.3%] | pre-registered |
| confirmation 2 | 881021 | 100 | 45-55 | 45.0% | [35.6%, 54.8%] | pre-registered |
| exploratory 3 | 881022 | 100 | 54-46 | 54.0% | [44.3%, 63.4%] | post-gate |
| **pooled, 3 blocks** | — | **300** | **167-133** | **55.7%** | **[50.0%, 61.2%]** | — |

**55.7% over 300 mirrored games, with the CI's lower bound sitting exactly on 50.0%.** The honest
reading is that `fracSet=aware + attackMargin=2` is worth **somewhere between nothing and about
+11 points**, most likely around **+5 or +6** — a real but small effect, of a size this notebook
has never promoted and, at this variance, cannot reliably detect. Blocks of 100 read 68, 45 and 54.

### 33.6 Versus NecrozmaAgent — the one place the candidate looks better than the champion

`runExp vsxsweep 25 "necro:fixed=1200" "<candidate>" "<WI>"`, both configurations against
NecrozmaAgent interleaved in one process on the same seed **881080**, `fixed=1200` everywhere,
50 games per cell.

| Configuration | W-L | win rate vs NecrozmaAgent | Wilson 95% CI | seat P1/P2 |
|---|---|---|---|---|
| Wolfe's Incineroar | 22-28 | **44.0%** | [31.2%, 57.7%] | 44%/44% |
| candidate | 31-19 | **62.0%** | [48.2%, 74.1%] | — |

**+18 points over the champion against the only external opponent in the building.** A
two-proportion test on 31/50 versus 22/50 gives z = 1.80, two-sided **p = 0.072** — suggestive and
not significant, and at n = 50 per cell it cannot be more than that. Wolfe's 44.0% here is
consistent with its pooled 50.8% baseline from 30.4 (63-61 over 124 games).

Set against 33.4(f), where the same candidate is **10 points below** the champion against Masked
Royal on the same maps, this gives a pattern rather than a verdict — and the pattern has a
mechanism, offered explicitly as **speculation that this session did not test**:

> The cushion should be worth most against an opponent that **defends well**, because the two
> extra ships are exactly what survives a defender's answering reinforcement. NecrozmaAgent aims
> **56.5% of its launches at its own planets** and gates them on an arrival-time projection
> (30.3); Masked Royal reinforces less and sizes it with the crude untimed estimator. If that is
> the real mechanism, the candidate's value is a *function of the opponent's defensive quality* —
> which would explain the 23-point block spread (map sets differ in how much defending happens),
> would explain the split between 33.4(f) and 33.6, and would make it worth **more** against a
> strong rival than these self-play numbers suggest.
>
> It would also mean **none of the instruments in this repository can measure the thing that
> matters about it**, since the only opponents available are the champion, its own ancestors, a
> saturated heuristic field, and one sibling. That is a reason to hold the change, not to ship it.

### 33.7 The full post-gate picture — 400 games at the working budget, 100 at double

| Block | seed | n | W-L | win rate vs Wolfe's Incineroar | Wilson 95% CI | status |
|---|---|---|---|---|---|---|
| confirmation 1 | 881020 | 100 | 68-32 | **68.0%** | [58.3%, 76.3%] | pre-registered |
| confirmation 2 | 881021 | 100 | 45-55 | **45.0%** | [35.6%, 54.8%] | pre-registered |
| exploratory 3 | 881022 | 100 | 54-46 | 54.0% | [44.3%, 63.4%] | post-gate |
| exploratory 4 | 881023 | 100 | 53-47 | 53.0% | [43.3%, 62.5%] | post-gate |
| **POOLED, `fixed=1200`** | — | **400** | **220-180** | **55.0%** | **[50.1%, 59.8%]** | — |
| transfer 1 | 881030 | 50 | 27-23 | 54.0% | [40.4%, 67.0%] | pre-registered |
| transfer 2 | 881031 | 50 | 21-29 | 42.0% | [29.4%, 55.8%] | post-gate |
| **POOLED, `fixed=2400`** | — | **100** | **48-52** | **48.0%** | **[38.5%, 57.7%]** | — |

**Two things settle the question, and neither is the failed significance test.**

**(1) The effect does not survive more search.** 55.0% at `fixed=1200`, **48.0% at `fixed=2400`.**
Compare the three changes that gated:

| change | at the working budget | at double the budget | direction |
|---|---:|---:|---|
| `sizeFloor` (20.3/20.4) | 70.0% | **87.5%** | grows strongly |
| `evalSquash` (24.7) | 69.5% | **78.0%** | grows |
| `projectDefence` (27.8) | 61.5% | **64.0%** | flat |
| **`fracSet=aware + atkMargin=2`** | **55.0%** | **48.0%** | **decays to nothing** |

A change that adds *information the search cannot derive for itself* is worth the same or more at
any depth — that is what `projectDefence`'s flatness and `sizeFloor`'s growth both express. A
change that **decays as the search gets deeper is compensating for shallowness**: at 1,200 rollouts
the search has not sampled enough of the opponent's answering moves to learn that its fleets are
two ships short, so a hand-supplied cushion helps; at 2,400 it has, and the cushion is just two
ships that could have been elsewhere. **That is the definition of a tuning parameter, and no tuning
parameter has ever gated in this notebook.**

**(2) The pooled 400-game interval's lower bound is 50.1%.** Four hundred mirrored games on four
virgin seeds put the effect at +5.0 points with a CI that barely clears 50% — and the same
candidate is 48.0% at double the budget and 50.0% against Masked Royal. This is the profile of
something worth approximately zero once the search is given the budget the league actually pays
for.

### 33.8 Competition-scoring update, and what it does to the reading

*Received mid-session from the organiser thread (Simon Lucas, issue #175) and recorded here
because it changes which gate conditions are load-bearing:* **the CoG 2026 final ranking is
AVERAGE WIN RATE, backed by a round robin of the top N distinct entries**, and our three obsolete
entries (`litten`, `torracat`, `incineroar`) will be retired from the league.

Both halves make the verdict *more* negative, not less.

- **Average win rate over the whole field** is dominated by the many matchups both configurations
  win outright. 33.4(d) has the champion and the candidate both sweeping the sparring gauntlet at
  **100.0% over 160 matched games** — under average-win-rate scoring they are *identical* there,
  and there is no headroom for the candidate to convert its h2h edge into ranking. The
  field-wide no-regression condition is now competition-critical rather than hygiene, and the
  candidate passes it — but passing it buys nothing.
- **The round robin among top entries** is exactly the h2h chain, and the chain is where the
  candidate is weakest: **55.0% over 400 games at the working budget, 48.0% at double, 50.0%
  against Masked Royal.** The one bright spot is 33.6's +18 against NecrozmaAgent, which is
  non-significant at n = 50 and is the only cell pointing that way.
- The retirement of the three obsolete entries does not change the notebook: `torracat()`,
  `incineroar()` and `incineroarZ()` remain the **reproducibility anchors** for every experiment
  recorded here and must keep reproducing bit-exactly regardless of what the league serves.

Under the previous assumption (`mu - 3sigma`) a candidate with a 23-point block-to-block spread
was already unattractive because variance is priced. Under average win rate the spread costs
nothing directly — but the metric also gives a +5-point mirror-match edge almost no way to express
itself, since both configurations already beat everything else in the pool.

### 33.9 (h) MECHANISM AUDIT — the fix worked completely, and it was worth nothing

Gate condition (h) was added in section 33 because of my own contrarian critique 32b(3): a bigger
fleet is a fleet the source can less often afford, so the candidate might be winning by **attacking
less** rather than by **attacking better** — a different change from the one 30.3(c) argues for.
`runExp forensics 12 "<candidate>" ... self "necro:fixed=1200"`, seed 881095, 48 games, against the
identical run for the champion from 30.3 (seed 881003, 48 games).

| statistic (agent's own, vs NecrozmaAgent) | Wolfe's Incineroar | **candidate** | NecrozmaAgent (reference) |
|---|---:|---:|---:|
| ticks on which it launched | 19.7% | **14.0%** | 16.2% |
| mean fleet size | 6.09 | **8.36** | 6.30 |
| offensive arrivals over the block | 2,047 | **1,511** | 1,454 |
| **offensive fleets REPELLED** | **40.9%** | **25.3%** | **24.3%** |
| offensive ships lost on arrival | 30.4% | **19.3%** | 22.9% |
| ticks slot-locked | 41.5% | **17.1%** | 18.3% |
| launches aimed at our own planets | 40.3% | **61.3%** | 56.5% |

**The answer to my own critique is "both, and the mechanism story is correct".** The repel rate
falls **15.6 points, from 40.9% to 25.3% — landing within one point of NecrozmaAgent's 24.3%**, the
agent whose behaviour motivated the change. Ships lost on arrival fall from 30.4% to 19.3%. The
candidate does not merely send fewer fleets; the fleets it sends **survive at the rate the
reference agent's do.** Condition (h) is met on its own terms.

It also converges on every other Necrozma-like statistic at once: launch rate 14.0% against
Necrozma's 16.2%, reinforce share 61.3% against 56.5%, slot-lock 17.1% against 18.3%. The candidate
is, behaviourally, a re-implementation of Necrozma's launch discipline inside our search.

> **And that is exactly why it is worth nothing.** The 30.3(c) asymmetry — we are repelled 40.9% of
> the time, they 24.3% — was a real, correctly measured, completely closable gap. Closing it moved
> the win rate from 50% to **55.0% over 400 games, and to 48.0% once the search gets twice the
> budget.** The asymmetry was a **style difference, not an edge**: NecrozmaAgent's disciplined,
> low-repel launch profile buys it dead-even results against a champion that throws away four in
> ten of its attacking fleets, because that champion is buying *tempo and slot turnover* with the
> fleets it loses, and the search knows what it is doing.
>
> This is the session's deepest finding and it generalises past this candidate: **a behavioural
> statistic in which we look worse than a peer is not automatically a defect.** Sessions 3 and 4
> found real defects by exactly this route (49.5% under-strength launches, a linear objective), so
> the method is sound — but 16.2's "48% of arriving fleets are repelled", which has been sitting in
> this notebook as an open indictment since session 3, is now measured, closed, and shown to be
> **worth approximately zero.** Cross that one off.

### 32.1 Anytime measurements — taken on a QUIET machine, which is the whole point

`runExp bench`, budget 150 ms, single thread, nothing else running (load average under 1):

| planets | Wolfe's Incineroar rollouts/move | worst warm move | with `anytime=true` | worst warm move |
|---|---:|---:|---:|---:|
| 10 | 11,898 | **127.52 ms** | 11,481 (−3.5%) | 127.57 ms |
| 20 | 5,977 | **127.53 ms** | 6,004 (+0.5%) | 127.51 ms |
| 30 | 2,888 | **127.56 ms** | 2,836 (−1.8%) | 128.71 ms |

**Section 27.11's flag does not reproduce.** The internal deadline at `budget = 150` and
`safetyFraction = 0.85` is **127.5 ms**, and the champion's worst warm move at 30 planets is
**127.56 ms** — an overshoot of **0.06 ms**, not the 9.45 ms measured on a loaded box. That
section was right to call its own number "a flag, not a measurement": the between-rollout check
granularity is fine, and the 136.95 ms observation was machine load, not search coarseness.

**The websocket session test — 960 real moves at 30 planets, zero timeouts.**
`./gradlew runServerBench -Pargs="session 24 40 30"`, one websocket session, 24 games x 40 moves,
30 planets, through the real serving path with real serialisation:

| regime | games | budget in force | mean move | p95 | **max over the block** | headroom |
|---|---|---|---:|---:|---:|---|
| qualifier (games 1-12) | 12 | 35 ms | 30.3-33.0 | 30.7-36.3 | **40.11 ms** (game 1) | vs a 40 ms timeout |
| league (games 13-24) | 12 | 150 ms | 127.1-127.5 | 128.5-130.8 | **133.98 ms** | vs a 200 ms budget, **66 ms** |
| **SESSION TEST** | — | — | — | — | — | **PASSED**, two-phase budgets correct on every game |

The league regime is comfortable: 134 ms worst case against 200 ms. **The one real finding is in the
qualifier regime, and it is marginal:** game 1's worst move is **40.11 ms against a 40 ms
admission timeout**. Games 2-12 top out at 31-37 ms, so it is the cold serving path on the first
game and nothing else — but it is 0.11 ms the wrong side of the line on the one run that decides
admission. `firstMoveFraction = 0.6` shrinks move 1 of each *game* and does not help move ~5 of the
JVM's life, which is where this lands.

**And `anytime` does not fix it — it makes it slightly worse.** In the same test with the anytime
clock on, the qualifier regime's worst moves were **43.10, 45.45 and 46.57 ms** (games 2, 3 and 5)
against the shipped agent's 40.11 ms, while the league regime was indistinguishable (max 132.53 vs
133.98). Those are single-sample outliers over 40-move games and are most likely GC, but they are
not an improvement, and the extra in-rollout clock checks cost 1.8-3.5% of throughput.

**Verdict on brief item 3: the mechanism is built, documented, differential-safe and DEFAULTED
OFF, and it should stay off.** The problem it was designed for does not exist on a quiet host, and
on a loaded host it does not measurably help. It is worth keeping in the tree for one reason only:
if the league ever runs us on a host slow enough that the constants are wrong, `anytime = true` is
a one-argument response that self-corrects, and it has now been measured so nobody has to discover
its cost in a live match. **`ours/server/ServerMain.kt` was not edited.**

The actionable safety item this session found is **not** the anytime clock. It is:

> **The qualifier's first game touches 40.11 ms against a 40 ms timeout.** If we are ever
> re-admitted (a resubmission, a rebuild, a new entry), the cheap fix is `AGENT_BUDGET_MS=30`
> — an env var that already exists and needs no code change — which would put the worst first-game
> move at roughly 35 ms. It costs about 14% of the qualifier's search on a gate we pass at 100%.

## 34. GATE VERDICT — **FAILED. Honest null. No name, no factory, nothing shipped.**

| Gate condition (pre-registered in section 33) | Required | Delivered | verdict |
|---|---|---|---|
| **(a) h2h vs `wolfesIncineroar()`** | n >= 200, two virgin seeds, **each individually significant** | **68.0%** [58.3, 76.3] and **45.0%** [35.6, 54.8]; pooled 56.5% [49.6, 63.2] | **FAIL** |
| (b) transfer at `fixed=2400` | a positive block | 54.0% then 42.0%; **pooled 48.0%** [38.5, 57.7] | **FAIL** |
| (c) cost | cost-neutral or equalised | cost-neutral by construction | pass |
| (d) gauntlet | 100% sweep holds | **100.0% vs 100.0%**, 160 matched games | pass |
| (e) qualifier | ~100% | **100.0%**, 100 games | pass |
| (f) vs Masked Royal | >= Wolfe's 61.5% | **50.0%** where Wolfe is 60.0% on the same 30 maps | **FAIL** |
| (f) vs NecrozmaAgent | >= Wolfe's 50.8% | **62.0%** where Wolfe is 44.0% on the same 50 maps | pass |
| (g) correctness | diff tests green, projection exact, factories reproduce | all green; projection **2.096e-13**; guards bit-identical | pass |
| (h) mechanism audit | the arrival win rate must actually improve | **repel rate 40.9% → 25.3%**, matching the reference agent | pass |

**Three of the nine conditions fail, including the primary.** Per the honest-null clause:
**no `perishSong()` factory is added, no version name is claimed, and `RheaAgent`'s shipped
configuration is unchanged.** `wolfesIncineroar` remains the champion and
`ours/server/ServerMain.kt` still serves it, untouched.

Every parameter built this session stays in the tree as measured, documented, defaulted-off code:
`slotW`, `slotMode`, `evac`, `evacMode`, `reinforceSize`, `anytime`, `anytimeCapFraction`. All
earlier factories reproduce bit-exactly.

## 35. Summary, and the honest ledger

### What was asked for, and what happened to it

| brief item | result |
|---|---|
| 1. Launch-slot pricing (leak (d)) | **Significantly harmful.** 41.7% / **13.3%** / **30.0%**, monotone in the weight. The premise was stale: we are slot-locked 41.5% of ticks, not 72.7%, and we decline two thirds of the launches we could make. |
| 2. Evacuation decode | **Flat.** 46.7% / 43.3% against a 45.0% control, with the mechanism firing 241,247 times in six traced games. The search already simulates the planet falling. |
| 3. Anytime-clock robustness | **Built, measured, shipped OFF.** 27.11's overshoot does not reproduce on a quiet box (0.06 ms, not 9.45 ms); 960 real websocket moves, zero timeouts; `anytime` costs 1.8-3.5% and does not improve worst case. Found a *different*, real, marginal item: the qualifier's first game touches **40.11 ms against a 40 ms timeout**. |
| 4. Fresh forensics on the champion | **The most productive item, and it produced both the session's live candidate and the argument that killed item 1.** Also added NecrozmaAgent to the opponent pool and established the champion's baseline against it. |
| 5. Discount-in-squash / D5 reinforcement estimator | D5 as an **estimator without the gate**: **46.7% against a 45.0% control — flat.** Closes 27.4's open question. Discount-in-squash not reached. |
| Candidate gate | **FAILED**, honest null. |

### The four things actually learned

1. **The champion's biggest visible behavioural defect is real, completely fixable, and worth
   nothing.** 16.2 has recorded "48% of arriving offensive fleets are repelled" as an open
   indictment since session 3. This session measured it at 40.9%, built the fix, drove it to
   **25.3% — within one point of the reference agent that motivated it** — and measured the result
   at **55.0% over 400 games and 48.0% at double the search budget.** A behavioural statistic in
   which we look worse than a peer is not automatically a defect; the champion is buying tempo and
   slot turnover with the fleets it loses, and the search knows what it is doing.
2. **Anything added to the objective that duplicates a judgement the rollout already makes will at
   best do nothing, and will hurt in proportion to how loudly you say it.** Three instances now:
   `reinforceGate` vetoed launches the search had priced (−18), the `elimBonus` sweep re-weighted a
   term that had stopped being a number (nine nulls), `slotW` taxed an action the search had
   already declined (**−32 at weight 300, monotone**). Every change that has gated in six sessions
   changed what the search is allowed to **know**. Nothing that changed what it is allowed to
   **want** has ever gated.
3. **A change that decays with search budget is a tuning knob, and this notebook can now say so
   before spending the gate.** `sizeFloor` 70 → 87.5, `evalSquash` 69.5 → 78, `projectDefence`
   61.5 → 64, this candidate **55.0 → 48.0**. The `fixed=2400` block should be promoted from a
   confirmation step to a **screening** step: it is 100 games and it separates accuracy fixes from
   compensations for shallowness before 400 games are spent on the primary.
4. **Two 100-game blocks on virgin seeds can differ by 23 points (z = 3.25, p = 0.001).** The
   confirmation protocol assumes binomial block-to-block variation and that assumption is false
   for map-dependent effects. A candidate in the +5 to +10 range cannot reliably pass a
   "two blocks, each individually significant" test even when the effect is real.

### Negative and null results — the honest list

| Candidate | Best reading | Verdict |
|---|---|---|
| `slotW=300` (count) | **13.3%** [6.9, 24.2] | **CATASTROPHIC**, and monotone in the weight |
| `slotW=3,slotMode=time` | **30.0%** [19.9, 42.5] | **SIGNIFICANTLY WORSE** |
| `slotW=100` (count) | 41.7% vs a 45.0% control | negative |
| `evac` (fallback) | 46.7% vs a 45.0% control | null; fires 2.55% of considerations |
| `evac` (own gene symbol) | 43.3% vs a 45.0% control | null |
| `reinforceSize` (D5 estimator, no veto) | 46.7% vs a 45.0% control | null; closes 27.4 |
| `atkMargin=2` / `=4` alone | 55.0% / 58.3% (n=60 each) | positive, ns, not pursued alone |
| **`fracSet=aware,atkMargin=2`** | **55.0%** over 400 games; **48.0%** at `fixed=2400` | **screened 63.3%, gate FAILED** |
| `anytime` clock | 1.8-3.5% throughput cost, no worst-case improvement | built, off |

### What is NOT done

- **Discount-inside-squash interaction** (brief item 5, second half) — not reached.
- **The candidate's opponent-dependence is untested.** 33.6 is the only cell suggesting the cushion
  is worth more against a *good defender*, and testing it needs an opponent this repository does
  not have.
- **`AGENT_BUDGET_MS=30` for a future qualifier** — identified in 32.1, not applied, because we are
  already admitted and applying it now would change a passing configuration for no present gain.

### The one thing I would tell the next person

**Run the `fixed=2400` block first.** It costs 100 games. `sizeFloor`, `evalSquash` and
`projectDefence` all held or grew there; this candidate lost seven points there and would have been
dropped after 100 games instead of 400. The notebook already knew that accuracy fixes transfer
across depth and tuning does not — it just had never used that as a *screen*.

### 35.1 Final verification on the tree as left

Run on the complete working tree (`expsnap/exp18.jar`), after every edit in this session:

| check | result |
|---|---|
| `./gradlew :app:test --rerun-tasks` (incl. `FastSimDiffTest`) | **BUILD SUCCESSFUL** |
| `./gradlew verifyRheaProjection` | **EXACT (green)**, 0 failures / 55 pairs, worst error **2.096e-13 ships** |
| `runExp vsone 4 TitansHeuristic "<Z2>"` @ `conc=1`, seed 990001 | **8-0-0, seat 100%/100%** — bit-identical |
| `runExp h2h 6 "<Z2>" "<Incineroar>"` @ `conc=1`, seed 990001 | **11-1-0, seat 100%/83%** — bit-identical |
| `FastSim.step` | **not touched at all this session** |
| `ours/server/ServerMain.kt` | **not touched**; still serves `wolfesIncineroar` |
| `RheaAgent.perishSong()` | **does not exist** — the gate failed |
| committed? | **no.** Working tree only, as instructed. |

Files changed: `ours/RheaAgent.kt` (seven new defaulted-off parameters, the launch-slot block in
`ValueTrace`, the firing counters), `ours/RunExp.kt` (the new config keys, the `necro:` opponent
spec, the firing-count report), `ours/server/ServerBench.kt` (an `anytime` flag on the session
test), `ours/server/AnytimeServedAgent.kt` (new test fixture), `EXPERIMENTS.md`, `VERSIONS.md`.
New: `expsnap/run6.sh`, `expsnap/exp15-18.jar`, `results/session6/` (every raw output and every
driver script behind the tables above).

---

## 36. Wolfe's Incineroar against the readable field (session 7)

Not a gate, not a tuning experiment: a **calibration measurement**. NECROZMA.md 14 established
which rivals' repositories are public; this section plays the champion against all three of them
that are ported into this repo, at matched search budgets, and records the result.

### 36.1 Provenance check — our TeamTitans port is exact

`ours/sparring/TitansHeuristicAgent.kt` was written from TeamTitans' public
`StrategicHeuristicAgent.kt` in an earlier session. With the upstream repo now archived locally
(`../rival-archive/ammarlakho_planet-wars-rts`, commit `638af6c`) the port was diffed against
the original:

```
norm() { sed -e '1,/^class /d' -e 's/[[:space:]]\+/ /g' -e '/^ *$/d' "$1" | sed -e '/^ *\/\//d'; }
diff <(norm <orig> | sed '/^fun main/,$d') <(norm app/src/main/kotlin/ours/sparring/TitansHeuristicAgent.kt)
```

Only differences: trailing whitespace on five lines, and the `getAgentType()` string. Every
weight, threshold and branch is identical. **The "titans" cell in every gauntlet in this notebook
has been the real agent all along**, not an approximation of it.

### 36.2 Harness change

`namedOpponent()` in `RunExp.kt` gained two entries so the other two ported rivals are reachable
from the experiment driver (they previously existed only in `RunTournament.kt`'s roster):

```
sebba[:<sims>]     -> Sebba14ChampionAgent(fixedSims  = sims  ?: 1200)   # board rank 12, PUCT/UCT MCTS
warrior[:<evals>]  -> PlanetWarriorV2Agent(fixedEvals = evals ?: 1200)   # board rank 22, RHEA family
```

Both take a **count-bounded** budget, not a clock, for the reason in section 0: a shared machine
must not be able to skew a cross-agent comparison. 1200 on both sides matches our `fixed=1200`.

### 36.3 Results

Champion config throughout (VERSIONS.md `wolfes-incineroar`, commit `2fd1340`):

```
fixed=1200,horizon=42,reinforce=true,opp=none,warmup=true,firstMove=0.6,
sizeFloor=true,discount=0.93,squash=1000,projectDef=true
```

```
runExp forensics 100 "<champion>" /tmp/titans200.tsv titans           seed 811261
runExp forensics  60 "<champion>" /tmp/rivals.tsv   sebba warrior     seed 811262
```

Both seeds virgin. Seats alternate within each mirrored pair.

| Opponent | Board rank | Method | W-L | Win rate | Wilson 95% |
|---|---|---|---|---|---|
| TitansHeuristic | 6 (lineage) | greedy one-ply heuristic | **200-0** of 200 | 100.0% | [98.1%, 100%] |
| PlanetWarriorV2[1200] | 22 | rolling-horizon evolutionary | **120-0** of 120 | 100.0% | [96.9%, 100%] |
| Sebba14Champion[1200] | 12 | PUCT/UCT MCTS | **119-1** of 120 | 99.2% | [95.4%, 99.9%] |

**439-1 over 440 games against three real competition entries.**

A pilot at 15 pairs on seed 811260 gave TitansHeuristic 30-0 before the 100-pair run; both are
reported so the sequence is on the record.

### 36.4 The single loss, and what it is not

The one dropped game, read straight out of the forensics TSV:

```
opp=Sebba14Champion[1200]  seat=P2  numPlanets=14  transporterSpeed=4.9970
neutralRatio=0.3256  maxTicks=2000  ticks=454
finalShipsA=0.0  finalShipsB=197.5  finalPlanetsA=0  finalPlanetsB=14
```

Not a narrow loss - a **total elimination at tick 454 of 2000**, on a 14-planet board with
`transporterSpeed` 4.997 against a generator range of 2.0-5.0, i.e. the maximum-speed corner of
the parameter space. High speed collapses effective distance, so an attack launched now lands
almost immediately, which is the regime in which a 42-tick horizon is furthest from the game's
actual reaction time.

**This is one game out of 440 and is recorded as a lead, not a finding.** A single seed cannot
separate "structural weakness at extreme transporter speed" from "unlucky draw"; section 30's
methodology (stratify the forensics dump by `transporterSpeed`, then screen at n large enough to
resolve a few points) is what would settle it. It has not been run. Nothing here has been changed
in response to it.

### 36.5 Scope

Every agent in the table is *readable*. None of the five agents nearest us on the board -
`anti-1`, `anti-0`, `teamtitansagentv3`, `nanaboshi*`, Priwinn's `gnn_cont999_*` - is public
(NECROZMA.md 14), and none can be run here. In particular **TeamTitans v3 is not the agent in row
one**: row one is the 2025-era `StrategicHeuristicAgent` ancestor from a public fork. 439-1
bounds the readable field. It says nothing about the top of the leaderboard, which remains
measured only by Simon's server.

---

## 37. The 08-13 rating drop — what was ruled out, and one weak lead

On 2026-08-13 12:31 `wolfes-incineroar` fell 39.815 -> 37.580 mu in one rebuild and lost the
board lead to `masked-royal`. This section records the diagnosis. **Nothing was changed or
submitted as a result of it.**

### 37.1 Reconstructing the league schedule from public data

`results/spring-2026/leaderboard.md` in the submissions repo is version-controlled and its
`Matches` column is cumulative, so differencing consecutive commits recovers, per cycle, exactly
which agents played and how many games each got. 30 snapshots were pulled. The drop cycle
(05:48 -> 12:31) was 220 games / 440 slots, which the per-agent deltas account for exactly:

| Agent | games | dMu | dMu/game | dSigma |
|---|---|---|---|---|
| incineroar (ours) | 60 | +0.819 | +0.0137 | **-0.003** |
| isilab-agent-c615ae7 | 20 | +0.402 | **+0.0201** | +0.001 |
| incineroar-z | 60 | +0.053 | +0.0009 | +0.028 |
| masked-royal | 40 | 0.000 | 0.0000 | +0.023 |
| litten | 40 | -0.065 | -0.0016 | +0.024 |
| anti-0 | 20 | -0.083 | -0.0042 | +0.010 |
| *(8 others)* | 20 each | ~0 | - | up |
| **wolfes-incineroar** | **60** | **-2.235** | -0.0372 | **-0.090** |

Two readings that do not depend on modelling:

- **sigma falls only on informative (surprising) results.** Twelve of fourteen agents had sigma
  rise (tau drift, expected outcomes). Only Wolfe's (-0.090) and Incineroar (-0.003) fell.
- **Masked Royal and Incineroar-Z are excluded as the beneficiaries.** Both played and neither
  gained mu, so the rating Wolfe's lost did not go to its siblings.

Inverting the TrueSkill update equations (beta=25/6, tau=0.028, no draws) under the hypothesis
that all 60 of Wolfe's games were against Incineroar best-fits **~26 losses of 60**; the sigma
residual (0.61 modelled vs 0.649 observed) says the schedule was not purely that pairing, but the
direction is not sensitive to the assumption. Wolfe's lost on the order of 40% of its games.

### 37.2 Local baseline — the same pairing, on our machine

```
runExp h2h 60 "<wolfe>" "<incineroar>"   seed 813001, fixed=1200 both sides
114-6 of 120   WR=95.0%   CI=[89.5%, 97.7%]   seat P1/P2 = 95%/95%
```

95% locally against ~57% in the league. The intervals are nowhere near each other, and the seat
split is clean, so this is not a P1/P2 artefact.

### 37.3 Timing: ruled out

The served-agent bench on an idle machine, full serving path including transport:

```
qualifier (35ms budget)   mean  25.6  p95  26.4  max  31.5   vs 40ms admission cap
league   (150ms budget)   mean 124.9  p95 128.4  max 130.3   vs 200ms cap
```

~70 ms of league headroom, and the agent self-limits between rollouts rather than overrunning.

Decisively, `ServerMain.kt` was read out of all three *deployed* commits:

| Deployed | qualifier | league | ramp |
|---|---|---|---|
| masked-royal `4ba9aab` | 35 ms | 150 ms | 12 |
| incineroar-z `863250b` | 35 ms | 150 ms | 12 |
| wolfes-incineroar `2fd1340` | 35 ms | 150 ms | 12 |

**All three are identical.** The session-6 qualifier change (35 -> 30 ms) landed in `28dae43`,
*after* the Wolfe's submission, and is not deployed. Host contention would have hit all three
agents equally; only one fell. Timing does not explain it.

### 37.4 The one real difference, and a weak lead

Wolfe's differs from Masked Royal in exactly one feature: `projectDefence`. Since the single loss
in section 36's 440-game run was on a `transporterSpeed=4.997` board, the hypothesis was that the
exact arrival projection is a liability when fleets arrive almost immediately.

```
runExp forensics 100 "<wolfe>" /tmp/wolfe_vs_mr.tsv "rhea:<masked royal>"   seed 813100
overall 121-79 of 200   WR=60.5%   CI=[53.6%, 67.0%]
```

| transporterSpeed | W-L | win rate | Wilson 95% |
|---|---|---|---|
| [2.00, 2.75) | 52-16 of 68 | **76.5%** | [65.1%, 85.0%] |
| [2.75, 3.50) | 24-20 of 44 | 54.5% | [40.1%, 68.3%] |
| [3.50, 4.25) | 20-26 of 46 | **43.5%** | [30.2%, 57.8%] |
| [4.25, 5.01) | 25-17 of 42 | 59.5% | [44.5%, 73.0%] |

There **is** a speed dependence: the slow and the 3.5-4.25 buckets have non-overlapping intervals,
so Wolfe's margin over Masked Royal is real on slow maps and gone in mid-fast ones. But the
pattern is **not monotonic** - the fastest bucket recovers to 59.5% - so "projectDefence fails at
high speed" is *not* supported as stated. With 42-68 games a bucket these are noisy. **Recorded
as a lead, not a finding.**

Note also the headline: 60.5% [53.6%, 67.0%] over Masked Royal reproduces the original gate.
Wolfe's is not broken relative to its predecessor on our machine.

`neutralRatio` was 0.25-0.40 in all 200 games, so that column carries no stratifying power.

### 37.5 Status

Not explained. Timing excluded, siblings excluded, strategy contradicted by 95% and 60.5% local
baselines. Remaining candidates are transient host contention during that one cycle, and ordinary
variance amplified by Wolfe's large sigma. **One cycle is one data point**; the decision was to
wait for the next rebuild rather than act or contact the organiser.

### 37.6 Incidental bug fixed

`ServerBench.session()` asserted a 35 ms qualifier budget as a literal while `ServerMain` now
defaults to 30 ms, so the session test printed `SESSION TEST FAILED` on a correct agent. Since
SUBMISSION.md's checklist requires `SESSION TEST PASSED`, this would have blocked a legitimate
release. It now reads `qualifierBudgetMs()` / `leagueBudgetMs()` from `ServerMain` directly
(commit `972a13c`).

### 37.7 Rollout-cost compensation — hypothesis raised and refuted

Every gate in this notebook compared configurations at `fixed=` **equal rollout counts**, which is
load-immune but silently gives the more expensive configuration compute it does not have under a
wall clock. Section 0 requires cost-changing parameters to be tick-matched; that rule was applied
to horizon and opponent models and **not** to `projectDefence`. Measured cost, `runExp bench` at
`budget=150`, conc=1, idle machine, rollouts per move:

| planets | Wolfe's | Masked Royal | Incineroar |
|---|---|---|---|
| 10 | 12050 | 11964 | 12733 (+5.7%) |
| 20 | 5967 | 6784 (+13.7%) | 7913 (+32.6%) |
| 30 | 3016 | 3511 (+16.4%) | 3774 (+25.1%) |

So the hypothesis: Wolfe's won its gates on rollouts it never gets in a real game. Test — hand the
opponent its measured cost advantage as extra rollouts and replay.

```
runExp h2h 100 "<wolfe>@1200" "<masked royal>@1364"    seed 814001
125-75 of 200   WR=62.5%   CI=[55.6%, 68.9%]   seat 62%/63%
runExp h2h  60 "<wolfe>@1200" "<incineroar>@1592"      seed 814002
113- 7 of 120   WR=94.2%   CI=[88.4%, 97.1%]   seat 92%/97%
```

| pairing | equal rollouts | cost-compensated | delta |
|---|---|---|---|
| vs Masked Royal | 60.5% | **62.5%** | +2.0 |
| vs Incineroar | 95.0% | **94.2%** | -0.8 |

**Refuted.** Both deltas are inside noise. The quality gain from `projectDefence` comfortably
outweighs the 13-33% rollout loss, and the gates were sound as run. The rollouts-per-move table is
kept because the cost itself is real and previously unquantified, but it does not explain anything
about the league.

### 37.8 Closing the section — the inference that probably failed

With timing, siblings, strategy and rollout cost all excluded, the weakest link is the one piece
of this section that was never evidence: **section 37.1 established which agents played in a
cycle, not which agents played each other.** The step from "Incineroar gained while Wolfe's lost"
to "Wolfe's lost to Incineroar" was an assumption, and the TrueSkill inversion in 37.1 inherits
it. Three independent local measurements (95.0%, 94.2%, and 62.5% against the sibling that was
actually ahead on the board) all contradict that assumption.

The most economical reading is therefore that the assumption is simply wrong: Wolfe's lost its
games to some other distribution of opponents, or to ordinary variance amplified by the largest
sigma on the board (0.718 at the time, against ~0.49 for a settled agent).

**Status: closed with no action.** Nothing was submitted, nothing was changed, no organiser
contact was made. Later cycles bear this out - the same pattern moved to Incineroar-Z
(-1.12 on 08-13 18:21) and then Masked Royal (-1.20 on 08-14 00:52) while Wolfe's recovered
+0.40 and returned to rank 1. It is family-wide rating convergence, not a defect in any one agent.

---

## 38. Session 7 — eleven candidates against the champion, and a measured noise floor

Brief: "use every trick under the sun to get a bot that beats Wolfe's a majority of the time",
including algorithms outside the RHEA/MCTS families. Everything below is measured against
`wolfes-incineroar` (commit `2fd1340`) at matched `fixed=` rollout budgets.

**Result: no candidate beat the champion. Four are significantly worse, the rest are null.**

### 38.1 The most useful number of the session: a self-match control

A cell in 38.3's sweep was intended to be a variant and, through a no-op string substitution, ran
**the champion against itself** - identical configuration, different RNG seed, so its true value is
exactly 50%.

| n | control reading | Wilson 95% |
|---|---|---|
| 60 games | **61.7%** | [49.0%, 72.9%] |
| 100 games | 46.0% | [36.6%, 55.7%] |
| 100 games | 53.0% | [43.3%, 62.5%] |

**A null cell read +11.7 points at n=60.** Section 35.4 warned that two 100-game blocks can differ
by 23 points; this is the same phenomenon measured directly against a known truth. The practical
rule: **a 60-game screen cannot resolve anything under about +12, and every sweep from now on
carries a self-match control cell.** Without it, the `evalPeriod=5` cell below (66.7%, flagged
*SIG*) would have been promoted to a 400-game gate on the strength of being 5 points above nothing.

### 38.2 New code, all default-off and shipped-inert

| switch | default | what it does |
|---|---|---|
| `squashMode` | `"level"` | `"total"` moves the tanh from each evaluation level to the rollout total |
| `mutPolicy` / `nrpaAlpha` | `"uniform"` / 1.0 | `"nrpa"` replaces uniform locus resampling with a learned Gibbs proposal (Rosin 2011; Cazenave GNRPA) |
| `accept` / `annealT0` / `annealT1` | `"greedy"` / 0 / 0 | `"metropolis"` accepts a worse candidate with `exp(-dE/T)`, geometric cooling over the move's budget, `T` scaled by `|best|` |
| `speedH` / `speedThresh` | 0 / 3.0 | `SpeedAdaptiveRheaAgent`: pick the horizon per game from `transporterSpeed` |

`ours.*` diff tests pass at every default, i.e. the champion is bit-identical.

Two implementation notes worth keeping. `squashMode="total"` holds the elimination contribution
**out** of the squash and re-adds it, because it is deliberately lexicographic (section 26 measured
it inert above ~4000) and squashing it to +/-`evalSquash` would silently destroy that. The
annealing path keeps an **elite** genome: the Metropolis walk may wander downhill but the move
actually played is never worse than the best configuration the walk visited.

### 38.3 Results

All cells vs the champion. Control readings quoted alongside their own batch.

| Candidate | n | W-L | win rate | Wilson 95% | verdict |
|---|---|---|---|---|---|
| `sqMode=total` | 60 | 14-46 | **23.3%** | [14.4%, 35.4%] | **significantly worse** |
| `macro=2` | 60 | 17-43 | **28.3%** | [18.5%, 40.8%] | **significantly worse** |
| `src=6,tgt=6` | 60 | 22-38 | 36.7% | [25.6%, 49.3%] | **significantly worse** |
| `src=8,tgt=8` | 60 | 25-35 | 41.7% | [30.1%, 54.3%] | negative |
| `horizon=28` | 120 | 53-67 | 44.2% | [35.6%, 53.1%] | null/negative |
| `tail=240` | 60 | 27-33 | 45.0% | [33.1%, 57.5%] | negative |
| speed-adaptive h60/h42 | 200 | 96-104 | 48.0% | [41.2%, 54.9%] | **null** |
| `accept=metropolis` T0=0.05 | 100 | 48-52 | 48.0% | [38.5%, 57.7%] | **null** (control 46.0%) |
| `accept=metropolis` T0=0.01 | 100 | 47-53 | 47.0% | [37.5%, 56.7%] | **null** (control 46.0%) |
| `horizon=60` | 120 | 59-61 | 49.2% | [40.4%, 58.0%] | null overall - see 38.4 |
| `horizon=56` | 60 | 33-27 | 55.0% | [42.5%, 66.9%] | below the 61.7% control |
| `pmut=0.25` | 60 | 33-27 | 55.0% | [42.5%, 66.9%] | below the 61.7% control |
| `evalPeriod=5` | 60 | 40-20 | 66.7% *SIG* | [54.1%, 77.3%] | +5.0 over a null control |
| `mutPolicy=nrpa` a=1.0 | 100 | 18-82 | **18.0%** | [11.7%, 26.7%] | **significantly worse** |
| `mutPolicy=nrpa` a=0.1 | 100 | 46-54 | 46.0% | [36.6%, 55.7%] | null (control 53.0%) |

### 38.4 The one lead, raised and closed inside the session

`horizon=60` is flat overall but its forensics dump stratifies monotonically by map speed:

| transporterSpeed | horizon=60 win rate | Wilson 95% |
|---|---|---|
| [2.0, 3.0) | **61.1%** | [44.9%, 75.2%] |
| [3.0, 4.0) | 47.9% | [34.5%, 61.7%] |
| [4.0, 5.01) | **38.9%** | [24.8%, 55.1%] |

Mechanism predicted in advance: the horizon is a tick count, but a tick buys less strategic
progress when fleets fly faster, so a fixed 42 covers ~2.5x as many arrivals at speed 5.0 as at
2.0. `horizon=28` shows **no mirror-image effect** (50.0 / 38.6 / 44.1), which already undercut it.

Rather than spend ~600 games resolving buckets whose intervals overlap, the shippable candidate was
built (`SpeedAdaptiveRheaAgent`, horizon 60 below speed 3.0 and 42 above) and played directly:
**48.0% over 200 games, [41.2%, 54.9%]**. Closed. Given 38.1, a 22-point gradient over buckets of
36-48 games is inside what this harness produces from nothing.

### 38.5 Why the two algorithm changes failed

**Metropolis annealing is a clean null, and the regime explains it.** The genome is a vector of
discrete spins and the rollout value is its energy, so the (1+1) climber is literally
zero-temperature Potts sampling and annealing is the principled version of `restartAfter`. But the
search runs **~60,000 rollouts per move over 126 loci**. At that sample-to-dimension ratio the
existing restart already escapes what there is to escape; temperature buys nothing. Annealing pays
when samples are scarce relative to ruggedness, and this is the opposite regime.

**NRPA failed twice, the first time on a bug of mine.** `polW` persisted across moves, so a policy
learned on move 1 steered mutation on move 50 of a changed board, and the weights accumulated
unbounded over 2000 ticks until the softmax was effectively deterministic - at which point both
mutation *and* `restartAfter` stop exploring and the search freezes. `polW?.fill(0.0)` in
`beginMove` fixes it and moved a=0.1 from 12.0% to 46.0%. But the corrected result is a clean
dose-response: **harm is monotone in the adaptation rate** (a=1.0 -> 18.0%, a=0.1 -> 46.0%,
a=0 -> the shipped operator by construction). Concentrating the proposal distribution removes the
diversity a (1+1) climber depends on. The uniform operator is not a placeholder; it is the right
choice for this search.

### 38.6 Status

**No change to any deployed agent. Nothing submitted. Nothing contacted.** Wolfe's Incineroar
remains the champion, now against eleven candidates including two search algorithms from outside
the RHEA family. Section 35's finding that the champion sits at a measured optimum survives an
attack from four directions it had not been attacked from (acceptance rule, proposal distribution,
objective shape, map-adaptive depth).

Banked for any future session: the **noise floor of 38.1**, and the rollouts-per-move cost table of
37.7 (`projectDefence` costs 13-33% of search on 20-30 planet boards).

---

## 39. Session 8 — anti-1 revealed, a dead instrument, and the source-side twin that does not exist

Brief: "dissect the weak point of anti-1 so we can beat it more often, without overfitting and
losing to other bots", then measure the result against Necrozma, Wolfe's, the anti replica, and
Masked Royal.

**Result: no change to any deployed agent.** The candidate (`dusk-necrozma`) screened null. The
session's value is in two things that are not a win: an intelligence windfall on the rank-4 agent,
and a structural finding that closes an entire direction of future work.

### 39.1 The windfall — anti-1 is fully described by its own authors

On 2026-08-10 the organiser updated `simonlucas.github.io/planet-wars-rts` (commits `dcf5b91`,
`978ba5f`) with a CoG 2026 rules page and two PDFs from WCCI 2026. Archived locally at
`rival-archive/anti-wcci/`. Until now `anti-1` was unreadable (private repo, no logs, no papers -
NECROZMA.md 14). It is now the best-documented agent in the field except our own.

**Who.** Team Anti, University of Pretoria: Aren Repko, Alec Watson, Daniel Geerdink. Supervisors
Prof. Nelishia Pillay, Dr. Thambo Nyathi. `anti-1` won IEEE WCCI 2026.

**How it was built.** An LLM-driven (1+1) hill climber over the agent's *source code*: one
structural mutation per iteration, promoted only if it beats the current champion in self-play by a
fixed win-rate threshold. **20 promotions over 558 iterations (3.6% acceptance).** Structurally the
same loop as ours; the mutation operator is an LLM edit rather than a human hypothesis, and the
acceptance test is self-play rather than a pre-registered gate.

**What it is.** Not a planner. Per their slides: candidate fleet dispatches, each constrained by a
per-planet survival calculation, ranked by a multi-factor heuristic, with the top candidates
validated by forward simulation inside a fixed 45ms budget; simulation horizon extended dynamically
for the best candidates; threat response that reinforces at-risk planets and *abandons those that
cannot be defended*; neutral expansion weighted by growth rate, proximity, and "strategic position".
It evaluates single dispatches for the current turn. Our genome is a 42-tick macro-action sequence.
**That is the real difference between the two agents.**

**Their stated limitation, verbatim:** they would like to model the opponent's moves "instead of
assuming static moves for forward models". Their rollouts assume the opponent does nothing.

**The tell.** Their published round robin (top 7 distinct from 37 entries):

| anti-1 vs | win rate |
|---|---|
| anti-0 | 76.0% |
| teamtitansagentv3 | **80.5%** |
| gnn_cont999_128_top64 | 82.8% |
| nanaboshi08271 | 97.2% |
| adversarial-dba | 98.1% |
| galacticarmada | 99.4% |
| **overall** | **89.0%** |

94-99% against every RL, GNN and heuristic entry - and 80.5% against the one agent described as
"human heuristics *together with forward planning*". **Their margin collapses by 15 points against a
planner**, which is what 558 iterations of self-play against a greedy lookahead would predict.

**Two rules facts banked from the same update.** The round robin is over **distinct** entries, so
our ranks 1/2/3 collapse to one slot (almost certainly Wolfe's) - the podium sweep is a leaderboard
artifact, not three results. And the deciding statistic is *"Overall = mean of per-opponent win
rates (each opponent weighted equally)"*: **flat weighting**, so beating galacticarmada counts
exactly as much as beating anti-1. Section 36's 439-1 over the readable field is on-target for this
metric. Deadline is Aug 30 **Anywhere on Earth** (midnight UTC-12).

### 39.2 AntiReplicaAgent — faithful to the slides, and a dead instrument

`ours/sparring/AntiReplicaAgent.kt`, built from the published description: survival-constrained
candidate generation, multi-factor ranking, elimination-round forward simulation on `FastSim` with
resumed snapshots, phase-aware aggression, and a deliberately static opponent in rollouts. Budget is
count-bounded (`fixedEvals`, one eval = one simulated tick) rather than wall-clock, matching the
sebba/warrior convention so results are load-immune. Also added `xvsx` mode to `RunExp.kt`: every
existing head-to-head mode pins a seat to a Rhea config, so calibrating a new sparring partner
against the *existing* field was not expressible.

| AntiReplica[1200] vs | n | win rate |
|---|---|---|
| CarefulRandom | 100 | 100.0% |
| PassivePuncher | 100 | 98.0% |
| GreedyHeuristic | 100 | 87.0% |
| TitansHeuristic (V1) | 100 | 78.0% |
| PlanetWarriorV2[1200] | 30 | 63.3% |
| GalacticArmada | 100 | **27.0%** |
| Sebba14Champion[1200] | 100 | 2.0% (~200x compute mismatch, meaningless) |

**The replica is not a stand-in for anti-1 and must never be treated as one.** Real anti-1 beats
galacticarmada **99.4%**; the replica manages **27.0%** against our port of the same agent, whose
constants are copied as-is from Priwinn's public source. A five-slide deck describes an
architecture, not an agent - the twenty accepted structural mutations that made it strong are not in
any slide.

One near-miss to disarm explicitly: the replica beats our `TitansHeuristic` 78.0% and real anti-1
beat `teamtitansagentv3` 80.5%. **That is a coincidence, not a calibration.** Our port is TeamTitans'
V1-era `StrategicHeuristicAgent`; `teamtitansagentv3` is a different and much stronger private agent.

### 39.3 Baseline matrix — which instruments can actually resolve anything

Champion is `wolfes-incineroar` (`2fd1340`) at `fixed=1200`; all cells 120 games, mirrored.

| Wolfe's vs | W-L | win rate | Wilson 95% | sig | verdict |
|---|---|---|---|---|---|
| AntiReplica[1200] | 120-0 | **100.0%** | [96.9%, 100%] | yes | **dead instrument, zero resolving power** |
| Masked Royal | 72-48 | **60.0%** | [51.1%, 68.3%] | **yes** | reproduces the original gate |
| Necro[fixed=1200] | 64-56 | 53.3% | [44.4%, 62.0%] | no | **the live instrument** |

The Masked Royal cell is the session's quality control: Wolfe's gated at **61.5%** over 200 games
when it shipped, and reads **60.0%** here on a fresh seed. The harness reproduces a known result to
within a point.

**This is why the anti-counter line of attack was abandoned rather than pursued.** An opponent that
cannot take a single game off the champion cannot tell us whether a candidate is better or worse
than the champion. Tuning against it would have fit our own reconstruction of anti, which is exactly
the overfitting the brief forbade, with an extra layer of self-deception on top. Necrozma, dead even
and not significant, is the only external cell with room to move.

### 39.4 dusk-necrozma — `projectSource`, and a hypothesis that was half false

Premise: `projectDefence` made *target* pricing exact (section 27), and the symmetric half was never
done - `selectSources` ranks candidate sources by `s.ships[i]` alone, with no awareness of what is
inbound to them. Implemented as `projectSource: Boolean = false` on `RheaAgent`, token `projectSrc`
in `RunExp`, reusing `buildEvents`/`project()`; the ranking key becomes `min(current ships, worst
dip in ships-still-ours across that planet's inbound arrivals)`. Candidate set and `srcRanks` are
untouched and the key only ever moves downward.

**The literal framing is vacuous, and this was established before measuring.** `decodeGene` runs at
the rollout step the action is applied on - decode, then `s.stepAs(...)` in the same iteration. The
launch time *is* now, so `s.ships[src]` is **exact by construction**. There is no sizing error on the
source side analogous to the one `projectDefence` fixed on the target side. The only non-vacuous
reading left is the *ranking key*.

**And a prior result contradicts even that.** NECROZMA.md 7.3(5), verbatim: *"Do NOT widen source
selection."* `srcMode=union` cost **31 points** (37.5%, n=16), and the stated mechanism generalises
to any source re-ranking - the genome indexes into a ranked list, so changing the ranking changes
what every gene value means and the shift buffer stops carrying information across ticks. This was
recorded in the KDoc as the leading a-priori explanation *before* the cells were run.

Two judgement calls worth keeping. A source projected to be **lost is not demoted** - its key stays
`s.ships[i]`, because demoting it is a *preference* ("prefer safe sources") and it would silently
delete the evacuation option, since every ship on a doomed planet is launchable right now. And one
real bug was caught and fixed mid-session: `projOwner` from `project(s,j,st,who)` is the owner
*before* step `st` resolves, so a planet killed by its **first** inbound fleet still reports
`projOwner == who` with a negative remainder; the first implementation drove that key to 0, a full
veto in exactly the case the design protects. Guarded with `if (free < 0.0) return cur`. No number
below came from the buggy version.

### 39.5 Results — null at both budgets

| # | cell | n | W-L | win rate | Wilson 95% | sig |
|---|---|---|---|---|---|---|
| 1 | null control, champion vs champion (seed 91010) | 60 | 33-27 | **55.0%** | [42.5%, 66.9%] | no |
| 2 | candidate vs champion @`fixed=1200` (seed 91011) | 120 | 65-55 | **54.2%** | [45.3%, 62.8%] | no |
| 3 | candidate vs champion @`fixed=2400` (seed 91012) | 120 | 65-55 | **54.2%** | [45.3%, 62.8%] | no |
| 4 | candidate vs `necro:fixed=1200` (seed 91013) | 120 | 68-52 | 56.7% | [47.7%, 65.2%] | no |

**Every cell is inside the 38.1 noise floor**, and the provably-inert control read **+5 points** on
the same harness - that is the honest yardstick for how much of 54.2% is real.

The screening rule (accuracy fixes hold or grow at higher budget, tuning decays) reads 54.2% ->
54.2%, i.e. flat. **This is not "the accuracy-fix pattern".** The rule discriminates between two
*real* effects; both readings here are null, and the flatness of a null is the flatness of zero.
Calling it a transfer would be reading structure into noise.

**Liveness check** - a null and a silently-inert flag look identical, so cost was measured
separately (`runExp bench`, single-threaded, time-budget mode):

| planets | rollouts/move OFF | ON | delta |
|---|---|---|---|
| 10 | 1637 | 1657 | +1.2% (noise) |
| 20 | 863 | 766 | **-11.2%** |
| 30 | 440 | 408 | **-7.3%** |

The flag does real work and costs 7-11% of search at 20-30 planets. Zero measurable benefit, real
cost: **strictly negative for deployment.**

### 39.6 The finding worth banking — there is no source-side twin

The reusable result is not the candidate, it is the asymmetry that killed it:

> **`projectDefence` has no source-side twin, because a source's state at launch time is already
> exact.** `decodeGene` commits out of `s.ships[src]` on the step the action is applied, so there is
> no forecasting error to correct. The only thing left on the source side is a *ranking*, and
> NECROZMA.md 7.3(5) already establishes that re-ranking sources is at best free and at worst
> catastrophic, because gene-value semantics are tied to rank order.

This also sharpens *why* `projectDefence` gated, correcting the loose reading in section 27's
summary: it fixed the **action encoding** - what fleet size a gene decodes to, the `sizeFloor`
family - and not merely a ranking. The ranking half of that mechanism has never paid, in any
session. **No future session should look for a source-side projection fix; it does not exist.**

Section 35's project law survives intact and is now better specified. Knowledge-side changes gate
only when the knowledge reaches the *action encoding*. Knowledge that only reorders a candidate list
has produced twelve nulls and one 31-point loss.

### 39.7 Status

**No change to any deployed agent. Nothing submitted. Nothing contacted.** `projectSource` stays in
as a documented, defaulted-off, measured parameter (as `reinforceGate` does), so the negative result
is preserved rather than lost; the champion path is bit-identical with the flag off.

Running total since Wolfe's Incineroar shipped: **twelve consecutive nulls** (eleven in section 38,
one here). That is the shape of a converged search, not a run of bad luck. Board at 2026-08-18
16:51: ranks **1, 2, 3** (39.62 / 37.98 / 37.04), best non-ours agent `anti-1` at 36.22, margin
**3.40 mu**, field silent since Aug 11, no `anti-2`, 12 days to deadline.

Banked for any future session: **39.1** (anti-1's architecture, provenance, and the flat
mean-of-per-opponent-win-rates scoring rule), **39.3** (the replica is a dead instrument; Necrozma
is the live one), and **39.6** (no source-side twin exists).
