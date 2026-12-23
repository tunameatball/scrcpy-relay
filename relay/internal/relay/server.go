// Package relay 는 중계기 본체다: 리스너(27200 TCP·UDP), 첫 틀로 연결을 나누기(HEALTH·HELLO·ATTACH·LOG_*), 세션.
// 세션 = 공유 서버(hub)의 시청자(attach) × 조작 길(control.go) × 미디어 길(media.go).
// 규약은 protocol/PROTOCOL.md.
package relay

import (
	"crypto/rand"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"log"
	"net"
	"net/http"
	"runtime"
	"runtime/debug"
	"strconv"
	"sync"
	"sync/atomic"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/adb"
	"github.com/tunameatball/scrcpy-relay/relay/internal/hub"
	"github.com/tunameatball/scrcpy-relay/relay/internal/logup"
	"github.com/tunameatball/scrcpy-relay/relay/internal/obs"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
	"github.com/tunameatball/scrcpy-relay/relay/internal/scrcpy"
)

// Config 는 환경변수에서 읽는다(relay/main.go).
type Config struct {
	Listen    string        // 192.0.2.10:27200 — TCP·UDP 같은 포트
	AdbAddr   string        // 192.0.2.10:5555
	Allow     []*net.IPNet  // 받는 출발 주소
	PaceMbps  float64       // UDP 보내기 속도
	IdleAfter time.Duration // 조용하면 세션을 닫는다
	TestLoss  float64       // 시험용: UDP 보내기를 이 확률로 버린다(0~1, 기본 0)
	// ResyncOff 는 다시 맞추기를 끈다(RESYNC=off): features bit0 을 알리지 않고 RESYNC 틀을 버리며 bit6 시청자도 옛 시청자처럼
	// 넘침 때 키까지 건너뛴다. 되돌리기·전후 견주기용.
	ResyncOff bool
	TestSpike time.Duration // 시험용: TestEvery 마다 보내기를 이만큼 멈춘다(UDP·tcp-relay 모두)
	TestEvery time.Duration
	// TestDrop 는 시험용 몰린 손실: TestEvery 마다 처음 이만큼 UDP 보내기를 모두 버린다(Wi-Fi 끊김 흉내, 기본 꺼짐).
	TestDrop time.Duration
	// 공유 서버 끝내기·쓸기 adb shell 에 주는 시간(0 이면 3초, hub.Config.KillTimeout).
	KillTimeout time.Duration
	// 시청자가 비트레이트를 말하지 않을 때의 값(0 이면 proto.DefaultBitRateKbps).
	BitRateKbps int
	// 공유 서버: 마지막 시청자가 나간 뒤 끝내기까지(0 이면 SharedIdle = 60초).
	SharedIdle time.Duration
	// STATS 주기(0 이면 5초). 시험용.
	StatsEvery time.Duration
	// 세션 1분 로그 줄(`session id=… stats …`) 주기(0 이면 1분). 시험용.
	StatsLogEvery time.Duration

	// 웹 입구(web.go). HTTPListen 이 비면 열지 않는다. WebOrigins 는 /ws·/ws/media·/wt 가 받는 Origin(main.go WEB_ORIGINS,
	// 개발 주소는 WEB_DEV_ORIGINS). WebFS 는 정적 파일(relay/webui).
	HTTPListen string
	WebOrigins []string
	WebFS      fs.FS
	// 개발용(DEV_NO_SWEEP): 시작·끝낼 때 공유 서버(7fff····) 쓸기를 하지 않는다. 같은 기기에 붙은 개발 중계기가 운영 중계기의 공유 서버를 끝내지 않게.
	NoSweep bool
	// LogUpload: 진단 로그 올리기(선택, 기본 끔 — main.go LOG_UPLOAD=1 일 때만). 켜면 앱의 LOG_* 와 웹 로그(W_LOG)를
	// Redroid /data/local/tmp/viewer-logs/ 에 붙인다. 끄면 LOG_* 는 ERR 로 거절하고, 웹 로그는 Session·Stats 줄만 중계기 로그에 남긴다.
	LogUpload bool
	// WebTransport 입구(wt.go). 비면 열지 않는다(브라우저는 /ws/media 로).
	WTListen string
	// 개발용(DEV_SHARED_PREFIX): 공유 서버 scid 의 위 16비트(0 이면 proto.SharedPrefix=0x7fff). 쓸기도 이 접두만 한다(hub).
	SharedPrefix uint16
	// StateDir: 중계기가 기억할 것(화면 키보드 want)을 두는 곳(이미지의 볼륨 /state). 비면 기억하지 않는다(다시 띄우면 기본값).
	StateDir string
	// ImeLinkOff: 원격 입력기 길을 붙이지 않는다(시험 도우미가 켠다. 운영·개발 중계기는 늘 붙인다).
	ImeLinkOff    bool
	imeLinkWanted bool // 시험: startRelay 가 ImeLinkOff 를 켜지 않게
	denyAll       bool // 시험: startRelay 가 Allow 를 채우지 않게(ALLOW_CIDR 빈 값)
}

