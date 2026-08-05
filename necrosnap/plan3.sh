#!/bin/bash
set -u
cd "$(dirname "$0")/.."
R=./necrosnap/run.sh
J=necrosnap/necro02.jar
O=necrosnap/out
# binding Tier-1 constraint: 50 more games vs Sebba14Champion on a second seed
$R $J 4 900002 h2h 25 "necro:fixed=1200" "sebba14:fixed=1200"           > $O/sebba_deep.txt 2>$O/sebba_deep.err
# attribution: does the control (all Necrozma flags off) do the same against the field?
$R $J 4 900001 field 10 "necro:fixed=1200,project=false,timedDef=false" > $O/field_ctrl.txt 2>$O/field_ctrl.err
# flag ablation, peer vs peer
$R $J 4 900003 sweep 8 "necro:fixed=1200,project=false,timedDef=false" \
    "necro:fixed=1200,project=false,timedDef=false" \
    "necro:fixed=1200,project=true,timedDef=false" \
    "necro:fixed=1200,project=true,timedDef=true" \
    "necro:fixed=1200,project=true,timedDef=true,srcMode=union"         > $O/ablation.txt   2>$O/ablation.err
# Tier 3 probe
$R $J 4 771002 h2h 20 "necro:fixed=1200" "incineroarz:fixed=1200"       > $O/tier3.txt      2>$O/tier3.err
$R $J 4 771003 h2h 20 "necro:fixed=1200" "maskedroyal:fixed=1200"       > $O/tier3b.txt     2>$O/tier3b.err
echo ALLDONE > $O/DONE
