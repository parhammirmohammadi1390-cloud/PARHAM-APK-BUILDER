plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// PARHAM APK BUILDER 0.5.0 local Termux bridge build
android {
    namespace = "ir.parham.apkbuilder"
    compileSdk = 35

    defaultConfig {
        applicationId = "ir.parham.apkbuilder"
        minSdk = 26
        targetSdk = 35
        versionCode = 5
        versionName = "0.5.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}
