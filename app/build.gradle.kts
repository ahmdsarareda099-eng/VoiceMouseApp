plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.voicemouse"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.voicemouse"
        minSdk = 26
        targetSdk = 34
        versionCode = 23
        versionName = "1.6.2"
    }

    signingConfigs {
        getByName("debug") {
            val fixedKs = file("${System.getProperty("user.home")}/.android/debug.keystore")
            if (fixedKs.exists()) {
                storeFile = fixedKs
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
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
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
