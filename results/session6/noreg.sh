#!/bin/bash
set -u
cd "$(dirname "$0")/../.."
source results/session6/wi.sh
O=results/session6
C="$WI,fracSet=aware,atkMargin=2"
R="expsnap/run6.sh expsnap/exp16.jar 4"
$R 881050 gauntlet2 10 "$C" "$WI"                       > $O/g_gauntlet.txt 2>&1
$R 881060 qual 25 "$C"                                  > $O/g_qual.txt 2>&1
$R 881070 sweep 15 "$MR" "$C" "$WI"                     > $O/g_vsMR.txt 2>&1
$R 881080 vsxsweep 25 "necro:fixed=1200" "$C" "$WI"     > $O/g_vsnecro.txt 2>&1
echo NOREG_DONE
