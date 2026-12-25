// Package hub 는 공유 scrcpy 서버 하나를 띄우고 그 영상·소리를 붙은 시청자 모두에게 나눠 보낸다(protocol/PROTOCOL.md "Shared server · attach").
//
// 구조
//   - sharedServer 는 서버 하나(scid 0x7fffXXXX)와 그 adb 연결: shell v2(서버 출력·종료), 영상·소리·조작 스트림. 고루틴 넷이
//     각각을 끝없이 읽는다(adb 연결 하나에 스트림이 함께 실려, 하나라도 안 읽으면 다른 스트림까지 막힌다). shared.go.
//   - 영상·소리 읽기 고루틴은 패킷마다 hub.mu 를 잡고 GOP 기억을 고친 뒤 시청자마다 대기열(pktQueue, queue.go)에 넣는다. 넣기는
//     막히지 않는다. 시청자마다 보내기 고루틴(세션 쪽)이 자기 대기열을 꺼내(Viewer.NextVideo·NextAudio) 자기 길로 보낸다.
//     느린 시청자는 자기 대기열만 넘친다.
//   - 소리는 시청자가 고른 꼴의 트랙(audioTrack, track.go)을 거친다. raw 는 그대로, flac·opus 는 꼴마다 부호기 하나(제 고루틴)가
//     부호화해 그 꼴의 시청자 모두에게 나눈다. 그 꼴의 마지막 시청자가 나가면 부호기를 멈춘다.
//   - 다시 띄우기(캡처 리셋·설정·서버 끝남)는 시청자를 그대로 두고 서버만 바꾼다: 기억을 비우고, 새 서버의 패킷(세션 메타·설정·
//     키프레임)이 같은 대기열로 이어서 들어간다.
//   - 늦게 붙는 시청자: hub.mu 안에서 기억(세션 메타·영상 설정·GOP, 소리 코덱·설정)을 대기열에 먼저 넣고 등록한다. 같은 잠금 안이라
//     빠지거나 겹치는 패킷이 없다.
//
// 잠금: hub.mu(상태·시청자·기억) → pktQueue.mu 순서로만 잡는다. startMu 는 서버 띄우기·끝내기를 한 번에 하나씩(hub.mu 밖에서).
// ctrlMu 는 조작 소켓 쓰기를 틀 하나씩 차례로.
package hub

import (
	"errors"
	"fmt"
	"log"
	"strconv"
	"sync"
	"sync/atomic"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
	"github.com/tunameatball/scrcpy-relay/relay/internal/scrcpy"
)

const (
	// 마지막 시청자가 나간 뒤 서버를 끝내기까지(Config.Idle 로 바꾼다).
	SharedIdle = 60 * time.Second
	// 시청자 상한(대역폭 기준).
	MaxViewers = 3
	// 시청자 대기열 상한: 넘치면 영상은 다음 키프레임까지 건너뛰고 소리는 넘친 만큼 버린다.
	viewerQueueAge   = 2 * time.Second
	viewerQueueBytes = 4 << 20
	// GOP 기억 상한. 넘으면 다음 키프레임까지 기억하지 않는다(늦게 붙는 시청자는 키프레임을 기다린다).
	// 미리 넣은 GOP 는 대기열 넘침 셈(바이트·나이)에 들지 않는다(queue.go over).
	// 가장 높은 비트레이트(25Mbps)로 키 간격 2.5초면 7.8MB 다. 장면에 따라 평균을 넘는 몫까지 넉넉히 둔다.
	gopMaxBytes = 12 << 20
	// 1분 안에 이만큼 다시 띄우면 그만둔다(서버가 곧바로 죽는 고리).
	maxRestartsPerMin = 5
	// 서버 끝내기 adb shell 에 주는 시간의 기본값(Config.KillTimeout 이 0 일 때).
	defaultKillTimeout = 3 * time.Second
	// 설정을 바꿔 다른 기기를 닫은 뒤 이만큼은 혼자 붙은 기기도 바뀐 값을 따른다. 닫힌 기기는 곧 되붙는데, 바꾼 기기가 마침 끊겨 있으면 혼자로 보여
	// 자기 값으로 되돌린다. 그러면 두 기기가 번갈아 서버를 다시 띄울 수 있다. 조용한 연결을 닫기까지의 기본 시간(IDLE_S 15초)과 같게 둔다.
	changeGuard = 15 * time.Second
)

