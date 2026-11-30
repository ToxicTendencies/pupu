plugins {
    id("com.android.application")
}

val backendUrl = providers.gradleProperty("PUPU_BACKEND_URL").orElse("ws://10.0.2.2:8080/ws")

android {
    namespace = "app.pupu.watch.android"
    compileSdk = 37

    defaultConfig {
        applicationId = "app.pupu.watch"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0-dev"
        buildConfigField("String", "PUPU_BACKEND_URL", "\"${backendUrl.get().replace("\\", "\\\\").replace("\"", "\\\"")}\"")
    }

    buildFeatures { buildConfig = true }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":core"))
    implementation(project(":client-common"))
    // NewPipe Extractor (client-common) needs java.time/nio on minSdk 26.
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.4")
    // Native player for DIRECT + YouTube (progressive MP4/HLS resolved client-side).
    implementation("androidx.media3:media3-exoplayer:1.9.4")
    // HLS module: without it DefaultMediaSourceFactory fails to resolve .m3u8 (ClassNotFound
    // for HlsMediaSource$Factory) — YouTube videos without a progressive stream and direct
    // HLS links would die natively and fall back to the (often embed-restricted) web player.
    implementation("androidx.media3:media3-exoplayer-hls:1.9.4")
    implementation("androidx.media3:media3-ui:1.9.4")
    implementation("androidx.media3:media3-session:1.9.4")
}
