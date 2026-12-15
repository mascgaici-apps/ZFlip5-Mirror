plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.zflip5.mirror"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.zflip5.mirror"
        minSdk = 29
        targetSdk = 35
        versionCode = 2
        versionName = "0.2.0-shizuku-probe"
    }

    buildFeatures {
        aidl = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
}