// Join 이 돌려주는 오류 중 앱에 그대로 보내는 까닭(ERR).
var (
	ErrTooManyViewers = errors.New("too_many_viewers")
	ErrBadSettings    = errors.New("bad_settings")
	// ErrStarting: 기기가 느려 서버가 아직 뜨는 중이다(띄우기는 계속한다). 앞부분이 shared_start_failed 라 옛 웹(0.3.1 이하)도 스스로 다시 붙는다.
	// 다른 까닭은 오류 화면에서 멈춘다.
	ErrStarting = errors.New("shared_start_failed: starting")
)

// Status 의 state 값.
const (
	StateDown     = "down"
	StateStarting = "starting"
	StateUp       = "up"
)

// Config 는 Hub 설정.
type Config struct {
	AdbAddr     string        // Redroid adbd(192.0.2.10:5555)
	Idle        time.Duration // 마지막 시청자가 나간 뒤 서버를 끝내기까지(0 이면 SharedIdle)
	KillTimeout time.Duration // 서버 끝내기 adb shell 에 주는 시간(0 이면 3초)
	// SharedPrefix 는 공유 서버 scid 의 위 16비트(0 이면 proto.SharedPrefix = 0x7fff). 개발 중계기가 운영 공유 서버와
	// 섞이지 않게 다른 값(예 0x7ffe)을 쓴다. 시작·끝 쓸기도 이 접두만 쓴다.
	SharedPrefix uint16
	BitRateKbps  int // 시청자가 말하지 않을 때의 비트레이트(0 이면 proto.DefaultBitRateKbps)
	// OnStart 는 공유 서버가 뜰 때마다(why=first|settings|own|codec|capture_reset|exit) 부른다(막지 않게 부르는 쪽이 go). 화면 키보드 맞추기.
	OnStart func(why string)
}

// Prefix 는 이 Hub 의 공유 서버 접두.
func (h *Hub) Prefix() uint16 {
	if h.cfg.SharedPrefix != 0 {
		return h.cfg.SharedPrefix
	}
	return proto.SharedPrefix
}

// ── Hub ──

type Hub struct {
	cfg  Config
	encs scrcpy.Encoders // 고른 영상 인코더(startMu)
	// 아직 끝나지 않은 띄우기·끝내기 수. 중계기 Shutdown 이 기다린다(Pending).
	pending atomic.Int64

	mu       sync.Mutex
	state    string
	params   proto.ServerParams
	cur      *sharedServer // up 일 때만
	epoch    int           // 띄우기·끝내기마다 하나씩(늦게 끝난 띄우기를 알아본다)
	ready    chan struct{} // 지금 띄우기가 끝나면 닫힌다
	lastErr  error
	viewers  map[*Viewer]struct{}
	idleGen  int
	idle     *time.Timer
	restarts []time.Time
	changeAt time.Time // 설정을 바꿔 다른 기기를 닫은 때(changeGuard)
	h265     h265State
	noCap    bool // 마지막으로 뜬 서버의 인코더가 비트레이트를 지키지 않는다: 그 값만 달라서는 다시 띄우지 않는다

	// 기억(GOP)
	meta          *proto.Packet
	vconf         []proto.Packet
	lastWasConfig bool
	gop           []proto.Packet
	gopBytes      int
	gopOverflowN  int64 // GOP 가 상한을 넘어 다음 키까지 기억하지 않은 횟수(누적)
	gopOK         bool
	gopAt         time.Time
	keyIntMs      int64  // 지켜본 키 간격(ms, EWMA, 0 은 모른다). 다시 맞추기 판단
	acodec        uint32 // 공유 서버 소리 스트림의 첫 u32(늘 raw)
	acodecOK      bool
	tracks        map[uint8]audioTrack // 쓰는 소리 꼴마다 하나

	startMu sync.Mutex
	closed  bool // Shutdown 뒤에는 새로 붙이지 않는다(hub.mu)
	ctrlMu  sync.Mutex

	// 로그 수치: 원천 영상 재기(hub.mu), 서버가 없어 버린 CTRL 수(누적)
	src       srcTrack
	ctrlDropN atomic.Int64

	// 시험용(0 이면 기본값)
	idleAfter time.Duration
}

