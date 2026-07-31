# Planet Wars RTS — Competitive Intelligence

Target: #1 on the rolling spring-2026 TrueSkill leaderboard, IEEE CoG 2026 (deadline Aug 30, 2026).
Ground truth for Section A = local clone at `/Users/manan/WORK/COG/planet-wars/agent-repo`
(github.com/SimonLucas/planet-wars-rts, HEAD `f16cf92`).

---

## A. League Evaluation Config (exact facts, with file references)

### A.1 The actual league loop

`start_league.sh` → tmux → `run_shrink_log_league.sh N`, which per cycle runs:

```
python -m league.process_completed_submissions   # pull new closed issues into DB
python -m league.launch_agents                   # podman build + run each agent container
python -m league.run_agents_trueskill            # PLAY 10 PAIRINGS
python -m league.league_ratings --reset --order time   # FULL TrueSkill rebuild from scratch
python -m league.export_leaderboard_md
python -m league.commit_leaderboard_to_git
sleep 4h
```

- `run_league.sh` is the older variant and calls `run_agents_uniform` (strict uniform pair sampling).
  The live loop (`start_league.sh` → `run_shrink_log_league.sh`) uses `run_agents_trueskill`.
- **Cadence: one cycle every ~4 hours**, 10 pairings per cycle (`main(10)` at
  `app/src/main/python/league/run_agents_trueskill.py:561`). Each pairing = 20 games (see A.3).
  So roughly **200 games per 4 h across the whole 40+ agent pool** — expect *slow* rating movement.
- League id = **5** (`run_agents_trueskill.py:45`, `run_agents_from_db.py:39`).
- Season/phase = `spring-2026`; agent repos cloned to `~/spring-2026/agents`
  (`app/src/main/python/league/config.py`).

### A.2 Pair selection (this matters for how fast you climb)

`app/src/main/python/league/scheduler.py::choose_next_pair`:

- Focal agent `i` = argmax of `0.1*mu + 100*sqrt(log(T+1)/(played+1))` — i.e. **massively
  exploration-weighted**: a brand-new agent with 0 games is selected as focal essentially every
  time until it has played a lot. A new submission gets played *a lot* immediately.
- Opponent `j`: with prob `P_EXPLOIT = 0.25` restricted to top-8 by μ, else the whole pool;
  scored by `10 * TrueSkill match-quality(i,j) − 0.2 * (times this pair has already met)`.
  Match quality peaks when μ's are close ⇒ **you get matched against agents near your own rating**.
- Consequence: to reach #1 you must beat anti-1 head-to-head; you can't farm weak agents, because
  once your μ rises the scheduler pairs you with the top of the table.

### A.3 How a single pairing is run

Python side (`run_agents_trueskill.py:348`) shells out to Gradle:

```
./gradlew runRemotePairEvaluation --args=<portA>,<portB>,10,200
```

- `GAMES_PER_PAIR = 10` (`run_agents_trueskill.py:26`)
- `REMOTE_TIMEOUT = 200` ms (`run_agents_trueskill.py:29`) — **this is the per-move budget in
  the live league, not 50 ms.** (The competition pages advertise 50 ms; the code passes 200 ms.
  `RunRemotePairEvaluation.kt:39` and `RoundRobinLeague.kt:87` default to 50 ms if not supplied,
  and the submission qualifier uses 40 ms — see A.8.)

`app/src/main/kotlin/games/planetwars/runners/RunRemotePairEvaluation.kt`:

- Builds **one** `GameParams` via `GameParamGenerator.randomParams()` for the whole invocation
  (line 42), then `RoundRobinLeague(listOf(agentA, agentB), gameParams=params, gamesPerPair=10,
  runRemoteAgents=true, timeout=200)`.
- `RoundRobinLeague.runRoundRobin()` plays both orderings (A as P1 vs B as P2, then B as P1 vs
  A as P2), 10 games each ⇒ **20 games per pairing, seat-balanced**, all sharing the same
  GameParams but with a **fresh random map each game** (`newMapEachRun = true`,
  `GameRunnerCoRoutines.runGame():32`).
- Wins are reconstructed from win-rate percentages:
  `winsA = round(winRateA/100 * 20)`, `draws = 20 − winsA − winsB` (`RunRemotePairEvaluation.kt:77-79`).
- `store_matches()` inserts **one Match row per win**; **draws are silently discarded** and never
  reach TrueSkill (`run_agents_trueskill.py:443-484`, `league_ratings.py:159`).

### A.4 The game loop, timing, and the P1/P2 timing asymmetry

`app/src/main/kotlin/games/planetwars/runners/GameRunnerCoRoutines.kt`:

```kotlin
val action1 = scope.async(Dispatchers.Default) { agent1.getAction(state.deepCopy()) }
val action2 = scope.async(Dispatchers.Default) { agent2.getAction(state.deepCopy()) }
val time1 = measureTimeMillis { action1Result = withTimeoutOrNull(timeoutMillis) { action1.await() } }
val time2 = measureTimeMillis { action2Result = withTimeoutOrNull(timeoutMillis) { action2.await() } }
```

Facts that follow:

1. **Simultaneous moves.** Both agents get a `deepCopy()` of the same `GameState` and act on it.
2. **Timeout ⇒ `Action.doNothing()` for that tick** (line 81-83). It is not a loss, just a wasted
   tick. The pending coroutine is then cancelled (`job.cancelChildren()`), which is the source of
   the `ClosedReceiveChannelException` / WS-reset quarantine path in the Python driver.
3. **There is no wall-clock pacing.** No `delay()`, no 20 Hz clock. The tick advances as soon as
   both actions return. "20 Hz / 50 ms" on the competition pages is nominal; in practice the game
   runs as fast as the two agents answer. Being fast makes games finish faster but confers no
   in-game advantage.
