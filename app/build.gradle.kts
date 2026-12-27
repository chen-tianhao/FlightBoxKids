plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.parcelize)
}

android {
    namespace = "com.flightbox"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.flightbox"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"

        // No internet: this app is local-only. We intentionally do NOT add
        // <uses-permission android:name="android.permission.INTERNET"/>.
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("debug")
        }
        debug {
            isMinifyEnabled = false
        }
    }

    // ---- Per-instance flavors (main + flavors = separate installs, shared code) ----
    // "main" keeps the original applicationId so existing users get a
    //  no-op upgrade. Each flavor gets its own applicationId + launcher
    //  icon + app name. Per-flavor resources live under src/<flavor>/res/
    //  and override main/.
    flavorDimensions += "instance"

    productFlavors {
        create("xuewang") {
            dimension = "instance"
            applicationId = "com.flightbox.xuewang"
        }
        create("peiqi") {
            dimension = "instance"
            applicationId = "com.flightbox.peiqi"
        }
        create("ledi") {
            dimension = "instance"
            applicationId = "com.flightbox.ledi"
        }
        create("blippi") {
            dimension = "instance"
            applicationId = "com.flightbox.blippi"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.viewpager2)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.lifecycle.viewmodel)
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.androidx.documentfile)
    implementation(libs.androidx.preference.ktx)
    implementation(libs.coil)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.ui)
    implementation(libs.kotlinx.coroutines.android)
}