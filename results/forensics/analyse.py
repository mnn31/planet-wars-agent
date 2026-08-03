#!/usr/bin/env python3
"""Loss forensics for ours.RheaAgent: turn per-game records into a failure taxonomy.

usage: python3 analyse.py <records.tsv> [opponent-filter]
"""
import sys, math
from collections import defaultdict

def wilson(k, n, z=1.959963985):
    if n == 0: return (0.0, 0.0)
    p = k / n
    d = 1 + z*z/n
    c = p + z*z/(2*n)
    m = z*math.sqrt(p*(1-p)/n + z*z/(4*n*n))
    return (max(0.0,(c-m)/d), min(1.0,(c+m)/d))

def load(path):
    rows = []
    with open(path) as f:
        hdr = f.readline().rstrip("\n").split("\t")
        for line in f:
            parts = line.rstrip("\n").split("\t")
            if len(parts) != len(hdr): continue
            r = dict(zip(hdr, parts))
            traj = []
            for s in r["traj"].split(";"):
                if not s: continue
                a = s.split(":")
                traj.append((int(a[0]), int(a[1]), int(a[2]), float(a[3]), float(a[4]), float(a[5]), float(a[6])))
            r["traj"] = traj
            for k in ("numPlanets","maxTicks","ticks","aWon","finalPlanetsA","finalPlanetsB",
                      "aMoves","aDoNothing","aIllegal","aLaunches","aToNeutral","aToEnemy","aToOwn",
                      "aFreeSourceTicks","aIdleWithSource","aLockedOutTicks","aFirstLaunch",
                      "bMoves","bDoNothing","bIllegal","bLaunches","bToNeutral","bToEnemy","bToOwn",
                      "bFreeSourceTicks","bIdleWithSource","bLockedOutTicks","bFirstLaunch",
                      "aOffArrivals","aOffArrivalsWon","bOffArrivals","bOffArrivalsWon"):
                if k in r: r[k] = int(r[k])
            for k in ("transporterSpeed","neutralRatio","finalShipsA","finalShipsB",
                      "aShipsLaunched","bShipsLaunched",
                      "aOffShips","aOffShipsLost","bOffShips","bOffShipsLost"):
                if k in r: r[k] = float(r[k])
            rows.append(r)
    return rows

def at_frac(traj, frac, total):
    """trajectory sample nearest to frac*total ticks"""
    want = frac * total
    return min(traj, key=lambda s: abs(s[0]-want))

def classify(r):
    """Return a failure-mode label for a lost game."""
    traj, total = r["traj"], max(r["ticks"], 1)
    s25, s50, s75 = at_frac(traj,0.25,total), at_frac(traj,0.5,total), at_frac(traj,0.75,total)
    end = traj[-1]
    # growth share = share of total owned growth rate on the board
    def gshare(s):
        tot = s[5] + s[6]
        return s[5]/tot if tot > 0 else 0.5
    def lead(s):   # ship lead, our side minus theirs
        return s[3] - s[4]
    eliminated = end[1] == 0
    if eliminated and s50[1] > 0 and gshare(s25) >= 0.45:
        return "collapse-from-parity"
    if eliminated:
        return "eliminated"
    if gshare(s25) < 0.42:
        return "early-expansion-deficit"
    if lead(s50) > 0 and lead(end) < 0:
        return "late-reversal"
    if lead(s75) > 0 and lead(end) < 0:
        return "endgame-reversal"
    if abs(lead(end)) < 0.10 * max(1.0, end[3]+end[4]):
        return "wire-loss"
    return "steady-deficit"