// Server 는 리스너와 세션 목록.
type Server struct {
	cfg      Config
	wt       *wtServer // WebTransport(없으면 nil)
	csp      string
	ln       net.Listener
	udp      *net.UDPConn
	mu       sync.Mutex
	sessions map[uint32]*session
	byPrefix map[uint16]*session
	started  time.Time
	// HEALTH 의 adb= 를 잠깐 기억한다
	adbLast      string
	adbCheckedAt time.Time
	// 공유 서버(attach 시청자)
	hub *hub.Hub
	// Redroid 화면 키보드
	ime *imeKeeper
	// Redroid 전용 입력기 길
	imeLink *imeLink
	// 웹 시청자의 접두(앱 접두와 따로: 웹 탭이 같은 접두의 폰 앱 세션을 닫지 않게)
	byWebPrefix map[uint16]*session
	// 웹 입구
	httpLn   net.Listener
	httpSrv  *http.Server
	webFiles map[string]*webFile

	// 로그 수치: 앱 UDP 입구에서 버린 것(누적, 1분 stats 줄은 델타), 거절한 TCP 입구(10초에 한 줄로 묶음)
	udpInUnknownN, udpInBadN atomic.Int64
	udpReadErr               obs.Counter
	rejectTCP, rejectAttach  obs.Counter
	// probeTCP: 아무 바이트 없이 닫힌 TCP(앱의 닿기·길 데우기 확인). 거절이 아니라 분당 한 줄 `probe tcp`.
	probeTCP obs.Counter
}

func NewServer(cfg Config) (*Server, error) {
	if cfg.BitRateKbps == 0 {
		cfg.BitRateKbps = proto.DefaultBitRateKbps
	}
	ln, err := net.Listen("tcp", cfg.Listen)
	if err != nil {
		return nil, err
	}
	ua, err := net.ResolveUDPAddr("udp", cfg.Listen)
	if err != nil {
		ln.Close()
		return nil, err
	}
	uc, err := net.ListenUDP("udp", ua)
	if err != nil {
		ln.Close()
		return nil, err
	}
	ew, er := uc.SetWriteBuffer(4<<20), uc.SetReadBuffer(1<<20)
	// 실제 크기(호스트 rmem_max·wmem_max 로 깎인다). 리눅스 getsockopt 는 커널이 두 배로 잡은 값을 준다.
	rcv, snd := sockBufs(uc)
	log.Printf("udp rcvbuf_kb=%d sndbuf_kb=%d want_rcv_kb=%d want_snd_kb=%d set_err=%s", rcv>>10, snd>>10, 1<<10, 4<<10, errPair(er, ew))
	s := &Server{cfg: cfg, ln: ln, udp: uc, sessions: map[uint32]*session{}, byPrefix: map[uint16]*session{},
		byWebPrefix: map[uint16]*session{}, started: time.Now()}
	s.ime = newImeKeeper(cfg.AdbAddr, cfg.StateDir, s.broadcastIme)
	s.imeLink = newImeLink(cfg.AdbAddr, func(bool) { s.broadcastImeInfo() })
	if !cfg.ImeLinkOff {
		go s.imeLink.run()
	}
	s.hub = hub.New(hub.Config{AdbAddr: cfg.AdbAddr, Idle: cfg.SharedIdle, KillTimeout: s.killTimeout(), SharedPrefix: cfg.SharedPrefix, BitRateKbps: cfg.BitRateKbps,
		OnStart: func(why string) { go s.ime.sync(why) }})
	if err := s.startHTTP(); err != nil {
		ln.Close()
		uc.Close()
		return nil, err
	}
	if err := s.startWT(); err != nil {
		ln.Close()
		uc.Close()
		if s.httpLn != nil {
			s.httpLn.Close()
		}
		return nil, err
	}
	s.csp = buildCSP(cfg.WebOrigins, s.WTPort())
	return s, nil
}

