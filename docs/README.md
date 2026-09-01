# Documentation

Notes on the Planet Wars CoG 2026 entries by Manan Gupta (The Harker School).

All three documents below are current and were checked against the official rolling
league board of 2026-09-01 15:52 UTC. The league was still running at that snapshot.

## Contents

- `presentation/entry_slides.tex` / `.pdf` — six-slide summary of the entries. **Start here.**
- `paper/paper.tex` / `.pdf` — competition paper, five pages, IEEEtran.
- `presentation/deck.tex` / `.pdf` — longer conference talk, 13 slides plus 4 backup.

## Entries

Eleven agents, one lineage: litten, torracat, incineroar, incineroar-z, wolfes-incineroar,
masked-royal, onix, mega-heracross, beldum, metang, metagross.

`metang` is the leading entry at rank 2 of 60 ranked entries, mu 46.364.

## The metagross result

`metagross` is byte-identical to `metang` apart from two container environment lines that
raise the league move budget from 150 ms to 185 ms and adjust the internal per-move budget
from 35 ms to 30 ms. It was submitted as a separate entry rather than as a replacement, so
both budgets ran in the league against the same field and differ in one variable.

It debuted at mu 41.117, rose to 47.904 and briefly held the top of the board, then lost
rating at every subsequent rebuild: 46.857, 46.833, 46.694, 46.112, 44.078, 42.537, and
39.289 at 620 matches. Over the same window metang was unchanged at 46.364.

We did not isolate the mechanism. Contention was the obvious candidate and our emulation
did not reproduce it. This is described in the paper, Section VI, and on slide 6 of
`entry_slides.pdf`.
