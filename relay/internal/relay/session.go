package relay

// 세션 = Hub 의 공유 서버 시청자 × 조작 길(control.go) × 미디어 길(media.go).
// 세션은 늘 attach(runAttach, 공유 서버 시청자)다. 웹은 attach 세션에 WS 조작 길·미디어 길을 붙인다.

import (
	"fmt"
	"log"
	"net"
	"runtime/debug"
	"strconv"
	"sync"
	"sync/atomic"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/hub"
	"github.com/tunameatball/scrcpy-relay/relay/internal/obs"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
)

// session 은 앱 하나의 연결: 조작 길(ctrl) + 미디어 길(tcp-relay ATTACH 또는 UDP).
// 영상·소리는 Hub 의 시청자 대기열(viewer)에서 온다.
type session struct {
	srv      *Server
	ctrl     ctrlPath
	cw       sync.Mutex // ctrl 쓰기
	hello    proto.Hello
	mode     string // 미디어 길: "tcp"(tcp-relay) · "udp"
	id       uint32
	token    uint32
	started  time.Time
	lastSeen atomic.Int64
	closed   chan struct{}
	once     sync.Once
	reason   string

	// attach: 공유 서버 시청자.
	viewer *hub.Viewer
	// 웹: /ws 로 온 세션이면 웹 정보와 미디어 길(/ws/media). 앱이면 nil.
	web *webInfo
	wm  *wsMedia
	// WebTransport: WT token(W_OK 로 준 것, 한 번만·10초)
	wtMu      sync.Mutex
	wtTok     [16]byte
	wtTokAt   time.Time
	wtTokUsed bool
	// 웹 로그 올리기(W_LOG): 세션 고루틴 하나가 차례로
	wlogOnce sync.Once
	wlogCh   chan []byte

	attachCh map[byte]chan net.Conn
	tcpConns []net.Conn
	tcpMu    sync.Mutex

	ctrlErrLogged bool // ctrlIn 고루틴만
	// IME_STATE 를 받을 수 있다(attach OK·W_OK 뒤)
	imeReady atomic.Bool
	// IME_EDIT 를 넘기지 못한 수(첫 번만 로그)
	imeDropN atomic.Int64
	// IME_INFO 보내기 차례와 마지막으로 보낸 것
	imeInfoMu   sync.Mutex
	imeInfoLast string

	udpAddr  atomic.Pointer[net.UDPAddr]
	udpReady chan struct{}
	udpOnce  sync.Once
	pacer    *pacer
	resend   *resendBuffer

	// 세 셈(로그·STATS)
	pkts, bytes, nackN, resentN, keyN atomic.Int64
	ageMaxMs, unsentMax               atomic.Int64 // STATS 5초 창(statsLoop 가 비운다)

	// 로그 수치. 패킷마다는 원자 하나, 줄은 1분·끝·사건 때만.
	ctrlErr                   atomic.Pointer[string] // 조작 길 읽기 오류(끝 줄 ctrl_err: EOF·reset·WS close code)
	lastCtrl, lastUDP         atomic.Int64           // 마지막 조작 틀·앱 UDP 를 받은 때(UnixMilli, 0 은 없음)
	ctrlN                     atomic.Int64           // 받은 CTRL 틀
	ageAll, unsentAll         atomic.Int64           // 세션 전체 최대(끝 줄 age_max_ms·unsent_max)
	ageMin, unsentMin         atomic.Int64           // 1분 줄 창 최대
	nackMissN, nackBadN       atomic.Int64           // NACK 했는데 기억에서 빠진 프레임, 꼴 틀린 NACK
	paceWaitNs                atomic.Int64           // 앱 UDP 속도 맞추기로 잔 시간 합
	imeEditN, imeEditNotReady atomic.Int64           // 받은 IME_EDIT, 준비 전이라 버린 것
	udpSendErr                obs.Counter            // WriteToUDP 오류(첫 번·10초마다 한 줄)
	udpStray                  obs.Counter            // 기억한 주소가 아닌 곳에서 온 U_PING·NACK
	udpHelloBad               obs.Counter            // 토큰 틀린 U_HELLO
	udpAddrChange             obs.Counter            // U_HELLO 로 주소가 바뀜
	rtt                       rttStat                // 앱이 U_PING 꼬리로 알려 준 왕복
}

func (ss *session) touch() { ss.lastSeen.Store(time.Now().UnixMilli()) }

func (ss *session) logf(format string, args ...any) {
	log.Printf("session id=%08x "+format, append([]any{ss.id}, args...)...)
}