// errPair 는 두 오류를 로그 칸 하나로(-, 또는 "읽기|쓰기").
func errPair(a, b error) string {
	if a == nil && b == nil {
		return "-"
	}
	str := func(e error) string {
		if e == nil {
			return "-"
		}
		return e.Error()
	}
	return strconv.Quote(str(a) + "|" + str(b))
}

// InCounts 는 1분 stats 줄의 입구 셈(누적): 모르는 세션의 UDP, 꼴·출발지가 틀린 UDP, 서버가 없어 버린 CTRL.
func (s *Server) InCounts() (udpUnknown, udpBad, ctrlDrop int64) {
	return s.udpInUnknownN.Load(), s.udpInBadN.Load(), s.hub.CtrlDrops()
}

// HubSrc 는 1분 stats 줄의 원천 영상 칸(hub.SrcStats, 창을 비운다).
func (s *Server) HubSrc() (hub.SrcStat, time.Duration) { return s.hub.SrcStats() }

// ImeCounts 는 [Server.ImeStats] 의 누계.
type ImeCounts = imeCounts

// ImeStats 는 1분 stats 줄 끝 칸: `ime_link=up|down ime_ver=N ime_up_n=Δ ime_down_n=Δ ime_reject_n=Δ ime_edits_n=Δ`.
// prev 는 지난 줄의 누계(처음은 0), 돌려준 누계를 다음에 넘긴다.
func (s *Server) ImeStats(prev ImeCounts) (string, ImeCounts) {
	c := s.imeLink.counts()
	return fmt.Sprintf("ime_link=%s ime_ver=%d ime_up_n=%d ime_down_n=%d ime_reject_n=%d ime_edits_n=%d", upDown(s.imeLink.isUp()), s.imeLink.version(),
		c.up-prev.up, c.down-prev.down, c.reject-prev.reject, c.edits-prev.edits), c
}

// rejectLog 는 거절한 TCP 입구를 남긴다. 같은 갈래는 첫 번과 10초마다 한 줄, 사이는 n=.
func (s *Server) rejectLog(c *obs.Counter, format string, args ...any) {
	if k, ok := c.Hit(time.Now(), 10*time.Second); ok {
		log.Printf(format+" n=%d", append(args, k)...)
	}
}

func (s *Server) allowed(addr net.Addr) bool {
	var ip net.IP
	switch a := addr.(type) {
	case *net.TCPAddr:
		ip = a.IP
	case *net.UDPAddr:
		ip = a.IP
	}
	if ip == nil {
		return false
	}
	for _, n := range s.cfg.Allow {
		if n.Contains(ip) {
			return true
		}
	}
	return false
}

