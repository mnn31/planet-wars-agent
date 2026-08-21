import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar

plugins {
    kotlin("jvm") version "2.1.0"
    kotlin("plugin.serialization") version "2.1.0"
    application
    id("com.github.johnrengelman.shadow") version "8.1.1"
}



repositories {
    mavenCentral()
}

group = "sml"
version = "1.0-SNAPSHOT"

dependencies {
    // Kotlin Standard Library
    implementation("org.jetbrains.kotlin:kotlin-stdlib:2.1.0")

    // Ktor dependencies
    implementation("io.ktor:ktor-server-core:2.3.3")
    implementation("io.ktor:ktor-server-netty:2.3.3")
    implementation("io.ktor:ktor-server-websockets:2.3.3")
    implementation("io.ktor:ktor-client-core:2.3.3")
    implementation("io.ktor:ktor-client-cio:2.3.3")
    implementation("io.ktor:ktor-server-content-negotiation:2.3.3")
    implementation("io.ktor:ktor-serialization-kotlinx-json:2.3.3")

    // Kotlinx Serialization
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.5.1")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-jdk8:1.7.3")

    // Testing
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
    testImplementation("org.junit.jupiter:junit-jupiter-engine:5.10.0")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")

    // Additional Libraries
    implementation("com.google.guava:guava:32.1.2-jre")
}
tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}

tasks.withType<Jar> {
    manifest {
        attributes["Main-Class"] = "client_server.MultiRTSServer"
    }
}

tasks.named<ShadowJar>("shadowJar") {
    archiveBaseName.set("client-server")
    archiveClassifier.set("")
    archiveVersion.set("")
}


java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21) // Java 21 LTS - best compatibility
    }
}

application {
    mainClass.set("competition_entry.RunEntryAsServerKt") // Adjust this if your package structure is different
}

kotlin {
    jvmToolchain(21) // Ensure Kotlin targets JVM 21 as well
}

tasks.register<JavaExec>("runEvaluation") {
    mainClass.set("games.planetwars.runners.EvaluateAgentKt")
    classpath = sourceSets["main"].runtimeClasspath
    args = listOf(project.findProperty("args")?.toString() ?: "49875")
}

tasks.register<JavaExec>("runUnifiedExample") {
    mainClass.set("games.planetwars.runners.UnifiedGameRunnerKt")
    classpath = sourceSets["main"].runtimeClasspath
    standardInput = System.`in`
}
tasks.register<JavaExec>("runOursLeague") {
    mainClass.set("ours.harness.RunLeagueKt")
    classpath = sourceSets["main"].runtimeClasspath
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
}

tasks.register<JavaExec>("runSparring") {
    mainClass.set("ours.sparring.RunSparringKt")
    classpath = sourceSets["main"].runtimeClasspath
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
}

tasks.register<JavaExec>("runTournament") {
    // Full local sparring tournament (all-pairs round robin + tournament.md/.json/_report.html):
    // see ours/harness/Tournament.kt + RunTournament.kt. Optional `-Pargs="<nPairsPerMatchup>"`
    // to override the default 25 pairs (50 games) per pairing, e.g. for a quick smoke run.
    mainClass.set("ours.harness.RunTournamentKt")
    classpath = sourceSets["main"].runtimeClasspath
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
    val raw = project.findProperty("args")?.toString()
    args = raw?.split(" ")?.filter { it.isNotBlank() } ?: listOf()
    maxHeapSize = "4g"
}

tasks.register<JavaExec>("runQuickEval") {
    mainClass.set("ours.RunQuickEvalKt")
    classpath = sourceSets["main"].runtimeClasspath
    javaLauncher.set(javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(21) })
    val raw = project.findProperty("args")?.toString()
    args = raw?.split(" ")?.filter { it.isNotBlank() } ?: listOf()
}

