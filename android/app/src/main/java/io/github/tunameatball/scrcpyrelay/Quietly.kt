package io.github.tunameatball.scrcpyrelay

/**
 * 실패해도 그만인 정리·닫기·전송(닫기, 콜백 풀기, 버리는 쓰기). 던진 것은 모두 삼킨다 — `runCatching { … }` 의 결과를 버리던 자리와 같다.
 * Kotlin 2.5 부터 버린 runCatching 결과를 경고해(0.5.0 에서 57곳) 뜻이 드러나는 이름으로 바꿨다.
 */
inline fun quietly(block: () -> Unit) {
    try { block() } catch (_: Throwable) {}
}
