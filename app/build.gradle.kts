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
        versionCode = 3
        versionName = "1.2"

        // 대부분의 폰(64비트)과 구형 32비트 폰만 포함해서 APK 크기를 줄임
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    // 고정 서명 키 (GitHub 시크릿 → CI 환경 변수). 키가 같아야 새 APK를 덮어 설치할 수 있음.
    val ksPath = System.getenv("SIGNING_KEYSTORE")
    signingConfigs {
        if (ksPath != null) {
            create("fixed") {
                storeFile = file(ksPath)
                storeType = "pkcs12"
                storePassword = System.getenv("SIGNING_PASSWORD")
                keyAlias = System.getenv("SIGNING_ALIAS")
                keyPassword = System.getenv("SIGNING_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // CI에선 고정 키, 로컬 빌드에선 debug 키
            signingConfig = if (ksPath != null) signingConfigs.getByName("fixed")
            else signingConfigs.getByName("debug")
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