func New(cfg Config) *Hub {
	if cfg.KillTimeout <= 0 {
		cfg.KillTimeout = defaultKillTimeout
	}
	if cfg.BitRateKbps == 0 {
		cfg.BitRateKbps = proto.DefaultBitRateKbps
	}
	h := &Hub{cfg: cfg, state: StateDown, viewers: map[*Viewer]struct{}{}, tracks: map[uint8]audioTrack{}, idleAfter: cfg.Idle}
	h.src.reset()
	h.src.winFrom = time.Now()
	if h.idleAfter <= 0 {
		h.idleAfter = SharedIdle
	}
	return h
}

// Gop 은 지금 기억한 GOP 크기와 공유 서버가 GOP 를 상한에 걸려 버린 누적 횟수(STATS gop_bytes·gop_overflow_n).
func (h *Hub) Gop() (bytes int, overflowN int64) {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.gopBytes, h.gopOverflowN
}

// Status 는 HEALTH·1분 stats 줄의 viewers·shared.
func (h *Hub) Status() (viewers int, state string) {
	h.mu.Lock()
	defer h.mu.Unlock()
	return len(h.viewers), h.state
}

// Pending 은 아직 끝나지 않은 서버 띄우기·끝내기 수(중계기 Shutdown 이 0 이 되기를 기다린다).
func (h *Hub) Pending() int64 { return h.pending.Load() }

// SweepOrphans 는 시작할 때 한 번: 앞 중계기가 남긴 공유 서버를 끝낸다. startMu 는 여기서(Serve 전에) 잡아, 첫 Join 의
// 띄우기가 반드시 이 쓸기 뒤에 오게 한다(새로 띄운 것을 쓸지 않게). 쓸기 자체는 뒤에서.
func (h *Hub) SweepOrphans() {
	h.startMu.Lock()
	go func() {
		defer h.startMu.Unlock()
		r := scrcpy.KillSharedOrphans(h.cfg.AdbAddr, h.Prefix(), h.cfg.KillTimeout)
		log.Printf("shared orphan_kill why=start result=%s n=%s err=%v", r.Result, r.N, r.Err)
	}()
}

// fillLocked 는 0.2.x 시청자가 말하지 않은 값(비트레이트·코덱 바람)을 채운다: 서버가 있으면 지금 값, 없으면 기본값.
func (h *Hub) fillLocked(p proto.ServerParams) proto.ServerParams {
	if p.BitRateKbps == 0 {
		if h.state == StateDown {
			p.BitRateKbps, p.CodecPref = h.cfg.BitRateKbps, proto.CodecPrefAuto
		} else {
			p.BitRateKbps, p.CodecPref = h.params.BitRateKbps, h.params.CodecPref
		}
	}
	return p
}

// pickLocked 는 이 시청자가 실은 설정을 쓸지(PickOwn·PickApply) 지금 값을 따를지(PROTOCOL.md "Whose settings are used"). 다른 기기는 같은
// 기기의 옛 세션을 뺀 시청자다: 끊겼다 되붙는 기기가 자기 옛 세션 때문에 혼자가 아닌 것으로 보이지 않게.
func (h *Hub) pickLocked(v *Viewer, apply bool, now time.Time) (pick uint8, others int) {
	for o := range h.viewers {
		if o != v && !v.sameDevice(o) {
			others++
		}
	}
	switch {
	case apply:
		pick = proto.PickApply
	case h.state == StateDown:
		pick = proto.PickOwn
	case !v.own || others > 0:
		pick = proto.PickFollow
	case !h.changeAt.IsZero() && now.Sub(h.changeAt) < changeGuard:
		pick = proto.PickRecentChange
	default:
		pick = proto.PickOwn
	}
	return pick, others
}