// Serve 는 리스너가 닫힐 때까지 돈다.
func (s *Server) Serve() error {
	go s.udpLoop()
	go s.serveHTTP()
	if s.wt != nil {
		go s.wt.run()
	}
	for {
		c, err := s.ln.Accept()
		if err != nil {
			return err
		}
		healthOnly := false
		if !s.allowed(c.RemoteAddr()) {
			// ALLOW_CIDR 밖이라도 루프백(같은 컨테이너·호스트)의 HEALTH 하나는 받는다: 이미지의 healthcheck 가 127.0.0.1 로 묻는다.
			if !isLoopback(c.RemoteAddr()) {
				log.Printf("reject tcp from=%s reason=not_allowed", c.RemoteAddr())
				c.Close()
				continue
			}
			healthOnly = true
		}
		go s.handleConn(c, healthOnly)
	}
}

// Shutdown 은 리스너를 닫고 세션을 모두 정리한다(SIGTERM).
func (s *Server) Shutdown() {
	s.imeLink.close()
	s.ln.Close()
	s.udp.Close()
	if s.httpSrv != nil {
		_ = s.httpSrv.Close() // 리스너만(붙은 WS 는 세션 Close 가 닫는다)
	}
	if s.wt != nil {
		s.wt.close()
	}
	s.mu.Lock()
	all := make([]*session, 0, len(s.sessions))
	for _, ss := range s.sessions {
		all = append(all, ss)
	}
	s.mu.Unlock()
	for _, ss := range all {
		ss.Close("shutdown")
	}
	s.hub.Shutdown()
	// 서버 끝내기 줄까지 찍히게 잠깐 기다린다(재배포 때 남는 서버가 없게).
	deadline := time.Now().Add(s.killTimeout() + time.Second)
	for s.pending() > 0 && time.Now().Before(deadline) {
		time.Sleep(20 * time.Millisecond)
	}
	// 공유 서버를 띄우는 중이었으면(adb·jar·소켓 열기는 길게 걸린다) 그 띄우기가 끝내기 전에 프로세스가 끝날 수 있다:
	// 7fff 서버를 한 번 쓸어 둔다(그 뒤에 뜬 것은 다음 중계기가 시작할 때 쓴다). docker stop 기본 10초 안.
	if s.pending() > 0 && !s.cfg.NoSweep {
		r := scrcpy.KillSharedOrphans(s.cfg.AdbAddr, s.hub.Prefix(), s.killTimeout())
		log.Printf("shared orphan_kill why=shutdown result=%s n=%s err=%v", r.Result, r.N, r.Err)
	}
}

// pending 은 아직 끝나지 않은 공유 서버 띄우기·끝내기 수(hub.Pending).
func (s *Server) pending() int64 { return s.hub.Pending() }

// SweepSharedOrphans 는 시작할 때 한 번(Serve 전에): 앞 중계기가 남긴 공유 서버를 끝낸다(hub.SweepOrphans).
func (s *Server) SweepSharedOrphans() {
	if s.cfg.NoSweep {
		log.Printf("shared orphan_kill why=start result=skip reason=dev_no_sweep")
		return
	}
	s.hub.SweepOrphans()
}

// HubStatus 는 공유 서버의 시청자 수와 상태(hub.StateDown·StateStarting·StateUp).
func (s *Server) HubStatus() (viewers int, state string) { return s.hub.Status() }

// HubGop 은 1분 stats 줄의 gop_overflow_n(누적).
func (s *Server) HubGop() (bytes int, overflowN int64) { return s.hub.Gop() }

// HubEncoders 는 1분 stats 줄의 소리 부호기 칸(enc_<codec>_cpu_pct·enc_<codec>_viewers).
func (s *Server) HubEncoders() []hub.EncStat { return s.hub.EncoderStats() }

// Counts 는 세션 수와 열린 adb 스트림 수(누수 보기용).
func (s *Server) Counts() (sessions int, streams int64) {
	s.mu.Lock()
	sessions = len(s.sessions)
	s.mu.Unlock()
	return sessions, adb.OpenStreams()
}

