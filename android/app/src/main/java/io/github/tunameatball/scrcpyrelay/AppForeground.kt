package io.github.tunameatball.scrcpyrelay

/**
 * 앱 전체가 앞에 있는지(0.2.2). 보이는(started) 화면 수를 센다. 보기 화면 → 첫 화면은 둘이 겹쳐 0 이 되지 않으므로
 * 뒤로 간 것으로 치지 않는다. 내장 터널 수명(앞·뒤)·주 스레드 감시·Mem 줄이 쓴다. 안드로이드 없이 시험한다(AppForegroundTest).
 */
class AppForeground {
    private var started = 0

    @Synchronized fun onStart() { started++ }

    @Synchronized fun onStop() { started = (started - 1).coerceAtLeast(0) }

    val inForeground: Boolean @Synchronized get() = started > 0
}