// Close 는 세션을 한 번만 닫는다: 조작 길, ATTACH 로 온 TCP 들, 웹 미디어 길. 시청자는 Hub 에서 뗀다(서버는 Hub 가 갖는다).
func (ss *session) Close(reason string) {
	ss.once.Do(func() {
		ss.reason = reason
		close(ss.closed)
		ss.ctrl.close()
		ss.tcpMu.Lock()
		for _, c := range ss.tcpConns {
			c.Close()
		}
		ss.tcpMu.Unlock()
		if ss.wm != nil {
			ss.wm.close()
		}
		ss.srv.remove(ss)
		// age_max_ms·unsent_max 는 세션 전체 최대(statsLoop 가 5초마다 비우는 창 값이 아니다).
		ageMax, unsentMax := max(ss.ageAll.Load(), ss.ageMaxMs.Load()), max(ss.unsentAll.Load(), ss.unsentMax.Load())
		el := time.Since(ss.started)
		// mode=: 웹 세션은 실제로 붙은 길 차례(예 wt>ws, 안 붙었으면 none — media_end 와 같은 값). 앱은 시작 값(udp·tcp).
		mode := ss.mode
		if ss.wm != nil {
			if p, _ := ss.wm.path.Load().(string); p != "" {
				mode = p
			} else {
				mode = "none"
			}
		}
		// 공유 서버 시청자: 서버는 Hub 가 갖는다(끝내지 않는다).
		v := ss.viewer
		ss.srv.hub.Leave(v)
		skipN, dropN := v.Counts()
		_, src := ss.srv.hub.ViewerSrc(v)
		rn, rw, rb := v.ResyncCounts()
		ss.logf("end reason=%s mode=%s secs=%.1f pkts=%d bytes=%d key_n=%d nack_n=%d resent_n=%d age_max_ms=%d unsent_max=%d attach=1 skip_to_key_n=%d drop_n=%d gop_ms=%d %s %s resync_n=%d resync_wait_n=%d resync_kb=%d",
			reason, mode, el.Seconds(), ss.pkts.Load(), ss.bytes.Load(), ss.keyN.Load(), ss.nackN.Load(), ss.resentN.Load(),
			ageMax, unsentMax, skipN, dropN, v.GopMs(), ss.endTail(), src.Format(el), rn, rw, rb>>10)
	})
}

// sinceMs 는 [at](UnixMilli)부터 지금까지 ms. 0(없음)이면 -1.
func sinceMs(at int64) int64 {
	if at == 0 {
		return -1
	}
	return time.Now().UnixMilli() - at
}

// endTail 은 끝 줄 뒤에 더하는 칸: 실제 까닭과 마지막으로 들은 때, 세션 합계.
// `prefix=… ctrl_err=-|"…" idle_ms=… last_ctrl_ms=… last_udp_ms=… ctrl_n=… nack_miss_n=… nack_bad_n=… pace_wait_ms=… udp_send_err_n=…
// udp_stray_n=… udp_hello_bad_n=… udp_addr_change_n=… ime_edit_n=… ime_edit_drop_n=… rtt_n=… rtt_min_ms=… rtt_avg_ms=… rtt_max_ms=…` (-1 은 받은 적 없음).
func (ss *session) endTail() string {
	ce := "-"
	if p := ss.ctrlErr.Load(); p != nil {
		ce = strconv.Quote(clip(*p, 200))
	}
	return fmt.Sprintf("prefix=%04x ctrl_err=%s idle_ms=%d last_ctrl_ms=%d last_udp_ms=%d ctrl_n=%d nack_miss_n=%d nack_bad_n=%d pace_wait_ms=%d udp_send_err_n=%d udp_stray_n=%d udp_hello_bad_n=%d udp_addr_change_n=%d ime_edit_n=%d ime_edit_drop_n=%d %s",
		ss.hello.Prefix, ce, sinceMs(ss.lastSeen.Load()), sinceMs(ss.lastCtrl.Load()), sinceMs(ss.lastUDP.Load()), ss.ctrlN.Load(),
		ss.nackMissN.Load(), ss.nackBadN.Load(), ss.paceWaitNs.Load()/1e6, ss.udpSendErr.Total.Load(), ss.udpStray.Total.Load(),
		ss.udpHelloBad.Total.Load(), ss.udpAddrChange.Total.Load(), ss.imeEditN.Load(), ss.imeDropN.Load()+ss.imeEditNotReady.Load(), ss.rtt.total())
}

// okFeatures 는 attach OK 끝 features: 다시 맞추기를 켰으면 bit0.
func (ss *session) okFeatures() uint8 {
	if ss.srv.cfg.ResyncOff {
		return 0
	}
	return proto.OKFeatureResync
}

