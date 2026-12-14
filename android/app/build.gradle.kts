plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// CI release builds must use the stable signing keystore: fail loudly
// instead of silently falling back to the debug signing config (which every
// CI run would re-key, breaking upgrades — "App not installed"). Scoped to
// invocations that actually build a release/AAB bundle so unit-test-only CI
// steps without KEYSTORE_PATH (see .github/workflows/build-android.yml) are
// unaffected. Local (non-CI) builds keep the debug fallback below.
val requestedTasks = gradle.startParameter.taskNames.map { it.substringAfterLast(':') }
val releaseBuildRequested = requestedTasks.any { task ->
    task.contains("Release") || task == "build" || task == "assemble" || task == "bundle"
}
if (System.getenv("CI") == "true" && System.getenv("KEYSTORE_PATH").isNullOrBlank() &&
    releaseBuildRequested
) {
    throw GradleException("stable signing keystore required in CI")
}

android {
    namespace = "com.omacom.omawrite"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.omacom.omawrite"
        minSdk = 26
        targetSdk = 35
        // CI passes its run number (monotonic per repo) so each CI build
        // upgrades in place; local builds fall back to 1.
        // Trap: that local versionCode=1 fallback is a downgrade relative to
        // any CI build (versionCode = run number, grows past 1 fast), so
        // Android refuses to install a local APK over a CI build. Either
        // uninstall first, or set CI_RUN_NUMBER locally to a number higher
        // than the last CI run.
        versionCode = System.getenv("CI_RUN_NUMBER")?.toIntOrNull() ?: 1
        // Same derivation for display: "0.1.<run>" in CI, "0.1.0" local.
        versionName = System.getenv("CI_RUN_NUMBER")?.toIntOrNull()?.let { "0.1.$it" } ?: "0.1.0"
    }

    signingConfigs {
        // Stable signing key supplied by CI via KEYSTORE_PATH (see
        // .github/workflows/build-android.yml). Without it, fall back to the
        // standard debug signing so local builds keep working.
        create("stable") {
            val keystorePath = System.getenv("KEYSTORE_PATH")
            if (!keystorePath.isNullOrBlank()) {
                storeFile = file(keystorePath)
                storeType = "pkcs12"
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            if (!System.getenv("KEYSTORE_PATH").isNullOrBlank()) {
                signingConfig = signingConfigs.getByName("stable")
            }
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName(
                if (System.getenv("KEYSTORE_PATH").isNullOrBlank()) "debug" else "stable"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    // WorkManager periodic sync fallback (minCompileSdk 35, matches compileSdk 35)
    implementation("androidx.work:work-runtime-ktx:2.10.0")

    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    // Lightweight open-source QR scanning (CameraX + pure Java ZXing core, no Play Services)
    implementation("androidx.camera:camera-core:1.4.0")
    implementation("androidx.camera:camera-camera2:1.4.0")
    implementation("androidx.camera:camera-lifecycle:1.4.0")
    implementation("androidx.camera:camera-view:1.4.0")
    implementation("com.google.zxing:core:3.5.3")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
