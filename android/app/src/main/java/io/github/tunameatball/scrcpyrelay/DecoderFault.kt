package io.github.tunameatball.scrcpyrelay

import java.util.concurrent.atomic.AtomicInteger

/**
 * 시험용 디코더 고장: 하드웨어 디코더 start 바로 앞에서 던져 NO_MEMORY 를 흉내 낸다. configure 를 마친 codec 이라
 * 실패 뒤 놓는 길(start_released)도 함께 시험된다. 디버그 빌드에서 앱 바깥 폴더(files/)의 `debug_decoder_fail` 파일에 N 을 적으면
 * 이 프로세스의 하드웨어 start 앞 N 번이 실패한다(세션을 넘어 센다). 릴리스 빌드는 늘 [NONE].
 */
fun interface DecoderFault {
    fun beforeStart()

    companion object {
        val NONE = DecoderFault {}

        private val used = AtomicInteger(0)

        /** 디버그 빌드이고 파일이 있으면 앞 N 번 던지는 고장, 아니면 [NONE]. */
        fun fromDebugFile(c: android.content.Context): DecoderFault {
            if (c.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE == 0) return NONE
            val f = java.io.File(c.getExternalFilesDir(null), "debug_decoder_fail")
            val n = runCatching { f.readText().trim().toInt() }.getOrNull() ?: return NONE
            return failFirst(n, used)
        }

        /** 앞 [n] 번 IllegalStateException("debug_fault NO_MEMORY"). [counter] 를 나눠 쓰면 세션을 넘어 센다. */
        fun failFirst(n: Int, counter: AtomicInteger = AtomicInteger(0)) = DecoderFault {
            if (counter.incrementAndGet() <= n) throw IllegalStateException("debug_fault NO_MEMORY")
        }
    }
}