// resyncPaceBps 는 다시 맞추기 판단의 pace_bps: 영상이 보내기 속도 맞추기(pacer)를 거치는 길이면 PACE_MBPS, 아니면 0.
// 앱 UDP, 웹은 지금 WT 로 보낼 때. Hub 가 hub.mu 안에서 부른다(원자 읽기만).
func (ss *session) resyncPaceBps() int64 {
	paced := ss.hello.UDP
	if ss.wm != nil {
		paced = ss.wm.mode() == "wt"
	}
	if !paced || ss.srv.cfg.PaceMbps <= 0 {
		return 0
	}
	return int64(ss.srv.cfg.PaceMbps * 1e6)
}

func (ss *session) isClosed() bool {
	select {
	case <-ss.closed:
		return true
	default:
		return false
	}
}

// guard 는 세션 고루틴 하나를 감싼다: 패닉이나 오류가 나도 프로세스는 살리고 세션만 닫는다.
func (ss *session) guard(name string, f func() error) {
	go func() {
		defer func() {
			if r := recover(); r != nil {
				ss.logf("panic in=%s err=%v\n%s", name, r, debug.Stack())
				ss.Close("panic_" + name)
			}
		}()
		if err := f(); err != nil && !ss.isClosed() {
			ss.Close(fmt.Sprintf("%s: %v", name, err))
		}
	}()
}

// fail 은 ERR 까닭을 보내고 닫는다.
func (ss *session) fail(why string) {
	_ = ss.sendCtrl(proto.TypeErr, []byte(why))
	ss.Close(why)
}

func (ss *session) run() {
	defer func() {
		if r := recover(); r != nil {
			ss.logf("panic in=run err=%v\n%s", r, debug.Stack())
			ss.Close("panic_run")
		}
	}()
	ss.runAttach()
}

// ── attach: 공유 서버 시청자 ──

// joinWait 는 공유 서버가 올라오기를 기다리는 시간. 넘으면 hub.ErrStarting 을 보내고, 받는 쪽이 스스로 다시 붙는다. 그 답이 먼저 닿게
// 앱(12초)과 웹(20초)이 답을 기다리는 시간보다 짧아야 한다. 시험이 줄인다.
var joinWait = struct{ app, web time.Duration }{11 * time.Second, 17 * time.Second}

// runAttach 는 Hub 에 붙어(필요하면 서버를 띄운다) attach OK 를 보내고, 조작 길과 미디어 길(대기열 → 보내기)을 돌린다.
func (ss *session) runAttach() {
	h, wait := ss.hello, joinWait.app
	if ss.web != nil {
		wait = joinWait.web
	}
	info, err := ss.srv.hub.Join(ss.viewer, h.Params(ss.srv.cfg.BitRateKbps), h.Apply, wait)
	if err != nil {
		if !ss.isClosed() {
			ss.fail(err.Error())
		}
		return
	}
	var okErr error
	if ss.web != nil {
		// 웹: W_OK JSON. 미디어 길 기다리기(10초)는 여기서부터 센다.
		ss.wm.mu.Lock()
		ss.wm.since = time.Now()
		ss.wm.mu.Unlock()
		okErr = ss.sendCtrl(proto.TypeWOK, ss.webOK(info).encode())
	} else {
		port := uint16(ss.srv.udp.LocalAddr().(*net.UDPAddr).Port)
		ok := proto.AttachOK{OK: proto.OK{Session: ss.id, Token: ss.token, UDPPort: port, Name: info.Name, VideoCodec: info.VideoCodec},
			MaxFps: uint8(info.Params.MaxFps), AudioCodec: info.AudioCodec, MaxSize: uint16(info.Params.MaxSize),
			Viewers: uint8(info.Viewers), Features: ss.okFeatures()}
		if h.Settings != nil {
			ok.Settings = &info.Settings
		}
		okErr = ss.sendCtrl(proto.TypeOK, ok.Encode())
	}
	if err := okErr; err != nil {
		ss.Close("send_ok: " + err.Error())
		return
	}
	ss.logf("ready name=%q codec=%08x attach=1 fps=%d max_size=%d audio=%s viewers=%d gop_ms=%d bitrate_kbps=%d codec_pref=%s", info.Name, info.VideoCodec, info.Params.MaxFps, info.Params.MaxSize,
		proto.AudioCodecName(info.AudioCodec), info.Viewers, ss.viewer.GopMs(), info.Settings.BitRateKbps, proto.CodecPrefName(info.Settings.CodecPref))
	ss.imeReadyNow()

	ss.guard("ctrl_in", ss.ctrlIn)
	ss.guard("idle", ss.idleWatch)
	mp := ss.mediaPath()
	ss.guard("video_"+mp.name(), func() error {
		out, err := mp.openVideo()
		if err != nil {
			return err
		}
		return ss.pumpVideo(out)
	})
	if ss.viewer.HasAudio() {
		ss.guard("audio_"+mp.name(), func() error {
			out, err := mp.openAudio()
			if err != nil {
				return err
			}
			return ss.pumpAudio(out)
		})
	}
	ss.guard("stats", ss.statsLoop)
	ss.guard("stats_log", ss.statsLog)
}

