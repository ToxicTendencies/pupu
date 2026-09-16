plugins {
    kotlin("jvm")
    application
}
kotlin { jvmToolchain(21) }
dependencies {
    implementation(project(":core"))
    implementation(project(":client-common"))
}
application { mainClass.set("app.pupu.watch.desktop.MainKt") }
