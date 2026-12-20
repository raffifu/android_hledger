plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.kotlin.compose)
    id("org.jetbrains.compose") version "1.7.3"
}

kotlin { jvmToolchain(17) }

sourceSets {
    main {
        kotlin.srcDir("../../android/app/src/main/kotlin")
        kotlin.srcDir("stubs")
    }
}

dependencies {
    implementation(project(":core"))
    compileOnly("org.robolectric:android-all:16-robolectric-13921718-2")
    implementation(compose.desktop.currentOs)
    implementation("org.jetbrains.compose.material3:material3:1.7.3")
    implementation("org.jetbrains.compose.material:material-icons-extended:1.7.3")
}
