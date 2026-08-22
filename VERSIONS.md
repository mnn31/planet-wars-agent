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
| **Masked Royal** | working tree | Incineroar-Z + **`evalSquash = 1000`**: every evaluation inside a rollout is passed through `S x tanh(e/S)` before its delta is taken. The league scores the **sign** of the final ship difference and discards margin, but the evaluation was **linear** in margin at a mean absolute value of **1609** — so the search bought the 1600th point of a decided lead at the same rate as the 4th point of an undecided one. `RheaAgent.maskedRoyal()`. | **69.5% h2h vs Incineroar-Z over 200 mirrored games, CI [63.0%, 75.7%]**, two virgin seeds each individually significant (77.5% / 64.2%); **78.0%** at double the rollout budget; gauntlet **100.0%** (sweep held), qualifier 100%; vs Incineroar **96.7%** (Z is 90.0%), vs Torracat **90.0%** (Z is 83.3%) |
| **Wolfe's Incineroar** | working tree | Masked Royal + **`projectDefence = true`**: a target's defence is an **exact arrival-time projection** instead of an extrapolation of its current garrison. `selectTargets` priced every target as `ships[j] + growth[j] * ticks` and ignored every transporter in the air, ours and theirs alike — so our own in-flight fleets never reduced the requirement (16.7's seven launches at one planet), the **neutral surplus** was invisible, and attacking into an inbound reinforcement was priced as if it did not exist. `RheaAgent.wolfesIncineroar()`. | **61.5% h2h vs Masked Royal over 200 mirrored games, CI [54.6%, 68.0%]**, two virgin seeds each individually significant (61.0% / 62.0%); **64.0%** at double the rollout budget; **68.0%** cost-equalised at a 12.5% rollout handicap; projection **exact to 2.1e-13 ships** against the engine; gauntlet **100.0%** (sweep held; Masked Royal dropped one), qualifier 100%; vs Incineroar-Z **96.7%** (Masked Royal is 70.0%) |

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


Masked Royal gate: **PASSED.** Required a CI-significant head-to-head win over Incineroar-Z
across >=200 mirrored games on two virgin seeds *each individually significant*, evidence of
transfer to a higher rollout budget, and no regression on the gauntlet, the qualifier, the
differential tests or the earlier lineage. Delivered **139-61 = 69.5% [63.0%, 75.7%]** over 200
games (77.5% and 64.2% on the two seeds), **78.0%** at `fixed=2400`, and a gauntlet that stays a
clean 100.0% sweep. Details in EXPERIMENTS.md sections 24-25.

The session was commissioned to fix the section 16.5 attrition defect and its main result is that
**16.5 was wrong**. Decomposing 18,889 committed rollouts (`ours.ValueTrace`, `runExp evaltrace`)
puts **conquest at 90.0%** of everything the objective moves and **attrition at 1.05%** — because
`gwEff` is ~1798 early in a 2000-tick game, so a planet is worth 200-740 evaluation units and a
ship is worth 1. The reasoning in 16.5 was right about the *sign* of the term and wrong by two
orders of magnitude about its *size*. The attrition-asymmetry fix built from that hypothesis
screened at 40-45% and is not shipped.

The real defect was one level up, and the win comes by an unexpected route: bounding the
evaluation does not bound the `+/-100000` elimination bonus, so capping what a margin can be worth
raises the relative weight of actually ending the game. Committed plans now eliminate the
opponent in **23.3%** of rollouts against **11.1%**, and self-eliminate in **2.7%** against
**5.4%** — which is the right objective given that **no game in this notebook has ever been
decided by the tick limit** (mean length 630 of `maxTicks` 2000, 0 of 30 reaching the clock).

Planned evolutions:
- **Deploy it.** `ours/server/ServerMain.kt` still serves `incineroarZ`; switching it to
  `maskedRoyal` is a one-line change that was outside this session's file boundary.
- The objective's largest single component is now the **elimination bonus**: an unbounded
  `+/-100000` against a squashed evaluation bounded by roughly `+/-2000`, firing in a quarter of
  all committed rollouts. It has never been swept and it is now by construction the biggest number
  in the value function.
- Everything else re-screened is at its optimum: `horizon=42` (32 flat, 52 worse), `pmut=0.15`
  (0.08 is 37.5%), `discount=0.93` (0.90 does not replicate), `planetW=10` (20 is 33.3%), `tgt=4`
  (6 is 25.0%), `transitW=0.85` (**1.0 is 50.0% over 120 games — the notebook now has no
  unconfirmed positives left**), `growthFactor=1.0` (0.5 is exactly 10-10), `evalSquash=1000`
  (400/2000/4000 all also win, so the scale is a plateau rather than an optimum).
- Give `SessionAdaptiveAgent` an actuator worth pulling — most plausibly turning `oppModel` back
  *on* only for opponents the fingerprint says are genuinely reactive, which section 4 could never
  do because it had to pick one policy for the entire field.

Wolfe's Incineroar gate: **PASSED.** Required a CI-significant head-to-head win over Masked Royal
across >=200 mirrored games on two virgin seeds *each individually significant*, a positive block at
double the rollout budget, and no regression on the gauntlet, the qualifier, the differential tests
or the earlier lineage. Delivered **123-77 = 61.5% [54.6%, 68.0%]** over 200 games (61.0% and 62.0%,
each individually significant), **64.0%** at `fixed=2400`, and a gauntlet that stays a clean 100.0%
sweep. Two conditions were **added mid-gate** rather than waived, both because the change is the
first in this lineage that costs measurable throughput: a **cost-equalised** head to head, in which
the candidate gets 1050 rollouts against Masked Royal's 1200 (the worst-case measured penalty) and
still wins **68.0% [58.3%, 76.3%]**; and a **differential test of the estimator against the engine**
(`ours/VerifyRheaProjection.kt`, `./gradlew verifyRheaProjection`), which binary-searches the
engine's own capture threshold to 60 bits and reports the projection **exact to 2.1e-13 ships**.
Details in EXPERIMENTS.md sections 27-28.

The change that carried it was **structural again — an accuracy fix to an estimator, found by an
external field analysis rather than by sweeping.** That is four for four: every gate this notebook
has passed was carried by a structural change, and **no hyper-parameter sweep has ever gated.**
Section 26 is the most expensive demonstration of that: the elimination bonus, named as the biggest
number in the value function and never swept in five sessions, was swept properly across a factor of
250 and in every structural direction, and **every one of nine cells is a null.** The reason is that
it is 59x larger than the largest value any rollout attains without it, so the comparator is three
disjoint tiers and any magnitude above ~4000 induces the identical ordering — `elimBonus=20000` was
shown to be the identity function up to double-precision rounding.

Section 26 also **refutes the mechanism story in this file's Masked Royal entry and in section
24.8**: deleting the elimination term from both sides leaves `evalSquash` winning **62.5%**, still
significant. The squash does not win by unleashing the elimination bonus; it wins because the
objective was linear in a quantity whose only payoff is its sign, exactly as 24.4 originally said.

Planned evolutions:
- **Deploy it.** `ours/server/ServerMain.kt` serves `maskedRoyal`; switching it to
  `wolfesIncineroar` is a one-line change that was outside this session's file boundary.
- **Re-take the timing on an idle machine.** The candidate's worst warm move at 30 planets was
  136.95 ms against a 127.5 ms internal deadline (Masked Royal: 127.56 ms), on a loaded box. The
  deadline is only checked between rollouts and a projection-bearing rollout is coarser.
  `safetyFraction` is the lever if it holds.
- **Add NecrozmaAgent to the gate's opponent pool.** It is reportedly dead even with Masked Royal at
  equal rollouts, which makes it the only non-lineage opponent with any resolving power left — the
  sparring gauntlet is a regression floor, not an instrument (a 22-point peer-level change registers
  as exactly zero against it).
- **Dossier leaks (c) and (d)**: union source selection (the source selector ranks by garrison only,
  so small frontier planets are outside the action space) and launch-slot pricing (we are slot-locked
  72.7% of ticks and `evaluate` charges nothing for it).
- **Do NOT port more gates from one-ply agents.** `reinforceGate` is the cautionary case: correct
  reasoning, **-18 points**, because a search with a forward model already prices the launches a
  veto would remove.

---

## "PerishSong" — the reserve weapon that was NOT built (session 6)

**No new version.** The session's candidate — `wolfesIncineroar()` + `fracSet = "aware"` +
`attackMargin = 2.0` — **failed its pre-registered gate**, so per the honest-null clause there is
no `perishSong()` factory, no lineage entry and no change to what is served.
**`RheaAgent.wolfesIncineroar()` remains the champion, and `ours/server/ServerMain.kt` is
unchanged.** Full account in EXPERIMENTS.md sections 29-35.

| Gate condition | Required | Delivered | verdict |
|---|---|---|---|
| h2h vs `wolfesIncineroar()` | n >= 200, two virgin seeds, each individually significant | 68.0% then **45.0%**; pooled 56.5% [49.6%, 63.2%] | **FAIL** |
| transfer at `fixed=2400` | a positive block | **48.0%** [38.5%, 57.7%] over 100 games | **FAIL** |
| vs `maskedRoyal` | >= Wolfe's 61.5% | **50.0%**, where Wolfe is 60.0% on the same maps | **FAIL** |
| gauntlet / qualifier / diff tests / vs NecrozmaAgent | no regression | 100.0% / 100.0% / green / 62.0% (Wolfe 44.0%) | pass |

Post-gate, **400 mirrored games** put the candidate at **55.0% [50.1%, 59.8%]** at the working
budget and **48.0%** at double it. It is a small, real, **map-dependent** effect that decays with
search depth — the signature of a tuning parameter, and **no tuning parameter has gated in six
sessions.**

### What this session establishes for the lineage

- **NecrozmaAgent is now in the opponent pool** (`runExp` opponent spec `necro:<k=v,...>`), and the
  champion's baseline against it is **50.8%** (63-61 over 124 games). On one interleaved seed the
  whole lineage measured **Incineroar-Z 22.0% → Masked Royal 30.0% → Wolfe's Incineroar 52.0%** —
  the first **external** confirmation that the last two promotions are real rather than artefacts
  of self-play.
- **Dossier leaks (c) and (d) are closed.** Launch-slot pricing is significantly harmful and
  monotone in its weight (13.3% at `slotW=300`); its premise was stale, because `sizeFloor` had
  already cut the slot-lock rate from 72.7% to 41.5%. Union source selection remains untested and
  is still contraindicated by NECROZMA.md 7.3(5).
- **Evacuation and the arrival-gated reinforcement estimator are both nulls**, each measured
  against a provably-null mirror control on the same 60 maps.
- **16.2's "48% of arriving fleets are repelled" is closed.** Driven to 25.3% — one point off the
  reference agent — and worth approximately nothing.
- **Timing**: on a quiet host the champion's worst warm move at 30 planets is **127.56 ms against a
  127.5 ms deadline**, so section 27.11's 136.95 ms flag was machine load. 960 real websocket moves,
  **zero timeouts**, league worst case 134 ms against 200 ms. The anytime clock is built and
  **shipped off**. One marginal item found: the qualifier's first game touches **40.11 ms against a
  40 ms admission timeout**; `AGENT_BUDGET_MS=30` is the fix if we are ever re-admitted.
- **Competition scoring update** (organiser thread, issue #175): the CoG 2026 final ranking is
  **average win rate**, backed by a round robin of the top N distinct entries; `litten`, `torracat`
  and `incineroar` are retired from the league. Those three factories stay in the code as the
  notebook's **reproducibility anchors**.

New parameters in `RheaAgent`, all measured, all **defaulting off**, none shipped: `slotW`,
`slotMode`, `evac`, `evacMode`, `reinforceSize`, `anytime`, `anytimeCapFraction`.

## Shipped entries (CoG 2026 sprint, appended 2026-08-21)

| Name | Commit | Issue | Notes |
|---|---|---|---|
| onix | 39d1f88 | #182 | bit-identical rollout speedups + served-path JVM flags |
| mega-heracross | dbf7d66 | #184 | distilled-policy agent (AGENT_IMPL switch), 2.1 ms/move |
| beldum | 2b51d65 | #185 | forward staging + home/contest guards on served path; gate 79.2/85.8 @1200, 85.0/93.3/80.8 @4800; necro 93.3, pool 80-0; qualifier AVG=100 |
