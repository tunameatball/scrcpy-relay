package io.github.tunameatball.scrcpyrelay.log

import io.github.tunameatball.scrcpyrelay.quietly
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import io.github.tunameatball.scrcpyrelay.relay.RelayLog
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.zip.GZIPOutputStream

/**
 * 진단 로그 올리기(0.1.9, 선택). Redroid `/data/local/tmp/viewer-logs/<기기 접두>/` 에만 쓰고, 거기서 아무것도 지우지 않는다.
 * - 설정 "진단 로그를 중계기로 보내기"([KEY_ENABLED], 기본 끔)가 켜져 있을 때만 돈다. 꺼져 있으면 중계기에 연결을 열지 않고
 *   올리기·시계 확인·표시 남기기를 하지 않는다([busy] 도 늘 false). 폰 안의 로그 파일(AppLog·SegmentLog)은 그대로 쓴다.
 * - 중계기가 LOG_UPLOAD 를 꺼 두었으면 LOG_* 를 ERR "log upload disabled" 로 거절한다: 한 줄 남기고 이번 보기가 끝날 때까지
 *   다시 묻지 않는다([relayUploadOff], 다음 연결이나 설정을 바꾸면 다시 해 본다).
 * - 연결 30초 뒤(0.1.26, 시작 화면과 대역을 다투지 않게): lastUploadedSeq 보다 큰 닫힌 조각을 오래된 것부터, 그다음 active.log, 그다음 meta.txt.
 * - active.log 는 지난번 뒤 새 줄만 gzip 멤버 하나로 서버 active.log.gz 끝에 이어 붙인다(0.1.26). 서버 크기가 기대와 다르거나 이어 붙이기가
 *   실패하면, 또 처음·회전 뒤면 전체를 올린다. 새 줄이 없으면 건너뛴다. 연결 직후·주기 올리기는 마지막 active 올리기 30초 안이면 미룬다.
 * - 연결 중: 조각이 닫히면 바로 올린다. 60초마다 중계기 시계(LOG_INFO serverMs)와 왕복 시간을 남긴다.
 * - 쓰기(0.6.0 부터 중계기 틀, protocol/PROTOCOL.md "로그 올리기"): `<이름>.part` 에 올린 뒤 LOG_COMMIT — 최종 이름의 파일은 언제나 완전하다.
 * - 영상 세션과 따로 중계기 TCP 연결 하나를 낮은 우선순위 스레드 하나에서 쓴다(영상에 영향 없게). 앱은 adb 를 쓰지 않는다.
 * - 진행 중 표시 uploadInflight("seq,시작 ms")를 올리기 직전에 쓰고 성공·중단 때 지운다. 앱 시작 때 남아 있으면 강제 종료·충돌로 끊긴 것.
 */
object LogSync {
    const val REMOTE_ROOT = "/data/local/tmp/viewer-logs"
    /** 설정: 진단 로그를 중계기로 보내기(기본 끔). */
    const val KEY_ENABLED = "log_upload"
    /** 중계기가 LOG_UPLOAD 를 꺼 두었을 때의 ERR 내용(relay server.go). */
    private const val RELAY_DISABLED = "log upload disabled"
    private const val KEY_LAST = "log_last_uploaded_seq"
    private const val KEY_INFLIGHT = "log_upload_inflight"
    /** 서버 active.log.gz 에 올린 데까지(UploadPlan.ActiveState). */
    private const val KEY_ACTIVE = "log_active_state"
    /** 연결 뒤 첫 올리기까지(첫 화면·LTE 대역을 비켜서). */
    private const val CONNECT_DELAY_MS = 30_000L
    @Volatile private var lastActiveUploadMs = 0L
    private const val CLOCK_MS = 60_000L
    private const val PERIODIC_MS = 10 * 60_000L
    const val KEY_DEBUG_PERIODIC_S = "debug_periodic_s"

    /** [host]:[port] 는 중계기. [prefixHex] 는 기기 접두 16진 4자리(폴더 이름). */
    data class Target(val host: String, val port: Int, val prefixHex: String, val version: String) {
        val prefix: Int get() = prefixHex.toInt(16)
    }