func (ss *session) idleWatch() error {
	t := time.NewTicker(time.Second)
	defer t.Stop()
	for {
		select {
		case <-ss.closed:
			return nil
		case <-t.C:
			if time.Since(time.UnixMilli(ss.lastSeen.Load())) > ss.srv.cfg.IdleAfter {
				ss.Close("idle")
				return nil
			}
		}
	}
}

// statsLoop: 5초마다 클라이언트에 STATS(밀림·보낸 양).
func (ss *session) statsLoop() error {
	every := ss.srv.cfg.StatsEvery
	if every <= 0 {
		every = 5 * time.Second
	}
	t := time.NewTicker(every)
	defer t.Stop()
	var lastPkts, lastBytes int64
	last := time.Now()
	for {
		select {
		case <-ss.closed:
			return nil
		case now := <-t.C:
			p, b := ss.pkts.Load(), ss.bytes.Load()
			age, unsent := ss.ageMaxMs.Swap(0), ss.unsentMax.Swap(0)
			foldMax(ss, age, unsent)
			mode := ss.mode
			if ss.wm != nil {
				mode = ss.wm.mode()
			}
			// 버린 패킷(건너뛰기·소리 넘침)과 Hub 칸(PROTOCOL.md "Metric fields").
			v := ss.viewer
			skipN, dropN := v.Counts()
			vn, _ := ss.srv.hub.Status()
			gb, gov := ss.srv.hub.Gop()
			line := fmt.Sprintf("relay_mode=%s relay_pkts=%d relay_bytes=%d relay_age_max_ms=%d relay_unsent_max=%d relay_nack_n=%d relay_resent_n=%d relay_drop_n=%d viewers=%d skip_to_key_n=%d gop_ms=%d gop_bytes=%d gop_overflow_n=%d",
				mode, p-lastPkts, b-lastBytes, age, unsent, ss.nackN.Load(), ss.resentN.Load(), dropN,
				vn, skipN, v.GopMs(), gb, gov)
			if w := ss.wmWT(); w != nil {
				line += fmt.Sprintf(" wt_shard=%d wt_late_drop_n=%d wt_in_drop_n=%d", w.shardMax.Load(), w.lateDrop.Load(), w.inDrop.Load())
			}
			// 소리(시청자별): 받는 꼴, raw 블록(21.33ms)마다 부호화 시간 평균·최대(µs), 받은 소리 데이터 kbps.
			codec, avg, mx, ab := v.AudioStats()
			if !v.HasAudio() {
				codec = "off"
			}
			var kbps int64
			if el := now.Sub(last).Milliseconds(); el > 0 {
				kbps = ab * 8 / el
			}
			line += fmt.Sprintf(" aud_codec=%s aud_enc_us_avg=%d aud_enc_us_max=%d aud_enc_kbps=%d", codec, avg, mx, kbps)
			// 원격 입력기: 길 up|down, 붙은(마지막으로 본) 입력기 versionCode, 이 세션이 보낸 IME_EDIT·넘기지 못한 수(누적).
			line += fmt.Sprintf(" ime_link=%s ime_ver=%d ime_edit_n=%d ime_edit_drop_n=%d", upDown(ss.srv.imeLink.isUp()), ss.srv.imeLink.version(),
				ss.imeEditN.Load(), ss.imeDropN.Load()+ss.imeEditNotReady.Load())
			last = now
			lastPkts, lastBytes = p, b
			if err := ss.sendCtrl(proto.TypeStats, []byte(line)); err != nil {
				return err
			}
		}
	}
}

// foldMax 는 STATS 5초 창에서 비운 최대를 1분 줄 창·세션 전체 최대로 옮긴다.
func foldMax(ss *session, age, unsent int64) {
	obs.Max(&ss.ageMin, age)
	obs.Max(&ss.ageAll, age)
	obs.Max(&ss.unsentMin, unsent)
	obs.Max(&ss.unsentAll, unsent)
}

