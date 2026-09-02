# Documentation

Notes on the Planet Wars CoG 2026 entries by Manan Gupta (The Harker School).

Board figures below are from the official rolling league of 2026-09-02 22:43 UTC.
The league was still running, and it was reset partway through this record (see below).

## Contents

- `presentation/entry_slides.tex` / `.pdf` — six-slide summary of the entries. **Start here.**
- `paper/paper.tex` / `.pdf` — competition paper, five pages, IEEEtran.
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

**We have not isolated the mechanism.** Contention emulation did not reproduce the decline, and
a static audit plus a live run through the patched engine ruled out the action-validation change
as a cause.

**A separate measurement worth stating.** In 60 mirrored games on a quiet machine through the
official league runner, the agent at a 45 ms move budget scored 50.0% against the same agent at
150 ms, 95% interval 37.7% to 62.3%. At this operating point extra move budget does not buy
measurable strength, which is the premise the metagross change rested on.
