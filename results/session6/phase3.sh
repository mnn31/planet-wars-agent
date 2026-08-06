#!/bin/bash
set -u
cd "$(dirname "$0")/../.."
source results/session6/wi.sh
O=results/session6
C="$WI,fracSet=aware,atkMargin=2"
C24="${C/fixed=1200/fixed=2400}"
W24="${WI/fixed=1200/fixed=2400}"
R="expsnap/run6.sh expsnap/exp16.jar 5"
# (b) transfer at double the rollout budget, two blocks
$R 881030 h2h 25 "$C24" "$W24"   > $O/g_transfer1.txt 2>&1
$R 881031 h2h 25 "$C24" "$W24"   > $O/g_transfer2.txt 2>&1
# (h) mechanism audit: does the arrival win rate actually improve, or do we just launch less?
$R 881095 forensics 12 "$C" $O/h_cand.tsv self "necro:fixed=1200" > $O/h_cand.txt 2>&1
echo PHASE3_DONE
