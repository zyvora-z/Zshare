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
        targetSdk = 35
        versionCode = 28
        versionName = "0.3.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.core:core:1.15.0")
}