4. **Asymmetry / exploit:** the two timers are *sequential*. Agent 2's 200 ms window only starts
   after agent 1's await has returned. If agent 1 burns its full 200 ms, agent 2 effectively has
   up to ~400 ms of wall clock before it is cut off, and its `timeoutCount`
   (`it > timeoutMillis`, line 130-131) under-reports. Seat P2 is materially more forgiving of
   slow moves. Since seats are balanced 10/10, don't rely on it — but do budget to ~150 ms so you
   never time out in the P1 seat.

### A.5 Win condition — **in-transit ships do NOT count**

`app/src/main/kotlin/games/planetwars/core/ForwardModel.kt:64-75`:

```kotlin
fun getShips(player: Player) = state.planets.filter { it.owner == player }.sumOf { it.nShips }
fun getLeader(): Player { ... if (s1 == s2) Neutral else if (s1 > s2) Player1 else Player2 }
```

- Ships are **subtracted from the source planet the instant a transporter launches**
  (`applyActions`, line 37) and only re-added on arrival (`transporterArrival` → `pending` →
  `updatePlanets`). **Ships in flight at the final tick are simply lost.**
- Same in the Python model (`app/src/main/python/core/forward_model.py:59-67`).
- **Actionable:** hard end-game rule — stop launching around `maxTicks − ceil(maxDistance /
  transporterSpeed)`; recall nothing, just hold. With `transporterSpeed ∈ [2,5]` and a 640×480
  board, a long hop is ~400–800 px ⇒ **80–400 ticks of flight**. At speed 2.0 a cross-map launch
  inside the last ~400 ticks is a pure donation. Also verify: the *margin* doesn't matter, only
  the sign — a 1-ship win counts the same as a wipe-out, so late-game risk should be minimised.
- Terminal: `state.gameTick > params.maxTicks` (2000) **or** either player owns zero planets
  (`isTerminal`, line 52-58). Exact ship tie ⇒ `Neutral` ⇒ draw ⇒ discarded from ratings.
- `nShips` is a `Double` (fractional ships). Neutral capture: incoming is netted
  (`p1 − p2`) then subtracted from the neutral garrison; overflow flips ownership with
  `nShips = -nShips` (`updateNeutralPlanet`, line 121-135). Own-planet growth `+= growthRate`
  **every tick** and happens *before* combat resolution (`updatePlayerPlanet`, line 137-152).

### A.6 Action space constraint

`ForwardModel.applyActions` (line 28-50): an action is legal only if
`source.transporter == null && source.owner == player && source.nShips >= action.numShips`.

- **One transporter in flight per planet at a time**, and **one `Action` per player per tick** —
  the runner takes a single `Action` from each agent. Action bandwidth is the scarcest resource
  in the game: with 30 planets and 2000 ticks you get at most 2000 launches total, but each
  planet is blocked while its transporter is in flight.
- Illegal actions are silently dropped (`nFailedActions++`) — no penalty, but a wasted tick.

### A.7 Randomized GameParams (what you must generalize over)

`app/src/main/kotlin/games/planetwars/core/GameParamGenerator.kt` — sampled **once per pairing**:

| Param | Value / range |
|---|---|
| `numPlanets` | `rng.nextInt(10, 31)` rounded **up to even** ⇒ {10,12,…,30} (31→32 is possible) |
| `initialNeutralRatio` | Uniform(0.25, 0.35) |
| `minGrowthRate` / `maxGrowthRate` | fixed 0.05 / 0.2 (per-planet growth ~U(0.05,0.2)) |
| `transporterSpeed` | Uniform(2.0, 5.0) |

Everything else is `GameParams` defaults (`GameParams.kt`): `width=640, height=480,
edgeSeparation=25, radialSeparation=1.5, growthToRadiusFactor=200, maxTicks=2000,
min/maxInitialShipsPerPlanet=2/20, newMapEachRun=true`.

**Map generation** (`GameStateFactory.kt`): planets are laid out only in the **left half**
(`x < width/2`) and then **point-reflected** through the centre to make the right half ⇒ maps are
perfectly **symmetric and fair**; P1 and P2 start mirrored. `planet.radius = growthRate * 200`, so
**bigger planets literally grow faster** and are visually identifiable. Neutral count is
`(numPlanets * neutralRatio).toInt() / 2` per side, laid down first.

**Your agent receives the params**: `prepareToPlayAs(player, params, opponent)` is called at the
start of *every* game with the actual `GameParams` object, so `transporterSpeed`, `numPlanets`
and `maxTicks` are known — use them (e.g. flight-time estimates, end-game cutoff).

**Opponent identity is hidden**: `RemoteAgent.prepareToPlayAs` sends `opponent ?: "Anonymous"`
and the runner never passes a real name (`GameRunnerCoRoutines:35`). You must fingerprint by
behaviour, not by name.

### A.8 Observability

**Fully observable only.** The league path (`RunRemotePairEvaluation` → `RoundRobinLeague` →
`GameRunnerCoRoutines` → `RemoteAgent.getAction(GameState)`) passes the complete `GameState`
including the opponent's planets *and* every in-flight `Transporter` (position, velocity, owner,
source, destination, nShips). Partial observability exists in the codebase
(`games/planetwars/partial/*`, `UnifiedGameRunner(partialObservability=true)`) but is **not**
wired into the league. AAMAS 2026, WCCI 2026 and CoG 2025 were all explicitly fully observable
(`competitions/*.md`). Assume CoG 2026 is too, but keep the unified-agent adapter in mind as
cheap insurance.

### A.9 Submission → league admission pipeline

1. Open an issue on `SimonLucas/planet-wars-rts-submissions` with a YAML block
   (`id`, `repo_url` pointing at a **commit**, optional `commit`). `submit_entry.md`.
2. Bot (`runner_utils/process_issue.py`) clones (60 s timeout), checks out the commit, detects
   project type **from the Dockerfile**, `podman build`, `podman run -d -p <free>:8080`.
