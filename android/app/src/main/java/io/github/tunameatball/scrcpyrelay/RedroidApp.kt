package io.github.tunameatball.scrcpyrelay

import io.github.tunameatball.scrcpyrelay.connect.EndpointPrefs
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.Application
import io.github.tunameatball.scrcpyrelay.log.AppLog
import io.github.tunameatball.scrcpyrelay.log.LogSync
import io.github.tunameatball.scrcpyrelay.log.UploadPlan
import java.time.Instant
import java.time.ZoneId

class RedroidApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // 앱 전체가 앞에 있는지(0.2.2): 보이는 화면 수를 센다(내장 터널 앞·뒤, 주 스레드 감시).
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(a: android.app.Activity) {
                val wasBg = !foreground.inForeground
                foreground.onStart()
                if (wasBg) io.github.tunameatball.scrcpyrelay.vpn.VpnPath.lifecycle(io.github.tunameatball.scrcpyrelay.vpn.tunnel.TunnelLifecycle.Event.FOREGROUND)
                // 주 스레드 막힘 감시는 앱이 앞에 있을 때만 돈다.
                if (wasBg) io.github.tunameatball.scrcpyrelay.log.MainWatch.start()
            }
            override fun onActivityStopped(a: android.app.Activity) {
                foreground.onStop()
                // 홈·앱 전환(앱 전체가 뒤로): 내장 터널을 60초 뒤 끈다(보는 중은 둔다, 0.3.0). 뒤로 끝은 exitCleanup 이 바로 끈다.
                if (!foreground.inForeground && !a.isFinishing) io.github.tunameatball.scrcpyrelay.vpn.VpnPath.lifecycle(io.github.tunameatball.scrcpyrelay.vpn.tunnel.TunnelLifecycle.Event.BACKGROUND)
                if (!foreground.inForeground) io.github.tunameatball.scrcpyrelay.log.MainWatch.stop()
            }
            override fun onActivityCreated(a: android.app.Activity, b: android.os.Bundle?) {}
            override fun onActivityResumed(a: android.app.Activity) {}
            override fun onActivityPaused(a: android.app.Activity) {}
            override fun onActivitySaveInstanceState(a: android.app.Activity, b: android.os.Bundle) {}
            override fun onActivityDestroyed(a: android.app.Activity) {}
        })
        val prefs = getSharedPreferences("main", MODE_PRIVATE)
        AppLog.init(this, segmentKb = prefs.getInt(KEY_DEBUG_SEGMENT_KB, 0))
        // VPN 자동 켜기(1.0.2): 처음 한 번 기본값(늘 끔, 사용자가 설정에서 켠다).
        runCatching { io.github.tunameatball.scrcpyrelay.vpn.VpnAuto.migrateOnce(this) }.onFailure { AppLog.caught("vpn_auto_default", it) }
        // IP 가리기에서 사용자가 넣은 서버 주소는 남긴다.
        // 앱이 처음 뜰 때 옛 칸(0.5.x 서버(adb)·중계기)을 옮긴다(0.6.0). 옮겼으면 그 줄을 남긴다.
        // 이름 풀기(1.0.7): 풀린 주소는 저장해 다음에 기다리지 않고 쓴다. 뒤에서 푼 결과가 바뀌거나 실패하면 Dns 한 줄.
        io.github.tunameatball.scrcpyrelay.connect.HostResolver.store = object : io.github.tunameatball.scrcpyrelay.connect.HostResolver.Store {
            override fun get(host: String) = prefs.getString("dns_$host", null)?.split('@')?.takeIf { it.size == 2 }
                ?.let { (ip, at) -> at.toLongOrNull()?.let { ip to it } }
            override fun put(host: String, ip: String, at: Long) { prefs.edit().putString("dns_$host", "$ip@$at").apply() }
        }
        io.github.tunameatball.scrcpyrelay.connect.HostResolver.log = { AppLog.i("Dns", it) }
        val ep = EndpointPrefs.load(prefs)
        AppLog.setServerHost(ep.host)
        // 앱 소리 크기(1.0.8): 기억한 값으로 시작한다(보기 화면 시트가 바꾼다).
        io.github.tunameatball.scrcpyrelay.audio.AppGain.current = io.github.tunameatball.scrcpyrelay.audio.AppGain.load(prefs)
        // 앱이 뜨자마자 뒤에서 한 번 풀어 둔다: [연결] 을 누를 때는 캐시가 있게.
        io.github.tunameatball.scrcpyrelay.connect.HostResolver.refresh(ep.host)
        LogSync.init(this)
        // 보기 화면 전에도 로그를 올릴 곳: 저장한 중계기 주소 + 이름 풀기 캐시(기다리지 않음) + 기기 접두. 이름을 못 풀었으면 null.
        val appCtx = applicationContext
        LogSync.defaultTarget = {
            val e = EndpointPrefs.load(appCtx.getSharedPreferences("main", MODE_PRIVATE))
            io.github.tunameatball.scrcpyrelay.connect.HostResolver.cached(e.host).ip?.let { ip ->
                LogSync.Target(ip, e.port, io.github.tunameatball.scrcpyrelay.scrcpy.ScrcpyServer.prefixHex(devicePrefix(appCtx)), version(appCtx).let { "${it.first} (${it.second})" })
            }
        }
        // 이 기기의 FLAC·Opus 디코더(0.6.0 소리 선택지). 한 번만.
        io.github.tunameatball.scrcpyrelay.log.Bg.thread("codec-list") { AppLog.i("Audio", "codecs ${io.github.tunameatball.scrcpyrelay.audio.AudioPlayer.decoderNames()}") }
        io.github.tunameatball.scrcpyrelay.vpn.tunnel.TunnelKeeper.init(this)
        io.github.tunameatball.scrcpyrelay.relay.ImeRemote.init(this)
        io.github.tunameatball.scrcpyrelay.log.LogcatTap.start()

        // 충돌: 부르는 스레드에서 바로 한 줄 쓰고 원래 처리기로 넘긴다.
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            AppLog.crashSync(thread, e)
            previous?.uncaughtException(thread, e)
        }

        val (vName, vCode) = version(this)
        val segKb = prefs.getInt(KEY_DEBUG_SEGMENT_KB, 0)
        AppLog.i("App", "start version=$vName code=$vCode sdk=${android.os.Build.VERSION.SDK_INT}" + if (segKb > 0) " debug_segment_kb=$segKb" else "")
        LogSync.reportInterruptedOnStart(this)
        io.github.tunameatball.scrcpyrelay.log.VpnWatch.logState(this, "app_start")
        io.github.tunameatball.scrcpyrelay.log.VpnWatch.start(this)
        logExitReasons()
    }

    /** 지난 프로세스가 어떻게 끝났는지(API 30+, 권한 없음). 이미 남긴 것보다 새것만. */
    private fun logExitReasons() {
        val prefs = getSharedPreferences("main", MODE_PRIVATE)
        val last = prefs.getLong(KEY_LAST_EXIT_TS, 0)
        val exits = runCatching {
            getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(packageName, 0, 5)
        }.getOrElse {
            AppLog.w("Exit", "unavailable err=${it.javaClass.simpleName}")
            return
        }
        val fresh = UploadPlan.newExits(exits, last) { it.timestamp }
        for (e in fresh) {
            AppLog.i("Exit", "reason=${reasonName(e.reason)} desc=${AppLog.q(e.description)} at=${iso(e.timestamp)} " +
                "importance=${e.importance} pss_kb=${e.pss} rss_kb=${e.rss} status=${e.status}")
            // ANR 이면 주 스레드 스택 머리를 함께. 네이티브 충돌의 trace 는 tombstone protobuf 라 글로 읽지 않는다(trace=protobuf 만).
            if (e.reason == ApplicationExitInfo.REASON_ANR) {
                val at = e.timestamp
                io.github.tunameatball.scrcpyrelay.log.Bg.thread("exit-trace") {
                    val head = e.traceInputStream?.use { io.github.tunameatball.scrcpyrelay.log.AnrTrace.mainHead(it) }
                    AppLog.i("Exit", "trace reason=anr at=${iso(at)} lines=${head?.second ?: 0} main=${AppLog.q(head?.first ?: "-")}")
                }
            } else if (e.reason == ApplicationExitInfo.REASON_CRASH_NATIVE) {
                AppLog.i("Exit", "trace reason=crash_native at=${iso(e.timestamp)} trace=${if (runCatching { e.traceInputStream?.use { true } ?: false }.getOrDefault(false)) "protobuf" else "-"}")
            }
        }
        fresh.maxOfOrNull { it.timestamp }?.let { prefs.edit().putLong(KEY_LAST_EXIT_TS, it).apply() }
    }

    private fun reasonName(r: Int) = when (r) {
        ApplicationExitInfo.REASON_CRASH -> "crash"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "crash_native"
        ApplicationExitInfo.REASON_ANR -> "anr"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "low_memory"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "user_requested"
        ApplicationExitInfo.REASON_USER_STOPPED -> "user_stopped"
        ApplicationExitInfo.REASON_SIGNALED -> "signaled"
        ApplicationExitInfo.REASON_EXIT_SELF -> "exit_self"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "init_failure"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "permission_change"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "excessive_resource"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "dependency_died"
        ApplicationExitInfo.REASON_OTHER -> "other"
        14 -> "freezer" // REASON_FREEZER (API 33)
        15 -> "package_state_change" // REASON_PACKAGE_STATE_CHANGE (API 33)
        16 -> "package_updated" // REASON_PACKAGE_UPDATED (API 33)
        else -> "unknown($r)"
    }

    /** 메모리가 모자라다는 시스템 알림: 받은 단계와 그때의 우리 힙. */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        val rt = Runtime.getRuntime()
        AppLog.i("Mem", "trim level=$level heap_used_mb=${(rt.totalMemory() - rt.freeMemory()) / 1048576} native_mb=${android.os.Debug.getNativeHeapAllocatedSize() / 1048576} " +
            "fg=${foreground.inForeground}")
    }

    private fun iso(ms: Long) = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toOffsetDateTime().toString()

    companion object {
        /** 앱 전체 앞·뒤(0.2.2). */
        val foreground = AppForeground()
        /** 시험용 조각 크기(KB). 화면에는 없고 adb 로만 바꾼다(0 = 기본 5MB). */
        const val KEY_DEBUG_SEGMENT_KB = "debug_segment_kb"
        private const val KEY_LAST_EXIT_TS = "last_exit_ts_logged"

        /** 이 기기의 scid 접두(ANDROID_ID 에서, 로그 폴더 이름). 보기 화면과 로그 올리기가 같은 값을 쓴다. */
        fun devicePrefix(ctx: android.content.Context): Int = io.github.tunameatball.scrcpyrelay.scrcpy.ScrcpyServer.devicePrefix(
            android.provider.Settings.Secure.getString(ctx.contentResolver, android.provider.Settings.Secure.ANDROID_ID) ?: "unknown")

        fun version(app: android.content.Context): Pair<String, Long> {
            val info = app.packageManager.getPackageInfo(app.packageName, 0)
            return (info.versionName ?: "?") to info.longVersionCode
        }
    }
}
