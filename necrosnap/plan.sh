#!/bin/bash
# Necrozma measurement plan. Runs strictly sequentially so total load stays at conc=4.
set -u
cd "$(dirname "$0")/.."
R=./necrosnap/run.sh
J=necrosnap/necro02.jar
O=necrosnap/out

# 1. Tier 1: full Necrozma vs the whole ported field
$R $J 4 900001 field 10 "necro:fixed=1200"                                  > $O/field_full.txt 2>$O/field_full.err
# 2. Tier 1 control: the same search with every Necrozma flag off (a Masked Royal restatement)
$R $J 4 900001 field 10 "necro:fixed=1200,project=false,timedDef=false"      > $O/field_ctrl.txt 2>$O/field_ctrl.err
# 3. Tier 1 binding constraint: deep run vs Sebba14Champion on a second seed
$R $J 4 900002 h2h 25 "necro:fixed=1200" "sebba14:fixed=1200"               > $O/sebba_deep.txt 2>$O/sebba_deep.err
# 4. Tier 2: h2h vs RheaAgent.incineroar() on a virgin seed
$R $J 4 771001 h2h 25 "necro:fixed=1200" "incineroar:fixed=1200"            > $O/tier2.txt 2>$O/tier2.err
# 5. Flag ablation, peer vs peer, against the control
$R $J 4 900003 sweep 8 "necro:fixed=1200,project=false,timedDef=false" \
    "necro:fixed=1200,project=false,timedDef=false" \
    "necro:fixed=1200,project=true,timedDef=false" \
    "necro:fixed=1200,project=true,timedDef=true" \
    "necro:fixed=1200,project=true,timedDef=true,srcMode=union" \
    "necro:fixed=1200,project=true,timedDef=true,slotW=5"                   > $O/ablation.txt 2>$O/ablation.err
# 6. Tier 3 probe: h2h vs RheaAgent.incineroarZ()
$R $J 4 771002 h2h 20 "necro:fixed=1200" "incineroarz:fixed=1200"           > $O/tier3.txt 2>$O/tier3.err
echo ALLDONE > $O/DONE