3. Runs `./gradlew runEvaluation --args=<port>` — `runners/EvaluateAgent.kt`:
   - **timeout = 40 ms per move** (line 46) — *stricter than the league's 200 ms*
   - `gamesPerPair = 3`, `GameParams(numPlanets = 20, maxTicks = 1000)` (lines 50-52) — **fixed
     params, not randomized, and half-length games**
   - baselines: `CarefulRandomAgent`, `GreedyHeuristicAgent` (lines 54-57)
   - ⇒ 6 games per baseline (3 as P1 + 3 as P2), 12 games total; posts `AVG=<win%>` to the issue.
   - Whole evaluation is killed at 300 s (`run_evaluation`, `timeout_seconds=300`).
4. `league/process_completed_submissions.py` scans **closed** issues, greps the last comment for
   `AVG=`, and admits the agent only if `AVG >= MIN_AVG_SCORE = 60.0` (line 26).
5. `league/launch_agents.py` clones to `~/spring-2026/agents/<slug>-<commit8>`, runs
   `./gradlew build` on the host if a `gradlew` exists, `podman build`, `podman run -d
   -p <port>:8080`, and registers an `AgentInstance`. Containers are long-lived and reused;
   they are only restarted on failure.

**Gotchas that will bite:**
- Must **EXPOSE 8080** literally in the Dockerfile or `validate_submission` rejects it.
- Image must be self-contained; **no network at runtime**.
- The 40 ms qualifier is the real gate for a heavy search agent. Build in an adaptive budget:
  read the clock, and if moves are being cut off, shrink the search. A search agent tuned to
  200 ms that blows 40 ms every tick will do-nothing its way through qualification.
- Only *closed* issues are ingested — the organiser closes them after evaluation.

### A.10 Hardware / resource limits

**There are none enforced.** `podman run` is issued with no `--cpus`, `--memory`, `--cpuset-cpus`
or `--pids-limit` (`launch_agents.py:267-276`, `process_issue.py::build_and_launch_container`).
Only `--log-driver none` is injected, and that only for the podman calls made by the match driver
(`_run_podman`). Implications:

- Your container may use **all cores**. Multi-threaded / parallel rollouts are legal and
  unconstrained by the harness. (Fair-play clause in `competitions/competition_terms.md` §6
  forbids exploiting infrastructure; hogging every core while ~40 containers idle is a grey area,
  but parallel search inside your own budget is clearly normal and is what everyone does.)
- Everything runs on **one host** (localhost websockets, ports found via `find_free_port`).
  All 40+ agent containers sit resident simultaneously ⇒ RAM pressure is real; keep your image
  and heap modest so you are never the container that gets OOM-killed and quarantined.
- Java baseline is `eclipse-temurin:20-jdk`; Python baseline `python:3.11-slim`. You choose your
  own base image.

### A.11 The RPC protocol (and a free speedup)

- `ws://localhost:<port>/ws`, JSON-RMI (`json_rmi/`): `init` → `{objectId}`, then `invoke`
  with `method` ∈ {`prepareToPlayAs`, `getAction`, `getAgentType`, `processGameOver`}, then `end`.
- **One agent object is created per websocket session and reused for every game in the pairing.**
  `GameAgentServer.kt:43-48` creates the instance on `init`; `RemoteAgent` connects once
  (`connectOnceIfNeeded`) and **`processGameOver` / `end` are never called by
  `GameRunnerCoRoutines`** (only `UnifiedGameRunner` calls them, which the league does not use).
  ⇒ **Your agent keeps state across all 20 games of a pairing.** You may accumulate an opponent
  model over the block, cache per-map precomputations, warm up JIT, and adapt after losses.
  This is the single most under-exploited feature of the harness.
- `prepareToPlayAs(player, params)` is invoked at the start of each game — use it as the
  per-game reset hook, and as the counter that tells you which game of the block you're in.
- **The sample Kotlin server prints the full deserialized request every frame**
  (`GameAgentServer.kt:38`: `println("Frame $frameCount; Received: $request")`). That
  string-formats the entire GameState ~2000× per game. If you build on the sample server,
  **delete those printlns** — it is free latency.
- `getAgentType()` string is what appears on the leaderboard, and `RemoteAgent` appends
  `" (Remote)"`.

### A.12 TrueSkill settings and leaderboard ordering

`app/src/main/python/league/league_ratings.py:17-24`:

| Setting | Value |
|---|---|
| `mu0` | 25.0 |
| `sigma0` | 25/3 ≈ 8.3333 |
| `beta` | 25/6 ≈ 4.1667 |
| `tau` | (25/3)/300 ≈ **0.02778** (deliberately low → σ collapses and stays collapsed) |
| `draw_probability` | **0.0** — draws are ignored entirely; schema requires a winner |
| σ floor | `MIN_SIGMA_ABS = 1e-3` |

- Custom hand-rolled TrueSkill (not the `trueskill` package), 1v1 only, **one update per game**
  (each of the 20 games in a pairing is a separate Match row ⇒ 20 sequential updates).
- Ratings are **fully rebuilt from scratch every cycle** in chronological order
  (`league_ratings --reset --order time`), so history is re-consumed, not incrementally patched.
- **Leaderboard is ordered by the conservative score μ − 3σ**, with μ as tiebreak
  (`export_leaderboard_md.py:52,66`; also `league_ratings.export_ratings_markdown(k=3.0)` and
  `round_robin_top_n.py:59`). The `results/round_robin_anti.md` table you're benchmarking against
  is sorted by μ − 3σ too.
- With ~200 games played per agent, σ is already ≈0.5–0.7 for the top agents, so **μ − 3σ ≈ μ − 2**
  and rank is effectively μ. To beat anti-1 you need μ > 38.2, i.e. roughly a **>76% win rate
  against anti-1 itself** — not just a good record versus the field.
- Note the organisers already flagged TrueSkill as unstable once: for **CoG 2025 they abandoned
  the TrueSkill ranking and ranked on average win rate**, verified by head-to-head
  (`competitions/IEEE_CoG_2025.md`, "Update"). **Optimise for raw head-to-head win rate against
  the top 4, not for a rating quirk** — that is the metric that survives both schemes.

