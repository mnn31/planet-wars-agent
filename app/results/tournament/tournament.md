# Planet Wars local tournament report

Generated: 2026-08-05T00:55:50.121756Z  
Master seed: 20260804  
Pairs per matchup: 25 (=> 50 games/matchup)  
Cores: 11  
Total games: 3300, wall clock: 12236.0s, throughput: 0.3 games/s

See `tournament_report.html` in this directory for the visual version (heatmap + standings chart), and `tournament.json` for the raw data.

## Search / evaluation budgets

| Agent | Budget |
|---|---|
| Litten | RheaAgent defaults, fixedRollouts=1200 |
| Torracat | RheaAgent torracat() config, fixedRollouts=1200 |
| Incineroar | RheaAgent incineroar() config (horizon=42), fixedRollouts=1200 |
| Incineroar-Z | RheaAgent incineroarZ() config (horizon=42, sizeFloor, discount=0.93), fixedRollouts=1200 |
| TitansHeuristic | one-ply heuristic, no search budget |
| GalacticArmada | one-ply heuristic, no search budget |
| PassivePuncher | reactive one-ply heuristic, no search budget |
| Sebba14Champion | ported PUCT/UCT MCTS, fixedSims=1200 (deviation added to Mcts.kt for this tournament; see its port-notes header) |
| PlanetWarriorV2 | ported rolling-horizon evolutionary agent, fixedEvals=1200 (deviation added to PlanetWarriorV2Agent.kt for this tournament; see its port-notes header) |
| EgoRoi | one-ply heuristic reimplementation (ROI sniper only), no search budget |
| GreedyHeuristicAgent | framework baseline, one-ply heuristic |
| SimpleEvoAgent | framework baseline, nEvals=15 (already a fixed iteration count, no clock) |

## Standings (sorted by overall win rate)

| # | Agent | W-L-D | Win rate | 95% CI | Games | p50/p99 (ms) | Exceptions | Slow moves |
|---:|---|---:|---:|---:|---:|---:|---:|---:|
| 1 | Incineroar-Z | 516-34-0 | 93.8% | [91.5%, 95.5%] | 550 | 42.83/158.69 | 0 | 138757 |
| 2 | Torracat | 444-106-0 | 80.7% | [77.2%, 83.8%] | 550 | 31.39/106.46 | 0 | 96101 |
| 3 | Incineroar | 444-106-0 | 80.7% | [77.2%, 83.8%] | 550 | 39.34/142.68 | 0 | 147278 |
| 4 | Sebba14Champion | 402-148-0 | 73.1% | [69.2%, 76.6%] | 550 | 0.00/940.20 | 0 | 75505 |
| 5 | GalacticArmada | 333-217-0 | 60.5% | [56.4%, 64.5%] | 550 | 0.00/0.01 | 0 | 0 |
| 6 | Litten | 315-235-0 | 57.3% | [53.1%, 61.3%] | 550 | 43.92/175.54 | 0 | 170916 |
| 7 | PlanetWarriorV2 | 315-235-0 | 57.3% | [53.1%, 61.3%] | 550 | 115.12/331.73 | 0 | 359741 |
| 8 | TitansHeuristic | 174-376-0 | 31.6% | [27.9%, 35.6%] | 550 | 0.00/0.01 | 0 | 1 |
| 9 | GreedyHeuristicAgent | 173-377-0 | 31.5% | [27.7%, 35.5%] | 550 | 0.00/0.00 | 0 | 0 |
| 10 | PassivePuncher | 96-454-0 | 17.5% | [14.5%, 20.8%] | 550 | 0.00/0.01 | 0 | 0 |
| 11 | SimpleEvoAgent | 51-499-0 | 9.3% | [7.1%, 12.0%] | 550 | 0.18/2.55 | 0 | 22 |
| 12 | EgoRoi | 37-513-0 | 6.7% | [4.9%, 9.1%] | 550 | 0.00/0.02 | 0 | 0 |

## Pairwise win-rate cross-table

Row agent's win rate against column agent. Diagonal is blank. Read as row-vs-column.

