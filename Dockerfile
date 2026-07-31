# Planet Wars RTS competition submission - "Good Enough Randomness" / RheaAgent.
#
# NOTE ON FILENAME: this file replaces upstream's root Dockerfile (backed up
# unmodified as Dockerfile.upstream). The submission bot
# (app/src/main/python/runner_utils/process_issue.py) hardcodes the literal
# filename "Dockerfile" in both detect_project_type() (`repo_dir / "Dockerfile"`)
# and validate_submission(), and build_and_launch_container() runs
# `podman build -t <image> .` with no `-f` flag, i.e. Docker/Podman's own
# "Dockerfile" default. A file named Dockerfile.ours would simply never be
# looked at by the evaluator, so it has to live here under the exact name
# "Dockerfile" to be picked up at submission time.
#
# Self-contained multi-stage build: the gradle stage does the full build
# (including dependency resolution over the network), and only the resulting
# fat jar is copied into the slim JRE runtime stage - the runtime image needs
# no network access, matching the "image must be self-contained, no network at
# runtime" requirement (intel.md A.9).

# ---------- Stage 1: build with our own Gradle wrapper (self-contained) ----------
FROM eclipse-temurin:21-jdk AS builder

WORKDIR /home/build/project

# Copy the whole project (Gradle needs settings.gradle.kts / build.gradle.kts /
# the wrapper jar, plus all Kotlin sources) and build the fat jar via shadowJar,
# which already bundles ktor/coroutines/kotlinx-serialization etc (see
# app/build.gradle.kts `shadowJar` task -> archiveBaseName "client-server").
COPY . .

RUN chmod +x ./gradlew && \
    ./gradlew :app:shadowJar -x test --no-daemon

# ---------- Stage 2: slim JRE runtime, no network needed ----------
FROM eclipse-temurin:21-jre

WORKDIR /app

COPY --from=builder /home/build/project/app/build/libs/client-server.jar app.jar

# Required literally by the evaluator's validate_submission() check.
EXPOSE 8080

# Explicit main class (ours.server.ServerMain) rather than relying on the jar's
# manifest Main-Class, which app/build.gradle.kts points at
# client_server.MultiRTSServer for every Jar task. ServerMain starts our
# QuietGameAgentServer (no per-frame logging) serving RheaAgent, with the search
# time budget controlled by AGENT_BUDGET_MS (default 35ms, safe under the 40ms
# qualifier gate; raise later for league play without rebuilding the image).
ENV AGENT_BUDGET_MS=35
ENTRYPOINT ["java", "-cp", "app.jar", "ours.server.ServerMainKt"]
