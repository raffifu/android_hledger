plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    api(project(":plugin-api"))
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.json)
    api(libs.jgit)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}

// Tests that run the real hledger find it through -Phledger.test.binary=... or
// the HLEDGER_TEST_BINARY variable (the flake's devShell sets it). Without it they are skipped.
tasks.test {
    val bin = providers.gradleProperty("hledger.test.binary").orNull ?: System.getenv("HLEDGER_TEST_BINARY")
    if (bin != null) systemProperty("hledger.test.binary", bin)
    // Keep the developer's own ~/.gitconfig (signing and so on) out of the git tests.
    val home = layout.buildDirectory.dir("test-home").get().asFile
    doFirst { home.mkdirs() }
    systemProperty("user.home", home.absolutePath)
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
