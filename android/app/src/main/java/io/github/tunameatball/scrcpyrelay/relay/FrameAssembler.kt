package io.github.tunameatball.scrcpyrelay.relay

import io.github.tunameatball.scrcpyrelay.scrcpy.VideoCodec
import io.github.tunameatball.scrcpyrelay.scrcpy.VideoPacket

/**
 * UDP 영상 샤드를 프레임으로 모은다(PROTOCOL.md "앱의 받기 규칙"). 안드로이드 API 없이 시험한다(FrameAssemblerTest).
 *
 * - 블록마다 아무 샤드나 data 개가 모이면 RS 로 되살린다(데이터 샤드가 빠졌으면 fec_recovered, NACK 뒤면 nack_recovered).
 * - 프레임은 번호 순서로 [emit] 한다. 미완성 프레임은 **잃었다는 증거**가 있을 때만 NACK 한다: 뒤 프레임이 오기 시작했거나 같은 블록에서
 *   샤드 번호를 건너뛰었으면, 그때부터 [reorderMs](순서 바뀜 여유) 뒤 한 번. 뒤 프레임이 완성되면 곧바로. 모두가 늦게 오는 지연 급등
 *   (netem 300ms: 30ms 시계로 NACK 하니 손실 0 인데 NACK 155·다시 보냄 271)에는 NACK 하지 않는다.
 *   NACK 뒤 [nackWaitMs] 안에 못 채우면 버린다. 증거가 없어도 처음 본 뒤 [hardCapMs] 면 버린다. 한 샤드도 안 온 프레임은 번호 빈틈으로 알아 통째로 NACK.
 * - 버린 뒤에는 다음 키프레임까지 비-키프레임을 내보내지 않는다(마지막 정상 화면 유지, 오류 은닉 없음). 그 시간을 frozen_ms 로.
 *
 * 받기 스레드 하나가 부르고, [window]·[totals] 는 다른 스레드가 부르므로 묶는다.
 */
