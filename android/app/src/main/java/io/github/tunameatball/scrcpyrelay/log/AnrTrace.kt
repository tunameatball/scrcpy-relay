package io.github.tunameatball.scrcpyrelay.log

import java.io.InputStream

/**
 * ANR trace(ApplicationExitInfo.getTraceInputStream, 글)에서 주 스레드 부분의 머리만 꺼낸다(다음 시작 때 `Exit trace`).
 * 앞 [maxBytes] 만 읽고, `"main"` 으로 시작하는 줄부터 빈 줄 전까지 [maxLines] 줄. 우리 프로세스의 스택이라 다른 앱 정보는 없다.
 * 안드로이드 없이 시험한다(AnrTraceTest).
 */
object AnrTrace {
    /** (줄을 `\n` 글자로 이은 것, 줄 수). 주 스레드를 못 찾으면 null. */
    fun mainHead(input: InputStream, maxLines: Int = 40, maxBytes: Int = 256 * 1024): Pair<String, Int>? {
        val buf = ByteArray(maxBytes)
        var n = 0
        while (n < maxBytes) {
            val r = input.read(buf, n, maxBytes - n)
            if (r <= 0) break
            n += r
        }
        val lines = String(buf, 0, n, Charsets.UTF_8).lineSequence()
            .dropWhile { !it.startsWith("\"main\"") }
            .takeWhile { it.isNotBlank() }
            .take(maxLines)
            .map { it.trimEnd() }
            .toList()
        if (lines.isEmpty()) return null
        return lines.joinToString("\\n") to lines.size
    }
}
