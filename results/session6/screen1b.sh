#!/bin/bash
set -u
cd "$(dirname "$0")/../.."
source results/session6/wi.sh
O=results/session6
expsnap/run6.sh expsnap/exp16.jar 6 881010 sweep 30 "$WI" \
  "$WI,reinforceSize=true" \
  "$WI,evac=true" \
  "$WI,evac=true,evacMode=symbol" \
  "$WI,slotW=100" \
  "$WI,slotW=300" \
  "$WI,slotW=3,slotMode=time" \
  > $O/s1b_screen.txt 2> $O/s1b.err
