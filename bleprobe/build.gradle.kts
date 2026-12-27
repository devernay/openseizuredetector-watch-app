// Diagnostic app: checks whether a watch can act as a BLE peripheral speaking the
// OSD phone app's BLE2 protocol (as PineTime does), and reports sensor properties.
// No AndroidX dependencies so it stays tiny and fast on 2015-era watches.
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "uk.org.openseizuredetector.bleprobe"
    compileSdk {
        version = release(36)
    }

    defaultConfig {
        applicationId = "uk.org.openseizuredetector.bleprobe"
        minSdk = 23
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }
}

dependencies {
    // JVM unit tests only (Ble2PackingTest); the APK itself has no dependencies
    testImplementation(libs.junit)
}
