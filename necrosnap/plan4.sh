#!/bin/bash
set -u
cd "$(dirname "$0")/.."
R=./necrosnap/run.sh
J=necrosnap/necro02.jar
O=necrosnap/out
# CONFIRMATION of the one flag that screened positive, on a virgin seed
$R $J 4 660017 h2h 25 "necro:fixed=1200,project=true,timedDef=false" \
                      "necro:fixed=1200,project=false,timedDef=false" > $O/confirm_project.txt 2>$O/confirm_project.err
# Tier 3 probe
$R $J 4 771002 h2h 20 "necro:fixed=1200" "incineroarz:fixed=1200"       > $O/tier3.txt  2>$O/tier3.err
$R $J 4 771003 h2h 20 "necro:fixed=1200" "maskedroyal:fixed=1200"       > $O/tier3b.txt 2>$O/tier3b.err
echo ALLDONE > $O/DONE