### A.13 Head-to-head snapshot (from `results/round_robin_anti.md`, dated 2026-06-23)

> **Stale — superseded by §B.0**, which has the live `results/spring-2026/leaderboard.md` fetched
> 2026-07-31. The table below is retained only because it is the one source of *head-to-head*
> win rates among the top 7; no head-to-head file has been published for the current league.
> Since it was written, **teamtitansagentv3 has overtaken anti-0** for rank 2.

| Rank | Agent | μ | σ | μ−3σ | Overall WR (mean of per-opponent WR) |
|---|---|---|---|---|---|
| 1 | anti-1-8c8bf1c | 38.210 | 0.684 | 36.159 | 89.0% |
| 2 | anti-0-b1b8324 | 34.435 | 0.631 | 32.541 | 69.9% |
| 3 | teamtitansagentv3-256baf2 | 33.957 | 0.543 | 32.330 | 69.0% |
| 4 | gnn_cont999_128_top64-97050fd | 32.378 | 0.543 | 30.750 | 58.0% |
| 5 | nanaboshi08271-5ea4531 | 28.417 | 0.540 | 26.796 | 35.8% |
| 6 | adversarial-dba-ba51c9e | 25.965 | 0.519 | 24.408 | 16.0% |
| 7 | galacticarmada-ecd6ae8 | 24.114 | 0.504 | 22.603 | 12.4% |

Head-to-head highlights: anti-1 beats anti-0 76%, teamtitans 80.5%, gnn 82.8%, and ≥97% versus
everything below. anti-0 beats teamtitans only 57% and gnn 60.5% — **anti-0 is roughly
teamtitans-class; anti-1 is a genuine step above the whole field.**

---

## B. Rival Agents

### B.0 Live standings — `results/spring-2026/leaderboard.md`, fetched 2026-07-31 (data stamped 2026-07-30 01:27)

**This supersedes the stale `results/round_robin_anti.md` in the local clone.**

| # | Agent | μ | σ | μ−3σ | Matches | Notes |
|---:|---|---:|---:|---:|---:|---|
| 1 | anti-1-8c8bf1c | 37.653 | 0.608 | 35.830 | 5 680 | Kotlin, private |
| 2 | **teamtitansagentv3-256baf2** | 34.872 | 0.548 | 33.228 | 18 020 | **has overtaken anti-0** |
| 3 | anti-0-b1b8324 | 33.828 | 0.527 | 32.248 | 4 980 | |
| 4 | gnn_cont999_128_top64-97050fd | 31.913 | 0.498 | 30.420 | 17 180 | Priwinn, Python/torch |
| 5 | egocentric-gnn-master-de38a7a | 32.060 | 0.600 | 30.259 | 4 260 | **public repo**, new (Jun 28) |
| 6 | nanaboshi08281-8df146e | 29.947 | 0.482 | 28.502 | 14 020 | |
| 7 | sebba14-v2-9d3b196 | 29.534 | 0.513 | 27.996 | 3 880 | **public repo**, MCTS, new (Jun 25) |
| 8–10 | nanaboshi08280 / 08270 / 08271 | 28.30 / 28.25 / 27.56 | | | | |
| 11–14 | gnn_cont999_128_base / _200 / nanaboshi08268 / _200_top4 | 27.5 → 27.3 | | | | |
| 15 | sebba14-v1-dc85c04 | 25.903 | | 24.440 | 3 360 | SFP 1-ply |
| 16 | planetwarriors-agent-v2-1 | 24.613 | | 23.178 | | |
| 17 | adversarial-dba-ba51c9e | 24.420 | | 22.988 | 10 380 | organiser trial agent |
| 18 | galacticarmada-ecd6ae8 | 24.362 | | 22.940 | 10 580 | LLaMEA |
| 19–28 | gnn-master, genetic_v1, galacticarmada-fde9b74, gnn-master-2.0, planet-warriors-mcts v2.2/v2.1, isilab-agent, conditional-greedy, gnn_d5wg(v2) | 23.7 → 20.0 | | | | |

Read the rank-5 row carefully: **`egocentric-gnn-master` is ranked by μ−3σ (30.259) below `gnn_cont999_128_top64` (30.420) despite a higher μ (32.06 vs 31.91)** — purely because it has fewer games and therefore higher σ. That is the μ−3σ ordering biting a new entrant. Expect the same for us: we need volume as well as strength, and the scheduler gives new agents lots of games fast (§A.2).

Rating gap to close: **μ−3σ ≥ 35.9**, i.e. roughly +5 μ over TeamTitansV3 and +9 over the best public agent.

---

### B.1 anti-0 / anti-1 — the leaders (rank 1 and 3)

**Correction to the working assumption: these are NOT organiser-built agents.**

