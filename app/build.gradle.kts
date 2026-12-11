plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.homecam.viewer"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.homecam.viewer"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"

        // 대부분의 폰(64비트)과 구형 32비트 폰만 포함해서 APK 크기를 줄임
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // 개인용 앱이라 debug 키로 서명 (설치만 되면 됨)
            signingConfig = signingConfigs.getByName("debug")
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
        viewBinding = false
    }
}

dependencies {
    implementation("org.videolan.android:libvlc-all:3.6.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