func isLoopback(a net.Addr) bool {
	t, ok := a.(*net.TCPAddr)
	return ok && t.IP.IsLoopback()
}

// handleConn 은 연결의 첫 틀로 할 일을 고른다. [healthOnly] 면(허용 대역 밖의 루프백) HEALTH 만 받는다.
func (s *Server) handleConn(c net.Conn, healthOnly bool) {
	defer func() {
		if r := recover(); r != nil {
			log.Printf("panic conn from=%s err=%v\n%s", c.RemoteAddr(), r, debug.Stack())
			c.Close()
		}
	}()
	if tc, ok := c.(*net.TCPConn); ok {
		_ = tc.SetNoDelay(true)
	}
	_ = c.SetReadDeadline(time.Now().Add(10 * time.Second))
	typ, p, err := proto.ReadFrame(c)
	if err == nil && healthOnly && typ != proto.TypeHealth {
		log.Printf("reject tcp from=%s reason=not_allowed type=%d", c.RemoteAddr(), typ)
		c.Close()
		return
	}
	if err != nil {
		if errors.Is(err, io.EOF) {
			// 한 바이트도 없이 닫혔다: 앱의 닿기 확인(TCP connect 만)이다. 진짜 거절과 가려지게 따로, 분당 한 줄.
			if k, ok := s.probeTCP.Hit(time.Now(), time.Minute); ok {
				log.Printf("probe tcp from=%s n=%d", c.RemoteAddr(), k)
			}
			c.Close()
			return
		}
		s.rejectLog(&s.rejectTCP, "reject tcp from=%s reason=first_frame err=%q", c.RemoteAddr(), err.Error())
		c.Close()
		return
	}
	_ = c.SetReadDeadline(time.Time{})
	switch typ {
	case proto.TypeHealth:
		n, st := s.Counts()
		vn, shared := s.hub.Status()
		_ = proto.WriteFrame(c, proto.TypeHealthOK, []byte(fmt.Sprintf("proto=%d adb=%s sessions=%d adb_streams=%d goroutines=%d viewers=%d shared=%s ime_link=%s ime_ver=%d",
			proto.Version, s.adbState(), n, st, runtime.NumGoroutine(), vn, shared, upDown(s.imeLink.isUp()), s.imeLink.version())))
		c.Close()
	case proto.TypeHello:
		h, err := proto.DecodeHello(p)
		if err != nil {
			_ = proto.WriteFrame(c, proto.TypeErr, []byte(err.Error()))
			c.Close()
			return
		}
		if !h.Attach {
			// attach 가 아닌 HELLO 는 받지 않는다. 앱·웹은 늘 attach(공유 서버 시청자)다.
			log.Printf("reject hello from=%s prefix=%04x reason=attach_required", c.RemoteAddr(), h.Prefix)
			_ = proto.WriteFrame(c, proto.TypeErr, []byte("attach required"))
			c.Close()
			return
		}
		if _, okAudio := h.WantAudio(); h.Params(s.cfg.BitRateKbps).Validate() != nil || !okAudio || !h.SettingsOK() {
			log.Printf("reject hello from=%s prefix=%04x reason=bad_settings fps=%d audio_codec=%d max_size=%d%s", c.RemoteAddr(), h.Prefix, h.MaxFps, h.AudioCodec, h.MaxSize, wantSettings(h))
			_ = proto.WriteFrame(c, proto.TypeErr, []byte(hub.ErrBadSettings.Error()))
			c.Close()
			return
		}
		s.startSession(newTCPCtrl(c), h, nil)
	case proto.TypeAttach:
		a, err := proto.DecodeAttach(p)
		if err != nil {
			s.rejectLog(&s.rejectAttach, "reject attach from=%s reason=bad_frame err=%q", c.RemoteAddr(), err.Error())
			c.Close()
			return
		}
		s.mu.Lock()
		ss := s.sessions[a.Session]
		s.mu.Unlock()
		if ss == nil || ss.token != a.Token {
			why := "no_session" // 세션이 이미 닫힌 뒤 온 ATTACH(끊김 분석에 쓴다). 토큰 값은 남기지 않는다
			if ss != nil {
				why = "bad_token"
			}
			s.rejectLog(&s.rejectAttach, "reject attach from=%s session=%08x stream=%d reason=%s", c.RemoteAddr(), a.Session, a.Stream, why)
			_ = proto.WriteFrame(c, proto.TypeErr, []byte("no such session"))
			c.Close()
			return
		}
		ss.attach(a.Stream, c)
	case proto.TypeLogStat, proto.TypeLogPut, proto.TypeLogCommit, proto.TypeLogMark:
		if !s.cfg.LogUpload {
			s.rejectLog(&s.rejectTCP, "reject tcp from=%s reason=log_upload_off type=%d", c.RemoteAddr(), typ)
			_ = proto.WriteFrame(c, proto.TypeErr, []byte("log upload disabled"))
			c.Close()
			return
		}
		logup.Serve(c, typ, p, s.cfg.AdbAddr)
	default:
		s.rejectLog(&s.rejectTCP, "reject tcp from=%s reason=unknown_type type=%d", c.RemoteAddr(), typ)
		c.Close()
	}
}

