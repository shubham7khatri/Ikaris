plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.ikaris.camera"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.ikaris.camera"
        minSdk = 33
        targetSdk = 35
        versionCode = 14
        versionName = "1.3"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
