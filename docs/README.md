# Documentation

Notes on the Planet Wars CoG 2026 entries by Manan Gupta (The Harker School).

Board figures below are from the official rolling league of 2026-09-02 22:43 UTC.
The league was still running, and it was reset partway through this record (see below).

## Contents

- `presentation/entry_slides.tex` / `.pdf` — six-slide summary of the entries. **Start here.**
- `paper/paper.tex` / `.pdf` — competition paper, five pages, IEEEtran. Reports the
  diagnosis, the controlled A/B, and the independent reproduction on metang.
- `presentation/deck.tex` / `.pdf` — longer conference talk.

## Entries

Eleven agents, one lineage: litten, torracat, incineroar, incineroar-z, wolfes-incineroar,
masked-royal, onix, mega-heracross, beldum, metang, metagross.

`metang` is the leading entry at rank 2 of 60, mu 46.364.

## The metagross result, and what it is not

`metagross` is byte-identical to `metang` apart from two container environment lines that
raise the league move budget from 150 ms to 185 ms and adjust the internal per-move budget
from 35 ms to 30 ms.

It debuted at mu 41.117, rose to 47.904 and briefly held the top of the board, then lost
rating at every subsequent rebuild. The league was reset on 2026-09-02 at roughly 09:22 UTC.
metagross re-seeded at 45.692 and **declined again**, monotonically, to 35.087 at 1120 matches.
Two independent declines across a ratings reset.

**Correction, and an important limitation.** Earlier versions of these documents described
metang as a control that held flat while metagross fell. That is misleading and has been
corrected. metang's rating is unchanged because its match count has been frozen at 1020 since
2026-09-01 02:45 UTC: it stopped being scheduled and has not played a game under the current
engine or since the reset. An entry that is not playing is not a control. The paired comparison
those documents claimed is not available from the public leaderboard.

**The mechanism was found on 2026-09-02, and it was ours.** The organiser confirmed that his
round-robin script reset containers less often than the regular league. Our agent chose its move
budget from two signals, one of which was process-global: the first 12 games a container ever
played used a safe 30 ms budget, every game after used 185 ms. Frequent resets kept re-entering
the safe window, so the agent looked fine. Infrequent resets pushed the counter past the threshold
permanently, so every later game ran at full budget, missed the per-move deadline, and our moves
became doNothing.

Reproduced on the official runner at a 50 ms deadline, same container throughout, against the
greedy heuristic agent:

| games | metagross (ramp 12, 185 ms) | jasmines-metagross (no ramp, 45 ms) |
|---|---|---|
| 1-8 | 8/8 wins, 2 timeouts | 8/8 wins, 7 timeouts |
| 9-16 | 4/8 wins, 7,226 timeouts | 8/8 wins, 15 timeouts |
| 17-24 | 0/8 wins, 15,469 timeouts | 8/8 wins, 5 timeouts |
| total | 12/24, 22,697 | 24/24, 27 |

The fix removes the process-global counter, so the budget now depends only on maxTicks, a property
of the game rather than of the container. The updated entry is tagged `jasmines-metagross`.

Parallel search was tested and rejected: threads=2 passed a 40-game screen at 70.0% [54.6, 81.9]
and failed its 120-game confirm on a fresh seed at 55.0% [46.1, 63.6]. The entry is the bug fix
alone, three environment lines and zero code changes.

**A separate measurement worth stating.** In 60 mirrored games on a quiet machine through the
official league runner, the agent at a 45 ms move budget scored 50.0% against the same agent at
150 ms, 95% interval 37.7% to 62.3%. At this operating point extra move budget does not buy
measurable strength, which is the premise the metagross change rested on.