// needRestartLocked 는 [want] 로 바꾸려면 서버를 다시 띄워야 하는지. 코덱 바람은 고른 코덱이 달라질 때만.
func (h *Hub) needRestartLocked(want proto.ServerParams) bool {
	now := h.params
	if h.h265.now != 0 && want.CodecPref != now.CodecPref {
		if c, _ := h.pickCodecLocked(want.CodecPref); c != h.h265.now {
			return true
		}
	}
	return want.MaxFps != now.MaxFps || want.MaxSize != now.MaxSize || (want.BitRateKbps != now.BitRateKbps && !h.noCap)
}

// Join 은 시청자를 붙인다. 서버가 없으면 [want] 로 띄운다. 있으면 [want] 를 쓸지 pickLocked 가 고르고, 쓰는데 값이 다르면 다른 시청자를 닫고
// (settings_changed) 다시 띄운다.
// 서버가 올라오면 기억을 대기열에 먼저 넣고 돌아온다. [wait] 안에 못 올라오면 ErrStarting(띄우기는 계속한다).
func (h *Hub) Join(v *Viewer, want proto.ServerParams, apply bool, wait time.Duration) (JoinInfo, error) {
	if want.Validate() != nil {
		return JoinInfo{}, ErrBadSettings
	}
	h.mu.Lock()
	// 세션이 Join 전에 이미 닫혔으면(같은 접두 HELLO 가 잇따르거나 끝내는 중) 붙이지 않는다. 붙이면 Leave 가 다시 오지 않아
	// 자리 하나를 차지하고 60초 멈춤도 영영 안 온다.
	select {
	case <-v.done:
		h.mu.Unlock()
		return JoinInfo{}, errors.New("viewer closed")
	default:
	}
	if h.closed {
		h.mu.Unlock()
		return JoinInfo{}, errors.New("shared server shutting down")
	}
	if len(h.viewers) >= MaxViewers {
		n := len(h.viewers)
		h.mu.Unlock()
		log.Printf("hub reject viewer=%s prefix=%04x reason=too_many_viewers viewers=%d", v.name, v.prefix, n)
		return JoinInfo{}, ErrTooManyViewers
	}
	h.viewers[v] = struct{}{}
	h.disarmIdle()
	var kick []*Viewer
	now := time.Now()
	want = h.fillLocked(want)
	pick, others := h.pickLocked(v, apply, now)
	use, restart := pick == proto.PickOwn || pick == proto.PickApply, false
	switch {
	case use && h.state == StateDown:
		h.params = want
		h.h265.blocked = false
		h.beginStart("first")
	case use && h.needRestartLocked(want):
		restart = true
		kick = h.dropOthersLocked(v, others, now)
		why := "settings"
		if pick == proto.PickOwn {
			why = "own"
		}
		log.Printf("shared restart why=%s from=%q to=%q kicked=%d", why, h.params.String(), want.String(), len(kick))
		h.params = want
		h.beginStart(why)
	case use:
		h.params = want // 다시 띄우지 않아도 되는 값만 다르다: 적어 두고 다음에 띄울 때 쓴다
		if c, why := h.pickCodecLocked(want.CodecPref); c == h.h265.now {
			h.h265.why = why
		}
	}
	if !restart && h.h265.now == proto.CodecH265 && !v.h265 {
		// 이 시청자는 떠 있는 H.265 를 풀지 못한다: 모두 받을 수 있는 H.264 로.
		restart = true
		kick = h.dropOthersLocked(v, others, now)
		log.Printf("shared restart why=codec viewer=%s prefix=%04x kicked=%d", v.name, v.prefix, len(kick))
		h.beginStart("codec")
	}
	log.Printf("hub join_pick viewer=%s prefix=%04x web=%t why=%s others=%d mine=%q used=%q restart=%t", v.name, v.prefix, v.web, proto.PickName(pick), others,
		want.String(), h.params.String(), restart)
	h.mu.Unlock()
	for _, o := range kick {
		o.kick("settings_changed")
	}
	deadline := time.NewTimer(wait)
	defer deadline.Stop()
	for {
		h.mu.Lock()
		if _, ok := h.viewers[v]; !ok {
			h.mu.Unlock()
			return JoinInfo{}, errors.New("viewer closed")
		}
		switch h.state {
		case StateUp:
			if v.aq != nil {
				v.track = h.trackFor(v.wantAudio).codec()
			} else {
				v.track = proto.AudioCodecRaw // 소리를 받지 않으면 부호기를 만들지 않는다
			}
			v.aud.codec.Store(uint32(v.track))
			v.vcodec = h.cur.codec
			info := JoinInfo{Name: h.cur.name, VideoCodec: h.cur.codec, Params: h.params, AudioCodec: v.track, Viewers: len(h.viewers),
				Settings: proto.OKSettings{BitRateKbps: uint32(h.cur.encoder.BitRateKbps(h.cur.params)), CapSupported: h.cur.encoder.CapSupported(), Encoder: h.cur.encoder.Name,
					CodecPref: h.params.CodecPref, CodecAvail: h.h265.avail(), CodecWhy: h.h265.why, HasPick: v.own, Pick: pick}}
			h.prefillLocked(v)
			v.active = true
			h.mu.Unlock()
			return info, nil
		case StateDown:
			err := h.lastErr
			if err == nil {
				err = errors.New("shared server down")
			}
			h.removeLocked(v)
			h.mu.Unlock()
			return JoinInfo{}, err
		}
		ready := h.ready
		h.mu.Unlock()
		select {
		case <-ready:
		case <-v.done:
			h.Leave(v)
			return JoinInfo{}, errors.New("viewer closed")
		case <-deadline.C:
			h.Leave(v)
			log.Printf("hub join_wait_over viewer=%s prefix=%04x wait_ms=%d state=starting", v.name, v.prefix, wait.Milliseconds())
			return JoinInfo{}, ErrStarting
		}
	}
}

