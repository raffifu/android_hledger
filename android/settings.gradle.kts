pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "HledgerApp"
include(":core")
// -PcoreOnly=true builds and tests the pure Kotlin core without the Android SDK.
if (providers.gradleProperty("coreOnly").orNull != "true") {
    include(":app")
}
