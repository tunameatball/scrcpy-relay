// scrcpy-relay: 폰 앱·브라우저와 Redroid(또는 adb 로 닿는 안드로이드) scrcpy 서버 사이의 중계기. 규약은 ../protocol/PROTOCOL.md.
//
//	scrcpy-relay              중계기를 띄운다(환경변수로 설정, README "Configuration")
//	scrcpy-relay healthcheck  자기 리스너만 본다(HEALTH → HEALTH_OK). adb·Redroid 상태는 정보로만 찍고 실패로 치지 않는다.
//	scrcpy-relay version      판 번호만 찍는다.
//
// 짜임: internal/relay(리스너·세션·조작 길·미디어 길, 웹 입구 HTTP·/ws·/ws/media), webui(웹 정적 파일 embed), internal/hub(공유 서버·시청자), internal/scrcpy(서버 명령·jar),
// internal/adb(adb 클라이언트), internal/logup(로그 올리기), internal/proto(바이트 꼴·상수).
// 시험 전용: internal/fakeadb(adbd 흉내), internal/testutil.
package main

import (
	"fmt"
	"log"
	"net"
	"os"
	"os/signal"
	"runtime"
	"strconv"
	"strings"
	"sync/atomic"
	"syscall"
	"time"
	_ "time/tzdata" // scratch 이미지에 시간대 파일이 없다: TZ(예: Europe/Berlin)를 바이너리 안의 표로 푼다

	"github.com/tunameatball/scrcpy-relay/relay/internal/adb"
	"github.com/tunameatball/scrcpy-relay/relay/internal/hub"
	"github.com/tunameatball/scrcpy-relay/relay/internal/obs"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
	"github.com/tunameatball/scrcpy-relay/relay/internal/relay"
	"github.com/tunameatball/scrcpy-relay/relay/internal/scrcpy"
	"github.com/tunameatball/scrcpy-relay/relay/webui"
)

func numGoroutine() int { return runtime.NumGoroutine() }

func env(k, def string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return def
}

func envFloat(k string, def float64) float64 {
	if v, err := strconv.ParseFloat(os.Getenv(k), 64); err == nil {
		return v
	}
	return def
}

