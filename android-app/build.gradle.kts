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
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":core"))
    implementation(project(":client-common"))
}
