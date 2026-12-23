package io.github.tunameatball.scrcpyrelay.relay

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * 첫 화면·설정 화면의 중계기 상태 판정. HEALTH 를 한 번 보내 판정한다. 판정은 안드로이드 없이 시험한다(EndpointsTest.relayStatusClassification).
 */
object RelayStatus {
    enum class State(val logName: String) {
        OK("ok"),
        NO_RESPONSE("no_response"),
        REFUSED("refused"),
        ADB_DOWN("adb_down"),
        /** 기기는 답하지만 이 중계기를 허용하지 않았다(USB 디버깅 창에서 허용을 누르지 않음). */
        ADB_AUTH("adb_auth"),
        /** 중계기가 자기 adb 키를 읽지 못한다. */
        ADB_KEY("adb_key"),
        VERSION("version"),
        VPN_OFF("vpn_off"),
        /** 이름을 IP 로 풀지 못했다(기본 이름이 아니고 앞서 풀린 주소도 없음). */
        NO_NAME("no_name"),
        DISABLED("disabled"),
        /** 칸이 잘못됐다: 상태를 숨기고 칸 오류만 보인다. */
        HIDDEN("hidden"),
    }

    data class Status(val state: State, val ms: Long? = null)

    /** HEALTH 한 번의 결과. */
    sealed class Probe {
        data class Reply(val ms: Long, val body: String) : Probe()
        object Timeout : Probe()
        object Refused : Probe()
        data class Failed(val why: String) : Probe()
    }

    /**
     * 판정. [vpnUp] 은 지금 VPN 이 올라와 있는지. 답이 없는데(시간 초과·망 없음) VPN 이 꺼져 있으면 "VPN 꺼짐"(확인하지 못함)으로 본다.
     * 닿았으면 VPN 과 상관없이 결과대로(에뮬레이터는 VPN 없이 닿는다).
     */
    fun classify(enabled: Boolean, inputValid: Boolean, vpnUp: Boolean, probe: Probe?): Status {
        if (!inputValid) return Status(State.HIDDEN)
        if (!enabled) return Status(State.DISABLED)
        return when (probe) {
            null -> Status(if (vpnUp) State.NO_RESPONSE else State.VPN_OFF)
            is Probe.Reply -> {
                val kv = probe.body.split(" ").mapNotNull { it.split("=", limit = 2).takeIf { p -> p.size == 2 }?.let { p -> p[0] to p[1] } }.toMap()
                val proto = kv["proto"]?.toIntOrNull()
                when {
                    proto != null && proto != RelayProtocol.VERSION -> Status(State.VERSION, probe.ms)
                    kv["adb"] == "unauthorized" -> Status(State.ADB_AUTH, probe.ms)
                    kv["adb"] == "key_error" -> Status(State.ADB_KEY, probe.ms)
                    kv["adb"] != null && kv["adb"] != "ok" -> Status(State.ADB_DOWN, probe.ms)
                    else -> Status(State.OK, probe.ms) // proto·adb 칸이 없어도 응답했으니 정상으로
                }
            }
            Probe.Refused -> Status(State.REFUSED) // 거부는 그 호스트가 답한 것이다: VPN 과 상관없이 "꺼져 있음"
            Probe.Timeout, is Probe.Failed -> Status(if (vpnUp) State.NO_RESPONSE else State.VPN_OFF)
        }
    }

    /** HEALTH 를 한 번(연결·답 모두 [timeoutMs] 안). 막히는 호출이라 배경 스레드에서. */
    fun probe(host: String, port: Int, timeoutMs: Int = 2_000): Probe {
        val t0 = System.nanoTime()
        Socket().use { s ->
            try {
                s.connect(InetSocketAddress(host, port), timeoutMs)
                val left = (timeoutMs - (System.nanoTime() - t0) / 1_000_000).toInt().coerceAtLeast(200)
                s.soTimeout = left
                RelayProtocol.writeFrame(DataOutputStream(s.getOutputStream()), RelayProtocol.T_HEALTH, ByteArray(0))
                val (type, p) = RelayProtocol.readFrame(DataInputStream(BufferedInputStream(s.getInputStream())))
                if (type != RelayProtocol.T_HEALTH_OK) return Probe.Failed("bad_reply_$type")
                return Probe.Reply((System.nanoTime() - t0) / 1_000_000, String(p, Charsets.UTF_8))
            } catch (_: SocketTimeoutException) {
                return Probe.Timeout
            } catch (e: ConnectException) {
                // ECONNREFUSED 만 "꺼져 있음". 그 밖(망 없음·호스트 없음)은 응답 없음.
                return if (e.message?.contains("ECONNREFUSED") == true || e.message?.contains("refused", ignoreCase = true) == true) Probe.Refused
                else Probe.Failed(e.javaClass.simpleName)
            } catch (e: Exception) {
                return Probe.Failed(e.javaClass.simpleName)
            }
        }
    }
}
