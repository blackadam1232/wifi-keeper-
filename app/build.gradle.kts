plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.wifikeeper"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.wifikeeper"
        minSdk = 21
        // Deliberately 28: apps targeting <= 28 may still call the legacy
        // WifiManager.reconnect()/setWifiEnabled() even on Android 10+.
        targetSdk = 28
        versionCode = 1
        versionName = "1.0"
    }
    lint { abortOnError = false; checkReleaseBuilds = false }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
