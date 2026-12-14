package io.github.tunameatball.scrcpyrelay.log

import io.github.tunameatball.scrcpyrelay.quietly
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 번호 붙은 로그 조각(0.1.9). 지금 쓰는 것은 `active.log`. [maxBytes] 를 넘게 되면 닫아
 * `seg-<seq 6자리>-<시작 시각 yyyyMMdd-HHmmss>.log` 로 이름을 바꾸고, seq 는 늘기만 한다(`seq.txt` 에 남는다).
 * 닫힌 조각은 [keepClosed] 개까지만 둔다(가장 오래된 것부터 지운다). 합계 ≤ maxBytes × (keepClosed + 1).
 * 안드로이드 API 를 쓰지 않아 JVM 시험에서 돈다. 여러 스레드가 부를 수 있어 묶는다(충돌 기록은 부르는 스레드에서 바로 쓴다).
 */
class SegmentLog(
    private val dir: File,
    @Volatile var maxBytes: Long = 5L * 1024 * 1024,
    private val keepClosed: Int = 4,
    private val now: () -> Long = System::currentTimeMillis,
    /** 조각이 닫힐 때(seq, 파일). 묶인 채로 부르므로 오래 걸리는 일은 다른 스레드로 넘긴다. */
    var onSegmentClosed: ((Long, File) -> Unit)? = null,
    /** 새 active.log 의 첫 줄(Header). 조각 하나만 읽어도 맥락을 알게. null 이면 쓰지 않는다. */
    var header: (() -> String)? = null,
) {
    data class Segment(val seq: Long, val file: File)

    private val active = File(dir, "active.log")
    private val activeStartFile = File(dir, "active.start")
    private val seqFile = File(dir, "seq.txt")
    private var out: FileOutputStream? = null
    private var size = 0L

    @Synchronized
    fun append(line: String) {
        val bytes = (line + "\n").toByteArray(Charsets.UTF_8)
        ensureOpen()
        if (size > 0 && size + bytes.size > maxBytes) closeActive()
        ensureOpen()
        if (size == 0L) header?.let { h -> runCatching { h() }.getOrNull()?.let { writeRaw((it + "\n").toByteArray(Charsets.UTF_8)) } }
        writeRaw(bytes)
    }

    /**
     * Header 줄을 지금 자리에 한 번 더 쓴다(판이 바뀐 첫 시작, 0.1.18). [suffix] 는 ` reason=… from=…` 처럼 붙인다.
     * 빈 파일이면 이 줄이 첫 줄이 되므로 보통 Header 와 겹치지 않는다.
     */
    @Synchronized
    fun appendHeader(suffix: String) {
        val h = header ?: return
        ensureOpen()
        runCatching { h() }.getOrNull()?.let { writeRaw((it + suffix + "\n").toByteArray(Charsets.UTF_8)) }
    }

    /** 디스크까지 내린다(fsync). */
    @Synchronized
    fun sync() {
        quietly { out?.fd?.sync() }
    }

    private fun writeRaw(bytes: ByteArray) {
        out!!.write(bytes)
        out!!.flush()
        size += bytes.size
    }

    /** 닫힌 조각들, seq 오름차순. */
    @Synchronized
    fun segments(): List<Segment> = dir.listFiles().orEmpty().mapNotNull { f ->
        SEG.matchEntire(f.name)?.let { Segment(it.groupValues[1].toLong(), f) }
    }.sortedBy { it.seq }

    /** 지금 쓰는 파일(스냅숏을 올릴 때 읽는다). */
    fun activeFile(): File = active

    /** 지금 active.log 의 정체(시작 시각). 회전하면 바뀐다. 올리기가 이어 붙일지 새로 올릴지 가른다. */
    @Synchronized
    fun activeKey(): String = activeStartFile.takeIf { it.exists() }?.readText()?.trim().orEmpty().ifEmpty { "0" }

    /** 다음에 닫힐 조각의 seq. */
    @Synchronized
    fun nextSeq(): Long = seqFile.takeIf { it.exists() }?.readText()?.trim()?.toLongOrNull() ?: 1L

    @Synchronized
    fun close() {
        quietly { out?.close() }
        out = null
    }

    private fun ensureOpen() {
        if (out != null) return
        dir.mkdirs()
        if (!active.exists() || !activeStartFile.exists()) activeStartFile.writeText(now().toString())
        size = if (active.exists()) active.length() else 0L
        out = FileOutputStream(active, true)
    }

    private fun closeActive() {
        close()
        val seq = nextSeq()
        val start = activeStartFile.takeIf { it.exists() }?.readText()?.trim()?.toLongOrNull() ?: now()
        val name = "seg-%06d-%s.log".format(seq, SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(start)))
        val closed = File(dir, name)
        active.renameTo(closed)
        seqFile.writeText((seq + 1).toString())
        activeStartFile.writeText(now().toString())
        size = 0L
        // 닫힌 조각은 keepClosed 개까지만.
        val all = dir.listFiles().orEmpty().filter { SEG.matches(it.name) }.sortedBy { it.name }
        all.dropLast(keepClosed).forEach { it.delete() }
        onSegmentClosed?.invoke(seq, closed)
    }

    companion object {
        val SEG = Regex("""seg-(\d{6})-\d{8}-\d{6}\.log""")
    }
}
