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
        versionCode = 1
        versionName = "0.1.0-state-probe"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
