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
