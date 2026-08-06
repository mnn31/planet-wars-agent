#!/bin/bash
# Session-6 variant of expsnap/run.sh: same frozen-jar discipline, but with the JVM told how many
# cores it may assume. The default (11) gives each experiment JVM ~8 GC threads and a 6 GB heap,
# and three of those on an 11-core box spend most of their time in GC and scheduler contention.
# usage: expsnap/run6.sh <jar> <conc> <seed> <args...>
set -euo pipefail
JAVA="$HOME/.gradle/jdks/eclipse_adoptium-21-aarch64-os_x.2/jdk-21.0.12+8/Contents/Home/bin/java"
JAR="$1"; shift
CONC="$1"; shift
SEED="$1"; shift
cd "$(dirname "$0")/.."
exec "$JAVA" -Xmx2g -XX:+UseSerialGC -XX:ActiveProcessorCount="$CONC" \
  -Dpw.conc="$CONC" -Dpw.seed="$SEED" -cp "$JAR" ours.RunExpKt "$@"