| Agent | Litten | Torracat | Incineroar | Incineroar-Z | TitansHeuristic | GalacticArmada | PassivePuncher | Sebba14Champion | PlanetWarriorV2 | EgoRoi | GreedyHeuristicAgent | SimpleEvoAgent |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| Litten | - | 14.0% | 8.0% | 6.0% | 98.0% | 26.0% | 98.0% | 24.0% | 62.0% | 94.0% | 100.0% | 100.0% |
| Torracat | 86.0% | - | 52.0% | 18.0% | 100.0% | 80.0% | 100.0% | 66.0% | 86.0% | 100.0% | 100.0% | 100.0% |
| Incineroar | 92.0% | 48.0% | - | 22.0% | 98.0% | 82.0% | 100.0% | 60.0% | 86.0% | 100.0% | 100.0% | 100.0% |
| Incineroar-Z | 94.0% | 82.0% | 78.0% | - | 100.0% | 96.0% | 100.0% | 88.0% | 94.0% | 100.0% | 100.0% | 100.0% |
| TitansHeuristic | 2.0% | 0.0% | 2.0% | 0.0% | - | 8.0% | 90.0% | 4.0% | 12.0% | 100.0% | 32.0% | 98.0% |
| GalacticArmada | 74.0% | 20.0% | 18.0% | 4.0% | 92.0% | - | 92.0% | 34.0% | 48.0% | 100.0% | 84.0% | 100.0% |
| PassivePuncher | 2.0% | 0.0% | 0.0% | 0.0% | 10.0% | 8.0% | - | 0.0% | 0.0% | 100.0% | 40.0% | 32.0% |
| Sebba14Champion | 76.0% | 34.0% | 40.0% | 12.0% | 96.0% | 66.0% | 100.0% | - | 80.0% | 100.0% | 100.0% | 100.0% |
| PlanetWarriorV2 | 38.0% | 14.0% | 14.0% | 6.0% | 88.0% | 52.0% | 100.0% | 20.0% | - | 100.0% | 98.0% | 100.0% |
| EgoRoi | 6.0% | 0.0% | 0.0% | 0.0% | 0.0% | 0.0% | 0.0% | 0.0% | 0.0% | - | 0.0% | 68.0% |
| GreedyHeuristicAgent | 0.0% | 0.0% | 0.0% | 0.0% | 68.0% | 16.0% | 60.0% | 0.0% | 2.0% | 100.0% | - | 100.0% |
| SimpleEvoAgent | 0.0% | 0.0% | 0.0% | 0.0% | 2.0% | 0.0% | 68.0% | 0.0% | 0.0% | 32.0% | 0.0% | - |

## Pairwise match detail

