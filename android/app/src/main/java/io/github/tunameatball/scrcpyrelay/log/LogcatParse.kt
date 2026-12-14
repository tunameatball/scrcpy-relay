package io.github.tunameatball.scrcpyrelay.log

/** `logcat -v threadtime` 한 줄에서 레벨과 태그를 꺼낸다: `12-08 13:24:15.609  1234  1250 W Tag     : msg`. */
object LogcatParse {
    private val LINE = Regex("""^\d\d-\d\d \d\d:\d\d:\d\d\.\d{3}\s+\d+\s+\d+\s+([VDIWEF])\s+(.*?)\s*:\s(.*)$""")

    data class Entry(val level: Char, val tag: String, val message: String)

    fun parse(line: String): Entry? = LINE.matchEntire(line)?.let { Entry(it.groupValues[1][0], it.groupValues[2].trim(), it.groupValues[3]) }

    /**
     * 우리 앱이 logcat 에 쓰는 줄인가. 모든 우리 태그는 [AppLog.LOGCAT_PREFIX] 로 시작한다(AppLog·android.util.Log 직접 호출 둘 다).
     * 태그를 하나하나 적던 0.1.15 까지는 빠진 태그가 되돌아 들어왔다.
     */
    fun isOwn(line: String): Boolean = parse(line)?.let { it.tag.startsWith(AppLog.LOGCAT_PREFIX) } ?: false
}
