plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.zyvora.zshare"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.zyvora.zshare"
        minSdk = 26
        targetSdk = 32
        versionCode = 27
        versionName = "0.2.7"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}
