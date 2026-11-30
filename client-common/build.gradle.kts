plugins { kotlin("jvm") }
kotlin { jvmToolchain(17) }

dependencies {
    implementation(project(":core"))
    // GPLv3 NewPipe Extractor: client-side extraction of direct YouTube stream URLs
    // (Stage 7 — native YouTube player on both platforms; the video itself always
    // comes to the client straight from Google's servers, never through our backend).
    api("com.github.TeamNewPipe:NewPipeExtractor:v0.26.5")
}

// Online probe: extracts a real YouTube video with NewPipe Extractor and prints the
// resolved formats. Network-dependent, so it is NOT part of verify-all-local; run it
// on demand (like LAYERO_BACKEND_SMOKE): ./gradlew :client-common:youtubeExtractionProbe
tasks.register<JavaExec>("youtubeExtractionProbe") {
    group = "verification"
    description = "Extracts a real YouTube video and prints resolved stream formats (needs network)."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("app.pupu.watch.client.youtube.YouTubeExtractionVerificationKt")
}