// adbState 는 HEALTH 답의 adb= (앱 첫 화면의 중계기 상태 줄). 같은 호스트라 1초면 넉넉하다. 2초 동안은 앞 결과를 쓴다(여러 폰이 15초마다 물어도 adbd 를 두드리지 않게).
func (s *Server) adbState() string {
	s.mu.Lock()
	if time.Since(s.adbCheckedAt) < 2*time.Second {
		v := s.adbLast
		s.mu.Unlock()
		return v
	}
	s.mu.Unlock()
	v := "ok"
	if a, err := adb.Dial(s.cfg.AdbAddr, time.Second); err != nil {
		v = "unreachable"
		if errors.Is(err, adb.ErrUnauthorized) {
			v = "unauthorized"
		} else if errors.Is(err, adb.ErrKey) {
			v = "key_error"
		}
	} else {
		a.Close(nil)
	}
	s.mu.Lock()
	prev := s.adbLast
	s.adbLast, s.adbCheckedAt = v, time.Now()
	s.mu.Unlock()
	if prev != "" && prev != v {
		log.Printf("adb state from=%s to=%s", prev, v) // 바뀔 때만
	}
	return v
}

func randU32() uint32 {
	var b [4]byte
	_, _ = rand.Read(b[:])
	return binary.BigEndian.Uint32(b[:])
}

// wantSettings 는 시청자가 실은 설정 꼬리(세션 시작 줄). 0.2.x 시청자면 빈 글(줄이 0.2.1 과 같다).
func wantSettings(h proto.Hello) string {
	if h.Settings == nil {
		return ""
	}
	s := h.Settings
	return fmt.Sprintf(" want_bitrate_kbps=%d want_codecs=%d want_codec_pref=%d own=%t", s.BitRateKbps, s.Codecs, s.CodecPref, s.OwnIfAlone)
}

// webInfo 는 웹 세션(/ws)에만 있는 것. 앱 세션이면 nil.
type webInfo struct {
	client string // W_HELLO client(로그용)
	audio  string // W_HELLO audio(raw|flac|opus|off)
	wantWT bool   // W_HELLO want "wt"(WebTransport)
	origin string // /ws 의 Origin(WT 주소의 이름)
}

