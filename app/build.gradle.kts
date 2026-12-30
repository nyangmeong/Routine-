import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "io.nyangmeong.smartroutine"
    // 단위 테스트에서 android.util.Log(SrLog)가 예외 대신 기본값을 돌려주게
    testOptions { unitTests.isReturnDefaultValues = true }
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

    // 릴리스 서명: 키 경로·비밀번호는 git에 안 올라가는 local.properties의 release.* 에서. 없으면 서명 없이 빌드
    val localProps = Properties().apply {
        rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
    }
    val releaseKey = localProps.getProperty("release.storeFile")?.let { file(it) }?.takeIf { it.exists() }
    signingConfigs {
        if (releaseKey != null) create("release") {
            storeFile = releaseKey
            storePassword = localProps.getProperty("release.storePassword")
            keyAlias = localProps.getProperty("release.keyAlias")
            keyPassword = localProps.getProperty("release.keyPassword")
        }
    }

    buildTypes {
        debug {
            // 실기기(arm64)와 에뮬레이터(x86_64)
            ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        }
        release {
            if (releaseKey != null) signingConfig = signingConfigs.getByName("release")
            // LiteRT-LM 네이티브 라이브러리가 ABI마다 수십 MB라 배포본은 폰(arm64)만
            ndk { abiFilters += listOf("arm64-v8a") }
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
    // 기본 머티리얼 아이콘 (뒤로·재생·더보기·설정 등). 확장판은 크므로 안 씀
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.kotlinx.coroutines.android)
    // AI 복구의 로컬 모델: Gemma 4 E2B (.litertlm, 텍스트+이미지 입력). ML Kit GenAI Decision은 다른 앱이 앞에 있으면 막혀서 안 씀
    implementation(libs.litertlm.android)
    // 녹화 때 터치스크린 원시 입력(getevent)을 읽는 ADB 권한. 없으면 녹화는 접근성만으로
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)
    debugImplementation(libs.androidx.compose.ui.tooling)
    testImplementation(libs.junit)
    // 단위 테스트에서 org.json을 실제로 쓰기 위해 (안드로이드 것은 JVM 테스트에서 비어 있음)
    testImplementation(libs.org.json)
}
