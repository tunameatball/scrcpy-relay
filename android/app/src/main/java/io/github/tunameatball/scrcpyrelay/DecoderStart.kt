package io.github.tunameatball.scrcpyrelay

/**
 * 디코더 만들기가 실패했을 때 같은 연결 안에서 다시 하기. 안드로이드 없이 시험한다(DecoderStartTest).
 *
 * 하드웨어 디코더 start 가 자원 부족(NO_MEMORY)으로 실패하면 세션을 끝내지 않고 [DELAYS_MS] 뒤 다시 만든다. 그래도 안 되면
 * 소프트웨어 디코더로 내려가 화면은 나오게 한다. 이 상태는 디코더(세션)마다 새로라, 다음 세션은 다시 하드웨어부터 한다.
 * 예: 앱이 막 뜬 직후 start 가 NO_MEMORY 로 실패하면, 전에는 세션이 바로 `예외: CodecException` 으로 끝났다.
 */
class DecoderStart(private val delaysMs: LongArray = DELAYS_MS) {
    sealed interface Step {
        /** [delayMs] 뒤 하드웨어로 다시. */
        data class Retry(val delayMs: Long) : Step
        /** 하드웨어를 그만두고 소프트웨어로 지금. */
        data object Software : Step
        /** 소프트웨어도 실패: 세션을 끝낸다(지금까지처럼). */
        data object GiveUp : Step
    }

    /** 하드웨어 실패 수(미리 만들기 포함). */
    var hwFails = 0; private set
    var software = false; private set
    private var nextAtMs = 0L

    /** 지금 만들어 봐도 되나(기다릴 시간이 지났나). */
    fun canTry(nowMs: Long): Boolean = nowMs >= nextAtMs

    /** 다음 시도까지 남은 ms(0 이면 지금). */
    fun waitMs(nowMs: Long): Long = (nextAtMs - nowMs).coerceAtLeast(0)

    /** 만들기 하나가 실패했다. 소프트웨어였으면 GiveUp. */
    fun onFail(nowMs: Long): Step {
        if (software) return Step.GiveUp
        hwFails++
        if (hwFails > delaysMs.size) {
            software = true
            nextAtMs = nowMs
            return Step.Software
        }
        val d = delaysMs[hwFails - 1]
        nextAtMs = nowMs + d
        return Step.Retry(d)
    }

    fun reset() { hwFails = 0; software = false; nextAtMs = 0 }

    companion object {
        /** 하드웨어 실패 뒤 기다림. 넷째 실패에서 소프트웨어로(합 1.7초). */
        val DELAYS_MS = longArrayOf(200, 500, 1_000)

        /** MediaCodec.CodecException.ERROR_INSUFFICIENT_RESOURCE·ERROR_RECLAIMED(API 23). */
        const val ERROR_INSUFFICIENT_RESOURCE = 1100
        const val ERROR_RECLAIMED = 1101

        /**
         * 로그의 why=. [errorCode] 는 CodecException 의 것(아니면 null). 네이티브 NO_MEMORY 는 ERROR_INSUFFICIENT_RESOURCE 로 온다.
         * 시험 훅(디버그)은 CodecException 을 만들 수 없어 메시지에 NO_MEMORY 를 적는다.
         */
        fun why(errorCode: Int?, message: String?): String = when {
            errorCode == ERROR_INSUFFICIENT_RESOURCE -> "no_memory"
            errorCode == ERROR_RECLAIMED -> "reclaimed"
            message?.contains("NO_MEMORY") == true -> "no_memory"
            else -> "start_error"
        }

        /** 소프트웨어 H.264 디코더 이름 고르기: AOSP c2 → 옛 OMX → 그 밖의 소프트웨어(이름이 c2.android. 로 시작, secure 빼고). 없으면 null. */
        fun pickSoftware(names: List<String>): String? =
            names.firstOrNull { it == "c2.android.avc.decoder" }
                ?: names.firstOrNull { it == "OMX.google.h264.decoder" }
                ?: names.firstOrNull { it.startsWith("c2.android.") && "secure" !in it }
    }
}

/**
 * 디코더가 아직 없는 동안 온 프레임을 마지막 키프레임(SPS 포함)부터 모아 둔다. 디코더가 생기면 차례대로 넣어 첫 화면을 다음
 * 키프레임(Redroid 2.5초)까지 기다리지 않는다. 키프레임 전 프레임은 버린다. [maxFrames]·[maxBytes] 를 넘으면 비우고 다음 키프레임을 기다린다.
 */
class PendingGop<T>(private val maxFrames: Int = 300, private val maxBytes: Int = 16 * 1024 * 1024) {
    private val items = ArrayList<T>()
    private var bytes = 0
    /** 키프레임 전이라 버린 수·넘쳐 비운 수(로그용). */
    var dropped = 0; private set
    var overflows = 0; private set

    val size: Int get() = items.size

    /** [startsGop] = SPS 가 든 키프레임(여기부터 디코드할 수 있다). 모아 두었으면 true. */
    fun add(item: T, startsGop: Boolean, size: Int): Boolean {
        if (startsGop) { items.clear(); bytes = 0 }
        else if (items.isEmpty()) { dropped++; return false }
        if (items.size + 1 > maxFrames || bytes + size > maxBytes) {
            overflows++; dropped += items.size + 1
            items.clear(); bytes = 0
            return false
        }
        items += item; bytes += size
        return true
    }

    fun first(): T? = items.firstOrNull()

    /** 모은 것을 차례대로 꺼내고 비운다. */
    fun drain(): List<T> = ArrayList(items).also { items.clear(); bytes = 0 }

    fun clear() { items.clear(); bytes = 0 }
}
