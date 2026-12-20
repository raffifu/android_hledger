// The Android Gradle plugin is declared in app/ only, so `-PcoreOnly=true` can build and test the
// core where Google's Maven repository isn't reachable.
plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}
