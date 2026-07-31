# Competition Plan — IEEE CoG 2026 Planet Wars

Goal: #1 on the spring-2026 TrueSkill leaderboard by the Aug 30, 2026 deadline.

## Benchmark to beat

Current top of league (results/round_robin_anti.md, 42 agents):

| Rank | Agent | mu | Overall WR |
|---|---|---|---|
| 1 | anti-1 (organizer) | 38.2 | 89% |
| 2 | anti-0 (organizer) | 34.4 | 70% |
| 3 | teamtitansagentv3 (CoG 2025 winner) | 34.0 | 69% |
| 4 | gnn_cont999 (GNN entry) | 32.4 | 58% |

## Game facts that shape strategy

- One transporter per planet at a time — action bandwidth is the scarce resource.
- Simultaneous moves, ~50ms budget, game = 2000 ticks max, winner = most ships.
- Randomized params per game: 10–30 planets, 25–35% neutral, growth 0.05–0.2, speed 2–5. Agent must generalize.
- Full forward model available in Kotlin → simulation search (RHEA/MCTS) is the proven route.
- Fractional ships; arrivals resolved simultaneously; neutral capture costs its garrison.

## Approach

1. **Harness first**: fast parallel local league with randomized params, both-sides play, competition time budget. Trustworthy A/B testing is the multiplier for everything else.
2. **Strong search agent**: rolling-horizon evolution / MCTS over a macro-action space
   (scored target selection, ship fractions, multi-source coordination), fast
   forward-model rollouts (array-based state, minimal allocation), opponent model
   (greedy heuristic, not DoNothing).
3. **Counter-intel**: study TeamTitans + anti-1 behavior; anti-1 is likely an
   anticipatory/counter agent — understand what it exploits.
4. **Submit early, iterate**: league is rolling; get on the board, then climb.

## Timeline (deadline Aug 30)

- Week 1 (now–Aug 7): harness + baseline search agent beating GreedyHeuristic >90%.
- Week 2: search-space + rollout-speed optimization; first submission.
- Weeks 3–4: iterate vs league feedback, opponent modeling, param-adaptive tuning.
- Final week: freeze best agent, resubmit, verify Docker build.

## Submission mechanics

- GitHub issue on SimonLucas/planet-wars-rts-submissions with YAML (id, repo_url @ commit).
- Docker image, WebSocket server on port 8080, self-contained.
- Grant @SimonLucas read access to this private repo at submission time.
