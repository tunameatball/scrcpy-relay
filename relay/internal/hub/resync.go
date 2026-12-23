package hub

// 다시 맞추기(resync, protocol/PROTOCOL.md "다시 맞추기"): 세션 중간에 한 시청자의 디코드 줄이 끊기면(앱 RESYNC, bit6 시청자의
// 영상 대기열 넘침) GOP 기억(붙을 때 먼저 넣는 그것)을 그 시청자 대기열에 다시 넣는다. Redroid 인코더는 키 요청을 무시하고
// 150 프레임(약 2.5초)마다만 키를 내, 다음 키를 기다리면 최대 2.5초 멈춘다. 따라잡기가 다음 키보다 먼저 끝날 때만 보낸다(DecideResync).

import (
	"log"
	"math"
	"strconv"
	"time"
)

// 상수: protocol/constants.json resync(constants_test.go). MAX_BYTES 는 GOP 기억 상한과 같다: 보낼지는 크기가 아니라 회선 여유(catchup)로 정한다.
const (
	resyncMaxBytes        = gopMaxBytes
	resyncMarginMs        = 150
	resyncDefaultKeyIntMs = 2500
	resyncMinAgeMs        = 100
	resyncBusy            = 300 * time.Millisecond
	// capMinDrain: 먼저 넣은 것을 이보다 빨리 비우면 속도(cap)를 재지 않는다(작은 GOP 가 소켓 버퍼로 곧바로 빠지면 무한대가 된다).
	capMinDrain = 50 * time.Millisecond
	// resyncLogGap: resync 줄은 시청자마다 첫 번과 그 뒤 10초에 한 줄(사이는 n= 에 센다, viewer_overflow 와 같다).
	resyncLogGap = 10 * time.Second
	// 멈춘 화면: 안드로이드는 화면이 바뀌지 않으면 앞 프레임을 100ms 마다(scrcpy 의 repeat-previous-frame-after) 열 번까지만 인코더에 다시 넣고
	// 그친다. 프레임이 없으면 키도 없으므로, 키 간격으로 남은 때를 셀 수 없다. 끝에서 세 번째 프레임이 stillAfter 넘게 지났으면(15fps 아래)
	// 멈춘 것으로 본다: 100ms 되풀이는 걸리고, 30·60fps 에서 프레임 하나가 늦은 것은 걸리지 않는다. 기다리기로 정한 시청자는 키가 올 때까지
	// stillPoll(되풀이 간격과 같다)마다 다시 본다(정한 뒤에 멈추는 경우).
	stillAfter = 200 * time.Millisecond
	stillPoll  = 100 * time.Millisecond
)

// 판단 까닭(로그 reason=, resync_vectors.json decide).
const (
	ResyncNoGop      = "no_gop"
	ResyncBusy       = "busy"
	ResyncTooBig     = "too_big"
	ResyncKeySoon    = "key_soon"
	ResyncNoHeadroom = "no_headroom"
	ResyncKeySooner  = "key_sooner"
	ResyncOK         = "ok"
	ResyncStill      = "still"    // 멈춘 화면: 다음 키가 오지 않는다
	ResyncKeyLate    = "key_late" // 키 간격이 이미 지났다: 언제 올지 모른다
)

// ResyncIn 은 판단의 입력(resync_vectors.json decide 의 in). 0 은 "모른다"(KeyIntervalMs → 2500, CapBps → 2·src, PaceBps → 상한 없음).
type ResyncIn struct {
	GopOK, Busy   bool
	GopBytes      int64
	GopAgeMs      int64
	KeyIntervalMs int64
	CapBps        int64
	PaceBps       int64
	Still         bool // 멈춘 화면(stillLocked)
	Overflow      bool // 대기열 넘침으로 스스로 묻는 것(RESYNC 요청이 아님)
}

// ResyncOut 은 판단: 보낼지, 까닭, 따라잡기 예상(ms, 내림, 셈하지 못했으면 -1). SrcBps·CapBps 는 셈에 쓴 값(로그).
type ResyncOut struct {
	Send   bool
	Reason string
	EstMs  int64
	SrcBps int64
	CapBps int64
}

