plugins {
    kotlin("jvm") version "2.4.20" apply false
}

allprojects {
    group = "app.pupu.watch"
    version = "0.1.0-SNAPSHOT"
    // jitpack: NewPipeExtractor (client-common) — same repository set as the root build.
    repositories { google(); mavenCentral(); maven("https://jitpack.io") }
}

val testFatJar by tasks.registering(Jar::class) {
    group = "verification"
    description = "Self-contained JAR with core+client-common main+test classes for standalone verification mains."
    archiveBaseName.set("pupu-kotlin-tests-all")
    archiveClassifier.set("all")
    archiveVersion.set("0.1.0")
    destinationDirectory.set(layout.buildDirectory.dir("libs"))
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    manifest { attributes["Main-Class"] = "app.pupu.watch.core.CoreVerificationKt" }
    val core = project(":core")
    val clientCommon = project(":client-common")
    dependsOn(
        core.tasks.named("compileKotlin"), core.tasks.named("compileTestKotlin"),
        clientCommon.tasks.named("compileKotlin"), clientCommon.tasks.named("compileTestKotlin"),
    )
    val sourceSets: (org.gradle.api.Project) -> org.gradle.api.tasks.SourceSetContainer =
        { p -> p.extensions.getByName("sourceSets") as org.gradle.api.tasks.SourceSetContainer }
    val outputDirs = listOf(core, clientCommon).flatMap { p ->
        val ss = sourceSets(p)
        listOf(ss.getByName("main").output, ss.getByName("test").output)
    }
    from(outputDirs)
    from({
        listOf(core, clientCommon).flatMap { p -> sourceSets(p).getByName("main").runtimeClasspath.files }
            .filter { it.name.endsWith(".jar") }.map(::zipTree)
    })
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
}

fun runVerification(mainClass: String, vararg args: String) = tasks.register("verify_${mainClass.replace('.', '_')}") {
    group = "verification"
    dependsOn(testFatJar)
    doLast {
        val jar = testFatJar.get().archiveFile.get().asFile
        val pb = ProcessBuilder(
            System.getProperty("java.home").let { "$it/bin/java.exe" },
            "-cp", jar.absolutePath, mainClass, *args
        )
        pb.redirectErrorStream(true)
        val proc = pb.start()
        val out = proc.inputStream.bufferedReader().readText()
        println(out)
        if (proc.waitFor() != 0) throw GradleException("Verification $mainClass failed")
    }
}

runVerification("app.pupu.watch.core.CoreVerificationKt")
runVerification("app.pupu.watch.core.ConformanceVerificationKt", rootProject.file("../conformance/room-core-v1.json").absolutePath)
runVerification("app.pupu.watch.core.LanNetworkIntegrationKt")
runVerification("app.pupu.watch.core.LanAdmissionIntegrationKt")
runVerification("app.pupu.watch.core.ChatLanIntegrationKt")
runVerification("app.pupu.watch.core.PlaybackLanIntegrationKt")
runVerification("app.pupu.watch.core.LocalFileLanIntegrationKt")
runVerification("app.pupu.watch.core.RemoteMediaVerificationKt")
runVerification("app.pupu.watch.client.ClientControllerIntegrationKt")
runVerification("app.pupu.watch.client.ClientPreferencesVerificationKt")
runVerification("app.pupu.watch.client.P2pPageRoutingVerificationKt")
runVerification("app.pupu.watch.client.PageFrameStreamVerificationKt")
runVerification("app.pupu.watch.client.MultiStreamPumpVerificationKt")
runVerification("app.pupu.watch.client.TileSpecVerificationKt")
runVerification("app.pupu.watch.client.SourceSoundVerificationKt")
runVerification("app.pupu.watch.client.TilePolicyVerificationKt")
runVerification("app.pupu.watch.client.ScreenShareStreamVerificationKt")
runVerification("app.pupu.watch.client.AudioStreamVerificationKt")
runVerification("app.pupu.watch.client.ClientInternetLocalFileIntegrationKt")
runVerification("app.pupu.watch.client.youtube.YouTubeUrlVerificationKt")
runVerification("app.pupu.watch.client.ClientAdmissionIntegrationKt")
runVerification("app.pupu.watch.core.LanHostMigrationIntegrationKt")

