#!/bin/bash
# Run ours.RunExp from a frozen jar snapshot, so that editing/recompiling source during a
# long experiment cannot swap bytecode under a running JVM (which is what corrupted the
# first forensics attempt: Kotlin loads classes lazily off the Gradle output directory).
#
# usage: expsnap/run.sh <jar> <conc> <seed> <args...>
set -euo pipefail
JAVA="$HOME/.gradle/jdks/eclipse_adoptium-21-aarch64-os_x.2/jdk-21.0.12+8/Contents/Home/bin/java"
JAR="$1"; shift
CONC="$1"; shift
SEED="$1"; shift
cd "$(dirname "$0")/.."
exec "$JAVA" -Xmx6g -Dpw.conc="$CONC" -Dpw.seed="$SEED" -cp "$JAR" ours.RunExpKt "$@"