    private lateinit var app: Context
    private lateinit var handler: Handler
    @Volatile private var target: Target? = null
    @Volatile private var connected = false
    /** 중계기 로그 연결(log-sync 스레드에서만, [ReusedConn.abort] 만 다른 스레드). 쉰 연결은 새로, 이어 쓴 연결이 끊겼으면 한 번 더(0.6.3). */
    private val conns = ReusedConn(
        open = { val t = currentTarget() ?: throw java.io.IOException("no target"); RelayLog.open(t.host, t.port) },
        nowMs = SystemClock::elapsedRealtime,
    )
    /** 다시 해 볼 만한 실패: 중계기 ERR(거절)·취소가 아닌 IOException. */
    private val retryable: (java.io.IOException) -> Boolean = { it !is RelayLog.Refused && it !is java.io.InterruptedIOException }

    @Volatile private var running = false
    /** 요청했지만 아직 시작하지 않은 올리기 수. 요청하자마자 busy 가 되게(대기 화면이 놓치지 않게). */
    private val queued = java.util.concurrent.atomic.AtomicInteger(0)

    /** 올리는 중이거나 올릴 차례를 기다리는 중. */
    val busy: Boolean get() = running || queued.get() > 0
    @Volatile var sentBytes = 0L
        private set
    @Volatile var totalBytes = 0L
        private set
    @Volatile private var cancelReason: String? = null

