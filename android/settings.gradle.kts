pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "scrcpy-relay"
include(":app")
// Redroid 안에 까는 전용 입력기(RemoteIme). 앱과 따로 설치한다(권한 0개, 외부 라이브러리 없음).
include(":ime")
