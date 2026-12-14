plugins {
    id("com.android.application") version "9.5.3" apply false
    // AGP 9 는 Kotlin 을 내장한다(app 에 kotlin-android 플러그인을 걸지 않는다). 여기 선언은 내장 Kotlin 이 쓸 KGP 판을 고정하는 것뿐이다.
    id("org.jetbrains.kotlin.android") version "2.5.0" apply false
}
