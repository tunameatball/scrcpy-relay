package io.github.tunameatball.scrcpyrelay.stats

/** 중계기 왕복(조작 연결 PING→PONG) 표본을 모아 5초마다 중앙값·최댓값을 낸다. 여러 스레드가 부른다. */
class RttWindow {
    private val samples = ArrayList<Long>()

    @Synchronized fun add(ms: Long) { samples += ms }

    /** (중앙값, 최댓값, 표본 수). 비었으면 null. 부르면 비운다. */
    @Synchronized fun drain(): Triple<Long, Long, Int>? {
        if (samples.isEmpty()) return null
        val s = samples.sorted()
        samples.clear()
        val median = if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2
        return Triple(median, s.last(), s.size)
    }
}

/** 입력(좌표·내용 없이 수만): 터치·키 메시지 수, 조작 소켓 쓰기 최대 시간, 보낼 줄의 최대 길이. 5초마다 비운다. */
class InputStats {
    private var touch = 0
    private var key = 0
    private var writeMaxMs = 0L
    private var backlogMax = 0

    @Synchronized fun queued(kind: Kind, backlog: Int) {
        when (kind) { Kind.TOUCH -> touch++; Kind.KEY -> key++; Kind.OTHER -> {} }
        if (backlog > backlogMax) backlogMax = backlog
    }

    @Synchronized fun wrote(ms: Long) { if (ms > writeMaxMs) writeMaxMs = ms }

    data class Snapshot(val touch: Int, val key: Int, val writeMaxMs: Long, val backlogMax: Int)

    @Synchronized fun drain(): Snapshot = Snapshot(touch, key, writeMaxMs, backlogMax).also {
        touch = 0; key = 0; writeMaxMs = 0; backlogMax = 0
    }

    enum class Kind { TOUCH, KEY, OTHER }
}
