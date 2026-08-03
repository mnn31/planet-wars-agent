# Remaining run plan (session 3)

Working regime `fixed=1200` for both sides everywhere except the marked transfer check.
Base `B = fixed=1200,horizon=42,reinforce=true,opp=none,warmup=true,firstMove=0.6`
(= Incineroar's search configuration at the working rollout count).

Seeds: `20260803` selection/screens, `555017` confirmations and the gate.

| # | run | command sketch | status |
|---|---|---|---|
| 1 | forensics gauntlet | `forensics 25 B_2400 ... titans*8 puncher*8 greedy*8 armada*12` | DONE (section 16) |
| 2 | self-play baseline forensics | `forensics 15 B results/forensics/self_f1200.tsv self*15` | running |
| 3 | AntiCat ablation round 1 | `exploitsweep 12 B <5 cells>` | running |
| 4 | patch screen 1 | `sweep 10 B atkMargin=3 / inflight / both / macro=2` | running |
| 5 | patch screen 2 | `sweep 12 B sizeFloor / sizeFloor+atkMargin / sizeFloor+inflight` | running |
| 6 | confirmation of winner | `sweep 25 B <winner>` seed 555017 | pending |
| 7 | **gate** h2h | `h2h 100 <winner> B` seed 555017 | pending |
| 8 | AntiCat round 2 vs patched | `exploitsweep 12 <winner> <full+E5>` | pending |
| 9 | session adaptation gate | `session 3 10 <winner,adapt=true> anticat self` vs same without adapt | pending |
| 10 | regression | `gauntlet2 15 <winner> B`, `qual 25 <winner@35ms>`, `:app:test`, `runServerBench session`, `runSmokeTest` | pending |
| 11 | transfer check | `sweep 25 B_2400 <winner_2400>` seed 555017 | pending |
| 12 | backlog cells | `sweep 10 B planetW=20 / transitW=1.0 / discount=0.93 / evalPeriod=5 / src=6 / tgt=6` | if time |
