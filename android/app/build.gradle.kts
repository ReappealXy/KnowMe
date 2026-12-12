import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.isFile) f.inputStream().use { load(it) }
}

val keystoreProps = Properties().apply {
    val kfPath = localProps.getProperty("keystore.props.file", "")
    val kf = if (kfPath.isNotBlank()) File(kfPath) else File(System.getProperty("user.home"), ".knowme-secrets/keystore.properties")
    if (kf.isFile) {
        kf.readLines(Charsets.UTF_8).forEach { rawLine ->
            val line = rawLine.trim().trimStart('\uFEFF')
            val idx = line.indexOf('=')
            if (idx > 0) setProperty(line.substring(0, idx).trim(), line.substring(idx + 1).trim())
        }
    }
}

android {
    namespace = "com.rexy.knowme"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.rexy.knowme"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "1.1.0"

        val amapKey = localProps.getProperty("AMAP_ANDROID_KEY", "")
        val defaultUrl = localProps.getProperty("DEFAULT_SERVER_URL", "")
        val defaultToken = localProps.getProperty("DEFAULT_WRITE_TOKEN", "")

        manifestPlaceholders["AMAP_KEY"] = amapKey
        buildConfigField("String", "DEFAULT_SERVER_URL", "\"$defaultUrl\"")
        buildConfigField("String", "DEFAULT_WRITE_TOKEN", "\"$defaultToken\"")
    }

    signingConfigs {
        create("knowmeRelease") {
            val sf = keystoreProps.getProperty("storeFile", "")
            if (sf.isNotBlank() && File(sf).isFile) {
                storeFile = File(sf)
                storePassword = keystoreProps.getProperty("storePassword", "")
                keyAlias = keystoreProps.getProperty("keyAlias", "knowme")
                keyPassword = keystoreProps.getProperty("keyPassword", "")
            }
        }
    }

    buildTypes {
        getByName("debug") {
            val relSign = signingConfigs.getByName("knowmeRelease")
            if (relSign.storeFile != null) {
                signingConfig = relSign
            }
        }
        getByName("release") {
            isMinifyEnabled = false
            val relSign = signingConfigs.getByName("knowmeRelease")
            if (relSign.storeFile != null) {
                signingConfig = relSign
            }
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.amap.api:location:6.5.1")
}
