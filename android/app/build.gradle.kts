plugins {
    id("com.android.application")
}

// 서명: ../signing.gradle.kts(환경 변수 또는 signing/keystore.properties). 없으면 debug 는 기본 디버그 키, release 는 서명 없음.
apply(from = rootProject.file("signing.gradle.kts"))
@Suppress("UNCHECKED_CAST")
val relaySigning = extra["relaySigning"] as Map<String, Any>?

android {
    namespace = "io.github.tunameatball.scrcpyrelay"
    compileSdk = 37
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "io.github.tunameatball.scrcpyrelay"
        minSdk = 30
        // 37 은 미룬다: Android 17 에뮬레이터의 c2.goldfish.h264.decoder 가 targetSdk 37 앱에서만 디코드 오류로 코덱을 끝낸다
        // (35·36 은 "returned error but continuing" 으로 넘어간다, 0.5.0 실측). 실기기 Android 17 하드웨어 디코더로 보기 전까지 36.
        targetSdk = 36
        // 시험용 덮어쓰기: ./gradlew assembleDebug -Pvc=16 -Pvn=0.1.15-test (평소엔 쓰지 않는다)
        versionCode = (project.findProperty("vc") as String?)?.toInt() ?: 110
        versionName = (project.findProperty("vn") as String?) ?: "1.0.10"
        // 내장 WireGuard(0.3.0) 의 네이티브 라이브러리는 arm64 만(요즘 폰·Apple Silicon 에뮬레이터). 크기를 줄인다.
        ndk { abiFilters += listOf("arm64-v8a") }
        // 처음 켤 때 보이는 중계기 주소(설정에서 바꿀 수 있다). 자기 서버로 굽고 싶으면 -PdefaultRelayHost=relay.example.org
        // fallbackRelayIp: 기본 이름이 처음부터 풀리지 않을 때 쓸 IPv4(VPN 안에서 DNS 가 안 되는 경우). 비우면 쓰지 않는다.
        buildConfigField("String", "DEFAULT_RELAY_HOST", "\"${project.findProperty("defaultRelayHost") ?: "relay.example.com"}\"")
        buildConfigField("String", "FALLBACK_RELAY_IP", "\"${project.findProperty("fallbackRelayIp") ?: ""}\"")
    }
    buildFeatures { buildConfig = true }

    signingConfigs {
        if (relaySigning != null) create("shared") {
            storeFile = relaySigning["storeFile"] as File
            storePassword = relaySigning["storePassword"] as String
            keyAlias = relaySigning["keyAlias"] as String
            keyPassword = relaySigning["keyPassword"] as String
        }
    }

    buildTypes {
        debug {
            if (relaySigning != null) signingConfig = signingConfigs.getByName("shared")
        }
        // 배포 판: R8 로 안 쓰는 코드를 덜어 낸다(21MB → 약 9.5MB). 이름은 바꾸지 않는다(proguard-rules.pro).
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (relaySigning != null) signingConfig = signingConfigs.getByName("shared")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // GoBackend 는 libwg-go.so 만 올린다. libwg.so·libwg-quick.so 는 루트 모드(WgQuickBackend)용 실행 파일이라 뺀다(약 110KB).
    packaging {
        jniLibs.excludes += listOf("**/libwg.so", "**/libwg-quick.so")
    }
    lint {
        // AndroidX(0.3.0)를 켜자 core-ktx 의 Kotlin 확장을 쓰라는 제안(UseKtx)이 기존 코드에 39개 생겼다. 이 저장소는 플랫폼 API 를
        // 그대로 쓰는 쪽이라 끈다(동작과 무관한 문체 제안).
        disable += "UseKtx"
    }
    testOptions {
        unitTests.all {
            // 실제 중계기에 붙는 시험은 -Plive=<호스트>:27200 을 줄 때만 돈다(예: -Plive=192.0.2.10:27200).
            it.systemProperty("live", (project.findProperty("live") ?: "").toString())
            it.testLogging { showStandardStreams = true; events("passed", "skipped", "failed") }
        }
    }
}

dependencies {
    // 0.6.0: adb(dadb)를 쓰지 않는다(서버·로그는 중계기가). scrcpy 스트림 읽기에 okio 만 쓴다.
    implementation("com.squareup.okio:okio:3.18.2")
    // 내장 WireGuard(0.3.0): 공식 wireguard-android 의 tunnel 라이브러리(GoBackend, VpnService).
    implementation("com.wireguard.android:tunnel:1.0.20260102")
    // QR 인식(0.3.0): zxing-cpp 안드로이드 래퍼(활발히 관리, 기기 안에서만 읽음). 앨범 사진·카메라 프레임 모두 이것으로 읽는다.
    // ML Kit 은 사용 통계(datatransport)를 끌 공식 방법이 없어 쓰지 않는다. zxing 자바 판(core)은 유지보수만 되는 상태라 피한다.
    implementation("io.github.zxing-cpp:android:3.2.2")
    // [QR로 보이기](내보내기) 그리기 전용. zxing-cpp 래퍼에는 만들기가 없다.
    implementation("com.google.zxing:core:3.5.4")
    // QR 로 찍기(0.3.0): CameraX 1.7 ProcessCameraProvider(camera-lifecycle) + PreviewView.
    // camera-view 의 CameraController 는 VideoCapture 를 늘 만들어 camera-video·media3·guava(dex 약 12MB)를 끌고 온다.
    // 녹화는 쓰지 않으니 컨트롤러 대신 ProcessCameraProvider 로 묶고 camera-video 를 뺀다(PreviewView 는 video 를 참조하지 않는다).
    implementation("androidx.camera:camera-camera2:1.7.0")
    implementation("androidx.camera:camera-lifecycle:1.7.0")
    implementation("androidx.camera:camera-view:1.7.0") { exclude(group = "androidx.camera", module = "camera-video") }
    // registerForActivityResult·OnBackPressedDispatcher·Photo Picker(PickVisualMedia).
    implementation("androidx.activity:activity-ktx:1.13.0")
    // 보기 화면 연결 고리(SessionController, 0.5.1). activity 가 1.9 를 끌어오던 것을 최신으로 적어 둔다.
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    testImplementation("junit:junit:4.13.2")
    // 중계기 시험 벡터(protocol/vectors.json) 읽기. 안드로이드의 org.json 은 JVM 시험에서 빈 껍데기라 진짜를 쓴다.
    testImplementation("org.json:json:20260814")
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}
