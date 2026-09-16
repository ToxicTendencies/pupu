pluginManagement {
    repositories { google(); gradlePluginPortal(); mavenCentral() }
}

rootProject.name = "pupu-watch"
include(":core")

include(":client-common")
include(":desktop")

include(":android-app")
