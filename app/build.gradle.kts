plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val rawAppNum = (project.findProperty("appNum") as String?)?.trim().orEmpty()
val appNum = rawAppNum.replace(Regex("[^A-Za-z0-9]"), "").ifEmpty { "5" }

android {
    namespace = "com.custom.multimuse"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.custom.multimuse.m$appNum"
        minSdk = 24
        targetSdk = 35
        versionCode = 12
        versionName = "11.0"
        manifestPlaceholders["appName"] = "Muse $appNum"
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

    lint {
        abortOnError = false
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