// dropOthersLocked 는 [v] 말고 모두를 뺀다(부르는 쪽이 settings_changed 로 닫는다). 곧 되붙을 것이므로 그들이 못 받는 코덱은 다음 띄우기에서 고르지 않는다.
func (h *Hub) dropOthersLocked(v *Viewer, others int, now time.Time) (kick []*Viewer) {
	for o := range h.viewers {
		if o != v {
			kick = append(kick, o)
			delete(h.viewers, o)
			if !o.h265 && (v == nil || !v.sameDevice(o)) {
				h.h265.kickedOld = true
			}
		}
	}
	h.pruneTracksLocked()
	if others > 0 {
		h.changeAt = now
	}
	return kick
}

// prefillLocked: 세션 메타 · 영상 설정 · GOP, 소리 코덱 · 소리 설정을 먼저.
func (h *Hub) prefillLocked(v *Viewer) {
	var vi []Item
	if h.meta != nil {
		vi = append(vi, Item{kind: qVideo, p: *h.meta})
	}
	for _, c := range h.vconf {
		vi = append(vi, Item{kind: qVideo, p: c})
	}
	if h.gopOK {
		for i, g := range h.gop {
			vi = append(vi, Item{kind: qVideo, p: g, key: i == 0})
		}
		v.gopMs.Store(time.Since(h.gopAt).Milliseconds())
	}
	v.vq.prefill(vi, !h.gopOK)
	if v.aq != nil {
		var ai []Item
		t := h.tracks[v.track]
		// 설정 패킷은 코덱 뒤에만(코덱을 아직 모르면 readAudio 가 코덱 → 설정 차례로 넣는다). 코덱보다 먼저 가면
		// UDP 시청자가 codec=0 으로 보고 소리를 끈다.
		if h.acodecOK {
			ai = append(ai, Item{kind: qAudioCodec, codec: t.streamCodec(h.acodec)})
			if c := t.config(); c != nil {
				ai = append(ai, Item{kind: qAudio, p: *c})
			}
		} else {
			v.confPending = t.config() != nil
		}
		v.aq.prefill(ai, false)
	}
}