class FrameAssembler(
    private val sendNack: (frame: Long, block: Int, shards: IntArray) -> Unit,
    private val emit: (VideoPacket) -> Unit,
    private val reorderMs: Long = 10,
    private val nackWaitMs: Long = 150,
    /** 첫 NACK 뒤 아직 모자라면 이만큼 뒤 한 번 더(다시 보낸 것도 잃을 수 있다). */
    private val nackRetryMs: Long = 60,
    private val hardCapMs: Long = 1_000,
    /**
     * 프레임을 처음 버려 키를 기다리기 시작했다(멈춤 하나에 한 번). [latestPtsUs] 는 그때까지 머리를 본 가장 늦은 영상 pts(디코드 못 한 것
     * 포함, 모르면 -1) — 따라잡기 목표. 받기 스레드에서 부른다.
     */
    private val onLoss: (latestPtsUs: Long) -> Unit = {},
    private val codec: VideoCodec = VideoCodec.H264,
) {
    private class Block(val data: Int, val parity: Int, val size: Int) {
        val shards = arrayOfNulls<ByteArray>(data + parity)
        var have = 0
        var nacks = 0
        fun complete() = data == 0 || have >= data
    }

    private class Pending(val frame: Long, val firstSeenMs: Long) {
        var blocks: Array<Block?>? = null
        var head = 0L
        var frameLen = 0
        var flags = 0
        var known = false
        var nackedAtMs = -1L
        var lastNackMs = -1L
        var wholeNacks = 0
        /** 잃었다는 증거를 처음 본 시각(뒤 프레임 도착, 샤드 번호 건너뜀). */
        var evidenceMs = -1L
        var original = 0
        var expected = 0
        fun complete() = known && blocks!!.all { it != null && it.complete() }
    }

    private val pending = HashMap<Long, Pending>()
    /** 최근에 미완성으로 버린 프레임(늦게 온 샤드를 가르려고, 64개까지). */
    private val dropped = object : LinkedHashSet<Long>() {}
    /**
     * 완성해 낸 프레임의 손실 셈을 [SETTLE_MS] 동안 붙잡아 둔다. 데이터 샤드로 먼저 완성된 뒤 오는 패리티를 그 프레임 몫으로 받아,
     * 창 경계를 넘어도 받은 수가 기대 수를 넘지 않게 한다(넘으면 udp_loss_pct 가 음수가 된다).
     */
    private class Settle(val expected: Int, var got: Int, val atMs: Long)
    private val settling = LinkedHashMap<Long, Settle>()
    private var next = 1L
    private var maxSeen = 0L
    private var frozenSinceMs = -1L
    private var lastPacketMs = -1L
    /**
     * 손실로 얼었던 것이 키로 풀렸다(받기 스레드가 세우고 영상 읽기 고리가 [takeLossFreezeEnded] 로 거둔다). 그 빈틈의 멈춤은 원천(src)이 아니라
     * 손실(loss)이다 — 버린 프레임 탓에 pts 간격이 길어 그냥 두면 src 로 갈린다.
     */
    private val lossFreezeEnded = java.util.concurrent.atomic.AtomicBoolean(false)
    fun takeLossFreezeEnded(): Boolean = lossFreezeEnded.getAndSet(false)

    /** 머리를 본 가장 늦은 영상 프레임 pts(세션 메타·설정 제외, 따라잡기 목표). */
    private var latestPtsUs = -1L

    // 셈: 창(5초 Stats, window() 가 비운다)과 세션 누계
    private class Counts {
        var shards = 0L; var expected = 0L; var fec = 0; var nackSent = 0; var nackRecovered = 0
        var dropIncomplete = 0; var frozenMs = 0L; var reorder = 0; var gapMaxMs = 0L; var frames = 0; var late = 0
        fun add(o: Counts) {
            shards += o.shards; expected += o.expected; fec += o.fec; nackSent += o.nackSent; nackRecovered += o.nackRecovered
            dropIncomplete += o.dropIncomplete; frozenMs += o.frozenMs; reorder += o.reorder; gapMaxMs = maxOf(gapMaxMs, o.gapMaxMs)
            frames += o.frames; late += o.late
        }
    }
    private var win = Counts()
    private val total = Counts()

    @Synchronized
    fun onPacket(b: ByteArray, len: Int, nowMs: Long) {
        if (len < RelayProtocol.VIDEO_HEADER) return
        val h = RelayProtocol.VideoHeader(b)
        if (lastPacketMs >= 0) win.gapMaxMs = maxOf(win.gapMaxMs, nowMs - lastPacketMs)
        lastPacketMs = nowMs
        val resent = h.flags and RelayProtocol.FLAG_RESENT != 0
        if (h.frame < next) {
            // 이미 끝난 프레임: 완성 뒤 오는 패리티는 정상 도착이라 그 프레임 몫으로 받는다(기대 수까지).
            // 버린 프레임에 온 것은 늦음으로만 센다 — 받은 수에 넣으면 못 본 블록의 기대 수가 없어 손실이 음수가 된다.
            if (!resent && h.data > 0) {
                if (h.frame in dropped) win.late++
                else settling[h.frame]?.let { if (it.got < it.expected) it.got++ }
            }
            return
        }
        if (h.frame < maxSeen && !resent) win.reorder++
        if (h.frame > maxSeen) {
            // 뒤 프레임이 오기 시작했다: 앞의 미완성 프레임은 잃었을 수 있다.
            for (q in pending.values) if (q.frame < h.frame && q.evidenceMs < 0 && !q.complete()) q.evidenceMs = nowMs
            maxSeen = h.frame
        }
        val p = pending.getOrPut(h.frame) { Pending(h.frame, nowMs) }
        if (!p.known) {
            p.known = true
            p.head = h.head; p.frameLen = h.frameLen; p.flags = h.flags and RelayProtocol.FLAG_RESENT.inv()
            if (h.head >= 0 && h.head and CONFIG_BIT == 0L) latestPtsUs = maxOf(latestPtsUs, h.head and PTS_BITS)
            p.blocks = arrayOfNulls(maxOf(1, h.blocks))
        }
        val blocks = p.blocks!!
        if (h.block >= blocks.size) return
        val blk = blocks[h.block] ?: Block(h.data, h.parity, h.shardSize).also {
            blocks[h.block] = it
            p.expected += h.data + h.parity
        }
        // 샤드는 번호 차례로 보낸다: 받은 수보다 큰 번호가 오면 그 사이가 빠졌다.
        if (!resent && h.shard > blk.have && p.evidenceMs < 0) p.evidenceMs = nowMs
        if (blk.data > 0 && h.shard < blk.shards.size && blk.shards[h.shard] == null && len >= RelayProtocol.VIDEO_HEADER + blk.size) {
            blk.shards[h.shard] = b.copyOfRange(RelayProtocol.VIDEO_HEADER, RelayProtocol.VIDEO_HEADER + blk.size)
            blk.have++
            if (!resent) p.original++
        }
        // 뒤 프레임이 완성되면 앞의 미완성은 곧바로 NACK(기다리지 않는다).
        if (p.complete() && h.frame > next) nackOlder(h.frame, nowMs)
        deliver(nowMs)
        if (pending.size > MAX_PENDING) pending.keys.sorted().take(pending.size - MAX_PENDING).forEach { pending.remove(it) }
    }

    /** 자주(10ms 마다) 부른다: NACK 시각, 버릴 시각. */
    @Synchronized
    fun tick(nowMs: Long) {
        // 번호 빈틈: 한 샤드도 안 온 프레임을 자리 잡아 둔다(통째로 NACK 하려고).
        var f = next
        while (f < maxSeen) { if (!pending.containsKey(f)) pending[f] = Pending(f, nowMs).also { it.evidenceMs = nowMs }; f++ }
        for (p in pending.values) {
            if (p.frame < next || p.complete() || p.evidenceMs < 0) continue
            if (p.nackedAtMs < 0) { if (nowMs - p.evidenceMs >= reorderMs) nack(p, nowMs) }
            else if (nowMs - p.lastNackMs >= nackRetryMs) nack(p, nowMs) // 두 번째(블록마다 2번까지)
        }
        deliver(nowMs)
    }

    private fun nackOlder(upTo: Long, nowMs: Long) {
        for (fr in next until upTo) {
            val p = pending.getOrPut(fr) { Pending(fr, nowMs) }
            if (p.evidenceMs < 0) p.evidenceMs = nowMs
            if (!p.complete() && p.nackedAtMs < 0) nack(p, nowMs)
        }
    }

    private fun nack(p: Pending, nowMs: Long) {
        val first = p.nackedAtMs < 0
        if (first) p.nackedAtMs = nowMs
        p.lastNackMs = nowMs
        val blocks = p.blocks
        if (blocks == null) {
            // 아무것도 못 받았다: 블록 0 의 데이터 샤드 모두(블록 수는 그 답에서 안다). 두 번까지.
            if (p.wholeNacks < 2) { p.wholeNacks++; sendNack(p.frame, 0, IntArray(0)); win.nackSent++ }
            return
        }
        for ((i, blk) in blocks.withIndex()) {
            if (blk == null) { if (first) { sendNack(p.frame, i, IntArray(0)); win.nackSent++ }; continue } // 모르는 블록: 첫 번에만
            if (blk.complete() || blk.nacks >= 2) continue
            blk.nacks++
            // 모자란 만큼만이 아니라 빠진 데이터 샤드 모두(되돌아오는 길에 또 빠질 수 있다). 255 개까지.
            val miss = (0 until blk.data).filter { blk.shards[it] == null }.take(255).toIntArray()
            sendNack(p.frame, i, miss); win.nackSent++
        }
    }

    private fun deliver(nowMs: Long) {
        while (true) {
            val p = pending[next]
            if (p != null && p.complete()) {
                pending.remove(next); next++
                finish(p, nowMs)
                val pkt = build(p) ?: continue
                win.frames++
                if (frozenSinceMs >= 0) {
                    val key = p.flags and RelayProtocol.FLAG_KEY != 0 ||
                        (pkt is VideoPacket.Frame && !pkt.config && codec.hasKey(pkt.data))
                    val passes = pkt is VideoPacket.Session || (pkt is VideoPacket.Frame && pkt.config) || key
                    if (!passes) continue
                    if (key) { win.frozenMs += nowMs - frozenSinceMs; frozenSinceMs = -1; lossFreezeEnded.set(true) }
                }
                emit(pkt)
                continue
            }
            // 맨 앞이 미완성(또는 아직 모름): NACK 뒤 nackWaitMs 안에 못 채웠거나, 처음 본 지 hardCapMs 면 버린다.
            if (next < maxSeen || (p != null && !p.complete())) {
                p ?: return
                val waited = p.nackedAtMs >= 0 && nowMs - p.nackedAtMs >= nackWaitMs
                if (!waited && nowMs - p.firstSeenMs < hardCapMs) return
                pending.remove(next); next++
                finish(p, nowMs)
                win.dropIncomplete++
                dropped += p.frame
                if (dropped.size > 64) dropped.remove(dropped.first())
                if (frozenSinceMs < 0) { frozenSinceMs = nowMs; onLoss(latestPtsUs) }
                continue
            }
            return
        }
    }

    /** 프레임 하나가 끝났다(냈거나 버렸다): 받은 원래 샤드·기대 샤드 셈. 낸 프레임은 늦은 패리티를 기다려 [settle] 에서 센다. */
    private fun finish(p: Pending, nowMs: Long) {
        if (!p.complete()) {
            win.shards += p.original
            win.expected += p.expected
            return
        }
        settling[p.frame] = Settle(p.expected, minOf(p.original, p.expected), nowMs)
        if (settling.size > MAX_SETTLING) settle(Long.MIN_VALUE, keep = MAX_SETTLING / 2)
        val missingData = p.blocks!!.any { b -> b != null && b.data > 0 && (0 until b.data).any { b.shards[it] == null } }
        if (p.nackedAtMs >= 0) win.nackRecovered++ else if (missingData) win.fec++
    }

    private fun build(p: Pending): VideoPacket? {
        val blocks = p.blocks!!
        if (blocks.all { it!!.data == 0 }) return VideoPacket.of(p.head, p.frameLen, null)
        val out = ByteArray(p.frameLen)
        var off = 0
        for ((bi, blk) in blocks.withIndex()) {
            blk!!
            if (blk.data > 0 && (0 until blk.data).any { blk.shards[it] == null }) {
                ReedSolomon(blk.data, blk.parity).reconstructData(blk.shards, blk.size)
            }
            val blockLen = if (bi < blocks.size - 1) RelayProtocol.BLOCK_BYTES else p.frameLen - bi * RelayProtocol.BLOCK_BYTES
            var left = blockLen
            for (i in 0 until blk.data) {
                val n = minOf(left, blk.size)
                if (n <= 0) break
                System.arraycopy(blk.shards[i]!!, 0, out, off, n)
                off += n; left -= n
            }
        }
        return VideoPacket.of(p.head, p.frameLen, out)
    }

    /** Stats 줄 조각(5초 창)을 내고 창을 비운다. 칸 차례는 [FIELDS]. */
    @Synchronized
    fun window(nowMs: Long): String {
        settle(nowMs - SETTLE_MS)
        val w = win
        if (frozenSinceMs >= 0) { w.frozenMs += nowMs - frozenSinceMs; frozenSinceMs = nowMs }
        total.add(w)
        win = Counts()
        return line(w)
    }

    /** 세션 누계(아직 window() 로 꺼내지 않은 지금 창까지). */
    @Synchronized
    fun totals(): String = line(Counts().also { c ->
        c.add(total); c.add(win)
        for (s in settling.values) { c.shards += s.got; c.expected += s.expected }
    })

    /** 세션 누계: FEC 만으로 메운 프레임, 보낸 NACK. */
    @Synchronized fun fecN(): Int = total.fec + win.fec
    @Synchronized fun nackN(): Int = total.nackSent + win.nackSent

    /** [beforeMs] 이전에 끝난(또는 [keep] 개를 넘는 오래된) 프레임의 셈을 지금 창에 넣는다. */
    private fun settle(beforeMs: Long, keep: Int = Int.MAX_VALUE) {
        val it = settling.values.iterator()
        var left = settling.size
        while (it.hasNext()) {
            val s = it.next()
            if (s.atMs >= beforeMs && left <= keep) break
            win.shards += s.got; win.expected += s.expected
            it.remove(); left--
        }
    }

    private fun line(c: Counts): String {
        val loss = if (c.expected > 0) "%.2f".format(java.util.Locale.ROOT, (100.0 * (c.expected - c.shards) / c.expected).coerceIn(0.0, 100.0)) else "-"
        return "udp_loss_pct=$loss fec_recovered_n=${c.fec} nack_n=${c.nackSent} nack_recovered_n=${c.nackRecovered} " +
            "frame_drop_incomplete_n=${c.dropIncomplete} frozen_loss_ms=${c.frozenMs} reorder_n=${c.reorder} late_shard_n=${c.late} " +
            "shard_gap_max_ms=${c.gapMaxMs}"
    }

    companion object {
        /** scrcpy 영상 머리(pts·flags u64): bit63 세션 메타, bit62 설정, bit61 키, 그 아래 pts(µs). */
        private const val CONFIG_BIT = 1L shl 62
        private const val PTS_BITS = (1L shl 61) - 1
        private const val MAX_PENDING = 300
        /** 완성 뒤 늦은 패리티를 기다리는 시간. 지나면 그 창의 셈에 넣는다. */
        const val SETTLE_MS = 500L
        private const val MAX_SETTLING = 256
        val FIELDS = listOf("udp_loss_pct", "fec_recovered_n", "nack_n", "nack_recovered_n", "frame_drop_incomplete_n", "frozen_loss_ms",
            "reorder_n", "late_shard_n", "shard_gap_max_ms")
    }
}