tasks.register<JavaExec>("runExp") {
    // Charmeleon experiment driver: see ours/RunExp.kt
    mainClass.set("ours.RunExpKt")
    classpath = sourceSets["main"].runtimeClasspath
    javaLauncher.set(javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(21) })
    val raw = project.findProperty("args")?.toString()
    args = raw?.split(" ")?.filter { it.isNotBlank() } ?: listOf()
    systemProperty("pw.conc", project.findProperty("conc")?.toString() ?: "")
    systemProperty("pw.seed", project.findProperty("seed")?.toString() ?: "")
    maxHeapSize = "4g"
}

// Timing probe for Mega Heracross. RunExp's `bench` mode measures rollouts/ms, which is
// meaningless for a compute-flat agent that runs no rollouts; this one measures per-move wall
// clock directly. See ours/sparring/heracross/BenchHeracross.kt.
tasks.register<JavaExec>("benchHeracross") {
    mainClass.set("ours.sparring.heracross.BenchHeracrossKt")
    classpath = sourceSets["main"].runtimeClasspath
    javaLauncher.set(javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(21) })
    val raw = project.findProperty("args")?.toString()
    args = raw?.split(" ")?.filter { it.isNotBlank() } ?: listOf()
    maxHeapSize = "4g"
}

tasks.register<JavaExec>("runRemotePairEvaluation") {
    // Kotlin entry point above
    mainClass.set("games.planetwars.runners.RunRemotePairEvaluationKt")
    classpath = sourceSets["main"].runtimeClasspath

    // Support `--args=portA,portB,gpp,timeout` (comes in as a project property)
    val raw = project.findProperty("args")?.toString()
    args = if (raw != null) listOf(raw) else listOf("5001,5002,10,50")
}

tasks.register<JavaExec>("runOursServer") {
    // Local convenience: starts our submission entry point (QuietGameAgentServer
    // serving RheaAgent via ServerMain) without Docker, e.g. for pairing with
    // runSmokeTest during development.
    mainClass.set("ours.server.ServerMainKt")
    classpath = sourceSets["main"].runtimeClasspath
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
}

tasks.register<JavaExec>("runServerBench") {
    // Serving-path measurement harness: see ours/server/ServerBench.kt
    //   -Pargs="overhead [10/20/30] [moves]"   round-trip latency with a zero-cost agent
    //   -Pargs="session  [games] [ticks]"      two-phase budget verification over a session
    mainClass.set("ours.server.ServerBenchKt")
    classpath = sourceSets["main"].runtimeClasspath
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
    val raw = project.findProperty("args")?.toString()
    args = raw?.split(" ")?.filter { it.isNotBlank() } ?: listOf()
}

tasks.register<JavaExec>("runSmokeTest") {
    // CI/local Docker smoke test: connects a RemoteAgent to a already-running
    // served agent (see ours/server/ServerMain.kt + ours/server/SmokeTestClient.kt)
    // and plays one short game against GreedyHeuristicAgent.
    mainClass.set("ours.server.SmokeTestClientKt")
    classpath = sourceSets["main"].runtimeClasspath
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })

    // Support `--args="port timeoutMs maxTicks"` (all optional; env vars / defaults otherwise)
    val raw = project.findProperty("args")?.toString()
    args = raw?.split(" ")?.filter { it.isNotBlank() } ?: listOf()
}
tasks.register<JavaExec>("runReplayDump") {
    mainClass.set("ours.ReplayDumpKt")
    classpath = sourceSets["main"].runtimeClasspath
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
    args = (project.findProperty("args")?.toString() ?: "").split(" ").filter { it.isNotBlank() }
}

tasks.register<JavaExec>("verifyRheaProjection") {
    // differential test of RheaAgent.projectDefence against the engine; see EXPERIMENTS.md 27.9
    mainClass.set("ours.VerifyRheaProjectionKt")
    classpath = sourceSets["main"].runtimeClasspath
    javaLauncher.set(javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(21) })
    maxHeapSize = "2g"
}