// DecideResync 는 PROTOCOL.md 의 판단 그대로다(잠금 없음, 순수). 다음 키를 기다리면 remain 뒤, 보내면 catchup_ms 뒤에 화면이 돌아온다.
func DecideResync(in ResyncIn) ResyncOut {
	o := ResyncOut{EstMs: -1}
	switch {
	case !in.GopOK:
		o.Reason = ResyncNoGop
		return o
	case in.Busy:
		o.Reason = ResyncBusy
		return o
	case in.GopBytes > resyncMaxBytes && !in.Still: // 멈춘 화면이면 기다려도 키가 없다. 크기는 GOP 기억 상한(gopMaxBytes)이 막는다
		o.Reason = ResyncTooBig
		return o
	}
	ki := in.KeyIntervalMs
	if ki <= 0 {
		ki = resyncDefaultKeyIntMs
	}
	remain := float64(ki - in.GopAgeMs)
	src := float64(in.GopBytes) * 8000 / float64(max(in.GopAgeMs, resyncMinAgeMs))
	capb := float64(in.CapBps)
	if capb <= 0 {
		capb = 2 * src
	}
	if in.PaceBps > 0 && float64(in.PaceBps) < capb {
		capb = float64(in.PaceBps)
	}
	o.SrcBps, o.CapBps = int64(src), int64(capb)
	if in.Still { // 기다릴 키도, 자리를 다툴 실시간 영상도 없다
		o.EstMs = int64(math.Floor(float64(in.GopBytes) * 8000 / max(capb, 1)))
		o.Send, o.Reason = true, ResyncStill
		return o
	}
	// 키 간격이 여유(MARGIN)보다 더 지났으면 남은 때를 모른다. 지켜본 간격은 장면이 바뀌어 일찍 온 키 때문에 짧을 수 있어 기본값을 아래로 둔다.
	// 넘친 시청자는 그대로 기다린다(막힌 회선에 GOP 를 더 얹지 않는다).
	late := !in.Overflow && in.GopAgeMs > max(ki, resyncDefaultKeyIntMs)+resyncMarginMs
	if remain <= resyncMarginMs && !late {
		o.Reason = ResyncKeySoon
		return o
	}
	if capb <= src {
		o.Reason = ResyncNoHeadroom
		return o
	}
	catchup := float64(in.GopBytes) * 8000 / (capb - src)
	o.EstMs = int64(math.Floor(catchup))
	if late {
		o.Send, o.Reason = true, ResyncKeyLate
		return o
	}
	if catchup+resyncMarginMs > remain {
		o.Reason = ResyncKeySooner
		return o
	}
	o.Send, o.Reason = true, ResyncOK
	return o
}

// observeKeyIntLocked 는 키 간격(도착 기준) 하나를 지켜본 값에 섞는다(EWMA 1/4, hub.mu). 0 은 아직 모른다.
func (h *Hub) observeKeyIntLocked(ms int64) {
	if ms <= 0 {
		return
	}
	if h.keyIntMs == 0 {
		h.keyIntMs = ms
		return
	}
	h.keyIntMs = (3*h.keyIntMs + ms) / 4
}

// KeyIntervalMs 는 지켜본 키 간격(ms, 0 은 아직 모른다). 새 영상(세션 메타)·새 서버에서 비운다.
func (h *Hub) KeyIntervalMs() int64 {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.keyIntMs
}

// stillLocked 는 지금 화면이 멈춰 있는지(hub.mu): GOP 의 끝에서 세 번째 프레임(셋이 안 되면 키)이 stillAfter 넘게 지났다.
func (h *Hub) stillLocked(now time.Time) bool {
	return h.gopOK && len(h.gop) > 0 && now.Sub(h.gop[max(len(h.gop)-3, 0)].At) >= stillAfter
}

// stillWatchLocked 는 다음 키를 기다리기로 한 시청자 [v] 를 키가 올 때까지(onVideo 가 stillWait 를 지운다) 지켜본다(hub.mu): 그사이 화면이
// 멈추면 키가 오지 않으므로 다시 판단해 GOP 를 준다. [why] 는 처음 다시 맞추기의 까닭.
func (h *Hub) stillWatchLocked(v *Viewer, why string) {
	v.stillWait = why
	h.stillArmLocked(v)
}

// stillArmLocked 는 다음 확인을 하나만 건다(지웠다 곧 다시 기다려도 겹치지 않는다).
func (h *Hub) stillArmLocked(v *Viewer) {
	if !v.stillArmed {
		v.stillArmed = true
		time.AfterFunc(stillPoll, func() { h.stillCheck(v) })
	}
}

