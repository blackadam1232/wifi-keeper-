plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Build a second "compat" APK with:  ./gradlew assembleDebug -PwkTarget=28
// An app that targets Android 9 (28) may still use the old Wi-Fi calls on Android 10 and later.
val wkTarget: Int = (project.findProperty("wkTarget") as String?)?.toIntOrNull() ?: 34

// Optional persistent signing key, supplied through environment variables (see README).
// Without it the build falls back to the temporary debug key.
val wkKeystorePath: String = System.getenv("WK_KEYSTORE_FILE").orEmpty()
val wkSigningReady: Boolean = wkKeystorePath.isNotEmpty() &&
    file(wkKeystorePath).exists() &&
    !System.getenv("WK_KEYSTORE_PASSWORD").isNullOrEmpty() &&
    !System.getenv("WK_KEY_ALIAS").isNullOrEmpty() &&
    !System.getenv("WK_KEY_PASSWORD").isNullOrEmpty()

android {
    namespace = "com.example.wifikeeper"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.wifikeeper"
        minSdk = 21
        targetSdk = wkTarget
        versionCode = 7
        versionName = if (wkTarget < 34) "1.6-compat" else "1.6"
    }

    signingConfigs {
        if (wkSigningReady) {
            create("wk") {
                storeFile = file(wkKeystorePath)
                storePassword = System.getenv("WK_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("WK_KEY_ALIAS")
                keyPassword = System.getenv("WK_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        getByName("debug") {
            if (wkSigningReady) signingConfig = signingConfigs.getByName("wk")
        }
        getByName("release") {
            if (wkSigningReady) signingConfig = signingConfigs.getByName("wk")
        }
    }

    lint { abortOnError = false; checkReleaseBuilds = false }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