// announceCodecLocked 는 서버 소리 코덱을 알게 됐을 때: 붙어 있는 시청자마다 코덱 → (그 꼴의 부호기 설정) 차례로 넣는다.
// 설정은 붙을 때 코덱을 몰라 미뤄 둔 것이다(prefillLocked).
func (h *Hub) announceCodecLocked(codec uint32) {
	h.acodec, h.acodecOK = codec, true
	for v := range h.viewers {
		if v.active && v.aq != nil {
			t := h.tracks[v.track]
			v.aq.push(Item{kind: qAudioCodec, codec: t.streamCodec(codec)})
			if c := t.config(); c != nil && v.confPending { // 다시 띄운 서버(같은 꼴)에는 설정을 또 보내지 않는다
				v.aq.push(Item{kind: qAudio, p: *c})
			}
			v.confPending = false
		}
	}
}

// Leave 는 시청자를 뗀다. 마지막이면 SharedIdle 뒤 서버를 끝낸다.
func (h *Hub) Leave(v *Viewer) {
	h.mu.Lock()
	h.removeLocked(v)
	h.mu.Unlock()
}

func (h *Hub) removeLocked(v *Viewer) {
	if _, ok := h.viewers[v]; !ok {
		return
	}
	delete(h.viewers, v)
	v.active = false
	h.pruneTracksLocked()
	if len(h.viewers) == 0 && h.state != StateDown {
		h.armIdle()
	}
}

func (h *Hub) disarmIdle() {
	h.idleGen++
	if h.idle != nil {
		h.idle.Stop()
		h.idle = nil
	}
}

func (h *Hub) armIdle() {
	h.disarmIdle()
	gen := h.idleGen
	h.idle = time.AfterFunc(h.idleAfter, func() {
		h.mu.Lock()
		if gen != h.idleGen || len(h.viewers) > 0 || h.state == StateDown {
			h.mu.Unlock()
			return
		}
		old := h.stopLocked()
		life := lifeOf(old)
		h.mu.Unlock()
		log.Printf("shared stop why=idle idle_s=%.0f%s", h.idleAfter.Seconds(), life)
		h.retire(old)
	})
}

// Ctrl 은 시청자의 CTRL 틀 하나를 조작 소켓에 통째로 넣는다(다른 시청자의 틀과 섞이지 않게 차례로). 서버가 없으면 버린다.
func (h *Hub) Ctrl(p []byte) error {
	h.mu.Lock()
	s := h.cur
	h.mu.Unlock()
	if s == nil {
		h.ctrlDropN.Add(1) // 1분 stats 줄 ctrl_drop_n
		return nil
	}
	h.ctrlMu.Lock()
	defer h.ctrlMu.Unlock()
	_, err := s.control.Write(p)
	return err
}

// CtrlDrops 는 서버가 없어(다시 띄우는 중) 버린 CTRL 틀 수(누적).
func (h *Hub) CtrlDrops() int64 { return h.ctrlDropN.Load() }

// Shutdown 은 서버를 끝낸다(SIGTERM). 끝내기는 Pending 으로 중계기 Shutdown 이 기다린다.
func (h *Hub) Shutdown() {
	h.mu.Lock()
	h.closed = true
	h.disarmIdle()
	if h.state == StateDown {
		h.mu.Unlock()
		return
	}
	old := h.stopLocked()
	life := lifeOf(old)
	h.mu.Unlock()
	log.Printf("shared stop why=shutdown%s", life)
	h.retire(old)
}

// stopLocked 는 서버를 내린다(끝내기는 retire). 띄우는 중이면 그 띄우기가 스스로 끝낸다(epoch).
func (h *Hub) stopLocked() *sharedServer {
	h.epoch++
	old := h.cur
	h.cur = nil
	h.state = StateDown
	h.h265.now = 0
	h.lastErr = errors.New("shared server stopped")
	h.clearCacheLocked()
	return old
}

