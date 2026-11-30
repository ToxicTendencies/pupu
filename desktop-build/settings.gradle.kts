pluginManagement {
    repositories { google(); gradlePluginPortal(); mavenCentral() }
}

dependencyResolutionManagement {
    repositories { google(); mavenCentral() }
}

rootProject.name = "pupu-watch"

include(":core")
project(":core").projectDir = file("../core")
include(":client-common")
project(":client-common").projectDir = file("../client-common")
include(":desktop")
project(":desktop").projectDir = file("../desktop")
