package io.github.tunameatball.scrcpyrelay.log

import io.github.tunameatball.scrcpyrelay.quietly
import android.content.Context
import android.util.Log
import java.io.File
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 앱 로그 파일(filesDir/logs/: active.log + 닫힌 조각 seg-<seq>-<시각>.log 최대 4개, 조각 5MB). 연결되면 LogSync 가 Redroid 에 자동으로 올리고
 * 서버 쪽에서 읽는다.
 * 한 줄 = `ISO 시각(ms) 태그 key=value …`. 쓰기는 백그라운드 스레드 하나에서만 한다(메인·디코드 스레드를 막지 않는다). 줄마다 flush.
 * 터치 좌표·입력 내용·SSID/BSSID·IP·위치는 남기지 않는다. IP 는 쓰기 직전에 [LogRedact] 로 한 번 더 가린다(서버 주소·1.1.1.1 만 남긴다).
 */
object AppLog {
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "app-log").apply { isDaemon = true } }
    private val time = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX")
    @Volatile private var log: SegmentLog? = null

    /**
     * [segmentKb] 가 0 보다 크면 조각 크기를 그만큼으로(시험용 — prefs `debug_segment_kb` 를 adb 로만 바꾼다, 화면에는 없다).
     */
    fun init(context: Context, segmentKb: Int = 0) {
        if (log != null) return
        // 지난 프로세스가 잰 시계 차: Header 의 last_clock_offset_ms 가 늘 `-` 이던 것을 채운다. 나이는 last_clock_age_s.
        context.getSharedPreferences("main", Context.MODE_PRIVATE).let { p ->
            clockPrefs = p
            if (lastClockOffsetMs == null && p.contains(KEY_CLOCK_OFFSET)) {
                lastClockOffsetMs = p.getLong(KEY_CLOCK_OFFSET, 0)
                lastClockAtMs = p.getLong(KEY_CLOCK_AT, 0)
            }
        }
        val dir = File(context.filesDir, "logs")
        // 0.1.8 개발판의 viewer-N.log 는 쓰지 않는다.
        dir.listFiles()?.filter { it.name.matches(Regex("""viewer-\d\.log""")) }?.forEach { it.delete() }
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val app = "${info.versionName} code=${info.longVersionCode}"
        log = SegmentLog(dir).apply {
            if (segmentKb > 0) maxBytes = segmentKb * 1024L
            onSegmentClosed = { seq, f -> segmentClosedListener?.invoke(seq, f) }
            header = {
                val tz = java.util.TimeZone.getDefault()
                "${now()} Header app=$app device=${q(android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL)} " +
                    "android=${android.os.Build.VERSION.RELEASE} sdk=${android.os.Build.VERSION.SDK_INT} tz=${tz.id} " +
                    "utc_offset=${java.time.ZonedDateTime.now().offset} boot_elapsed_ms=${android.os.SystemClock.elapsedRealtime()} " +
                    "last_clock_offset_ms=${lastClockOffsetMs ?: "-"} last_clock_age_s=${lastClockAtMs.takeIf { it > 0 }?.let { (System.currentTimeMillis() - it) / 1000 } ?: "-"}"
            }
        }
        // 판이 바뀐 첫 시작이면 Header 를 다시 쓴다(조각 가운데를 읽어도 판 바뀜이 보이게).
        val prefs = context.getSharedPreferences("main", Context.MODE_PRIVATE)
        val before = prefs.getLong(KEY_LAST_VERSION_CODE, -1L)
        if (before != info.longVersionCode) {
            val l = log!!
            val from = prefs.getString(KEY_LAST_VERSION_NAME, null)
            executor.execute { quietly { l.appendHeader(" reason=version_change from=${if (before < 0) "-" else "${from ?: "?"} code=$before"}") } }
            prefs.edit().putLong(KEY_LAST_VERSION_CODE, info.longVersionCode).putString(KEY_LAST_VERSION_NAME, info.versionName).apply()
        }
    }

    private const val KEY_LAST_VERSION_CODE = "log_last_version_code"
    private const val KEY_LAST_VERSION_NAME = "log_last_version_name"

    /** 마지막으로 잰 Redroid 시계 차(ms, Clock 줄). Header 에 넣는다. 프로세스가 바뀌어도 남게 prefs 에 둔다. */
    @Volatile var lastClockOffsetMs: Long? = null
        private set
    /** [lastClockOffsetMs] 를 잰 벽시계 ms(0 이면 모름). */
    @Volatile private var lastClockAtMs = 0L
    @Volatile private var clockPrefs: android.content.SharedPreferences? = null
    private const val KEY_CLOCK_OFFSET = "log_last_clock_offset_ms"
    private const val KEY_CLOCK_AT = "log_last_clock_at_ms"

    /** Clock 줄을 남길 때(60초마다) 값을 기억한다. */
    fun rememberClockOffset(offsetMs: Long) {
        lastClockOffsetMs = offsetMs
        lastClockAtMs = System.currentTimeMillis()
        clockPrefs?.edit()?.putLong(KEY_CLOCK_OFFSET, offsetMs)?.putLong(KEY_CLOCK_AT, lastClockAtMs)?.apply()
    }

    /** 잡은 예외 하나: 어디서·무엇·스택(\n 이스케이프). Session error 와 같은 꼴. */
    fun caught(where: String, t: Throwable) = e("Caught", "where=${q(where)}", t)

    /** 조각이 닫혔을 때(LogSync 가 듣는다). 로그 쓰기 스레드에서 불린다. */
    @Volatile var segmentClosedListener: ((Long, File) -> Unit)? = null

    fun segmentLog(): SegmentLog? = log

    /** 로그 줄과 같은 꼴의 지금 시각(ISO, ms, 오프셋). 서버의 marks.log 도 이 꼴로 시작한다. */
    fun now(): String = ZonedDateTime.now().format(time)

    /** 충돌: 부르는 스레드에서 바로 쓰고 flush 한다(프로세스가 곧 죽으므로 줄 세우기를 거치지 않는다). */
    fun crashSync(thread: Thread, t: Throwable) {
        val stack = t.stackTraceToString().lineSequence().take(20).joinToString("\\n")
        val line = LogRedact.redact("${ZonedDateTime.now().format(time)} Crash thread=${q(thread.name)} err=${t.javaClass.name} msg=${q(t.message)} stack=${q(stack)}", keepHosts)
        quietly { log?.append(line) }
        Log.e(LOGCAT_PREFIX + "Crash", line)
    }

    /**
     * logcat 에 쓰는 이 앱 태그의 머리(0.1.16). LogcatTap 이 이 머리로 시작하는 줄을 통째로 뺀다 — 전엔 태그 목록에 없는
     * Connect 등의 예외 스택이 `Logcat line=` 으로 30줄씩 되돌아 들어왔다. 앱 로그 파일의 태그는 그대로(머리 없음).
     */
    const val LOGCAT_PREFIX = "RV."

    /** 한 줄 남긴다(logcat 에도). [fields] 는 `key=value …`. */
    fun i(tag: String, fields: String) {
        Log.i(LOGCAT_PREFIX + tag, fields)
        write(tag, fields)
    }

    fun w(tag: String, fields: String) {
        Log.w(LOGCAT_PREFIX + tag, fields)
        write(tag, fields)
    }

    /** 예외: 메시지와 스택 앞 20줄. [tail] 은 stack= 뒤에 붙일 칸(칸은 끝에만 더한다). */
    fun e(tag: String, fields: String, t: Throwable, tail: String = "") {
        Log.w(LOGCAT_PREFIX + tag, fields + tail, t)
        val stack = t.stackTraceToString().lineSequence().take(20).joinToString("\\n")
        write(tag, "$fields err=${t.javaClass.simpleName} msg=${q(t.message)} stack=${q(stack)}$tail")
    }

    /** 지금까지 넣은 줄이 다 쓰일 때까지 기다린다(올리기 전에). */
    fun flush(timeoutMs: Long = 2_000) {
        quietly { executor.submit { }.get(timeoutMs, TimeUnit.MILLISECONDS) }
    }

    private fun write(tag: String, fields: String) {
        val l = log ?: return
        val line = "${ZonedDateTime.now().format(time)} $tag $fields"
        // IP 가리기는 쓰기 스레드에서(부르는 쪽을 늦추지 않는다).
        executor.execute { quietly { l.append(LogRedact.redact(line, keepHosts)) } }
    }

    /** IP 가리기에서 남길 주소: 사용자가 넣은 서버 주소(연결 화면이 바꾼다)와 빌드 때 정한 FALLBACK_IP. */
    @Volatile var keepHosts: Set<String> = setOfNotNull(io.github.tunameatball.scrcpyrelay.connect.Endpoints.FALLBACK_IP.ifEmpty { null })

    fun setServerHost(host: String) {
        // 이름이면(1.0.7) 그 이름이 풀린 주소도 남긴다(기다리지 않는 캐시 값).
        val ip = io.github.tunameatball.scrcpyrelay.connect.HostResolver.cached(host).ip
        keepHosts = setOfNotNull(io.github.tunameatball.scrcpyrelay.connect.Endpoints.FALLBACK_IP.ifEmpty { null }, host, ip)
    }

    /** 값에 빈칸이 있으면 따옴표로 묶는다. */
    fun q(v: Any?): String {
        val s = v?.toString() ?: "-"
        return if (s.any { it.isWhitespace() || it == '"' || it == '=' }) "\"" + s.replace("\"", "'").replace("\n", "\\n") + "\"" else s
    }
}