func loadConfig() (relay.Config, error) {
	cfg := relay.Config{
		Listen:     env("LISTEN", "0.0.0.0:27200"),
		AdbAddr:    env("ADB_ADDR", "127.0.0.1:5555"),
		PaceMbps:   envFloat("PACE_MBPS", 40),
		IdleAfter:  time.Duration(envFloat("IDLE_S", 15) * float64(time.Second)),
		SharedIdle: time.Duration(envFloat("SHARED_IDLE_S", hub.SharedIdle.Seconds()) * float64(time.Second)),
		TestLoss:   envFloat("TEST_LOSS_PCT", 0) / 100,
		ResyncOff:  os.Getenv("RESYNC") == "off",
		TestSpike:  time.Duration(envFloat("TEST_SPIKE_MS", 0) * float64(time.Millisecond)),
		TestEvery:  time.Duration(envFloat("TEST_EVERY_S", 0) * float64(time.Second)),
		TestDrop:   time.Duration(envFloat("TEST_DROP_MS", 0) * float64(time.Millisecond)),
		HTTPListen: env("HTTP_LISTEN", "0.0.0.0:27280"),
		// WebTransport(UDP). "off" 면 끈다(브라우저는 모두 /ws/media). ALLOW_CIDR 밖의 UDP 는 QUIC 전에 버린다.
		WTListen: env("WT_LISTEN", "0.0.0.0:27201"),
		WebFS:    webui.FS(),
		NoSweep:  os.Getenv("DEV_NO_SWEEP") == "1",
		// 진단 로그 올리기(앱 LOG_*, 웹 W_LOG → Redroid /data/local/tmp/viewer-logs/). 기본 끔, LOG_UPLOAD=1 로 켠다.
		LogUpload: os.Getenv("LOG_UPLOAD") == "1",
		// 기억할 것(화면 키보드 want, adb 키)을 두는 곳. 이미지는 볼륨 /state. 비면 기억하지 않는다.
		StateDir: os.Getenv("STATE_DIR"),
	}
	adb.SetKeyDir(cfg.StateDir) // 기기가 adb 인증을 요구하면 여기에 키를 만든다
	// 개발용 공유 접두(예: 7ffe): 개발 중계기가 운영 공유 서버(7fff····)와 섞이지 않게. 평소에는 넣지 않는다.
	if v := os.Getenv("DEV_SHARED_PREFIX"); v != "" {
		p, err := strconv.ParseUint(v, 16, 16)
		if err != nil || p == 0 || p == proto.SharedPrefix {
			return cfg, fmt.Errorf("DEV_SHARED_PREFIX %q: 0 도 7fff 도 아닌 16진 4자리", v)
		}
		cfg.SharedPrefix = uint16(p)
	}
	// 영상 인코더: 비면 저절로 고른다(scrcpy/encoder.go). DEV_VIDEO_ENCODER 는 0.2.1 까지의 이름.
	if err := scrcpy.SetVideoEncoder(env("VIDEO_ENCODER", os.Getenv("DEV_VIDEO_ENCODER"))); err != nil {
		return cfg, fmt.Errorf("VIDEO_ENCODER: %w", err)
	}
	if err := scrcpy.SetH265(os.Getenv("VIDEO_CODEC"), os.Getenv("VIDEO_ENCODER_H265")); err != nil {
		return cfg, err
	}
	if err := scrcpy.SetKeyInterval(os.Getenv("VIDEO_KEY_INTERVAL_S")); err != nil {
		return cfg, fmt.Errorf("VIDEO_KEY_INTERVAL_S: %w", err)
	}
	if v := os.Getenv("VIDEO_BIT_RATE_KBPS"); v != "" {
		n, err := strconv.Atoi(v)
		if err != nil || n < proto.MinBitRateKbps || n > proto.MaxBitRateKbps {
			return cfg, fmt.Errorf("VIDEO_BIT_RATE_KBPS: bad bit rate %q (%d to %d)", v, proto.MinBitRateKbps, proto.MaxBitRateKbps)
		}
		cfg.BitRateKbps = n
	}
	if err := scrcpy.SetDevVideoCodecOptions(os.Getenv("DEV_VIDEO_CODEC_OPTIONS")); err != nil {
		return cfg, err
	}
	if cfg.HTTPListen == "off" {
		cfg.HTTPListen = ""
	}
	if cfg.WTListen == "off" || cfg.HTTPListen == "" {
		cfg.WTListen = ""
	}
	// 브라우저가 붙을 웹 주소(Origin, 쉼표로 여럿). 예: https://relay.example.com (TLS 를 끝내는 리버스 프록시의 주소).
	// 비면 /ws·/ws/media 가 모든 브라우저를 거절한다(교차 사이트 WebSocket 막기). WEB_DEV_ORIGINS 는 개발용(예: http://localhost:27280).
	for _, o := range strings.Split(os.Getenv("WEB_ORIGINS")+","+os.Getenv("WEB_DEV_ORIGINS"), ",") {
		if o = strings.TrimSpace(o); o != "" {
			cfg.WebOrigins = append(cfg.WebOrigins, o)
		}
	}
	// 받는 연결의 출발 주소(쉼표로 여럿). 기본값은 없다: 비면 모든 연결을 거절한다(루프백의 healthcheck 만 받는다).
	for _, c := range strings.Split(os.Getenv("ALLOW_CIDR"), ",") {
		if c = strings.TrimSpace(c); c == "" {
			continue
		}
		_, n, err := net.ParseCIDR(c)
		if err != nil {
			return cfg, fmt.Errorf("ALLOW_CIDR %q: %w", c, err)
		}
		cfg.Allow = append(cfg.Allow, n)
	}
	return cfg, nil
}

// version 은 저장소 맨 위 VERSION 의 판 번호다. 빌드 때 넣는다: go build -ldflags "-X main.version=$(cat ../VERSION)".
// 넣지 않고 빌드하면 "dev".
var version = "dev"

func healthcheck() int {
	addr := env("LISTEN", "0.0.0.0:27200")
	// 0.0.0.0 으로 듣고 있으면 자기 자신(127.0.0.1)에 묻는다.
	if h, p, err := net.SplitHostPort(addr); err == nil && (h == "0.0.0.0" || h == "" || h == "::") {
		addr = net.JoinHostPort("127.0.0.1", p)
	}
	c, err := net.DialTimeout("tcp", addr, 3*time.Second)
	if err != nil {
		fmt.Println("unhealthy:", err)
		return 1
	}
	defer c.Close()
	_ = c.SetDeadline(time.Now().Add(3 * time.Second))
	if err := proto.WriteFrame(c, proto.TypeHealth, nil); err != nil {
		fmt.Println("unhealthy:", err)
		return 1
	}
	typ, p, err := proto.ReadFrame(c)
	if err != nil || typ != proto.TypeHealthOK {
		fmt.Println("unhealthy: no HEALTH_OK", err)
		return 1
	}
	// 답의 adb= 는 정보로만 찍는다(Redroid 상태는 따로 감시한다. adb 가 안 돼도 중계기는 healthy).
	fmt.Printf("healthy version=%s %s\n", version, p)
	return 0
}

