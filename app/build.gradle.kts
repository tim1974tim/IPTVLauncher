plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.example.iptvlauncher"       // ← ваш namespace
    compileSdk = 35

    defaultConfig {
        applicationId = "com.example.iptvlauncher" // ← ваш applicationId
        minSdk = 30
        targetSdk = 35
        versionCode = 57                           // ← ваш versionCode
        versionName = "1.2.25"                     // ← ваша versionName
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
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
    implementation(libs.material)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.lifecycle.runtime.ktx)

    implementation(libs.media3.exoplayer)
    implementation(libs.media3.exoplayer.hls)
    implementation(libs.media3.ui)
    implementation(libs.media3.ui.leanback)
    implementation(libs.media3.common)
    implementation(libs.media3.ffmpeg.decoder)

    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.espresso.core)
}

// Task для CI: печатает versionName, чтобы workflow мог назвать APK
tasks.register("printVersionName") {
    doLast {
        println(android.defaultConfig.versionName)
    }
}