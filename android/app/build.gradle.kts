plugins {
    id("com.android.application")
}

android {
    namespace = "com.charles.g2bridge"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.charles.g2bridge"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // 개인 설치용: debug 키로 서명 (스토어 배포 시 별도 키 필요)
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":core"))
    // 기능 모듈: 새 모듈은 여기와 G2BridgeApp.kt 두 곳에 추가
    implementation(project(":modules:camera"))
    implementation(project(":modules:phone"))
}
