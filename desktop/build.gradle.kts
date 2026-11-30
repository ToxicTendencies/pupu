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
    // Dark theme by default (master-spec §83): FlatLaf Dark replaces the always-light
    // Windows L&F before any component is built; bundled automatically by fatJar.
    implementation("com.formdev:flatlaf:3.8")
}
application { mainClass.set("app.pupu.watch.desktop.MainKt") }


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