/**
 * UDP 소리 패킷: seq 로 중복을 버리고, 한 개 빠졌으면 다음 패킷에 실린 직전 프레임으로 채운다. 설정 패킷(FLAC STREAMINFO·OpusHead)은 seq 마다 한 번만.
 * 코덱(소리 스트림 첫 u32)은 패킷마다 실려 온다.
 */
class AudioAssembler(private val emit: (VideoPacket) -> Unit) {
    @Volatile var codec: Int? = null
        private set
    private var last = 0L
    private var configSeen = HashSet<Long>()
    @Volatile var lost = 0; private set
    @Volatile var recovered = 0; private set
    /** 잃은 프레임 가운데 조각이 하나도 안 온 것(몰아 잃음)·일부만 온 것. 늦게 와 되살아난 것은 빼지 않는다. */
    @Volatile var lostWhole = 0; private set
    @Volatile var lostPartial = 0; private set
    /** 빠졌다고 셌다가 늦게 온 것(순서 바뀜). 버린다(이미 뒤 소리를 냈다). */
    @Volatile var late = 0; private set
    private val missing = LinkedHashSet<Long>()

    @Synchronized
    fun onPacket(a: RelayProtocol.Audio) {
        if (codec == null) codec = a.codec
        if (a.flags and RelayProtocol.FLAG_CONFIG != 0) {
            if (configSeen.add(a.seq)) emit(VideoPacket.of(a.head, a.data.size, a.data))
            // 설정 패킷도 AUDIO·AUDIO_PIECE 와 seq 하나를 쓴다(PROTOCOL). 스트림 중간 설정(공유 서버 다시 띄움 등)에서 그 seq 를 빠짐으로 세거나,
            // 설정 다음 AUDIO 가 싣고 온 prev(설정 앞 프레임, 이미 냈다)를 "빠진 직전 프레임" 으로 다시 내지 않게 last 를 옮긴다.
            if (a.seq > last) {
                if (last > 0) for (q in last + 1 until a.seq) { missing += q; lost++ }
                while (missing.size > 256) missing.remove(missing.first())
                last = a.seq
                partials.keys.removeAll { it <= last }
            }
            return
        }
        if (a.data.isEmpty()) return // 코덱만 알리는 패킷(꺼짐·오류)
        if (a.seq <= last) {
            if (missing.remove(a.seq)) { lost--; late++ }
            return
        }
        if (last > 0 && a.seq == last + 2 && a.prev.isNotEmpty()) {
            emit(VideoPacket.of(a.prevHead, a.prev.size, a.prev)); recovered++
        } else if (last > 0 && a.seq > last + 1) {
            // 직전 프레임(seq−1)은 prev 로 채우므로 그 앞까지가 빠진 것.
            val to = if (a.prev.isNotEmpty()) a.seq - 2 else a.seq - 1
            for (q in last + 1..to) { missing += q; lost++ }
            if (a.prev.isNotEmpty()) { emit(VideoPacket.of(a.prevHead, a.prev.size, a.prev)); recovered++ }
            while (missing.size > 256) missing.remove(missing.first())
        }
        last = a.seq
        emit(VideoPacket.of(a.head, a.data.size, a.data))
    }