func (h *Hub) clearCacheLocked() {
	h.meta, h.vconf, h.lastWasConfig = nil, nil, false
	h.gop, h.gopBytes, h.gopOK = nil, 0, false
	h.keyIntMs = 0
	h.acodecOK = false
	for _, t := range h.tracks {
		t.reset()
	}
}

// retire 는 옛 서버의 adb 를 닫고 그 scid 를 끝낸다(뒤에서, Shutdown 이 기다린다).
func (h *Hub) retire(old *sharedServer) {
	if old == nil {
		return
	}
	old.close()
	h.pending.Add(1)
	go func() {
		defer h.pending.Add(-1)
		// 띄우기·끝내기는 한 번에 하나: 멈춘 바로 뒤 Join 이 새 서버를 띄워도 옛 서버를 먼저 끝낸다(둘이 같이 돌지 않게).
		h.startMu.Lock()
		defer h.startMu.Unlock()
		h.kill(old.scid)
	}()
}

func (h *Hub) kill(scid uint32) {
	t0 := time.Now()
	r := scrcpy.KillServer(h.cfg.AdbAddr, scid, h.cfg.KillTimeout)
	e := "-"
	if r.Err != nil {
		e = strconv.Quote(r.Err.Error())
	}
	log.Printf("shared server_kill scid=%08x result=%s n=%s ms=%d err=%s", scid, r.Result, r.N, time.Since(t0).Milliseconds(), e)
}

// beginStart 는 (지금 서버가 있으면 끝내고) 새 서버를 뒤에서 띄운다. hub.mu 를 잡고 부른다.
func (h *Hub) beginStart(why string) {
	h.epoch++
	ep := h.epoch
	old := h.cur
	h.cur = nil
	h.state = StateStarting
	h.lastErr = nil
	h.h265.begin(why)
	ready := make(chan struct{})
	h.ready = ready
	h.clearCacheLocked()
	params := h.params
	h.pending.Add(1) // 띄우는 동안 Shutdown 이 기다린다(띄운 서버를 끝낼 수 있게)
	go func() {
		defer h.pending.Add(-1)
		h.doStart(ep, old, params, ready, why)
	}()
}

func (h *Hub) stale(ep int) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	return ep != h.epoch
}

