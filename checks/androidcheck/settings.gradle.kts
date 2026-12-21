// Compile check for the app's Android glue (android/app/src/main/kotlin/app/hledgerapp/android) against the
// real Android framework API (Robolectric's android-all) and stand-ins for a few androidx APIs.
pluginManagement { repositories { mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement {
    repositories { mavenCentral() }
    versionCatalogs { create("libs") { from(files("../../android/gradle/libs.versions.toml")) } }
}
rootProject.name = "androidcheck"
include(":core")
project(":core").projectDir = file("../../android/core")
include(":plugin-api")
project(":plugin-api").projectDir = file("../../android/plugin-api")
