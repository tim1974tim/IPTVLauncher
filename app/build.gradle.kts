plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.example.iptvlauncher"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.example.iptvlauncher"
        minSdk = 23
        targetSdk = 30
        versionCode = 76
        versionName = "1.2.44"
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
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)

    implementation(libs.media3.decoder)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.ffmpeg.decoder)
    implementation(libs.media3.exoplayer.hls)
    implementation(libs.media3.ui)

    implementation(libs.okhttp)
    implementation(libs.zxing.core)
}

// CI reads version metadata from the Android Gradle model instead of parsing this file.
tasks.register("printVersionName") {
    doLast {
        println(android.defaultConfig.versionName ?: error("versionName is not configured"))
    }
}

tasks.register("printVersionCode") {
    doLast {
        println(android.defaultConfig.versionCode)
    }
}
