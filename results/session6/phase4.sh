#!/bin/bash
set -u
cd "$(dirname "$0")/../.."
source results/session6/wi.sh
O=results/session6
C="$WI,fracSet=aware,atkMargin=2"
R="expsnap/run6.sh expsnap/exp16.jar 4"
# POST-GATE, EXPLORATORY: the gate has already failed. These two blocks exist only to
# characterise the size and the map-dependence of the effect for the next session; they cannot
# and do not change the verdict recorded in 33.2.
$R 881022 h2h 50 "$C" "$WI"  > $O/x1_explore_881022.txt 2>&1
$R 881023 h2h 50 "$C" "$WI"  > $O/x2_explore_881023.txt 2>&1
echo PHASE4_DONE
