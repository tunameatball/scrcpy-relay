plugins {
    id("com.android.application")
}

// Redroid 전용 입력기(RemoteIme). Redroid 안에 adb install 로 깐다.
// 권한 0개, 외부 라이브러리 없음(안드로이드 SDK 만). 서명은 앱과 같은 설정(../signing.gradle.kts).
apply(from = rootProject.file("signing.gradle.kts"))
@Suppress("UNCHECKED_CAST")
val relaySigning = extra["relaySigning"] as Map<String, Any>?

android {
    namespace = "io.github.tunameatball.scrcpyrelay.ime"
    compileSdk = 37
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "io.github.tunameatball.scrcpyrelay.ime"
        minSdk = 30
        targetSdk = 36
        // 판은 저장소 맨 위 VERSION 에서(../build.gradle.kts, 앱과 같은 번호).
        versionCode = (project.findProperty("imevc") as String?)?.toInt() ?: rootProject.extra["repoVersionCode"] as Int
        versionName = (project.findProperty("imevn") as String?) ?: rootProject.extra["repoVersion"] as String
    }

    signingConfigs {
        if (relaySigning != null) create("shared") {
            storeFile = relaySigning["storeFile"] as File
            storePassword = relaySigning["storePassword"] as String
            keyAlias = relaySigning["keyAlias"] as String
            keyPassword = relaySigning["keyPassword"] as String
        }
    }

    buildTypes {
        // 디버그 판에만 Unity 흉내 화면(MockUnityActivity, src/debug)이 들어간다. Redroid 에는 릴리스 판을 깐다.
        debug { if (relaySigning != null) signingConfig = signingConfigs.getByName("shared") }
        release {
            isMinifyEnabled = false
            if (relaySigning != null) signingConfig = signingConfigs.getByName("shared")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}
