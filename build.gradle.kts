plugins {
    kotlin("jvm") version "2.4.20" apply false
    id("com.android.application") version "9.4.0" apply false
}

allprojects {
    group = "app.pupu.watch"
    version = "0.1.0-SNAPSHOT"
    repositories { google(); mavenCentral(); maven("https://jitpack.io") }
}