    private class Partial(val data: Int, val parity: Int, val size: Int, val head: Long, val frameLen: Int) {
        val shards = arrayOfNulls<ByteArray>(data + parity)
        var have = 0
    }
    private val partials = HashMap<Long, Partial>()

    /**
     * raw PCM 조각(AUDIO_PIECE). 아무 조각이나 data 개가 모이면 곧바로 되살려 낸다(조각 하나를 잃어도 기다림 없이, [recovered] 에 센다).
     * 다시 보내기는 없다: 뒤 프레임이 먼저 완성되면 앞의 미완성 프레임은 잃은 것([lost])이고, 그 뒤에 온 조각은 [late].
     * 내는 것은 tcp 길과 같은 scrcpy 소리 패킷(머리 + 데이터).
     */
    @Synchronized
    fun onPiece(p: RelayProtocol.AudioPiece) {
        if (codec == null) codec = p.codec
        val size = p.payload.size
        if (p.data == 0 || p.piece >= p.data + p.parity || p.frameLen <= 0 || p.frameLen > p.data * size) return
        if (p.seq <= last) {
            if (missing.remove(p.seq)) { lost--; late++ }
            return
        }
        val q = partials.getOrPut(p.seq) { Partial(p.data, p.parity, size, p.head, p.frameLen) }
        if (q.data != p.data || q.parity != p.parity || q.size != size || q.shards[p.piece] != null) return
        q.shards[p.piece] = p.payload
        q.have++
        if (q.have < q.data) {
            if (partials.size > MAX_PARTIALS) partials.keys.sorted().take(partials.size - MAX_PARTIALS).forEach { partials.remove(it) }
            return
        }
        partials.remove(p.seq)
        val fec = (0 until q.data).any { q.shards[it] == null }
        if (fec) { ReedSolomon(q.data, q.parity).reconstructData(q.shards, q.size); recovered++ }
        val out = ByteArray(q.frameLen)
        var off = 0
        for (i in 0 until q.data) {
            val n = minOf(q.size, q.frameLen - off)
            if (n <= 0) break
            System.arraycopy(q.shards[i]!!, 0, out, off, n)
            off += n
        }
        if (last > 0 && p.seq > last + 1) {
            // 잃은 프레임마다 조각이 몇 개 왔었나: 하나도 안 왔으면 몰아 잃음(묶음째), 일부면 패리티가 모자람.
            for (x in last + 1 until p.seq) { missing += x; lost++; if ((partials[x]?.have ?: 0) == 0) lostWhole++ else lostPartial++ }
            while (missing.size > 256) missing.remove(missing.first())
        }
        last = p.seq
        partials.keys.removeAll { it <= last } // 지나간 미완성 프레임(잃은 것으로 셌다)
        emit(VideoPacket.of(q.head, out.size, out))
    }

    private companion object {
        const val MAX_PARTIALS = 64
    }
}
