#!/bin/bash
set -u
cd "$(dirname "$0")/../.."
source results/session6/wi.sh
O=results/session6
expsnap/run.sh expsnap/exp16.jar 6 881010 sweep 30 "$WI" \
  "$WI" \
  "$WI,slotW=30" \
  "$WI,slotW=100" \
  "$WI,slotW=300" \
  "$WI,slotW=3,slotMode=time" \
  "$WI,slotW=10,slotMode=time" \
  "$WI,evac=true" \
  "$WI,evac=true,evacMode=symbol" \
  "$WI,reinforceSize=true" \
  > $O/s1_screen.txt 2> $O/s1.err