def summarise(rows, title):
    n = len(rows)
    if n == 0: return
    w = sum(r["aWon"] for r in rows)
    lo, hi = wilson(w, n)
    print(f"\n=== {title}   {w}-{n-w} of {n}   WR={100*w/n:.1f}%  CI=[{100*lo:.1f}%, {100*hi:.1f}%]")
    losses = [r for r in rows if not r["aWon"]]
    wins   = [r for r in rows if r["aWon"]]
    if losses:
        tax = defaultdict(int)
        for r in losses: tax[classify(r)] += 1
        print("  failure modes:")
        for k, v in sorted(tax.items(), key=lambda x:-x[1]):
            print(f"    {k:26s} {v:4d}  ({100*v/len(losses):.0f}% of losses)")
    # seat
    for seat in ("P1","P2"):
        sub = [r for r in rows if r["seat"]==seat]
        if sub:
            k = sum(r["aWon"] for r in sub)
            print(f"  seat {seat}: {100*k/len(sub):.0f}% ({k}/{len(sub)})")
    # game-parameter regimes
    def bucket(key, edges, fmt="{:.2f}"):
        print(f"  by {key}:")
        for i in range(len(edges)-1):
            lo_, hi_ = edges[i], edges[i+1]
            sub = [r for r in rows if lo_ <= r[key] < hi_]
            if len(sub) < 4: continue
            k = sum(r["aWon"] for r in sub)
            print(f"    [{fmt.format(lo_)},{fmt.format(hi_)}): {100*k/len(sub):5.1f}%  n={len(sub)}")
    bucket("numPlanets", [10,16,22,32], "{:.0f}")
    bucket("transporterSpeed", [2.0,2.75,3.5,4.25,5.01])
    bucket("neutralRatio", [0.25,0.30,0.351])
    # behaviour contrast
    def mean(rs, f):
        return sum(f(r) for r in rs)/len(rs) if rs else float("nan")
    if wins and losses:
        print("  behaviour  (win / loss):")
        metrics = [
            ("launches/1k ticks",     lambda r: 1000*r["aLaunches"]/max(1,r["ticks"])),
            ("frac ticks locked out", lambda r: r["aLockedOutTicks"]/max(1,r["aMoves"])),
            ("idle-with-source rate", lambda r: r["aIdleWithSource"]/max(1,r["aFreeSourceTicks"])),
            ("frac launches at enemy",lambda r: r["aToEnemy"]/max(1,r["aLaunches"])),
            ("frac launches reinforce",lambda r: r["aToOwn"]/max(1,r["aLaunches"])),
            ("ships per launch",      lambda r: r["aShipsLaunched"]/max(1,r["aLaunches"])),
            ("first launch tick",     lambda r: r["aFirstLaunch"]),
            ("game length",           lambda r: r["ticks"]),
            ("growth share @25%",     lambda r: (lambda s: s[5]/(s[5]+s[6]) if s[5]+s[6]>0 else .5)(at_frac(r["traj"],0.25,max(r["ticks"],1)))),
            ("growth share @50%",     lambda r: (lambda s: s[5]/(s[5]+s[6]) if s[5]+s[6]>0 else .5)(at_frac(r["traj"],0.50,max(r["ticks"],1)))),
        ]
        if "aOffArrivals" in rows[0]:
            metrics += [
                ("attack success rate",   lambda r: r["aOffArrivalsWon"]/max(1,r["aOffArrivals"])),
                ("ships lost on failed",  lambda r: r["aOffShipsLost"]/max(1.0,r["aOffShips"])),
                ("opp attack success",    lambda r: r["bOffArrivalsWon"]/max(1,r["bOffArrivals"])),
            ]
        for name, f in metrics:
            print(f"    {name:24s} {mean(wins,f):8.3f} / {mean(losses,f):8.3f}")

def main():
    rows = load(sys.argv[1])
    if len(sys.argv) > 2:
        rows = [r for r in rows if sys.argv[2].lower() in r["opponent"].lower()]
    by_opp = defaultdict(list)
    for r in rows: by_opp[r["opponent"]].append(r)
    print(f"total games: {len(rows)}")
    for opp in sorted(by_opp, key=lambda o: sum(x['aWon'] for x in by_opp[o])/len(by_opp[o])):
        summarise(by_opp[opp], opp)
    summarise(rows, "ALL OPPONENTS POOLED")

main()
