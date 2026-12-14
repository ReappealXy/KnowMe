plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    sourceSets.getByName("main").java.srcDir("../usageShared")
    namespace = "com.rexy.knowme.usagelab"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.rexy.knowme.usagelab"
        minSdk = 26
        targetSdk = 35
        versionCode = 3
        versionName = "0.1.2"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    // Keep the non-debuggable lab APK independent of the production app's signing key.
    buildTypes.getByName("release") { signingConfig = signingConfigs.getByName("debug") }
    testOptions.unitTests.isIncludeAndroidResources = true
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
}
