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
# QuietGameAgentServer (no per-frame logging) serving RheaAgent behind
# TwoPhaseRheaAgent, which picks the per-move budget per game:
#
#   AGENT_BUDGET_MS         35ms  - qualifier regime. The admission run
#                                   (runners/EvaluateAgent.kt) enforces a 40ms
#                                   per-move timeout, so this must stay under it.
#   AGENT_LEAGUE_BUDGET_MS  150ms - league regime. The league runs at 200ms/move;
#                                   150ms internal = a 127ms search deadline with
#                                   safetyFraction 0.85, leaving headroom for host
#                                   contention (see EXPERIMENTS.md section 9-10).
#   AGENT_RAMP_AFTER_GAMES  12    - games played cautiously before ramping. 12 is
#                                   exactly one qualifier session, and the counter
#                                   is process-global so a league container ramps
#                                   once and stays ramped.
#   AGENT_QUAL_MAX_TICKS    2000  - a game with maxTicks below this is qualifier-
#                                   shaped (the qualifier uses 1000, the league
#                                   always 2000) and is played at the safe budget.
#
# All four are read at startup, so the same image can be re-tuned by changing the
# container's environment rather than rebuilding.
# jasmines-metagross: the ramp is REMOVED.
#
# metagross chose its move budget partly from a PROCESS-GLOBAL game counter: the
# first AGENT_RAMP_AFTER_GAMES games a container ever played used the safe budget,
# every game after used the league budget. That made behaviour depend on how long
# the container had been alive, which is invisible to us and controlled by the
# organiser's script. With frequent container resets the counter kept re-entering
# the safe window and the agent was fine; with infrequent resets it passed the
# threshold permanently and every later game ran at the full budget, past a tighter
# per-move deadline, turning our moves into doNothing.
#
# Measured on the official runner at a 50ms deadline, same container throughout:
#   games 1-8  (inside the ramp, 30ms):  8/8 wins,     2 timeouts
#   games 9-16 (ramp flips at game 13):  4/8 wins, 7,226 timeouts
#
# RAMP_AFTER_GAMES=0 deletes the process-global signal entirely, so the budget is
# now determined ONLY by params.maxTicks, a property of the game itself. The league
# budget is lowered to 45ms, inside the 50ms per-decision intent. Measured cost of
# that reduction: none. 45ms vs 150ms scored 30/60 = 50.0%, 95% CI [37.7, 62.3]
# over 60 mirrored games on a quiet box.
ENV AGENT_BUDGET_MS=30
ENV AGENT_LEAGUE_BUDGET_MS=45
ENV AGENT_RAMP_AFTER_GAMES=0
ENV AGENT_QUAL_MAX_TICKS=2000
# JVM flags, measured on the serving path (see ONIX_RELEASE.md):
#   -XX:+UseParallelGC    the search allocates almost nothing per rollout, so the
#                         throughput collector's cheaper write barriers beat G1's
#                         concurrent machinery; G1's default pause targets buy us
#                         nothing at a 35ms move budget.
#   -XX:FreqInlineSize=600 the rollout inner loop (decodeGene -> stepAs -> step)
#                         is one deep chain of small hot methods that exceeds the
#                         default 325-byte frequent-inline threshold, so the chain
#                         was being cut mid-rollout.
ENTRYPOINT ["java", "-XX:+UseParallelGC", "-XX:FreqInlineSize=600", "-cp", "app.jar", "ours.server.ServerMainKt"]
