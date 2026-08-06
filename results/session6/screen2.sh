#!/bin/bash
set -u
cd "$(dirname "$0")/../.."
source results/session6/wi.sh
O=results/session6
expsnap/run.sh expsnap/exp16.jar 4 881011 sweep 30 "$WI" \
  "$WI,fracSet=aware" \
  "$WI,atkMargin=2" \
  "$WI,atkMargin=4" \
  "$WI,fracSet=aware,atkMargin=2" \
  > $O/s2_screen.txt 2> $O/s2.err
