# Version Line

Versions are named as Pokémon evolution lines (Gen 7 starters — Gen 1 belongs to
another comp): same lineage = same base design, evolution = verified upgrade.
A new base Pokémon = a new agent design lineage. RHEA lineage = Litten line;
Rowlet and Popplio lines reserved for future design lineages.

| Name | Commit | What it is | Gauntlet results |
|---|---|---|---|
| **Litten** | f557997 | First verified RHEA agent: FastSim (bit-exact, diff-tested), shift-buffer rolling-horizon evolution, 24 searched ticks + 160-tick heuristic tail, endgame launch cutoff, 40ms budget | Gauntlet mean **83.0%** at 40ms (Titans 96%, GalacticArmada **40%**, PassivePuncher 96%, Greedy 100%); qualifier 100% |
| **Torracat** | 099c28e | Litten + reinforcement moves (genes may defend our own threatened planets) + **opponent model removed** from rollouts + JIT/travel-table warm-up in `prepareToPlayAs` + shortened first-move budget. `RheaAgent.torracat()`. | Gauntlet mean **94.2%** vs Litten's 83.3% (matched run); **GalacticArmada 35% → 80%**; qualifier 100%; **90.75% h2h vs Litten over 400 mirrored games, CI [87.5%, 93.3%]** |
| **Incineroar** | 099c28e+ | Torracat + **two-phase time management** (35ms in the qualifier regime, 150ms once the league regime is detected, `ours/server/TwoPhaseRheaAgent.kt`) + **`horizon=42`** (the searched prefix of a rollout grows from 24 to 42 macro-actions, which pays off at the league budget) + serving-path trim (direct dispatch instead of reflection, monomorphic GameState decode, compact JSON). `RheaAgent.incineroar()`. | **61.0% h2h vs Torracat over 200 mirrored games with both at 150ms, CI [54.1%, 67.5%]**; no regression at 35ms (55.5% [48.6%, 62.2%]); qualifier 100%; gauntlet 94.2% vs 93.8% (matched run) |
| **Incineroar-Z** | working tree | Incineroar + two changes. **(1) `sizeFloor`**: a fleet is never launched at a size that cannot take the planet it is aimed at — raised to `defence-at-arrival + 1` when the source can afford it, cancelled otherwise. Fixes a defect in the action encoding, not a hyper-parameter: four of the five `FRACS` entries sized a fleet as a fraction of the *source* and never looked at the target, so **49.5% of launches were under-strength at launch** and **48–51% of arriving fleets were repelled**. **(2) `discount = 0.93`** (was 0.97): the discount had only ever been searched *upward* (1.0 costs 21 points), never downward. `RheaAgent.incineroarZ()`. | **84.5% h2h vs Incineroar over 200 mirrored games, CI [78.8%, 88.9%]**, two virgin seeds each individually significant (86.7% / 81.2%); `sizeFloor` alone **70.0%** [63.3, 75.9] over its own 200 games and **87.5%** at double the rollout budget; qualifier 100%; **gauntlet 100.0% vs 96.3%** — the first configuration in this lineage to sweep all four matchups |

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

Incineroar-Z gate: **PASSED.** Required a CI-significant head-to-head win over Incineroar across
>=200 mirrored games on virgin seeds, each promoted change beating the previous best
configuration, and no regression on the gauntlet, the qualifier, the differential tests, the
websocket smoke test or the two-phase session test. Delivered **169-31 = 84.5% [78.8%, 88.9%]**
over 200 games on two virgin seeds (86.7% and 81.2%, each individually significant), with the
gauntlet *improving* from 96.3% to a clean sweep at 100.0%. Details in EXPERIMENTS.md
sections 15-23.

The change that carried it was **structural again, and found by forensics rather than by
sweeping** — which is now three for three across the three sessions (reinforce, opponent-model
removal, fleet sizing). Per-game recording plus one tick-by-tick replay showed half of all
launches were doomed at the moment of launch; no hyper-parameter could have expressed the fix.

The counter-agent programme (`ours/sparring/AntiCatAgent.kt`) is a **negative result worth
keeping**: every exploit designed by reasoning about our opponent model cost the adversary
8-21 points, and the only adversary that beat Incineroar significantly (75-25) was *our own agent
with the bug fixed*. Against Incineroar-Z that same adversary drops to 41.7% — the exploitable
surface it measured is closed. Cross-game opponent fingerprinting
(`ours/SessionAdaptiveAgent.kt`) is built and its classifier verified, but its only actuator was
made redundant by `sizeFloor`; it ships off.

Planned evolutions:
- The clearest open lead is the **evaluation**, not the search: `FastSim.evaluate` is a signed sum
  of ships/growth/planets and a rollout's value is a sum of its deltas, so a *failed* attack still
  scores a positive delta for the attrition it inflicts. The search is correctly optimising an
  objective that cannot tell conquest from attrition, and more rollouts only make it better at
  attrition (EXPERIMENTS.md 16.5).
- `transitW = 1.0` screened at 66.7% and is the one **unconfirmed positive** left on the table
  (EXPERIMENTS.md 21). Everything else re-screened after `sizeFloor` is at its optimum:
  `horizon=42` (32 flat, 52 worse), `pmut=0.15` (0.08 is 37.5%), `discount=0.93` (0.90 does not
  replicate), `planetW=10` (20 is 33.3%), `tgt=4` (6 is 25.0%).
- Give `SessionAdaptiveAgent` an actuator worth pulling — most plausibly turning `oppModel` back
  *on* only for opponents the fingerprint says are genuinely reactive, which section 4 could never
  do because it had to pick one policy for the entire field.
