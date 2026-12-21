// The Jago plugin: pairs with the Jago Worker, pulls its queue, turns each Bank Jago transaction into a proposal.
// Depends only on :plugin-api and Android; push wake-ups come through UnifiedPush (the ntfy app), never Google Play.
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "app.hledgerapp.plugins.jago"
    compileSdk = 36
    defaultConfig { minSdk = 30 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin { jvmToolchain(17) }

dependencies {
    api(project(":plugin-api"))
    implementation(libs.unifiedpush.connector)
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
