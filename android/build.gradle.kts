plugins {
    id("com.android.application") version "9.5.3" apply false
    // AGP 9 는 Kotlin 을 내장한다(app 에 kotlin-android 플러그인을 걸지 않는다). 여기 선언은 내장 Kotlin 이 쓸 KGP 판을 고정하는 것뿐이다.
    id("org.jetbrains.kotlin.android") version "2.5.0" apply false
}

// 판 번호: 저장소 맨 위 VERSION 하나(SemVer). 중계기·웹·앱·입력기가 같은 번호를 쓴다.
// versionCode 는 판에서 셈: major*10000 + minor*100 + patch (0.1.0 → 100). minor·patch 는 99 까지.
val repoVersion: String = rootDir.resolve("../VERSION").readText().trim()
val repoVersionCode: Int = Regex("""(\d+)\.(\d+)\.(\d+)(?:[-+].*)?""").matchEntire(repoVersion)
    ?.destructured?.let { (major, minor, patch) ->
        require(minor.toInt() < 100 && patch.toInt() < 100) { "VERSION $repoVersion: minor·patch 는 99 까지" }
        major.toInt() * 10000 + minor.toInt() * 100 + patch.toInt()
    } ?: error("VERSION 이 X.Y.Z 꼴이 아니다: \"$repoVersion\"")
extra["repoVersion"] = repoVersion
extra["repoVersionCode"] = repoVersionCode