func (h *Hub) doStart(ep int, old *sharedServer, params proto.ServerParams, ready chan struct{}, why string) {
	defer close(ready)
	h.startMu.Lock()
	defer h.startMu.Unlock()
	if old != nil {
		old.close()
		h.kill(old.scid) // 새 서버보다 먼저(가상 화면·인코더가 둘이 되지 않게)
	}
	if h.stale(ep) {
		return
	}
	t0 := time.Now()
	lostN := 0
	s, pushed, err := h.startShared(ep, params, t0)
	for err != nil && h.h265StartFailed(ep, why, err, time.Since(t0), &lostN) {
		s, pushed, err = h.startShared(ep, params, t0)
	}
	h.encs.Started(err == nil)
	h.mu.Lock()
	if ep != h.epoch {
		h.mu.Unlock()
		if s != nil {
			s.close()
			h.kill(s.scid)
		}
		return
	}
	if err != nil {
		h.state = StateDown
		h.h265.now = 0
		h.lastErr = fmt.Errorf("shared_start: %v", err)
		var kick []*Viewer
		for v := range h.viewers {
			if v.active {
				kick = append(kick, v)
				delete(h.viewers, v)
			}
		}
		h.pruneTracksLocked()
		h.mu.Unlock()
		log.Printf("shared start_fail why=%s %s ms=%d err=%q", why, params, time.Since(t0).Milliseconds(), err.Error())
		// 닫기(ERR 보내기, 시청자마다 길면 10초)는 startMu 밖에서: 다음 띄우기를 늦추지 않게.
		go func() {
			for _, v := range kick {
				v.kick("shared_start_failed")
			}
		}()
		return
	}
	s.startAt = t0
	h.src.reset()
	h.cur = s
	h.state = StateUp
	h.noCap = !s.encoder.CapSupported()
	// 시청자를 둔 채 다시 띄웠는데 코덱이 달라졌다: 디코더를 새로 만들어야 하니 되붙게 한다.
	var kick []*Viewer
	for v := range h.viewers {
		if v.active && v.vcodec != s.codec {
			kick = append(kick, v)
			delete(h.viewers, v)
		}
	}
	h.pruneTracksLocked()
	if len(kick) > 0 && len(h.viewers) == 0 {
		h.armIdle()
	}
	codecWhy := h.h265.why
	earlyWhy, earlyDetail := s.earlyWhy, s.earlyDetail
	h.mu.Unlock()
	if earlyWhy != "" {
		defer h.serverGone(s, earlyWhy, earlyDetail+" early=1")
	}
	if len(kick) > 0 {
		log.Printf("shared codec_changed codec=%s kicked=%d", codecName(s.codec), len(kick))
		go func() {
			for _, v := range kick {
				v.kick("settings_changed")
			}
		}()
	}
	if s.encoder.H265 {
		time.AfterFunc(noKeyLimit(), func() { h.checkFirstKey(s) })
	}
	log.Printf("shared start scid=%08x fps=%d audio_codec=raw max_size=%d ms=%d jar_pushed=%t name=%q why=%s encoder=%s bitrate_kbps=%d cap=%t codec=%s codec_why=%d",
		s.scid, params.MaxFps, params.MaxSize, time.Since(t0).Milliseconds(), pushed, s.name, why, s.encoder.Label(), s.encoder.BitRateKbps(params), s.encoder.CapSupported(), codecName(s.codec), codecWhy)
	if h.cfg.OnStart != nil {
		h.cfg.OnStart(why)
	}
	go h.readVideo(s)
	go h.readAudio(s)
	go h.readControl(s)
}

// lifeOf 는 stop·restart 줄 끝에 붙는 서버 수명 요약(앞 빈칸 포함, 서버가 없으면 빈 글, hub.mu).
func lifeOf(s *sharedServer) string {
	if s == nil {
		return ""
	}
	return " " + s.lifeLocked()
}

// serverGone 은 서버가 멈췄거나(캡처 리셋) 끝났을 때. 지금 서버의 일이면 시청자를 둔 채 다시 띄운다.
func (h *Hub) serverGone(s *sharedServer, why, detail string) {
	h.mu.Lock()
	if h.cur != s || h.state != StateUp {
		if h.state == StateStarting && s.earlyWhy == "" {
			s.earlyWhy, s.earlyDetail = why, detail
		}
		h.mu.Unlock()
		return
	}
	now := time.Now()
	if s.encoder.H265 && why != "capture_reset" && !s.adbLost() {
		kick := h.h265FailedLocked(s, why, detail, now)
		h.mu.Unlock()
		for _, v := range kick {
			v.kick("settings_changed")
		}
		return
	}
	recent := h.restarts[:0]
	for _, t := range h.restarts {
		if now.Sub(t) < time.Minute {
			recent = append(recent, t)
		}
	}
	h.restarts = recent
	life := lifeOf(s)
	if len(h.restarts) >= maxRestartsPerMin {
		old := h.stopLocked()
		var kick []*Viewer
		for v := range h.viewers {
			kick = append(kick, v)
			delete(h.viewers, v)
		}
		h.pruneTracksLocked()
		h.disarmIdle()
		h.mu.Unlock()
		log.Printf("shared stop why=restart_loop restarts=%d last=%s scid=%08x%s", maxRestartsPerMin, why, s.scid, life)
		h.retire(old)
		for _, v := range kick {
			v.kick("shared_restart_loop")
		}
		return
	}
	h.restarts = append(h.restarts, now)
	log.Printf("shared restart why=%s scid=%08x viewers=%d %s%s", why, s.scid, len(h.viewers), detail, life)
	h.beginStart(why)
	h.mu.Unlock()
}
