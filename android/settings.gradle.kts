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
// The plugin contract, plain Kotlin like the core.
include(":plugin-api")
// -PcoreOnly=true builds and tests the pure Kotlin core without the Android SDK. Without Google's
// Maven repository at all, run the core tests from checks/uicheck instead.
if (providers.gradleProperty("coreOnly").orNull != "true") {
    include(":app")
    include(":plugins:jago")
}
