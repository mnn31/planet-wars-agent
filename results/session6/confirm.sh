#!/bin/bash
set -u
cd "$(dirname "$0")/../.."
source results/session6/wi.sh
O=results/session6
C="$WI,fracSet=aware,atkMargin=2"
expsnap/run6.sh expsnap/exp16.jar 5 881020 h2h 50 "$C" "$WI" > $O/c1_confirm_881020.txt 2>&1
expsnap/run6.sh expsnap/exp16.jar 5 881021 h2h 50 "$C" "$WI" > $O/c2_confirm_881021.txt 2>&1
echo DONE
