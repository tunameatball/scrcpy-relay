package io.github.tunameatball.scrcpyrelay.scrcpy

import io.github.tunameatball.scrcpyrelay.quietly
import okio.BufferedSource
import java.io.Closeable
import java.io.IOException

/**
 * scrcpy v5.0.1 스트림 한 연결(규약은 scrcpy 서버 device/Streamer.java, 중계기 틀은 protocol/PROTOCOL.md). 모든 정수는 빅엔디언.
 * 서버는 중계기가 하나만 띄워 나눠 보낸다(protocol/PROTOCOL.md "공유 서버·attach"). 앱은
 * 중계기에 attach 해 영상·소리·조작 길([MediaLink])만 연다(udp·tcp-relay).
 */
class ScrcpySession private constructor(val link: MediaLink, val video: VideoCodec) : Closeable {

    val deviceName: String get() = link.deviceName
    val transport: Transport get() = link.transport
    /** 소리를 받는 세션이면 소리 입력(첫 u32 가 코덱 id 또는 끔 표시). */
    val audio: AudioIn? get() = link.audio
    val controlWriter = ControlWriter { b -> link.sendControl(b) }
    /** 중계기가 알려 준 공유 서버 설정과 시청자 수(attach OK). */
    val shared: io.github.tunameatball.scrcpyrelay.relay.RelayProtocol.Shared? get() = (link as? io.github.tunameatball.scrcpyrelay.relay.RelayLink)?.ok?.shared
    val viewers: Int get() = (link as? io.github.tunameatball.scrcpyrelay.relay.RelayLink)?.ok?.viewers ?: 0
    /** 중계기 세션 id(16진 8자리). 중계기 로그 `session start id=` 와 같다. */
    val relayId: String get() = (link as? io.github.tunameatball.scrcpyrelay.relay.RelayLink)?.relayId ?: "-"

    @Volatile
    private var closed = false

    /** 영상 패킷을 하나 읽는다. 스트림이 끝나면 IOException. */
    fun readPacket(): VideoPacket = link.video.read()

    override fun close() {
        if (closed) return
        closed = true
        quietly { link.close() }
    }

    companion object {
        fun checkCodec(codec: Int): VideoCodec {
            VideoCodec.of(codec)?.let { return it }
            when (codec) {
                0 -> throw IOException("서버가 영상을 껐다(코드 0)")
                1 -> throw IOException("서버 설정 오류(코드 1)")
                else -> throw IOException("모르는 코덱 0x${codec.toString(16)}")
            }
        }

        /**
         * 중계기에 붙어 공유 서버에 attach → 길([transport]) → 헤더(기기 이름·코덱)까지. 중계기 길이 안 되면
         * [io.github.tunameatball.scrcpyrelay.relay.RelayUnavailable] — 부르는 쪽이 udp 면 tcp-relay 로 다시 열고, 중계기 자체가 안 되면 기다렸다 다시 한다.
         * [want] 는 공유 서버가 없을 때 띄울 설정, [apply] 면 있어도 그 설정으로 바꾼다(다른 시청자는 다시 붙는다).
         */
        fun open(
            relayHost: String,
            relayPort: Int,
            /** 이 기기의 접두(ScrcpyServer.devicePrefix). 중계기가 같은 접두의 옛 시청자를 닫고, 로그 폴더 이름에 쓴다. */
            devicePrefix: Int,
            transport: Transport,
            /** 이 기기에 소리를 보낼지(공유 서버는 소리를 늘 잡는다). */
            audio: Boolean,
            want: io.github.tunameatball.scrcpyrelay.relay.RelayProtocol.Shared,
            apply: Boolean = false,
            settings: io.github.tunameatball.scrcpyrelay.relay.RelayProtocol.Settings? = null,
            log: (String) -> Unit = {},
        ): ScrcpySession {
            val t0 = System.nanoTime()
            fun ms() = (System.nanoTime() - t0) / 1_000_000
            val steps = StepLog(log, ::ms)
            val link = io.github.tunameatball.scrcpyrelay.relay.RelayLink.open(relayHost, relayPort, transport, devicePrefix, audio, want, apply, settings, steps, ::ms)
            try {
                val video = checkCodec(link.ok.videoCodec)
                steps.step("헤더: 기기=${link.deviceName} 코덱=${video.label} 시청자=${link.ok.viewers} ${ms()}ms", "header")
                return ScrcpySession(link, video)
            } catch (e: Throwable) {
                quietly { link.close() }
                throw e
            }
        }
    }
}

/** 영상 소켓의 12바이트 헤더 하나와, 프레임이면 그 데이터. */
sealed class VideoPacket {
    data class Session(val width: Int, val height: Int, val flags: Int) : VideoPacket()

    class Frame(val ptsUs: Long, val config: Boolean, val keyFrame: Boolean, val data: ByteArray) : VideoPacket()

    companion object {
        private const val FLAG_SESSION = 1L shl 63
        private const val FLAG_CONFIG = 1L shl 62
        private const val FLAG_KEY = 1L shl 61
        private const val PTS_MASK = FLAG_KEY - 1

        fun read(src: BufferedSource): VideoPacket {
            val head = src.readLong()
            val tail = src.readInt()
            if (head and FLAG_SESSION != 0L) return of(head, tail, null)
            if (tail < 0 || tail > 64 * 1024 * 1024) throw IOException("패킷 크기 이상: $tail")
            return of(head, tail, src.readByteArray(tail.toLong()))
        }

        /** 12바이트 머리(첫 8바이트 [head], 뒤 4바이트 [tail] = 크기 또는 세션 높이)와 데이터로. 중계기 UDP 도 같은 머리를 싣는다. */
        fun of(head: Long, tail: Int, data: ByteArray?): VideoPacket =
            if (head and FLAG_SESSION != 0L) Session(width = (head and 0xffffffffL).toInt(), height = tail, flags = (head ushr 32).toInt())
            else Frame(ptsUs = head and PTS_MASK, config = head and FLAG_CONFIG != 0L, keyFrame = head and FLAG_KEY != 0L, data = data ?: ByteArray(0))
    }
}
