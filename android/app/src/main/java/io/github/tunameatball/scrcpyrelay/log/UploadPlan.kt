package io.github.tunameatball.scrcpyrelay.log

/**
 * 자동 올리기의 판단(안드로이드 API 없이, 시험한다).
 * - 올릴 것: seq > lastUploadedSeq 인 닫힌 조각, 오래된 것부터.
 * - 빈틈: 폰에서 올리기 전에 지워진 조각(lastUploadedSeq+1 .. 남은 가장 작은 seq-1).
 * - 진행 중 표시(uploadInflight = "seq,시작 ms"): 올리기 직전에 쓰고 성공·중단 때 지운다. 앱 시작 때 남아 있으면 강제 종료·충돌로 끊긴 것.
 */
object UploadPlan {
    data class Plan(val toUpload: List<SegmentLog.Segment>, val lost: LongRange?)

    fun plan(segments: List<SegmentLog.Segment>, lastUploadedSeq: Long): Plan {
        val pending = segments.filter { it.seq > lastUploadedSeq }.sortedBy { it.seq }
        val first = pending.firstOrNull()?.seq
        val lost = if (first != null && first > lastUploadedSeq + 1) (lastUploadedSeq + 1)..(first - 1) else null
        return Plan(pending, lost)
    }

    data class Inflight(val seq: Long, val startedMs: Long)

    fun encodeInflight(i: Inflight) = "${i.seq},${i.startedMs}"

    fun decodeInflight(s: String?): Inflight? {
        val parts = s?.split(",") ?: return null
        if (parts.size != 2) return null
        val seq = parts[0].toLongOrNull() ?: return null
        val started = parts[1].toLongOrNull() ?: return null
        return Inflight(seq, started)
    }

    /** 이미 남긴 것보다 새 종료 기록만, 오래된 것부터. */
    fun <T> newExits(exits: List<T>, lastLoggedMs: Long, timestamp: (T) -> Long): List<T> =
        exits.filter { timestamp(it) > lastLoggedMs }.sortedBy(timestamp)

    /**
     * active.log 를 서버에 어떻게 올릴지(0.1.26). 서버 active.log.gz 는 gzip 멤버를 이어 붙인 것이라 zcat·gzip -dc 로 그대로 읽힌다.
     * [sent] 는 지난번까지 올린 active.log 의 바이트 수, [key] 는 그 active.log 의 정체(active.start), [remoteSize] 는 그때 서버 파일 크기.
     */
    data class ActiveState(val key: String, val sent: Long, val remoteSize: Long)

    sealed class ActiveAction {
        /** 새 내용이 없다. */
        object Skip : ActiveAction()
        /** [from] 부터 새 줄만 멤버 하나로 이어 붙인다. 서버 크기가 [expectRemote] 가 아니면 전체로. */
        data class Append(val from: Long, val expectRemote: Long) : ActiveAction()
        /** 전체를 다시 올린다(처음, 회전 뒤, 폰 파일이 줄었을 때). */
        object Full : ActiveAction()
    }

    fun activeAction(state: ActiveState?, key: String, fileLen: Long): ActiveAction = when {
        state == null || state.key != key || state.sent > fileLen -> ActiveAction.Full
        state.sent == fileLen -> ActiveAction.Skip
        else -> ActiveAction.Append(state.sent, state.remoteSize)
    }

    fun encodeActive(s: ActiveState) = "${s.key},${s.sent},${s.remoteSize}"

    fun decodeActive(v: String?): ActiveState? {
        val p = v?.split(",") ?: return null
        if (p.size != 3) return null
        return ActiveState(p[0], p[1].toLongOrNull() ?: return null, p[2].toLongOrNull() ?: return null)
    }

    /** [bytes] 의 마지막 줄바꿈 뒤까지의 길이(쓰는 중인 반 줄은 다음에 보낸다). 줄바꿈이 없으면 0. */
    fun completeLines(bytes: ByteArray): Int {
        for (i in bytes.size - 1 downTo 0) if (bytes[i] == '\n'.code.toByte()) return i + 1
        return 0
    }

    /** 연결 직후·주기 올리기는 마지막 active 올리기에서 [minGapMs] 안이면 미룬다. 끊을 때·손으로 올리기·조각 닫힘은 늘 올린다. */
    fun deferActive(why: String, nowMs: Long, lastActiveUploadMs: Long, minGapMs: Long = MIN_GAP_MS): Boolean =
        why in DEFERRABLE && lastActiveUploadMs > 0 && nowMs - lastActiveUploadMs < minGapMs

    const val MIN_GAP_MS = 30_000L
    val DEFERRABLE = setOf("connect", "periodic")
}
