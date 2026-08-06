#!/bin/bash
# Session-6 gate battery. usage: gate.sh "<candidateCfgSuffix>" <tag>
# Runs sequentially so total load stays at conc=8 on an 11-core box.
set -u
cd "$(dirname "$0")/../.."
source results/session6/wi.sh
SUF="$1"; TAG="$2"
C="$WI$SUF"
C24="${C/fixed=1200/fixed=2400}"
W24="${WI/fixed=1200/fixed=2400}"
CCOST="${C/fixed=1200/fixed=1050}"
O=results/session6
R="expsnap/run6.sh expsnap/exp16.jar"

# (a) primary: two virgin seeds, 100 mirrored games each, vs the champion
$R 8 881020 h2h 50 "$C" "$WI"                    > $O/g_${TAG}_primary1.txt 2>&1
$R 8 881021 h2h 50 "$C" "$WI"                    > $O/g_${TAG}_primary2.txt 2>&1
# (b) transfer at double the rollout budget
$R 8 881030 h2h 25 "$C24" "$W24"                 > $O/g_${TAG}_transfer.txt 2>&1
# (c) cost equalisation (only meaningful if the change costs rollouts; see bench)
$R 8 881040 h2h 50 "$CCOST" "$WI"                > $O/g_${TAG}_cost.txt 2>&1
# (d) no regression: gauntlet, matched interleaved
$R 8 881050 gauntlet2 10 "$C" "$WI"              > $O/g_${TAG}_gauntlet.txt 2>&1
# (e) qualifier
$R 8 881060 qual 25 "$C"                         > $O/g_${TAG}_qual.txt 2>&1
# (f) earlier lineage + the external opponent
$R 8 881070 sweep 15 "$MR" "$C" "$WI"            > $O/g_${TAG}_vsMR.txt 2>&1
$R 8 881080 vsxsweep 25 "necro:fixed=1200" "$C" "$WI" > $O/g_${TAG}_vsnecro.txt 2>&1
echo "GATE BATTERY COMPLETE: $TAG"
