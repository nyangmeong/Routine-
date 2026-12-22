plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "io.nyangmeong.smartroutine"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "io.nyangmeong.smartroutine"
        // 30(Android 11): AccessibilityService.takeScreenshot()의 최소 버전.
        // 목표 기기 S25는 훨씬 최신이라 문제없다.
        minSdk = 30
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
        // LiteRT-LM 네이티브 라이브러리가 ABI마다 수십 MB라, 실기기(arm64)와 에뮬레이터(x86_64)만 넣는다
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }

    buildTypes {
        release {
            optimization {
                enable = false
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.kotlinx.coroutines.android)
    // AI 복구의 로컬 모델: Gemma 4 E2B (.litertlm, 텍스트+이미지 입력). ML Kit GenAI Decision은 다른 앱이 앞에 있으면 막혀서 안 씀
    implementation(libs.litertlm.android)
    debugImplementation(libs.androidx.compose.ui.tooling)
    testImplementation(libs.junit)
}