func (h *Hub) stillCheck(v *Viewer) {
	h.mu.Lock()
	defer h.mu.Unlock()
	v.stillArmed = false
	why := v.stillWait
	if why == "" {
		return
	}
	if _, ok := h.viewers[v]; !ok || !v.active {
		v.stillWait = ""
		return
	}
	now := time.Now()
	if !h.stillLocked(now) || h.resyncBusyLocked(v, now) {
		h.stillArmLocked(v)
		return
	}
	h.resyncLocked(v, why, now)
}

// resyncBusyLocked 는 다시 맞춘(또는 붙을 때 넣은) GOP 를 아직 보내는 중이거나 앞 다시 맞추기 바로 뒤인지(hub.mu).
func (h *Hub) resyncBusyLocked(v *Viewer, now time.Time) bool {
	return v.vq.preLeft() || (!v.lastResync.IsZero() && now.Sub(v.lastResync) < resyncBusy)
}

// Resync 는 시청자 [v] 를 다시 맞춘다: 판단해 보내기면 영상 대기열을 [영상 설정 · GOP] 로 바꾼다. [why] 는 로그
// (request:<udp_loss|decoder|reattach|other> 또는 overflow). 붙어 있지 않은 시청자면 아무것도 하지 않는다(Reason 빈 글).
func (h *Hub) Resync(v *Viewer, why string) ResyncOut {
	h.mu.Lock()
	defer h.mu.Unlock()
	if _, ok := h.viewers[v]; !ok || !v.active {
		return ResyncOut{EstMs: -1}
	}
	return h.resyncLocked(v, why, time.Now())
}

// resyncLocked 는 판단하고 보내기면 대기열을 바꾼다(hub.mu → pktQueue.mu). 셈과 줄(시청자마다 10초에 한 줄)도 여기서.
func (h *Hub) resyncLocked(v *Viewer, why string, now time.Time) ResyncOut {
	busy := h.resyncBusyLocked(v, now)
	var ageMs int64
	if h.gopOK {
		ageMs = max(now.Sub(h.gopAt).Milliseconds(), 0)
	}
	measured := v.vq.capBps()
	var pace int64
	if v.pace != nil {
		pace = v.pace()
	}
	out := DecideResync(ResyncIn{GopOK: h.gopOK, Busy: busy, GopBytes: int64(h.gopBytes), GopAgeMs: ageMs,
		KeyIntervalMs: h.keyIntMs, CapBps: measured, PaceBps: pace,
		Still: h.stillLocked(now), Overflow: why == "overflow"})
	decision := "wait"
	if out.Send {
		decision = "send"
		v.stillWait = ""
		items := make([]Item, 0, len(h.vconf)+len(h.gop))
		for _, c := range h.vconf {
			items = append(items, Item{kind: qVideo, p: c})
		}
		for i, g := range h.gop {
			items = append(items, Item{kind: qVideo, p: g, key: i == 0})
		}
		n := v.vq.replace(items)
		v.lastResync = now
		v.resyncN.Add(1)
		v.resyncBytes.Add(int64(n))
	} else {
		v.resyncWaitN.Add(1)
		if v.resyncWaitBy == nil {
			v.resyncWaitBy = map[string]int64{}
		}
		v.resyncWaitBy[out.Reason]++
		h.stillWatchLocked(v, why)
	}
	// 멈춘 화면이라 보낸 것은 앞의 기다리기 줄에 묶이지 않게 늘 남긴다.
	if n, ok := v.resyncLog.Hit(now, resyncLogGap); ok || out.Reason == ResyncStill {
		est, capk := "-", "-"
		if out.EstMs >= 0 {
			est = strconv.FormatInt(out.EstMs, 10)
		}
		if measured > 0 {
			capk = strconv.FormatInt(measured/1000, 10)
		}
		log.Printf("session id=%s resync why=%s decision=%s reason=%s gop_ms=%d gop_kb=%d est_ms=%s cap_kbps=%s src_kbps=%d n=%d",
			v.name, why, decision, out.Reason, ageMs, h.gopBytes>>10, est, capk, out.SrcBps/1000, max(n, 1))
	}
	return out
}
