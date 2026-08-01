# Version Line

Versions are named as Pokémon evolution lines (Gen 7 starters — Gen 1 belongs to
another comp): same lineage = same base design, evolution = verified upgrade.
A new base Pokémon = a new agent design lineage. RHEA lineage = Litten line;
Rowlet and Popplio lines reserved for future design lineages.

| Name | Commit | What it is | Gauntlet results |
|---|---|---|---|
| **Litten** | f557997 | First verified RHEA agent: FastSim (bit-exact, diff-tested), shift-buffer rolling-horizon evolution, 24 searched ticks + 160-tick heuristic tail, endgame launch cutoff, 40ms budget | Gauntlet mean **83.0%** at 40ms (Titans 96%, GalacticArmada **40%**, PassivePuncher 96%, Greedy 100%); qualifier 100% |
| **Torracat** | working tree | Litten + reinforcement moves (genes may defend our own threatened planets) + **opponent model removed** from rollouts + JIT/travel-table warm-up in `prepareToPlayAs` + shortened first-move budget. `RheaAgent.torracat()`. | Gauntlet mean **94.2%** vs Litten's 83.3% (matched run); **GalacticArmada 35% → 80%**; qualifier 100%; **90.75% h2h vs Litten over 400 mirrored games, CI [87.5%, 93.3%]** |

Torracat gate: **PASSED.** Required a CI-significant head-to-head win over Litten across >=200
mirrored games with no gauntlet or qualifier regression; delivered 400 games at 90.75%
[87.5%, 93.3%], gauntlet +10.9 points, qualifier unchanged at 100%. Details in EXPERIMENTS.md.

Note the two changes that carried it were **structural, not hyper-parameter**: the pre-bugfix
defaults turned out to be about right, but the agent was missing a whole move type (reinforce)
and was being actively misled by its own opponent model.

Planned evolutions:
- **Incineroar** — league-regime version (200ms budget, cross-game opponent adaptation). Gate: dominates the full local sparring gauntlet.
- **Incineroar-Z** — whatever it takes to beat anti-1 (Gen 7 = Z-moves, not megas).