// logSnap 은 1분 줄의 델타를 내려고 누적 셈을 한 번에 읽은 것.
type logSnap struct {
	pkts, bytes, nack, resent, nackMiss, paceMs, sendErr, stray, ctrl, skip, drop int64
	resync, resyncWait, resyncBytes                                               int64
}

func (ss *session) snap() logSnap {
	s := logSnap{pkts: ss.pkts.Load(), bytes: ss.bytes.Load(), nack: ss.nackN.Load(), resent: ss.resentN.Load(), nackMiss: ss.nackMissN.Load(),
		paceMs: ss.paceWaitNs.Load() / 1e6, sendErr: ss.udpSendErr.Total.Load(), stray: ss.udpStray.Total.Load(), ctrl: ss.ctrlN.Load()}
	if v := ss.viewer; v != nil {
		s.skip, s.drop = v.Counts()
		s.resync, s.resyncWait, s.resyncBytes = v.ResyncCounts()
	}
	return s
}

// statsLog: 세션마다 1분 한 줄을 중계기 로그에(5초 STATS 는 클라이언트로만 가 조작 길이 막히면 함께 잃는다).
// statsLoop 와 따로 돈다(STATS 쓰기가 10초 막혀도 이 줄은 제때). 칸은 지난 줄 뒤로의 델타·최대:
// `session id=… stats mode=… secs=… kbps=… pkts=… nack_n=… resent_n=… nack_miss_n=… age_max_ms=… unsent_max=… pace_wait_ms=…
// udp_send_err_n=… udp_stray_n=… ctrl_n=… rtt_n=… rtt_min_ms=… rtt_avg_ms=… rtt_max_ms=…` + attach 면 ` drop_n=… skip_to_key_n=… q_v_max_kb=… q_a_max_kb=… viewers=… src_… resync_n=… resync_wait_n=… resync_kb=…`.
func (ss *session) statsLog() error {
	every := ss.srv.cfg.StatsLogEvery
	if every <= 0 {
		every = time.Minute
	}
	t := time.NewTicker(every)
	defer t.Stop()
	prev, last := ss.snap(), time.Now()
	for {
		select {
		case <-ss.closed:
			return nil
		case now := <-t.C:
			cur, el := ss.snap(), now.Sub(last)
			var kbps int64
			if ms := el.Milliseconds(); ms > 0 {
				kbps = (cur.bytes - prev.bytes) * 8 / ms
			}
			mode := ss.mode
			if ss.wm != nil {
				mode = ss.wm.mode()
			}
			age := max(ss.ageMin.Swap(0), ss.ageMaxMs.Load())
			unsent := max(ss.unsentMin.Swap(0), ss.unsentMax.Load())
			line := fmt.Sprintf("stats mode=%s secs=%.0f kbps=%d pkts=%d nack_n=%d resent_n=%d nack_miss_n=%d age_max_ms=%d unsent_max=%d pace_wait_ms=%d udp_send_err_n=%d udp_stray_n=%d ctrl_n=%d %s",
				mode, el.Seconds(), kbps, cur.pkts-prev.pkts, cur.nack-prev.nack, cur.resent-prev.resent, cur.nackMiss-prev.nackMiss, age, unsent,
				cur.paceMs-prev.paceMs, cur.sendErr-prev.sendErr, cur.stray-prev.stray, cur.ctrl-prev.ctrl, ss.rtt.takeWin())
			if v := ss.viewer; v != nil {
				qv, qa := v.QueuePeak()
				vn, _ := ss.srv.hub.Status()
				src, _ := ss.srv.hub.ViewerSrc(v)
				line += fmt.Sprintf(" drop_n=%d skip_to_key_n=%d q_v_max_kb=%d q_a_max_kb=%d viewers=%d %s resync_n=%d resync_wait_n=%d resync_kb=%d",
					cur.drop-prev.drop, cur.skip-prev.skip, qv, qa, vn, src.Format(el),
					cur.resync-prev.resync, cur.resyncWait-prev.resyncWait, (cur.resyncBytes-prev.resyncBytes)>>10)
			}
			ss.logf("%s", line)
			prev, last = cur, now
		}
	}
}

// spike 는 시험용 지연 급등(TEST_SPIKE_MS·TEST_EVERY_S). 기본 꺼짐.
func (ss *session) spike() {
	cfg := ss.srv.cfg
	if cfg.TestSpike <= 0 || cfg.TestEvery <= 0 {
		return
	}
	el := time.Since(ss.started)
	if el%cfg.TestEvery < cfg.TestSpike {
		time.Sleep(cfg.TestSpike - el%cfg.TestEvery)
	}
}
