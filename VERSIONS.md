# Version Line

Versions are named as Pokémon evolution lines (Gen 7 starters — Gen 1 belongs to
another comp): same lineage = same base design, evolution = verified upgrade.
A new base Pokémon = a new agent design lineage. RHEA lineage = Litten line;
Rowlet and Popplio lines reserved for future design lineages.

| Name | Commit | What it is | Gauntlet results |
|---|---|---|---|
| **Litten** | f557997 | First verified RHEA agent: FastSim (bit-exact, diff-tested), shift-buffer rolling-horizon evolution, 24 searched ticks + 160-tick heuristic tail, endgame launch cutoff, 40ms budget | 100% vs Greedy, 98% vs SimpleEvo, 98.8% qualifier avg (gate 60%) |

Planned evolutions:
- **Torracat** — post-bugfix hyperparameter retune, JIT warmup, parallel rollouts, better opponent model. Gate: beats Litten head-to-head with CI-significant margin.
- **Incineroar** — league-regime version (200ms budget, cross-game opponent adaptation). Gate: dominates the full local sparring gauntlet.
- **Incineroar-Z** — whatever it takes to beat anti-1 (Gen 7 = Z-moves, not megas).
