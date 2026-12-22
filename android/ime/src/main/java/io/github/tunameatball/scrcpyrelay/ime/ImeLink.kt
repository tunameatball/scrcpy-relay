package io.github.tunameatball.scrcpyrelay.ime

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.util.Log
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/**
 * 중계기가 adb `localabstract:rv-ime` 로 붙는 소켓. 연결은 하나만: 새 연결이 오면 옛 것을 닫는다.
 * 상대 uid 가 root(0)·shell(2000)이 아니면 바로 끊는다(Chrome DevTools 소켓과 같은 규칙). 권한 없이 abstract 소켓만 쓴다.
 * 중계기가 도전값([Wire.T_AUTH])을 보내면 [ImeAuth] 로 답한다(중계기가 "붙은 것이 우리 입력기인가" 를 본다).
 * [onEdit] 는 읽는 스레드에서 부른다(받는 쪽이 메인 스레드로 넘긴다).
 */
class ImeLink(
    private val version: String,
    private val versionCode: Long,
    private val onEdit: (ByteArray) -> Unit,
    private val onConnected: () -> Unit,
) {
    @Volatile private var server: LocalServerSocket? = null
    @Volatile private var current: LocalSocket? = null
    @Volatile private var out: DataOutputStream? = null
    @Volatile private var stopped = false

    fun start() {
        val s = try {
            LocalServerSocket(SOCKET_NAME)
        } catch (e: IOException) {
            // 같은 이름을 이미 누가 쓴다(예전 프로세스가 아직 남음·이름 선점). 기록만 하고 다시 시도하지 않는다.
            Log.w(TAG, "listen_fail name=$SOCKET_NAME err=${e.javaClass.simpleName}")
            return
        }
        server = s
        Log.i(TAG, "listen name=$SOCKET_NAME")
        Thread({ acceptLoop(s) }, "rv-ime-accept").apply { isDaemon = true; start() }
    }

    fun stop() {
        stopped = true
        runCatching { current?.close() }
        // LocalServerSocket.close 는 막힌 accept 를 깨우지 못할 수 있다: 스레드는 데몬이라 프로세스와 함께 끝난다.
        runCatching { server?.close() }
    }

    private fun acceptLoop(s: LocalServerSocket) {
        while (!stopped) {
            val c = try { s.accept() } catch (e: IOException) { if (!stopped) Log.w(TAG, "accept_fail err=${e.javaClass.simpleName}"); return }
            val uid = runCatching { c.peerCredentials.uid }.getOrDefault(-1)
            if (uid != 0 && uid != 2000) {
                Log.w(TAG, "peer_reject uid=$uid")
                runCatching { c.close() }
                continue
            }
            current?.let { old -> Log.i(TAG, "replace_old"); runCatching { old.close() } }
            current = c
            Thread({ serve(c, uid) }, "rv-ime-conn").apply { isDaemon = true; start() }
        }
    }

    private fun serve(c: LocalSocket, uid: Int) {
        val t0 = System.currentTimeMillis()
        var edits = 0
        try {
            val o = DataOutputStream(BufferedOutputStream(c.outputStream))
            synchronized(this) { out = o; Wire.writeFrame(o, Wire.T_HELLO, "v=2 app=$version vc=$versionCode".toByteArray()) }
            Log.i(TAG, "peer_ok uid=$uid")
            onConnected()
            val input = DataInputStream(BufferedInputStream(c.inputStream))
            while (!stopped) {
                val (type, p) = Wire.readFrame(input)
                when (type) {
                    Wire.T_EDIT -> { edits++; onEdit(p) }
                    Wire.T_PING -> send(Wire.T_PONG, p)
                    Wire.T_AUTH -> send(Wire.T_AUTH_MAC, authReply(p, android.os.SystemClock.elapsedRealtime()))
                    else -> Log.w(TAG, "unknown_frame type=$type len=${p.size}")
                }
            }
        } catch (e: IOException) {
            // 끊김(중계기 재시작·adb 끊김): 다음 연결을 기다린다.
        } finally {
            runCatching { c.close() }
            if (current === c) { current = null; synchronized(this) { out = null } }
            Log.i(TAG, "peer_closed secs=${(System.currentTimeMillis() - t0) / 1000} edits=$edits")
        }
    }

    /** IME → 중계기(STATE 등). 붙어 있지 않으면 버린다. */
    fun send(type: Int, p: ByteArray) {
        synchronized(this) {
            val o = out ?: return
            try { Wire.writeFrame(o, type, p) } catch (_: IOException) { out = null }
        }
    }

    companion object {
        /** 도전값의 답(없으면 빈 답). 값은 남기지 않는다. no_nonce 면 중계기가 이 연결을 거절한다(nonce 가 오지 않았거나 낡았다). */
        fun authReply(challenge: ByteArray, nowMs: Long): ByteArray {
            val mac = ImeAuth.answer(challenge, nowMs)
            Log.i(TAG, "auth ${if (mac != null) "answer" else "no_nonce"}")
            return mac ?: ByteArray(0)
        }

        const val SOCKET_NAME = "rv-ime"
        private const val TAG = "RV.Ime"
    }
}
