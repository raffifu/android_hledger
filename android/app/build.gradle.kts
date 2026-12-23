import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// The arm64 rledger (rustledger) binary the flake builds. `nix run .#apk` passes it as -Prledger.binary=...
// It goes into the APK as lib/arm64-v8a/librledger.so, so Android unpacks it into the native
// library folder: the only place an app may run a program from since Android 10.
val rledgerBinary: String? = providers.gradleProperty("rledger.binary").orNull ?: System.getenv("RLEDGER_ANDROID_BINARY")
val rledgerSha256: String? = providers.gradleProperty("rledger.sha256").orNull
val jniOut = layout.buildDirectory.dir("generated/rledger-jni")

val copyRledger by tasks.registering {
    description = "Copies the arm64 rledger binary into the APK's native libraries as librledger.so"
    inputs.property("binary", rledgerBinary ?: "")
    outputs.dir(jniOut)
    doLast {
        val src = rledgerBinary?.let(::File)
            ?: throw GradleException("No rledger binary. Build with `nix run .#apk`, or pass -Prledger.binary=/path/to/aarch64/rledger")
        if (!src.isFile) throw GradleException("rledger binary not found: $src")
        val bytes = src.readBytes()
        // ELF, 64-bit, little endian, machine 0xB7 (AArch64)
        val elf = bytes.size > 20 && bytes[0] == 0x7f.toByte() && bytes[1] == 'E'.code.toByte() && bytes[4] == 2.toByte() && bytes[18] == 0xB7.toByte()
        if (!elf) throw GradleException("$src is not an arm64 (aarch64) Linux program")
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        if (rledgerSha256 != null && !rledgerSha256.equals(sha, ignoreCase = true)) {
            throw GradleException("rledger binary SHA-256 is $sha, expected $rledgerSha256")
        }
        val dir = jniOut.get().dir("arm64-v8a").asFile
        dir.mkdirs()
        File(dir, "librledger.so").writeBytes(bytes)
        File(jniOut.get().asFile, "rledger.sha256").writeText(sha + "\n")
        logger.lifecycle("rledger: ${src.name}, ${bytes.size / 1024} KiB, sha256 $sha")
    }
}

android {
    namespace = "app.hledgerapp"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.hledgerapp"
        minSdk = 30
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        ndk { abiFilters += "arm64-v8a" }
    }

    sourceSets["main"].jniLibs.srcDir(jniOut)

    buildTypes {
        release {
            // The build to install: a debug build runs Compose much slower, worst when a screen is first drawn.
            // Not shrunk: JGit uses reflection R8 can't see. Signed with the debug key so it installs without setup,
            // and over a debug build made on the same machine.
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }
    packaging {
        // Unpack native libraries on install, so librledger.so is a real file rledger can be run from.
        jniLibs.useLegacyPackaging = true
        resources.excludes += setOf("META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/*.kotlin_module", "plugin.properties")
    }
    lint {
        // The debug builds this replaced weren't linted either; lint can be its own CI step later.
        checkReleaseBuilds = false
    }
    androidResources {
        generateLocaleConfig = false
    }
}

kotlin { jvmToolchain(17) }

tasks.named("preBuild") { dependsOn(copyRledger) }

dependencies {
    implementation(project(":core"))
    // Plugins compiled into the APK, switched on in Settings > Plugins.
    implementation(project(":plugins:jago"))
    // Plugin sync on a schedule and saving from a notification button; no Google services.
    implementation(libs.androidx.work.runtime)
    // The Jago plugin's sign-in page opens in a Custom Tab (any browser that offers them, Vanadium included).
    implementation(libs.androidx.browser)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons)
    implementation(libs.kotlinx.coroutines.android)
    // Installs the startup profiles Compose ships with, so a sideloaded APK gets them too (Play does it otherwise).
    implementation(libs.androidx.profileinstaller)
    // Home screen widgets
    implementation(libs.androidx.glance.appwidget)
    implementation(libs.androidx.glance.material3)
    debugImplementation(libs.androidx.compose.ui.tooling)
    testImplementation(libs.junit)
}