| | |
|---|---|
| Submitter | **`daniel-geerdink`** (Daniel Geerdink, Pretoria, South Africa; GitHub account since 2023, 2 unrelated public repos) |
| Issues | [#145 "Anti-0 Agent Submission"](https://github.com/SimonLucas/planet-wars-rts-submissions/issues/145) (2026-06-03), [#146 "Anti-1 Agent Submission"](https://github.com/SimonLucas/planet-wars-rts-submissions/issues/146) (2026-06-09) |
| Repo | `daniel-geerdink/planet-wars-rts-research` — **private (404)**. Organiser was granted read access on 2026-06-08 after the first clone failed. |
| Commits | anti-0 `b1b8324956a9bee8fa875dca55c08c1cc5129b56`; anti-1 `8c8bf1c06d35e0e0bf098323b25ed90e9f24428c` |
| Language | **Kotlin/JVM**, `gradle-self-contained` multi-stage Dockerfile |
| `getAgentType()` | anti-0 → **`"Anti"`**, anti-1 → **`"Anti1"`** |
| Qualifier result | both 100.0% (12 games) vs CarefulRandom + GreedyHeuristic |
| **Avg action time** | anti-0 **11.93 ms**, anti-1 **18.93 ms** (at the 40 ms qualifier budget) |
| **Timeouts in qualifier** | anti-0 **24**, anti-1 **15** (out of ~12 000 ticks) |

**What can be inferred (and what cannot):**

- Nothing is published about the algorithm. The repo is private, the author has no papers, no blog, and never commented beyond the YAML. Everything below is inference, flagged as such.
- **They are search agents, not reflex agents.** 12–19 ms mean move time with a non-zero timeout count at a 40 ms cap is the signature of an anytime search that consumes a fixed budget, not a heuristic (compare: `adversarial-dba` 2.5–3.3 ms, TeamTitans-class heuristics are sub-ms). anti-1 is ~60% slower than anti-0 and correspondingly stronger — consistent with a deeper/wider search of the same family.
- **The name plus the timing plus the repo name `planet-wars-rts-research` point at a deliberately adversarial design.** anti-1 beats anti-0 76%, TeamTitansV3 80.5%, the GNN 82.8%, and ≥97% versus everything below. Beating *both* the previous champion and its own predecessor that decisively, from a standing start, is what you would expect from an agent that models and counters the opponent's move rather than assuming a passive or fixed opponent — which is exactly the documented blind spot of **every** other top agent (§B.2–B.6). This is the most probable explanation, not a confirmed one.
- **Fragility signal:** anti-0 timing out 24 times in 12 short qualifier games means its budget management is not airtight. Under the league's 200 ms it will never time out; but it is not a "zero-timeout by construction" agent like sebba14's.
- The 5 680 / 4 980 match counts (vs TeamTitans' 18 020) mean their ratings still carry the highest σ in the top group. anti-1's lead is real but has been measured on ~1/3 the sample.

**How to attack them.** We cannot read the code, so the plan must be empirical: build the local harness first (§A), replicate the league config exactly (200 ms, randomized params, 20 games per block, both seats), and if anti-1 is genuinely a counter-agent then it must be *predicting* us. A search agent that is stochastic at the macro level, or that deliberately randomizes among near-equal-value moves, is much harder to counter than a deterministic one. Deterministic agents are what counter-agents feed on — and TeamTitansV3, GalacticArmada, sebba14 and the GNNs are all deterministic.

---

### B.2 TeamTitansAgentV3 (rank 2) — CoG 2025 + GECCO 2025 + AAMAS 2026 winner

| | |
|---|---|
| Team | **Abuzar Rasool, Ammar Lakho, Hussain Abbas** — High Integrity Systems, Frankfurt University of Applied Sciences |
| Submitter | `ammarlakho`, [issue #82](https://github.com/SimonLucas/planet-wars-rts-submissions/issues/82) |
| Repo | `abuzar-rasool/planet-wars-rts` @ `256baf25c1609ec88e27a6aa676ada22df5ff2aa` — **private (404)** |
| Primary source | their own slide deck, present in the local clone at `slides/ieee-cog-2025/TeamTitansSlides.pdf` (identical copy at `competitions/TeamTitansSlides.pdf`) |

**Algorithm — one-shot greedy selection over forward-simulated candidates. Not MCTS, not a neural net:**

1. Generate candidate (source, target) pairs.
2. **Forward-simulate each for 25–100 ticks** (dynamic horizon).
3. Score the resulting state: **`(myShips − oppShips) + 10 × (myGrowth − oppGrowth)`**.
4. Pick the best within a **90 ms internal deadline**.

Heuristic factor weights: growth **3.0**, distance **2.0**, efficiency **1.0**, threat **1.5**. Optimisations: precomputed distance matrices, dynamic horizon tuning, time-bounded search. Version history: V1 pure heuristic 81.8% → V2 lookahead 86.5% → V3 refined 99.5% (600 games/agent vs the random trio + SimpleEvoAgent).

Their reported "**planning horizon sweet spot: 50–75 ticks**" — shorter misses strategy, longer causes timeouts.

**Documented weaknesses — from their own "Future Research Directions" slide:**

- **"Opponent Modeling: Move beyond passive opponent assumption."** Their forward simulation does **not model the opponent's actions at all**. They list minimax/expectimax with learned opponent models, and online adaptation, as future work. This is the single largest, self-confessed hole in the reigning champion.
- No MCTS or IS-MCTS (listed as future work).
- Hand-coded evaluation, no learned value function (listed as future work).
- Their evaluation counts **`myShips`** — if that includes in-flight ships, it systematically over-values fleets that will not land before tick 2000 (§A.5). Their eval also has no explicit end-game term.
- Their 90 ms internal budget was tuned against a 100 ms assumption; the live league gives 200 ms, so they are leaving ~55% of the budget unused.

**Exploit thesis:** bait it. Because it simulates a *passive* opponent, any position that looks winning under "opponent does nothing" but collapses once the opponent actually moves is a trap it will walk into. Concretely: leave a high-growth planet apparently under-defended while a counter-fleet is already timed to arrive, and it will commit.

---

### B.3 NanaBoshi (ranks 6, 8, 9, 10) — CoG 2025 runner-up, strongest *learned* agent

| | |
|---|---|
| Author | **Katsuki Ohto** (freelance), GitHub `YuriCat` |
| Repo | `YuriCat/PlanetWarsSubmission` — **private (404)** |
| Source | `slides/ieee-cog-2025/NanaBoshiSlides.pdf` in the local clone |

- Re-implemented the board in **C++** for speed.
- **Self-play reinforcement learning, policy gradient.** Policy *and* value are **linear functions with ~100 parameters** — deliberately not neural nets.
- Features: number of owned planets, ship amounts, **simulated owner of each planet**, and **simulated owner of each planet after each candidate action**.
- Training: **off-policy policy gradient, V-trace based** (IMPALA-style), with entropy + KL regularisation.
- Reported: 100% vs the random trio (500 games), 98% vs GreedyHeuristicAgent (2000 games).

**Weaknesses (their own Future Work slide):** **no tree search whatsoever**; wants richer features / neural nets and AlphaZero-style search. A ~100-parameter linear policy is a hard capacity ceiling. Empirically it is crushed by TeamTitans (5–8% win rate in CoG 2025 head-to-heads) — a pure reactive policy loses badly to even shallow lookahead. It submitted ~20 variants; the marginal gain between them is small (μ 27.4–29.9), which suggests the family has plateaued.

---

### B.4 GNN agents (ranks 4, 5, 11, 12, 14, 19, 22, 27, 28) — two separate authors

**(a) `Priwinn` — the `gnn_cont999_*` family, best at rank 4 (μ 31.9, 17 180 matches).**
Repo `Priwinn/planet-wars-private` — private. Priwinn also maintains the **public** `Priwinn/planet-wars-rts` fork, which `index.html` links as *"Python Example — Complete Python agent with neural network"*, and contributed the response-time/timeout-counting PRs to the organiser's repo (PRs #12, #13). Naming decodes as: `cont999` = continuous/continued training run, `128`/`200` = hidden width, `top64`/`top4` = top-k action selection, `adaptive_50` = adaptive time budget targeting 50 ms. Python + PyTorch, so per-move latency is the binding constraint. **`gnn_naive_self_play` sits dead last on the CoG-2025 board and the GECCO `TorchAgent PlanetWarsAgentGNN` scored 0.3%** — naive self-play GNNs are worthless here; the `cont999` line only works because of the top-k action restriction and continued training.

**(b) `josephsarafidis` — `egocentric-gnn-master` (rank 5) — REPO IS PUBLIC.**
`https://github.com/josephsarafidis/planet-wars-rts-submition` @ `de38a7aab068b4c4746a4998dafbecd89214ed79`. I read the source (`app/src/main/python/agents/gnn_agent.py`, 392 lines).

- **MaskablePPO** (sb3-contrib) with a custom `SpatialGNNExtractor`; obs = **754 floats** (30 planets × 25 node features + 4 globals), action space = **`Discrete(151)`** = 30 targets × 5 fleet-fraction buckets `[0.1, 0.25, 0.5, 0.75, 1.0]` + NOOP. `net_arch = {pi: [1024,512,256], vf: [1024,512,256]}`, CPU torch 2.3.1.
- **Egocentric**: each tick it picks ONE "active planet" and sorts all other planets by distance from it, so the net always sees a self-centred, distance-ordered view. Action masking rules out illegal/self/too-small moves.
- **The crucial detail: the network is mostly bypassed.** Before consulting the policy, a hand-written *"OPPORTUNISTIC SNIPER"* heuristic runs and returns immediately whenever its best ROI > 1.0:
  `roi = (target.growth_rate × 5000) / (required_attack_ships × eta)`, ×1.5 for neutrals,
  with `required = int(target.n_ships + incoming_enemy + growth_rate×eta) + 2` and a
  `minimum_safe_garrison = incoming_enemy_ships[source] + 3`. The PPO net is the **fallback**.
- Per-planet **cooldown of 50 ticks** after any net-chosen move (only 5 ticks after a heuristic snipe).

**Weaknesses — several are severe and directly exploitable:**
- **It never reinforces or defends.** Targets are drawn only from `p.owner != self.player`. It has no reinforcement action at all — a threatened planet of its own can only be saved by the garrison already sitting there.
- It **skips any target that already has a friendly fleet inbound** (`if incoming_friendly_ships[target.id] > 0: continue`), so it cannot stack two waves on one planet — feint at a planet, and it locks itself out of contesting it.
- The 50-tick cooldown **throttles its action bandwidth** massively whenever the net path is taken; on a 30-planet map that is a large fraction of its potential launches thrown away.
- `int(...)` truncation on ship counts plus a fixed `+2` buffer means its capture sizing is systematically thin against fractional-ship growth.
- Being a rank-5 agent that is really a heuristic with a neural fallback tells you the PPO net is not carrying the result.

---

### B.5 sebba14-v1 / v2 (ranks 15 and 7) — **the best public code reference**

`https://github.com/Sebba14/planet-wars-az-agent` — **public**, Kotlin/JVM, [issues #167–169](https://github.com/SimonLucas/planet-wars-rts-submissions/issues/169). I read the source.

- **v1 (`RolloutSearchAgent`, μ 25.9)**: Statistical Forward Planning — 1-ply lookahead + deterministic heuristic rollout over the provided `ForwardModel`.
- **v2 (`ChampionAgent`, μ 29.5)**: **rollout-MCTS / UCT** with:
  - `budgetMs = 28`, `firstMoveBudgetMs = 6`, `cPuct = 1.4`, `maxDepth = 6`, `rolloutTicks = 80`, `maxCandidates = 28`, **`fpuReduction = 0.2`** (first-play urgency instead of forcing a visit to every child — they report this as "the dominant lever").
  - Eval preset `vuln`: `material + (myGrowth−oppGrowth)×min(remaining, 400) + 5×planetDiff + vulnerabilitySwing`, where `vulnerabilitySwing` credits/debits the future growth of planets about to change hands per in-flight fleets, then squashed to [−1,1] via `x/(1+|x|)`.
  - Candidate generation (`ActionGen`): per idle planet, its best non-owned target at **three ship sizes** (bare capture `need+1`, capture-and-hold `2·need+2`, full commit), plus up to **two** reinforcement moves for planets predicted to fall, plus `DO_NOTHING`.
  - `Heuristics.travelTicks = ceil((dist − target.radius)/transporterSpeed)`, `defendersAtArrival = nShips + growthRate×arrivalTicks` (neutrals don't grow) — clean, correct model of the mechanics.
- **Two engineering tricks worth stealing outright:**
  1. `warmSerialization()` inside `prepareToPlayAs` — round-trips a 30-planet `GameState` through the JSON serializer 15× to JIT-compile the (de)serialisation path. `prepareToPlayAs` is **not** under the per-move timeout, so this is free. They traced their only WS timeout to move 1 of a cold JVM.
  2. `firstMoveBudgetMs = 6` — a deliberately tiny first-move budget for residual cold-start cost.
  They report **0 timeouts** over the WebSocket transport.

**Weakness / the key calibration point:** it models the opponent inside the tree as a **deterministic self-model** (`HeuristicAgent`), i.e. still a *fixed* opponent, just a smarter one than "do nothing". And crucially: **a competently engineered, well-tuned rollout-MCTS lands at rank 7, μ 29.5 — eight μ points short of anti-1.** Building "a good MCTS agent" is demonstrably not sufficient. It is also self-throttling at 28 ms when the league allows 200 ms.

---

### B.6 GalacticArmada / LLaMEA (ranks 18, 21) — CoG 2025 third place

| | |
|---|---|
| Author | **Niki van Stein**, LIACS, Leiden University (`nikivanstein`) |
| Repo | `nikivanstein/planet-wars-rts-python` — **private (404)**; framework at `https://github.com/XAI-liacs/LLaMEA` (public, 120★) |
| Source | `slides/ieee-cog-2025/llamea-agent.pdf` in the local clone |

**LLaMEA loop:** an LLM writes candidate agents in Python → the whole population is evaluated in a Planet Wars tournament across multiple scenarios → best selected → LLM mutates/refines → repeat until budget exhausted. Result = GalacticArmada.

**Resulting agent is a pure one-ply heuristic pipeline, no search:** planet analysis (categorise by owner, find strongest/weakest) → **consolidation** (transfer 20% of ships from nearby planets to reinforce the strongest) → target evaluation (ships, distance, growth, **randomness**) → ship allocation `min(available, required, 0.7×available)` → defence module (weighted enemy proximity; defence estimated as `ships + growth × arrival time`, coordinating multiple planets to defend the weakest).

**Stated failure modes (their own analysis slide):** **over-consolidation slows expansion**; **distance weighting sometimes underestimates far threats**. Their own parameter-sensitivity chart shows degradation on "more planets (40)" and "slower transport". Future work explicitly says "integrate Monte Carlo & tree search to look ahead beyond one decision" — confirming it is one-ply. Also submitted `FrontierSentryHyperGuardPlus` and `AdaptiveFrontierSentinel` (both low). Relevant precedent for us: **competition terms §1 explicitly welcome "LLM code generation and code evolution systems."**

---

### B.7 Organiser trial agents (`SimonLucas/planet-wars-private-trials`, private)

These are baselines Simon Lucas injects into the league, all from one private repo:

- **`adversarial-dba`** (rank 17, μ 24.4) — [issue #118](https://github.com/SimonLucas/planet-wars-rts-submissions/issues/118): *"This agent considers a number of opponent responses to the current action and optimises against them."* Its `getAgentType()` leaks the full parameterisation: **`AdversarialDecisionBoundaryAgent(sf=0.9, buf=4.0, keep=2.0, K=30)`** — safety factor 0.9, capture buffer 4.0 ships, keep-reserve 2.0 ships, **K=30 sampled opponent responses**. Avg action time **2.47–3.34 ms**. Note this *is* an opponent-modelling agent and it only reaches rank 17 — opponent modelling alone, bolted onto a greedy core, is not the answer either.
- **`conditional-greedy-agent`** (rank 26) — [#116](https://github.com/SimonLucas/planet-wars-rts-submissions/issues/116), "net gain now depends on whether neutral or not".
- **`better-greedy-agent`** — [#114](https://github.com/SimonLucas/planet-wars-rts-submissions/issues/114)/#115.

### B.8 Everyone else worth naming

- **`planet-warriors-mcts-agent-v2-*` / `planetwarriors-agent-v2-1`** (ranks 16, 23, 25) — `Swxzxey/PWCompPlanetWarriorsMCTSV2` (**public**), `melihuustun`. MCTS, mid-table.
- **`isilab-agent`** (rank 24) — `Roch-16`, constraint-programming flavour.
- **`genetic_v1`** (rank 20) — `likang03/planet-wars-rts` (**public**), 8 near-identical submissions in one day.
- **`team-agent-smith`** — GECCO 2025 runner-up as "Greedy Lookahead Agent" at **62.7%** vs TeamTitans' 99.0%. Not on the current board.
- **`forward-thinkers`** — an **RHEA** family (`aerika007`, private). Its GECCO relative "Dynamic RHEA Phase-Aware Agent v2" scored only **21.3%**. RHEA has consistently underperformed in this game despite being the strongest method in Lucas's original 2018 paper — worth noting before committing to RHEA.
- `ease_agent_*` (`wikkiw`), `EvoHAgent` (`shawnyan-01`), `bastiontempov4`, `MyGreedyHeuristicAgent` (`Surikkat`).

### B.9 Publication status — a useful negative result

**There is no 2025 or 2026 paper on this framework or its competitions**, verified against arXiv and dblp: no GECCO 2025 companion competition report, no CoG 2025 competition paper, no AAMAS 2026 demo, and no LLaMEA paper covering the Planet Wars agent. The only citable primary sources are:

1. S. M. Lucas, *"Game AI Research with Fast Planet Wars Variants,"* IEEE CIG 2018 — DOI 10.1109/CIG.2018.8490377, arXiv:1806.08544. This is what the competition pages themselves cite. **Its baseline result: RHEA (38 wins) > MCTS (19) > Random (3), RHEA beating MCTS 18–2** — which the current leaderboard contradicts (MCTS-family sebba14-v2 at rank 7, RHEA families near the bottom).
2. S. M. Lucas et al., *"Efficient Evolutionary Methods for Game Agent Optimisation: Model-Based is Best,"* arXiv:1901.00723.
3. LLaMEA base paper, arXiv:2405.20132 (IEEE TEVC).

For our own paper, everything 2025–26 must be cited as a web resource with an access date. It also means **a well-written CoG 2026 entry has an open publication lane** — nobody has written up this competition.

### B.10 Synthesis — what actually beats what

1. **Cheap heuristics + shallow forward simulation beat both deep RL and deep search here.** TeamTitansV3 (one-shot greedy over 25–100-tick rollouts) has won three editions. The best GNN is rank 4. Naive self-play GNN is last. The best learned agent (NanaBoshi) wins with a **~100-parameter linear** policy.
2. **Every published top agent assumes a fixed, non-adaptive opponent.** TeamTitans: passive (self-documented). GalacticArmada: one-ply, no search (self-documented). NanaBoshi: no search at all (self-documented). Both GNN families: no search. sebba14-v2: deterministic self-model in the tree. The only two agents above TeamTitans are named `anti-*`.
3. **A well-tuned MCTS is worth ~rank 7, not rank 1.** sebba14-v2 is the proof. Search quality alone is not the differentiator — what the search *assumes about the opponent*, and how well it handles the end-game/in-transit rule, are.
4. **Budget discipline is a first-class design constraint** and everyone is under-using it: TeamTitans tuned to 90 ms, sebba14 to 28 ms, while the live league gives **200 ms** (§A.3) and the qualifier gives **40 ms** (§A.9). An agent with a *measured, adaptive* budget gets a large free multiplier in the league that its rivals do not take.
5. **Cross-game memory within a pairing is untouched** (§A.11). Nobody in the public code uses it. 20 consecutive games against the same opponent with a persistent agent object is a free online-opponent-modelling channel.

---

## C. Sources

**Local repo (ground truth for Section A)** — `/Users/manan/WORK/COG/planet-wars/agent-repo`, HEAD `f16cf92`, upstream `SimonLucas/planet-wars-rts` @ `346c735` (2026-06-23; unchanged since, verified by `git fetch` on 2026-07-31):

- `app/src/main/python/league/` — `run_agents_trueskill.py`, `run_agents_uniform.py`, `scheduler.py`, `league_ratings.py`, `export_leaderboard_md.py`, `round_robin_top_n.py`, `launch_agents.py`, `process_completed_submissions.py`, `config.py`
- `app/src/main/kotlin/games/planetwars/` — `runners/RunRemotePairEvaluation.kt`, `runners/RoundRobinLeague.kt`, `runners/GameRunnerCoRoutines.kt`, `runners/EvaluateAgent.kt`, `runners/UnifiedGameRunner.kt`, `runners/LeagueUtils.kt`, `core/ForwardModel.kt`, `core/GameParams.kt`, `core/GameParamGenerator.kt`, `core/GameStateFactory.kt`, `core/GameState.kt`, `agents/RemoteAgent.kt`, `agents/AgentInterfaces.kt`, `agents/GameInterfaces.kt`, `agents/evo/SimpleEvoAgent.kt`, `competition_entry/GreedyHeuristicAgent.kt`
- `app/src/main/kotlin/json_rmi/GameAgentServer.kt`, `app/src/main/python/client_server/game_agent_server.py`
- `run_league.sh`, `run_shrink_log_league.sh`, `start_league.sh`, `Dockerfile`, `Dockerfile.python`, `submit_entry.md`, `index.html`
- `competitions/` — `WCCI_2026.md`, `AAMAS_2026.md`, `IEEE_CoG_2025.md`, `IEEE_CoG_2025_Results.md`, `GECCO_2025_Results.md`, `competition_terms.md`
- `results/round_robin_anti.md` (stale), `results/issues_league_table.md`, `results/ieee-cog-2025/*`
- `slides/ieee-cog-2025/TeamTitansSlides.pdf`, `NanaBoshiSlides.pdf`, `llamea-agent.pdf`; `competitions/TeamTitansSlides.pdf`

**GitHub (read-only, via `gh api` / `gh issue view`, 2026-07-31):**

- `SimonLucas/planet-wars-rts-submissions` — 170 issues, all states. Key: #145, #146 (anti-0/anti-1), #82 (TeamTitansV3), #167–169 (sebba14), #170, #166, #165 (josephsarafidis GNN), #111–90 (NanaBoshi), #128–112 (Priwinn GNN), #121, #127, #119, #89–83 (LLaMEA), #118, #116, #114 (organiser trials), #144–138 (Planet Warriors), #164–157 (Genetic_V1), #134–129 (ISILab)
- `SimonLucas/planet-wars-rts-submissions/results/spring-2026/leaderboard.md` — live standings, stamped 2026-07-30 01:27
- `SimonLucas/planet-wars-rts` issues #1–#9 (incl. philrod1's "Transporting ships doesn't decrease planet.nShips" engine bug, fixed)
- `https://github.com/Sebba14/planet-wars-az-agent` @ `9d3b196` — **public**, cloned and read
- `https://github.com/josephsarafidis/planet-wars-rts-submition` @ `de38a7a` — **public**, cloned and read
- Public but not read in depth: `Priwinn/planet-wars-rts`, `likang03/planet-wars-rts`, `Swxzxey/PWCompPlanetWarriorsMCTSV2`, `XAI-liacs/LLaMEA`
- Private/404 (access denied): `daniel-geerdink/planet-wars-rts-research`, `abuzar-rasool/planet-wars-rts`, `YuriCat/PlanetWarsSubmission`, `nikivanstein/planet-wars-rts-python`, `Priwinn/planet-wars-private`, `SimonLucas/planet-wars-private-trials`

**Web:**

- `https://simonlucas.github.io/planet-wars-rts/` and its competition/results/slides subpages
- `https://cog2026.org/competitions` — CoG 2026 listing; Lucas's framing: human-designed program-code agents currently beat deep-RL agents
- arXiv:1806.08544 (Lucas, CIG 2018 — the framework paper), arXiv:1901.00723, arXiv:2405.20132 (LLaMEA)
- Verified absent: any 2025/2026 Planet Wars competition report on arXiv or dblp; `results/spring-2026/league_matchups.html` (404 — no public head-to-head for the current league)

