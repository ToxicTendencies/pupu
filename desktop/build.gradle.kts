plugins {
    kotlin("jvm")
    application
}
kotlin { jvmToolchain(17) }
dependencies {
    implementation(project(":core"))
    implementation(project(":client-common"))
    val javafxVersion = "21.0.5"
    val javafxPlatform = "win"
    implementation("org.openjfx:javafx-base:$javafxVersion:$javafxPlatform")
    implementation("org.openjfx:javafx-graphics:$javafxVersion:$javafxPlatform")
    implementation("org.openjfx:javafx-controls:$javafxVersion:$javafxPlatform")
    implementation("org.openjfx:javafx-media:$javafxVersion:$javafxPlatform")
    implementation("org.openjfx:javafx-swing:$javafxVersion:$javafxPlatform")
    implementation("me.friwi:jcefmaven:146.0.10")
    // §123 (plan slice 2): window enumeration/bounds/foreground for application screen share.
    implementation("net.java.dev.jna:jna-platform:5.14.0")
    // Dark theme by default (master-spec §83): FlatLaf Dark replaces the always-light
    // Windows L&F before any component is built; bundled automatically by fatJar.
    implementation("com.formdev:flatlaf:3.8")
}
application {
    mainClass.set("app.pupu.watch.desktop.MainKt")
    // Required for the §122 site browser: JOGL's OSR renderer needs sun.awt internals
    // (JDK 16+ blocks the reflection without this export — the page then never paints).
    applicationDefaultJvmArgs = listOf("--add-exports=java.desktop/sun.awt=ALL-UNNAMED")
}

// Live §122 slice-3 probe: real page in JCEF, capture cadence and JPEG sizes (docs/WEB-SOURCE-PLAN.md).
tasks.register<JavaExec>("probePageCapture") {
    group = "verification"
    description = "Captures a real page in the embedded browser and reports fps/JPEG size."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("app.pupu.watch.desktop.PageCaptureProbeKt")
    // JOGL (JCEF's OSR renderer) reflectively reaches into sun.awt to match the pixel format;
    // JDK 16+ refuses that without an explicit export, and the site browser never paints.
    jvmArgs("--add-exports=java.desktop/sun.awt=ALL-UNNAMED")
    args(
        providers.gradleProperty("probeUrl").orElse("https://example.com").get(),
        providers.gradleProperty("probeSeconds").orElse("10").get(),
    )
    if (providers.gradleProperty("probeDebug").isPresent) {
        systemProperty("jogamp.debug.awt", "true")
        systemProperty("nativewindow.debug", "true")
        systemProperty("jogamp.debug.gl", "true")
    }
}

// Live §123 slice-2 probe: screen/region/application grabs through the real capture code.
tasks.register<JavaExec>("probeScreenCapture") {
    group = "verification"
    description = "Grabs screen, region and this window; reports cadence and JPEG size."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("app.pupu.watch.desktop.ScreenCaptureProbeKt")
    args(providers.gradleProperty("probeSeconds").orElse("8").get())
}

// Live §66 probe: microphone cadence, level and encoded packet size (docs/SCREEN-SHARE-PLAN.md).
tasks.register<JavaExec>("probeMicCapture") {
    group = "verification"
    description = "Reads the microphone for N seconds; reports fps, RMS level and Opus packet size."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("app.pupu.watch.desktop.MicCaptureProbeKt")
    args(providers.gradleProperty("probeSeconds").orElse("5").get())
}

// Live §66 slice-6б probe: WASAPI loopback hears a tone played through the shared mode.
tasks.register<JavaExec>("probeLoopbackCapture") {
    group = "verification"
    description = "Records system sound via loopback while playing a tone; compares levels."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("app.pupu.watch.desktop.LoopbackCaptureProbeKt")
    args(providers.gradleProperty("probeSeconds").orElse("5").get())
}


tasks.register<Jar>("fatJar") {
    group = "distribution"
    description = "Builds a self-contained desktop JAR for native packaging."
    archiveBaseName.set("pupu-watch-desktop")
    archiveClassifier.set("all")
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    manifest { attributes["Main-Class"] = application.mainClass.get() }
    from(sourceSets.main.get().output)
    dependsOn(configurations.runtimeClasspath)
    from({
        configurations.runtimeClasspath.get().filter { it.name.endsWith(".jar") }.map(::zipTree)
    })
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
}
