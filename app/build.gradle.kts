plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val signingKeystorePath = providers.environmentVariable("SIGNING_KEYSTORE_PATH").orNull
val signingStorePassword = providers.environmentVariable("SIGNING_STORE_PASSWORD").orNull
val signingKeyAlias = providers.environmentVariable("SIGNING_KEY_ALIAS").orNull
val signingKeyPassword = providers.environmentVariable("SIGNING_KEY_PASSWORD").orNull

android {
    namespace = "com.zflip5.mirror"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.zflip5.mirror"
        minSdk = 29
        targetSdk = 35
        // Previous organization-signed ZFlip5-Mirror builds reached versionCode 18.
        // Keep every subsequent test build upgradeable over those installations.
        versionCode = 27
        versionName = "1.3.7-surfaceflinger-mirror-experiment"
    }

    buildFeatures {
        aidl = true
    }

    signingConfigs {
        create("release") {
            if (!signingKeystorePath.isNullOrBlank()) {
                storeFile = file(signingKeystorePath)
            }
            storePassword = signingStorePassword
            keyAlias = signingKeyAlias
            keyPassword = signingKeyPassword
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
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
    testImplementation("junit:junit:4.13.2")
}
