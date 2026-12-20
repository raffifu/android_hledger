plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.kotlin.compose)
    id("org.jetbrains.compose") version "1.7.3"
}

kotlin { jvmToolchain(17) }

sourceSets {
    main {
        kotlin.srcDir("../../android/app/src/main/kotlin/app/hledgerapp/ui")
    }
}

dependencies {
    implementation(project(":core"))
    implementation(compose.desktop.currentOs)
    implementation("org.jetbrains.compose.material3:material3:1.7.3")
    implementation("org.jetbrains.compose.material:material-icons-extended:1.7.3")
}

