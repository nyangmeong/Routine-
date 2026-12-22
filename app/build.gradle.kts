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
    // 로컬 결정 모델 시험 (AI 복구 후보): ML Kit = 기기의 Gemini Nano(AICore), MediaPipe = 직접 받은 .litertlm
    implementation(libs.mlkit.genai.decision)
    implementation(libs.mediapipe.tasks.decision)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
