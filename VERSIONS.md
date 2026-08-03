# Version Line

Versions are named as Pokémon evolution lines (Gen 7 starters — Gen 1 belongs to
another comp): same lineage = same base design, evolution = verified upgrade.
A new base Pokémon = a new agent design lineage. RHEA lineage = Litten line;
Rowlet and Popplio lines reserved for future design lineages.

| Name | Commit | What it is | Gauntlet results |
|---|---|---|---|
| **Litten** | f557997 | First verified RHEA agent: FastSim (bit-exact, diff-tested), shift-buffer rolling-horizon evolution, 24 searched ticks + 160-tick heuristic tail, endgame launch cutoff, 40ms budget | Gauntlet mean **83.0%** at 40ms (Titans 96%, GalacticArmada **40%**, PassivePuncher 96%, Greedy 100%); qualifier 100% |
| **Torracat** | 099c28e | Litten + reinforcement moves (genes may defend our own threatened planets) + **opponent model removed** from rollouts + JIT/travel-table warm-up in `prepareToPlayAs` + shortened first-move budget. `RheaAgent.torracat()`. | Gauntlet mean **94.2%** vs Litten's 83.3% (matched run); **GalacticArmada 35% → 80%**; qualifier 100%; **90.75% h2h vs Litten over 400 mirrored games, CI [87.5%, 93.3%]** |
| **Incineroar** | working tree | Torracat + **two-phase time management** (35ms in the qualifier regime, 150ms once the league regime is detected, `ours/server/TwoPhaseRheaAgent.kt`) + **`horizon=42`** (the searched prefix of a rollout grows from 24 to 42 macro-actions, which pays off at the league budget) + serving-path trim (direct dispatch instead of reflection, monomorphic GameState decode, compact JSON). `RheaAgent.incineroar()`. | **61.0% h2h vs Torracat over 200 mirrored games with both at 150ms, CI [54.1%, 67.5%]**; no regression at 35ms (55.5% [48.6%, 62.2%]); qualifier 100%; gauntlet 94.2% vs 93.8% (matched run) |

Torracat gate: **PASSED.** Required a CI-significant head-to-head win over Litten across >=200
mirrored games with no gauntlet or qualifier regression; delivered 400 games at 90.75%
[87.5%, 93.3%], gauntlet +10.9 points, qualifier unchanged at 100%. Details in EXPERIMENTS.md.

Note the two changes that carried it were **structural, not hyper-parameter**: the pre-bugfix
defaults turned out to be about right, but the agent was missing a whole move type (reinforce)
and was being actively misled by its own opponent model.

Incineroar gate: **PASSED.** Required a CI-significant head-to-head win over Torracat at the
league budget across >=200 mirrored games, no regression at the qualifier budget, qualifier at
100%, working two-phase budgets through a real websocket, and green differential tests. All
delivered; details in EXPERIMENTS.md sections 8-14.

The league value is mostly in the **time management**, not the search change: the league allows
200ms/move and the qualifier 40ms, and Torracat was spending 35ms in both. Session 1 measured 5x
budget at +15 points. The one search change that survived a confirmation run is `horizon=42`
(+11 points at 150ms). Everything else screened flat or failed to replicate — notably the
population EA (`pop`, worth nothing) and parallel search (island model with migration: fixes the
old independent-climber design, 40% -> 56% at equal rollouts, but still does not beat one deep
climb, so it ships off).

Planned evolutions:
- **Incineroar-Z** — whatever it takes to beat anti-1 (Gen 7 = Z-moves, not megas). Open leads:
  cross-game opponent adaptation (never started, priority 5 of the Incineroar brief), and the
  session-1 evaluation-weight cells (`planetW`, `transitW`, selector widths, `evalPeriod`,
  `discount` neighbours) which remain unmeasured.
