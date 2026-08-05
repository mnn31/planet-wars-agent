#!/bin/bash
set -u
cd "$(dirname "$0")/.."
R=./necrosnap/run.sh
J=necrosnap/necro02.jar
O=necrosnap/out
$R $J 4 900001 field 10 "necro:fixed=1200"                             > $O/field_full.txt 2>$O/field_full.err
$R $J 4 771001 h2h 25 "necro:fixed=1200" "incineroar:fixed=1200"       > $O/tier2.txt      2>$O/tier2.err
$R $J 4 900001 field 10 "necro:fixed=1200,project=false,timedDef=false" > $O/field_ctrl.txt 2>$O/field_ctrl.err
$R $J 4 900003 sweep 8 "necro:fixed=1200,project=false,timedDef=false" \
    "necro:fixed=1200,project=false,timedDef=false" \
    "necro:fixed=1200,project=true,timedDef=false" \
    "necro:fixed=1200,project=true,timedDef=true" \
    "necro:fixed=1200,project=true,timedDef=true,srcMode=union"        > $O/ablation.txt   2>$O/ablation.err
$R $J 4 771002 h2h 20 "necro:fixed=1200" "incineroarz:fixed=1200"      > $O/tier3.txt      2>$O/tier3.err
$R $J 4 900002 h2h 20 "necro:fixed=1200" "sebba14:fixed=1200"          > $O/sebba_deep.txt 2>$O/sebba_deep.err
echo ALLDONE > $O/DONE
