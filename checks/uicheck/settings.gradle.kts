// Compile check for the app's shared Compose screens without the Android SDK: builds the same
// sources against Compose Multiplatform for desktop. Used where Google's Maven isn't reachable.
pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositories { mavenCentral() }
    versionCatalogs { create("libs") { from(files("../../android/gradle/libs.versions.toml")) } }
}
rootProject.name = "uicheck"
include(":core")
project(":core").projectDir = file("../../android/core")
include(":plugin-api")
project(":plugin-api").projectDir = file("../../android/plugin-api")