| Agent A | Agent B | W-L-D | Win rate A | 95% CI (A) | games/s | Exc A/B | Slow A/B |
|---|---|---:|---:|---:|---:|---:|---:|
| PlanetWarriorV2 | GreedyHeuristicAgent | 49-1-0 | 98.0% | [89.5%, 99.6%] | 0.0 | 0/0 | 33717/0 |
| Incineroar | TitansHeuristic | 49-1-0 | 98.0% | [89.5%, 99.6%] | 0.0 | 0/0 | 14256/0 |
| TitansHeuristic | EgoRoi | 50-0-0 | 100.0% | [92.9%, 100.0%] | 2.1 | 0/0 | 0/0 |
| Torracat | PassivePuncher | 50-0-0 | 100.0% | [92.9%, 100.0%] | 0.0 | 0/0 | 11581/0 |
| Incineroar | Incineroar-Z | 11-39-0 | 22.0% | [12.8%, 35.2%] | 0.0 | 0/0 | 17100/16809 |
| Incineroar | EgoRoi | 50-0-0 | 100.0% | [92.9%, 100.0%] | 0.0 | 0/0 | 12899/0 |
| Torracat | TitansHeuristic | 50-0-0 | 100.0% | [92.9%, 100.0%] | 0.0 | 0/0 | 10923/0 |
| Litten | GalacticArmada | 13-37-0 | 26.0% | [15.9%, 39.6%] | 0.0 | 0/0 | 27078/0 |
| Sebba14Champion | GreedyHeuristicAgent | 50-0-0 | 100.0% | [92.9%, 100.0%] | 0.0 | 0/0 | 7750/0 |
| Incineroar-Z | Sebba14Champion | 44-6-0 | 88.0% | [76.2%, 94.4%] | 0.0 | 0/0 | 18938/5352 |
| Litten | GreedyHeuristicAgent | 50-0-0 | 100.0% | [92.9%, 100.0%] | 0.0 | 0/0 | 13718/0 |
| Incineroar | Sebba14Champion | 30-20-0 | 60.0% | [46.2%, 72.4%] | 0.0 | 0/0 | 24099/6668 |
| Incineroar-Z | EgoRoi | 50-0-0 | 100.0% | [92.9%, 100.0%] | 0.0 | 0/0 | 12279/0 |
| TitansHeuristic | PlanetWarriorV2 | 6-44-0 | 12.0% | [5.6%, 23.8%] | 0.0 | 0/0 | 0/36518 |
| Sebba14Champion | PlanetWarriorV2 | 40-10-0 | 80.0% | [67.0%, 88.8%] | 0.0 | 0/0 | 6636/29111 |
| Torracat | SimpleEvoAgent | 50-0-0 | 100.0% | [92.9%, 100.0%] | 0.0 | 0/0 | 6640/1 |
| PassivePuncher | PlanetWarriorV2 | 0-50-0 | 0.0% | [0.0%, 7.1%] | 0.0 | 0/0 | 0/29586 |
| Incineroar | SimpleEvoAgent | 50-0-0 | 100.0% | [92.9%, 100.0%] | 0.0 | 0/0 | 9201/3 |
| TitansHeuristic | SimpleEvoAgent | 49-1-0 | 98.0% | [89.5%, 99.6%] | 1.5 | 0/0 | 0/2 |
| TitansHeuristic | PassivePuncher | 45-5-0 | 90.0% | [78.6%, 95.7%] | 0.7 | 0/0 | 0/0 |
| GalacticArmada | SimpleEvoAgent | 50-0-0 | 100.0% | [92.9%, 100.0%] | 0.7 | 0/0 | 0/0 |
| Incineroar-Z | GreedyHeuristicAgent | 50-0-0 | 100.0% | [92.9%, 100.0%] | 0.0 | 0/0 | 13637/0 |
| Incineroar-Z | SimpleEvoAgent | 50-0-0 | 100.0% | [92.9%, 100.0%] | 0.0 | 0/0 | 11518/6 |
| Sebba14Champion | SimpleEvoAgent | 50-0-0 | 100.0% | [92.9%, 100.0%] | 0.0 | 0/0 | 5931/0 |
| Incineroar-Z | PlanetWarriorV2 | 47-3-0 | 94.0% | [83.8%, 97.9%] | 0.0 | 0/0 | 14030/23055 |
| Litten | Incineroar | 4-46-0 | 8.0% | [3.2%, 18.8%] | 0.0 | 0/0 | 14125/9781 |
| Litten | Torracat | 7-43-0 | 14.0% | [7.0%, 26.2%] | 0.0 | 0/0 | 14251/8311 |
| Sebba14Champion | EgoRoi | 50-0-0 | 100.0% | [92.9%, 100.0%] | 0.0 | 0/0 | 8196/0 |
| Litten | Sebba14Champion | 12-38-0 | 24.0% | [14.3%, 37.4%] | 0.0 | 0/0 | 20592/6103 |
| Litten | Incineroar-Z | 3-47-0 | 6.0% | [2.1%, 16.2%] | 0.0 | 0/0 | 15311/14473 |
| Incineroar | PlanetWarriorV2 | 43-7-0 | 86.0% | [73.8%, 93.0%] | 0.0 | 0/0 | 13626/27197 |
| Litten | PassivePuncher | 49-1-0 | 98.0% | [89.5%, 99.6%] | 0.0 | 0/0 | 10449/0 |
| Incineroar | GalacticArmada | 41-9-0 | 82.0% | [69.2%, 90.2%] | 0.0 | 0/0 | 17092/0 |
| Torracat | Incineroar-Z | 9-41-0 | 18.0% | [9.8%, 30.8%] | 0.0 | 0/0 | 8109/10291 |
| Torracat | PlanetWarriorV2 | 43-7-0 | 86.0% | [73.8%, 93.0%] | 0.0 | 0/0 | 8898/30750 |
| PlanetWarriorV2 | EgoRoi | 50-0-0 | 100.0% | [92.9%, 100.0%] | 0.0 | 0/0 | 40987/0 |
| GalacticArmada | PlanetWarriorV2 | 24-26-0 | 48.0% | [34.8%, 61.5%] | 0.0 | 0/0 | 0/42651 |
| Torracat | Sebba14Champion | 33-17-0 | 66.0% | [52.2%, 77.6%] | 0.0 | 0/0 | 7861/6342 |
| PassivePuncher | EgoRoi | 50-0-0 | 100.0% | [92.9%, 100.0%] | 0.1 | 0/0 | 0/0 |
| Torracat | GalacticArmada | 40-10-0 | 80.0% | [67.0%, 88.8%] | 0.0 | 0/0 | 10358/0 |
| Incineroar | GreedyHeuristicAgent | 50-0-0 | 100.0% | [92.9%, 100.0%] | 0.0 | 0/0 | 9521/0 |
| PlanetWarriorV2 | SimpleEvoAgent | 50-0-0 | 100.0% | [92.9%, 100.0%] | 0.0 | 0/0 | 26740/2 |
| Litten | SimpleEvoAgent | 50-0-0 | 100.0% | [92.9%, 100.0%] | 0.0 | 0/0 | 9252/2 |
| Torracat | EgoRoi | 50-0-0 | 100.0% | [92.9%, 100.0%] | 0.1 | 0/0 | 9677/0 |
| Incineroar-Z | TitansHeuristic | 50-0-0 | 100.0% | [92.9%, 100.0%] | 0.0 | 0/0 | 7389/0 |
| PassivePuncher | GreedyHeuristicAgent | 20-30-0 | 40.0% | [27.6%, 53.8%] | 0.0 | 0/0 | 0/0 |
| PassivePuncher | Sebba14Champion | 0-50-0 | 0.0% | [0.0%, 7.1%] | 0.0 | 0/0 | 0/4989 |
| GalacticArmada | EgoRoi | 50-0-0 | 100.0% | [92.9%, 100.0%] | 0.1 | 0/0 | 0/0 |
| GreedyHeuristicAgent | SimpleEvoAgent | 50-0-0 | 100.0% | [92.9%, 100.0%] | 0.2 | 0/0 | 0/3 |
| EgoRoi | GreedyHeuristicAgent | 0-50-0 | 0.0% | [0.0%, 7.1%] | 0.1 | 0/0 | 0/0 |
| Torracat | Incineroar | 26-24-0 | 52.0% | [38.5%, 65.2%] | 0.0 | 0/0 | 8105/12455 |
| TitansHeuristic | Sebba14Champion | 2-48-0 | 4.0% | [1.1%, 13.5%] | 0.0 | 0/0 | 1/8645 |
| Incineroar-Z | PassivePuncher | 50-0-0 | 100.0% | [92.9%, 100.0%] | 0.0 | 0/0 | 7756/0 |
| Incineroar-Z | GalacticArmada | 48-2-0 | 96.0% | [86.5%, 98.9%] | 0.0 | 0/0 | 11637/0 |
| GalacticArmada | GreedyHeuristicAgent | 42-8-0 | 84.0% | [71.5%, 91.7%] | 0.0 | 0/0 | 0/0 |
| PassivePuncher | SimpleEvoAgent | 16-34-0 | 32.0% | [20.8%, 45.8%] | 0.0 | 0/0 | 0/1 |
| Torracat | GreedyHeuristicAgent | 50-0-0 | 100.0% | [92.9%, 100.0%] | 0.0 | 0/0 | 5638/0 |
| GalacticArmada | PassivePuncher | 46-4-0 | 92.0% | [81.2%, 96.8%] | 0.0 | 0/0 | 0/0 |
| Litten | EgoRoi | 47-3-0 | 94.0% | [83.8%, 97.9%] | 0.0 | 0/0 | 15304/0 |
| TitansHeuristic | GreedyHeuristicAgent | 16-34-0 | 32.0% | [20.8%, 45.8%] | 0.8 | 0/0 | 0/0 |
| TitansHeuristic | GalacticArmada | 4-46-0 | 8.0% | [3.2%, 18.8%] | 0.8 | 0/0 | 0/0 |
| GalacticArmada | Sebba14Champion | 17-33-0 | 34.0% | [22.4%, 47.8%] | 0.0 | 0/0 | 0/8893 |
| Incineroar | PassivePuncher | 50-0-0 | 100.0% | [92.9%, 100.0%] | 0.0 | 0/0 | 7248/0 |
| Litten | PlanetWarriorV2 | 31-19-0 | 62.0% | [48.2%, 74.1%] | 0.0 | 0/0 | 18359/39429 |
| EgoRoi | SimpleEvoAgent | 34-16-0 | 68.0% | [54.2%, 79.2%] | 0.0 | 0/0 | 0/2 |
| Litten | TitansHeuristic | 49-1-0 | 98.0% | [89.5%, 99.6%] | 0.0 | 0/0 | 12477/0 |