    /** 설정이 켜져 있나(기본 끔). 화면들이 [로그 보내기]·끊기 대기를 보일지 정할 때도 쓴다. */
    fun isEnabled(ctx: Context): Boolean = ctx.getSharedPreferences("main", Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    /** 설정 화면의 스위치. 끄면 하던 올리기를 멈추고 연결을 닫는다. 켜면 다음 올리기부터 지금 상태(UploadPlan)에서 이어 간다. */
    fun setEnabled(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences("main", Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, on).apply()
        AppLog.i("Config", "log_upload_changed to=${if (on) "on" else "off"} where=settings")
        relayUploadOff = false
        if (!on) {
            pendingConnectFail = false
            cancel("setting_off")
            if (::handler.isInitialized) handler.post { if (!running) closeConn() }
        }
    }

    /** 중계기가 이번 보기 동안 로그를 받지 않는다(ERR "log upload disabled"). 설정 화면이 알림 문구를 고를 때도 본다. */
    @Volatile var relayUploadOff = false
        private set

    /** 지금 중계기에 무엇이든 보내도 되나: 설정이 켜져 있고 중계기가 거절하지 않았다. */
    private fun on(): Boolean = ::app.isInitialized && isEnabled(app) && !relayUploadOff

    /** 중계기 LOG_UPLOAD 꺼짐 거절이면 한 번만 남기고 true(조용한 실패, 다시 하지 않는다). */
    private fun quietRefusal(e: Throwable, why: String): Boolean {
        if (e !is RelayLog.Refused || !e.reason.startsWith(RELAY_DISABLED)) return false
        if (!relayUploadOff) AppLog.w("Upload", "relay_refused why=$why reason=log_upload_disabled will_retry=next_connect")
        relayUploadOff = true
        return true
    }

    fun init(context: Context) {
        if (::handler.isInitialized) return
        app = context.applicationContext
        val t = HandlerThread("log-sync", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
        handler = Handler(t.looper)
        AppLog.segmentClosedListener = { _, _ -> if (connected) requestSync("segment_closed") }
    }

    private fun prefs() = app.getSharedPreferences("main", Context.MODE_PRIVATE)

    /** 영상 화면이 열릴 때(연결 전에도) 올릴 곳을 정한다. */
    fun setTarget(t: Target) {
        target = t
    }

    /**
     * 보기 화면이 아직 정하지 않았을 때의 올릴 곳: 앱이 시작할 때 RedroidApp 이 건다(저장한 중계기 주소 + 이름 풀기 캐시 IP + 기기 접두).
     * 설정 화면의 "로그 보내기"·첫 화면 연결 실패 뒤 올리기가 보기 화면 전에도 되게. 부를 때마다 계산한다(이름 풀기 결과가 바뀔 수 있다).
     */
    @Volatile var defaultTarget: (() -> Target?)? = null

    /** 보기 화면이 정한 곳, 없으면 [defaultTarget]. 둘 다 없으면 null(이름을 아직 못 풀었다 등). */
    private fun currentTarget(): Target? = target ?: runCatching { defaultTarget?.invoke() }.getOrNull()

    /** 첫 화면 연결이 실패해 아직 못 올린 것이 있다: 중계기에 닿는 것을 보면 올린다. */
    @Volatile private var pendingConnectFail = false

    /**
     * 연결이 첫 화면 없이 끝났다: 전에는 다음에 성공할 때까지 폰에만 있었다(그사이 지워진 적도 있다). 중계기가 답한 적이 있으면
     * [delayMs] 뒤 올리고, 아니면(DNS·VPN·닿지 않음) 첫 화면의 중계기 상태가 정상이 될 때([onRelayOk]) 올린다.
     */
    fun onConnectFail(relayReached: Boolean, delayMs: Long = 0) {
        if (!on()) return
        if (relayReached) { requestSync("connect_fail", delayMs); return }
        if (!pendingConnectFail) AppLog.i("Upload", "wait why=connect_fail until=relay_ok")
        pendingConnectFail = true
    }

    /** 첫 화면의 중계기 상태가 정상(HEALTH 답)이다: 미뤄 둔 연결 실패 로그를 올린다. */
    fun onRelayOk() {
        if (!pendingConnectFail) return
        pendingConnectFail = false
        requestSync("connect_fail")
    }

    /** 영상이 붙은 직후. 올릴 것을 올리고 시계 확인을 시작한다. */
    fun onConnected() {
        connected = true
        pendingConnectFail = false // 연결 30초 뒤 올리기가 함께 올린다
        relayUploadOff = false // 새 보기: 중계기가 거절했던 것을 한 번 다시 해 본다
        if (!on()) return // 설정이 꺼져 있으면 시계 확인·올리기를 걸지 않는다
        handler.removeCallbacks(connectSync)
        handler.postDelayed(connectSync, CONNECT_DELAY_MS)
        handler.removeCallbacks(clockTick)
        handler.post(clockTick)
        handler.removeCallbacks(periodicTick)
        handler.postDelayed(periodicTick, periodicMs())
    }

    /**
     * 올리기 한 번을 줄 세운다. why: connect / segment_closed / user_report / disconnect / background / periodic.
     * 연결이 끊긴 뒤(끊을 때·백그라운드)에도 올릴 곳(target)이 있으면 올린다.
     */
    fun requestSync(why: String, delayMs: Long = 0) {
        if (!on()) return // 꺼져 있으면 줄 세우지도 않는다(busy 가 서지 않게)
        // 대기 화면이 지난 올리기의 숫자를 보이지 않게.
        if (!running) { sentBytes = 0; totalBytes = 0 }
        queued.incrementAndGet()
        handler.postDelayed({
            queued.decrementAndGet()
            runSync(why)
        }, delayMs)
    }

    private val connectSync = Runnable { if (connected) runSync("connect") }

    /**
     * 중계기 왕복 표본(조작 연결의 1초 PING→PONG, 0.6.0 — 전엔 adb echo). Stats 가 5초마다 꺼낸다(rtt_ms 칸 이름 그대로).
     * 영상 지터와 순수 네트워크 왕복을 가르려고.
     */
    val rtt = io.github.tunameatball.scrcpyrelay.stats.RttWindow()

    /** 연결 중 10분마다 active.log 스냅숏(시험용 prefs debug_periodic_s 로 줄일 수 있다, adb 로만). */
    private fun periodicMs(): Long {
        val s = prefs().getInt(KEY_DEBUG_PERIODIC_S, 0)
        return if (s > 0) s * 1000L else PERIODIC_MS
    }

    private val periodicTick = object : Runnable {
        override fun run() {
            if (!connected || !on()) return
            runSync("periodic")
            handler.postDelayed(this, periodicMs())
        }
    }

    /** 영상 화면이 닫힐 때. 하던 올리기는 마저 한다(끊기 대기 화면이 기다린다). */
    fun onDisconnected() {
        connected = false
        handler.removeCallbacks(clockTick)
        handler.removeCallbacks(periodicTick)
        handler.removeCallbacks(connectSync)
        handler.post { if (!busy) closeConn() }
    }

    /** 메뉴 "로그 전송"(0.1.20 까지 "지금 이상함"): 표시 한 줄을 marks.log 에 덧붙이고 곧바로 올리기를 한 번 한다. */
    fun mark(line: String, onDone: (Boolean) -> Unit) {
        // 설정이 꺼져 있으면 중계기에 아무것도 보내지 않는다(화면은 이 단추를 숨긴다).
        if (!::app.isInitialized || !isEnabled(app)) { onDone(false); return }
        handler.post {
            relayUploadOff = false // 사용자가 누른 것: 한 번은 다시 묻는다
            val ok = runCatching {
                val t = currentTarget() ?: error("올릴 곳이 없어요")
                conns.use(retryable) { it.mark(t.prefix, line) }
                true
            }.onFailure { if (!quietRefusal(it, "mark")) AppLog.e("Upload", "mark_fail", it) }.getOrDefault(false)
            runSync("user_report")
            onDone(ok)
        }
    }

    /**
     * 앱을 끝낸다(첫 화면 뒤로, 0.2.1): 올리는 중이면 최대 [waitMs] 기다린 뒤, 세션 밖 중계기 연결을 닫는다. 부르는 스레드에서 막힌다(UI 스레드 말고).
     * 0.6.0 부터 adb 를 쓰지 않아 남는 adb 연결은 늘 0 이다(로그 칸 adb_open_n 은 그대로 둔다).
     */
    fun closeForExit(waitMs: Long = 1_000): Int {
        val until = SystemClock.elapsedRealtime() + waitMs
        while (busy && SystemClock.elapsedRealtime() < until) Thread.sleep(20)
        if (busy) cancel("app_exit")
        connected = false
        val done = java.util.concurrent.CountDownLatch(1)
        if (::handler.isInitialized) handler.post { closeConn(); done.countDown() } else done.countDown()
        done.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)
        return 0
    }

    /** [그냥 끊기]: 하던 올리기를 멈춘다. lastUploadedSeq 는 그대로라 다음 연결 때 다시 올린다. */
    fun cancel(reason: String) {
        if (!busy) return
        cancelReason = reason
        // 보내기가 막혀 있을 수 있어 연결을 닫아 깨운다(다른 스레드에서 닫아도 된다).
        conns.abort()
    }

    /** 앱 시작 때: 지난번 올리기가 강제 종료·충돌로 끊겼으면 남긴다(다음 연결 때 다시 올린다). */
    fun reportInterruptedOnStart(context: Context) {
        val p = context.getSharedPreferences("main", Context.MODE_PRIVATE)
        val i = UploadPlan.decodeInflight(p.getString(KEY_INFLIGHT, null)) ?: return
        AppLog.w("Upload", "interrupted seq=${i.seq} started=${iso(i.startedMs)} will_retry=next_connect")
        p.edit().remove(KEY_INFLIGHT).apply()
    }

    private val clockTick = object : Runnable {
        override fun run() {
            // 설정이 꺼졌거나 중계기가 거절했다: 이번 보기에서는 멈춘다(다음 연결 때 다시 건다).
            if (!connected || !on()) return
            val t = currentTarget()
            if (t != null && !running) { // 올리는 중엔 같은 연결을 쓰지 않는다
                // 중계기는 30초 쉰 로그 연결을 닫는다(logup logIdle): 쉰 연결은 새로 열고, 이어 쓴 연결이 끊겼으면 한 번 더 묻는다
                // (0.6.2 시계, 0.6.3 연결을 쓰는 곳 모두 [ReusedConn]).
                runCatching { conns.use(retryable) { probeClock(t, it) } }.onFailure {
                    if (quietRefusal(it, "clock")) Unit
                    else if (it is java.io.IOException) AppLog.w("Clock", "probe_fail err=${it.javaClass.simpleName}")
                    else AppLog.caught("clock_probe", it)
                }
            }
            handler.postDelayed(this, CLOCK_MS)
        }
    }

    private fun probeClock(t: Target, c: RelayLog) {
        val t0 = SystemClock.elapsedRealtime()
        val wall0 = System.currentTimeMillis()
        val remote = c.stat(t.prefix, "meta.txt").serverMs
        val rtt = SystemClock.elapsedRealtime() - t0
        val offset = remote - (wall0 + rtt / 2)
        AppLog.rememberClockOffset(offset)
        // 0.6.0: 시계는 중계기(같은 호스트) 것. adb 왕복 칸은 없어져 `-`, 대신 relay_rtt_ms.
        AppLog.i("Clock", "offset_ms=$offset adb_rtt_ms=- relay_rtt_ms=$rtt remote_ms=$remote")
    }

    /** 지금 연결(쉰 지 오래면 새로). [t] 는 [target] 과 같다(연결은 [target] 으로 연다). */
    @Suppress("UNUSED_PARAMETER")
    private fun client(t: Target): RelayLog = conns.get()

    private fun closeConn() = conns.close()

    /** 올릴 것 하나: 닫힌 조각(seq > 0) 또는 active.log 이어 붙이기·전체. */
    private class Item(val seq: Long, val name: String, val bytes: ByteArray, val action: UploadPlan.ActiveAction? = null, val activeEnd: Long = 0)

    /** 올릴 것을 다 올린다(log-sync 스레드에서). */
    private fun runSync(why: String) {
        if (!on()) return
        val t = currentTarget() ?: run {
            // 올릴 곳을 아직 모른다(저장한 주소가 이름인데 한 번도 못 풀었다 등). 조용히 버리지 않고 남긴다.
            AppLog.w("Upload", "skip why=$why reason=no_target")
            return
        }
        val log = AppLog.segmentLog() ?: return
        running = true
        cancelReason = null
        sentBytes = 0
        totalBytes = 0
        val p = prefs()
        val t0 = System.currentTimeMillis()
        var activeMode = "skip"
        try {
            val plan = UploadPlan.plan(log.segments(), p.getLong(KEY_LAST, 0))
            plan.lost?.let {
                AppLog.w("Upload", "gap seq=${it.first}..${it.last} lost")
                // 폰에서 이미 지워져 다시 올릴 수 없다. 다음부터 같은 빈틈을 또 적지 않게 넘긴다.
                p.edit().putLong(KEY_LAST, it.last).apply()
            }
            // 올릴 것을 미리 gzip 해 전체 크기를 안다(대기 화면의 N/M KB).
            AppLog.flush()
            val items = plan.toUpload.map { Item(it.seq, it.file.name + ".gz", gzip(it.file, 0, it.file.length())) }.toMutableList()
            val key = log.activeKey()
            val state = UploadPlan.decodeActive(p.getString(KEY_ACTIVE, null))
            val action = UploadPlan.activeAction(state, key, log.activeFile().length())
            val deferred = action != UploadPlan.ActiveAction.Skip && UploadPlan.deferActive(why, System.currentTimeMillis(), lastActiveUploadMs)
            if (deferred) activeMode = "deferred"
            else activeItem(log.activeFile(), action)?.let { items += it; activeMode = if (it.action is UploadPlan.ActiveAction.Append) "append" else "full" }
            if (items.isEmpty()) {
                AppLog.i("Upload", "sync_done why=$why sent_bytes=0 items=0 active=$activeMode ms=${System.currentTimeMillis() - t0}")
                return
            }
            totalBytes = items.sumOf { it.bytes.size.toLong() }
            val px = t.prefix
            for (item in items) {
                // 항목마다 살아 있는 연결로(ERR 뒤에는 중계기가 연결을 닫는다). 이어 쓴 연결이 끊겨 있으면 새 연결로 그 항목을 처음부터 한 번 더(0.6.3).
                val sentBefore = sentBytes
                val totalBefore = totalBytes
                conns.use(retryable, onRetry = { e ->
                    AppLog.w("Upload", "retry seq=${seqText(item.seq)} why=stale_conn err=${e.javaClass.simpleName} sent=${sentBytes - sentBefore}")
                    sentBytes = sentBefore; totalBytes = totalBefore
                }) { d -> uploadItem(t, d, why, item, p, key, log.activeFile())?.let { activeMode = it } }
            }
            val meta = buildString {
                appendLine("last_upload=${iso(System.currentTimeMillis())}")
                appendLine("app=${t.version}")
                appendLine("device=${Build.MANUFACTURER} ${Build.MODEL} android=${Build.VERSION.RELEASE} sdk=${Build.VERSION.SDK_INT}")
                appendLine("last_uploaded_seq=${p.getLong(KEY_LAST, 0)}")
                appendLine("prefix=${t.prefixHex}")
            }.toByteArray()
            conns.use(retryable) { pushAtomic(it, px, "meta.txt", meta, count = false) }
            AppLog.i("Upload", "sync_done why=$why sent_bytes=$sentBytes items=${items.size} active=$activeMode ms=${System.currentTimeMillis() - t0}")
        } catch (e: Throwable) {
            val inflight = UploadPlan.decodeInflight(p.getString(KEY_INFLIGHT, null))
            p.edit().remove(KEY_INFLIGHT).apply()
            val reason = cancelReason
            if (quietRefusal(e, why)) {
                // 중계기가 LOG_UPLOAD 를 꺼 두었다: 한 줄만(quietRefusal), 이번 보기에서는 다시 하지 않는다.
            } else if (reason != null) {
                AppLog.w("Upload", "aborted reason=$reason seq=${inflight?.seq ?: "-"} sent=$sentBytes/$totalBytes")
            } else {
                AppLog.e("Upload", "fail seq=${inflight?.seq ?: "-"} sent=$sentBytes/$totalBytes", e)
            }
            closeConn()
        } finally {
            running = false
            cancelReason = null
            if (!connected) closeConn()
        }
    }

    /** 항목 하나를 [d] 로 올린다. active 방식이 바뀌었으면(전체로 다시 등) 그 이름을 낸다. */
    private fun uploadItem(t: Target, d: RelayLog, why: String, item: Item, p: android.content.SharedPreferences, key: String, active: File): String? {
        val started = System.currentTimeMillis()
        val seq = item.seq
        if (seq > 0) p.edit().putString(KEY_INFLIGHT, UploadPlan.encodeInflight(UploadPlan.Inflight(seq, started))).commit()
        val mode = when (item.action) { null -> "seg"; is UploadPlan.ActiveAction.Append -> "append"; else -> "full" }
        AppLog.i("Upload", "start why=$why seq=${seqText(seq)} name=${item.name} mode=$mode bytes=${item.bytes.size}")
        var changed: String? = null
        if (seq > 0) {
            pushAtomic(d, t.prefix, item.name, item.bytes)
            p.edit().putLong(KEY_LAST, seq).remove(KEY_INFLIGHT).commit()
        } else {
            val remote = uploadActive(t, d, t.prefix, item.name, item, active)
            if (remote.second != mode) changed = remote.second
            p.edit().putString(KEY_ACTIVE, UploadPlan.encodeActive(UploadPlan.ActiveState(key, remote.third, remote.first))).commit()
            lastActiveUploadMs = System.currentTimeMillis()
        }
        val ms = (System.currentTimeMillis() - started).coerceAtLeast(1)
        AppLog.i("Upload", "done seq=${seqText(seq)} bytes=${item.bytes.size} ms=$ms kb_per_s=${"%.1f".format(item.bytes.size / 1024.0 / (ms / 1000.0))}")
        return changed
    }

    /** active.log 의 올릴 몫. 이어 붙일 새 줄이 없으면 null. 끝은 마지막 줄바꿈까지(쓰는 중인 반 줄은 다음에). */
    private fun activeItem(f: File, action: UploadPlan.ActiveAction): Item? {
        val from = (action as? UploadPlan.ActiveAction.Append)?.from ?: 0L
        if (action == UploadPlan.ActiveAction.Skip) return null
        val end = from + UploadPlan.completeLines(readRange(f, from, f.length()))
        if (end <= from) return null
        return Item(-1, "active.log.gz", gzip(f, from, end), action, end)
    }

    /**
     * active.log.gz 를 올린다. 이어 붙이기는 `.part` 에 올린 뒤 서버 크기가 기대와 같을 때만 뒤에 붙인다(LOG_COMMIT mode 1). 아니면 전체로.
     * (서버 크기, 실제 방식 append|full|full_fallback, 올린 데까지의 active.log 바이트)를 낸다.
     */
    private fun uploadActive(t: Target, d: RelayLog, prefix: Int, name: String, item: Item, f: File): Triple<Long, String, Long> {
        val a = item.action
        if (a is UploadPlan.ActiveAction.Append) {
            push(d, prefix, name, item.bytes)
            try {
                val info = d.commit(prefix, name, append = true, expect = a.expectRemote)
                return Triple(info.size, "append", item.activeEnd)
            } catch (e: RelayLog.Refused) {
                if (e.mismatchSize == null) throw e
                AppLog.w("Upload", "append_fallback reason=${AppLog.q(e.reason.take(60))} expect=${a.expectRemote}")
            }
            // 중계기는 ERR 를 보낸 뒤 연결을 닫는다(PROTOCOL "로그 올리기"): 전체로 다시 올리기는 새 연결로(에뮬레이터:
            // 같은 연결로 하다 EOFException).
            closeConn()
            val full = gzip(f, 0, item.activeEnd)
            totalBytes += full.size
            pushAtomic(client(t), prefix, name, full)
            return Triple(full.size.toLong(), "full_fallback", item.activeEnd)
        }
        pushAtomic(d, prefix, name, item.bytes)
        return Triple(item.bytes.size.toLong(), "full", item.activeEnd)
    }

    /** `<name>.part` 로 올리고 바꾸기(LOG_COMMIT mode 0). 최종 이름의 파일은 언제나 완전하다. */
    private fun pushAtomic(d: RelayLog, prefix: Int, name: String, bytes: ByteArray, count: Boolean = true) {
        push(d, prefix, name, bytes, count)
        d.commit(prefix, name, append = false)
    }

    /** `<name>.part` 에 조각(512KiB)으로 올린다(보낸 바이트를 센다, 취소되면 멈춘다). */
    private fun push(d: RelayLog, prefix: Int, name: String, bytes: ByteArray, count: Boolean = true) {
        var off = 0
        do {
            if (cancelReason != null) throw java.io.InterruptedIOException("cancelled")
            val n = minOf(RelayLog.MAX_PUT, bytes.size - off)
            d.put(prefix, name, off.toLong(), bytes, off, n)
            off += n
            if (count) sentBytes += n
        } while (off < bytes.size)
    }

    /** 파일의 [from, to) 를 gzip 멤버 하나로. */
    private fun gzip(f: File, from: Long, to: Long): ByteArray = ByteArrayOutputStream().also { bos ->
        GZIPOutputStream(bos).use { z -> if (f.exists() && to > from) z.write(readRange(f, from, to)) }
    }.toByteArray()

    private fun readRange(f: File, from: Long, to: Long): ByteArray {
        if (!f.exists() || to <= from) return ByteArray(0)
        return java.io.RandomAccessFile(f, "r").use { r ->
            val n = (minOf(to, r.length()) - from).coerceAtLeast(0).toInt()
            ByteArray(n).also { r.seek(from); r.readFully(it) }
        }
    }

    private fun seqText(seq: Long) = if (seq > 0) seq.toString() else "active"

    private fun iso(ms: Long) = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toOffsetDateTime().toString()
}