func main() {
	if len(os.Args) > 1 && os.Args[1] == "healthcheck" {
		os.Exit(healthcheck())
	}
	if len(os.Args) > 1 && os.Args[1] == "version" {
		fmt.Println(version)
		return
	}
	// 줄 머리: 2026-01-02T15:04:05.000+00:00(날짜·밀리초·시간대). 시간대는 TZ 환경 변수.
	log.SetFlags(0)
	log.SetOutput(obs.NewStampWriter(os.Stderr))
	log.Printf("start version=%s go=%s", version, runtime.Version())
	cfg, err := loadConfig()
	if err != nil {
		log.Fatal(err)
	}
	if len(cfg.Allow) == 0 {
		log.Print("warn ALLOW_CIDR is empty: every connection is refused. Set it to the networks that may connect, e.g. ALLOW_CIDR=192.168.0.0/16 (LAN), 10.0.0.0/24 (VPN) or 0.0.0.0/0,::/0 (anyone)")
	}
	if cfg.HTTPListen != "" && len(cfg.WebOrigins) == 0 {
		log.Print("warn WEB_ORIGINS is empty: browsers will be refused on /ws, /ws/media and /wt (set e.g. WEB_ORIGINS=https://relay.example.com)")
	}
	srv, err := relay.NewServer(cfg)
	if err != nil {
		log.Fatal(err)
	}
	log.Printf("listen tcp+udp=%s adb=%s allow=%v pace_mbps=%.0f idle_s=%.0f shared_idle_s=%.0f jar_sha=%.12s test_loss=%.3f test_spike=%s/%s resync=%s",
		cfg.Listen, cfg.AdbAddr, cfg.Allow, cfg.PaceMbps, cfg.IdleAfter.Seconds(), cfg.SharedIdle.Seconds(), scrcpy.JarSHA, cfg.TestLoss, cfg.TestSpike, cfg.TestEvery, map[bool]string{false: "on", true: "off"}[cfg.ResyncOff])
	log.Printf("web http=%s origins=%q files=%d dev_no_sweep=%t shared_prefix=%04x log_upload=%t wt=%s wt_port=%d", srv.HTTPAddr(), cfg.WebOrigins, srv.WebFileCount(), cfg.NoSweep, srv.SharedPrefix(), cfg.LogUpload, cfg.WTListen, srv.WTPort())

	go func() {
		t := time.NewTicker(time.Minute)
		proc := obs.NewProc()
		var lastUnk, lastBad, lastCtrl int64
		var lastIme relay.ImeCounts
		for range t.C {
			n, st := srv.Counts()
			vn, shared := srv.HubStatus()
			if shared != hub.StateUp {
				shared = hub.StateDown // 줄에는 up|down 만 쓴다(띄우는 중은 down)
			}
			_, gov := srv.HubGop()
			src, el := srv.HubSrc()
			unk, bad, cd := srv.InCounts()
			imeLine, imeNow := srv.ImeStats(lastIme) // 원격 입력기: 길·판·지난 1분 up·down·거절·편집 수
			lastIme = imeNow
			// 소리 부호기가 돌면 꼴마다 enc_<codec>_cpu_pct·enc_<codec>_viewers 를 더한다. 그 뒤에 원천 영상·입구 셈(지난 1분).
			log.Printf("stats sessions=%d adb_streams=%d goroutines=%d viewers=%d shared=%s gop_overflow_n=%d%s %s udp_in_unknown_n=%d udp_in_bad_n=%d ctrl_drop_n=%d %s",
				n, st, numGoroutine(), vn, shared, gov, hub.FormatEncStats(srv.HubEncoders()), src.Format(el), unk-lastUnk, bad-lastBad, cd-lastCtrl, imeLine)
			lastUnk, lastBad, lastCtrl = unk, bad, cd
			// 프로세스 메모리·GC·fd. runtime/metrics 라 세계를 멈추지 않는다.
			log.Print(proc.Line())
		}
	}()

	srv.SweepSharedOrphans()

	sig := make(chan os.Signal, 1)
	signal.Notify(sig, syscall.SIGTERM, syscall.SIGINT)
	done := make(chan struct{})
	var sigName atomic.Value // 신호로 닫았으면 그 이름(끝 줄이 오류처럼 보이지 않게)
	go func() {
		s := <-sig
		sigName.Store(s.String())
		log.Printf("signal %s: closing sessions", s)
		srv.Shutdown()
		close(done)
	}()
	err = srv.Serve()
	// 리스너가 닫혔다(SIGTERM): 세션 정리·끝 줄이 다 찍힐 때까지 기다린다(재배포 때 세션 기록이 빠지지 않게).
	select {
	case <-done:
	case <-time.After(5 * time.Second):
	}
	n, st := srv.Counts()
	if name, ok := sigName.Load().(string); ok {
		// 신호로 닫는 중: 리스너가 닫혀 Serve 가 돌려준 "use of closed network connection" 은 오류가 아니다.
		log.Printf("stopped why=signal sig=%q sessions=%d adb_streams=%d goroutines=%d", name, n, st, numGoroutine())
	} else {
		log.Printf("stopped err=%v sessions=%d adb_streams=%d goroutines=%d", err, n, st, numGoroutine())
	}
}