// startSession 은 HELLO(웹은 W_HELLO)를 받은 조작 길([ctrl])로 세션을 연다. 같은 접두의 옛 세션은 닫는다(앱·웹 접두는 따로 센다).
func (s *Server) startSession(ctrl ctrlPath, h proto.Hello, web *webInfo) {
	ss := &session{srv: s, ctrl: ctrl, hello: h, web: web, id: randU32() | 1, token: randU32(), started: time.Now(),
		closed: make(chan struct{}), attachCh: map[byte]chan net.Conn{0: make(chan net.Conn, 1), 1: make(chan net.Conn, 1)},
		udpReady: make(chan struct{})}
	if web != nil {
		ss.wm = newWSMedia(ss)
	}
	// 앱 HELLO 는 위에서 attach 만 받고, 웹 W_HELLO 는 늘 attach 다.
	want, _ := h.WantAudio()
	ss.viewer = hub.NewViewer(fmt.Sprintf("%08x", ss.id), h.Prefix, h.Audio, want, ss.closed, ss.fail)
	// 다시 맞추기: bit6 시청자만 넘침 때 스스로. 보내기 속도 상한은 UDP·WT 길만(PACE_MBPS), TCP·WS 는 없음.
	ss.viewer.SetResync(h.Resync && !s.cfg.ResyncOff, ss.resyncPaceBps)
	ss.viewer.SetOwn(web != nil, h.Settings != nil && h.Settings.OwnIfAlone)
	if h.Settings != nil {
		ss.viewer.SetCodecs(h.Settings.Codecs)
	}
	ss.touch()
	s.mu.Lock()
	byPrefix := s.byPrefix
	if web != nil {
		byPrefix = s.byWebPrefix
	}
	old := byPrefix[h.Prefix]
	s.sessions[ss.id] = ss
	byPrefix[h.Prefix] = ss
	s.mu.Unlock()
	if old != nil {
		if web != nil {
			old.fail("replaced") // 옛 탭은 "다른 탭에서 열었어요"
		} else {
			old.Close("replaced_by_new_session")
		}
	}
	p := h.Params(s.cfg.BitRateKbps)
	if h.Settings != nil && h.Settings.BitRateKbps != 0 && int64(h.Settings.BitRateKbps) != int64(p.BitRateKbps) {
		log.Printf("bitrate clamp id=%08x prefix=%04x want_kbps=%d used_kbps=%d", ss.id, h.Prefix, h.Settings.BitRateKbps, p.BitRateKbps)
	}
	mode := "tcp"
	if h.UDP {
		mode = "udp"
	}
	if web != nil {
		mode = "ws"
	}
	ss.mode = mode
	if web != nil {
		log.Printf("session start id=%08x prefix=%04x scid=%08x mode=%s audio=%t from=%s attach=1 fps=%d max_size=%d audio_want=%s apply=%t%s web=1 client=%s",
			ss.id, h.Prefix, h.Scid, mode, h.Audio, ctrl.remoteAddr(), p.MaxFps, p.MaxSize, web.audio, h.Apply, wantSettings(h), strconv.Quote(web.client))
	} else {
		want, _ := h.WantAudio()
		log.Printf("session start id=%08x prefix=%04x scid=%08x mode=%s audio=%t from=%s attach=1 fps=%d max_size=%d audio_want=%s apply=%t%s",
			ss.id, h.Prefix, h.Scid, mode, h.Audio, ctrl.remoteAddr(), p.MaxFps, p.MaxSize, proto.AudioCodecName(want), h.Apply, wantSettings(h))
	}
	go ss.run()
}

func (s *Server) remove(ss *session) {
	s.mu.Lock()
	if s.sessions[ss.id] == ss {
		delete(s.sessions, ss.id)
	}
	byPrefix := s.byPrefix
	if ss.web != nil {
		byPrefix = s.byWebPrefix
	}
	if byPrefix[ss.hello.Prefix] == ss {
		delete(byPrefix, ss.hello.Prefix)
	}
	s.mu.Unlock()
}

// killTimeout 은 공유 서버 끝내기(hub)의 adb 명령 시간 상한.
func (s *Server) killTimeout() time.Duration {
	if s.cfg.KillTimeout > 0 {
		return s.cfg.KillTimeout
	}
	return 3 * time.Second
}
