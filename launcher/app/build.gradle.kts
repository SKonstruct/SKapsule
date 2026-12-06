import java.util.Properties

plugins {
    // AGP 9 built-in Kotlin: no separate org.jetbrains.kotlin.android plugin.
    id("com.android.application")
}

// Release signing: gitignored launcher/keystore.properties, then environment variables (CI). With neither, `assembleRelease` is
// unsigned so the project still builds without the key (keystore.properties.template).
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun signingSecret(propKey: String, envKey: String): String? =
    (keystoreProps.getProperty(propKey) ?: System.getenv(envKey))?.takeIf { it.isNotBlank() }  // CI exports unset secrets as ""

val ksStoreFile = signingSecret("storeFile", "SK_KEYSTORE_FILE")
val ksStorePass = signingSecret("storePassword", "SK_KEYSTORE_PASSWORD")
val ksKeyAlias = signingSecret("keyAlias", "SK_KEY_ALIAS")
val ksKeyPass = signingSecret("keyPassword", "SK_KEY_PASSWORD")
val hasReleaseSigning = ksStoreFile != null && ksStorePass != null &&
    ksKeyAlias != null && ksKeyPass != null

// versionName is the latest reachable git tag (v1.4.0 -> "1.4.0"), so it cannot drift from releases. SK_VERSION_NAME overrides it
// (CI, shallow clones); with neither it is 0.0.1, which no release is. Tag BEFORE building or the APK reports the prior version.
val skVersionName: String = System.getenv("SK_VERSION_NAME")?.trim()?.removePrefix("v")?.takeIf { it.isNotEmpty() }
    ?: runCatching {
        val exec = providers.exec {
            commandLine("git", "describe", "--tags", "--abbrev=0")
            isIgnoreExitValue = true
        }
        if (exec.result.get().exitValue == 0) {
            exec.standardOutput.asText.get().trim().removePrefix("v")
        } else {
            null
        }
    }.getOrNull()?.takeIf { it.isNotEmpty() }
    ?: "0.0.1"

// versionCode must only rise (else INSTALL_FAILED_VERSION_DOWNGRADE): MAJOR*10000 + MINOR*100 + PATCH, independent of any CI counter
// (a github.run_number restarts per workflow file and gave 2.4.0 a code below 2.3.0's). SK_VERSION_CODE overrides it; 1 without an x.y.z name.
val skVersionCode: Int = System.getenv("SK_VERSION_CODE")?.toIntOrNull()
    ?: Regex("""^(\d+)\.(\d+)\.(\d+)""").find(skVersionName)?.destructured
        ?.let { (major, minor, patch) -> major.toInt() * 10000 + minor.toInt() * 100 + patch.toInt() }
        ?.coerceAtLeast(1)
    ?: 1

android {
    namespace = "com.skarm.launcher"
    compileSdk = 37
    // One toolchain for the app's cmake and the submodule scripts. openal-soft's C++20 ranges need Clang 19+ (NDK 27's Clang 18
        // miscompiles them), and it gives 16 KB-aligned .so by default. Keep in sync with NDK_VERSION in .github/workflows/build-apk.yml.
    ndkVersion = "30.0.14904198"

    defaultConfig {
        applicationId = "com.skarm.launcher"
        minSdk = 26
        targetSdk = 37
        versionCode = skVersionCode
        versionName = skVersionName

        ndk {
            abiFilters += listOf("arm64-v8a")
        }

        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=c++_shared")
                cppFlags += "-std=c++17"
            }
        }
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                // Relative paths resolve against launcher/ (rootProject); absolute paths pass through.
                storeFile = rootProject.file(ksStoreFile!!)
                storePassword = ksStorePass
                keyAlias = ksKeyAlias
                keyPassword = ksKeyPass
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
            // Signed when a keystore is configured; otherwise emits app-release-unsigned.apk.
            if (hasReleaseSigning) signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        // VectorPathDataTest reads the drawable XML, which Gradle would not notice changing: a stale "passed" after an icon edit.
        unitTests.all { it.inputs.dir("src/main/res").withPropertyName("res") }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // jvmTarget follows compileOptions.targetCompatibility (17) under AGP built-in Kotlin: no kotlinOptions block.

    buildFeatures {
        viewBinding = true
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    sourceSets {
        getByName("main") {
            jniLibs.srcDirs("src/main/jniLibs")
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    androidResources {
        noCompress += listOf("xz", "tar")
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.appcompat:appcompat:1.8.0")
    implementation("com.google.android.material:material:1.14.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.apache.commons:commons-compress:1.28.0")
    implementation("org.tukaani:xz:1.12")
    implementation("com.google.code.gson:gson:2.15.0")
    // Not sentry-android: it pulls sentry-android-ndk, whose signal handlers would fight the bundled HotSpot in this process.
    implementation("io.sentry:sentry-android-core:8.67.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20260814")
}

val stageBootstrapJar by tasks.registering(Copy::class) {
    from(project(":bootstrap").tasks.named("jar"))
    into(layout.projectDirectory.dir("src/main/assets/sk"))
    rename(".*", "sk-bootstrap.jar")
}
tasks.named("preBuild") { dependsOn(stageBootstrapJar) }

androidComponents {
    onVariants { variant ->
        variant.outputs.forEach { output ->
            if (variant.name == "release") {
                val suffix = if (hasReleaseSigning) "" else "-unsigned"
                output.outputFileName.set("skapsule-v$skVersionName$suffix.apk")
            }
        }
    }
}
