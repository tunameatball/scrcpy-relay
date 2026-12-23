package hub

// H.265 고르기(PROTOCOL.md "Choosing the codec"): 기기에 쓸 인코더가 있고, 붙은 시청자가 모두 받을 수 있고, 막히지 않았을 때만. 아니면 늘 H.264.
// H.265 가 실패하면 곧바로 H.264 로 다시 띄운다. 그 서버가 내려갈 때까지 H.264 로 두고, 10분 안에 두 번이면 중계기가 다시 뜰 때까지 쓰지 않는다.

import (
	"errors"
	"log"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
	"github.com/tunameatball/scrcpy-relay/relay/internal/scrcpy"
)

const (
	h265FailWindow = 10 * time.Minute
	h265MaxFails   = 2
	minNoKeyLimit  = 5 * time.Second

	// H.265 로 띄워 보는 시간. 안 되면 H.264 로 다시 띄우는데, 붙으려는 시청자는 12초를 기다린다(relay.joinWait). 그래서 인코더 목록을 묻는 데
	// 오래 걸렸으면 그만큼 줄인다.
	h265StartMax    = 5 * time.Second
	h265StartMin    = 2 * time.Second
	h265StartBudget = 8 * time.Second // 띄우기를 시작한 때부터
)

// errAdbLost: 띄우는 도중 기기와의 연결 자체가 끊겼다(인코더 탓이 아니다).
var errAdbLost = errors.New("adb connection lost")

func h265StartLimit(spent time.Duration) time.Duration {
	return min(h265StartMax, max(h265StartMin, h265StartBudget-spent))
}

// h265State 는 코덱 고르기의 상태(hub.mu).
type h265State struct {
	can       bool   // 기기에 쓸 H.265 인코더가 있다(마지막으로 띄울 때 본 것)
	now       uint32 // 고른 코덱. 아직 고르지 않았거나 서버가 없으면 0
	why       uint8  // proto.CodecWhy*
	keep      uint32 // 시청자를 둔 채 다시 띄운다: 받던 코덱 그대로(0 이면 새로 고른다)
	kickedOld bool   // 이번 띄우기로 닫은 시청자 중에 H.265 를 못 받는 것이 있다
	blocked   bool   // 실패했다: 서버가 내려갈 때까지 H.264
	off       bool   // 거듭 실패했다: 중계기가 다시 뜰 때까지 H.264
	fails     []time.Time
}

func (c *h265State) avail() uint8 {
	if c.can {
		return proto.CodecBitH264 | proto.CodecBitH265
	}
	return proto.CodecBitH264
}

// begin 은 띄우기를 시작할 때. 캡처가 멈췄거나 서버가 끝나 다시 띄울 때는 시청자가 붙어 있으므로 코덱을 바꾸지 않는다.
func (c *h265State) begin(why string) {
	if why == "capture_reset" || why == "exit" {
		if c.now != 0 {
			c.keep = c.now
		}
	} else {
		c.keep = 0
	}
	c.now = 0
}

// pickCodecLocked 는 바람 [pref] 와 지금 붙은 시청자로 코덱과 그 까닭을 고른다.
func (h *Hub) pickCodecLocked(pref uint8) (uint32, uint8) {
	c := &h.h265
	if pref == proto.CodecPrefH264 {
		return proto.CodecH264, proto.CodecWhyUser
	}
	ok := c.can && !c.blocked && !c.off && !c.kickedOld
	for v := range h.viewers {
		ok = ok && v.h265
	}
	switch {
	case ok && pref == proto.CodecPrefH265:
		return proto.CodecH265, proto.CodecWhyUser
	case ok:
		return proto.CodecH265, proto.CodecWhyAuto
	case c.can || pref == proto.CodecPrefH265:
		return proto.CodecH264, proto.CodecWhyFallback
	}
	return proto.CodecH264, proto.CodecWhyAuto
}

// chooseH265 는 인코더 목록을 본 뒤, 명령을 만들기 바로 앞에서 부른다. [can] 은 쓸 H.265 인코더가 있는지.
func (h *Hub) chooseH265(ep int, can bool) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	if ep != h.epoch {
		return false
	}
	c := &h.h265
	c.can = can
	if c.keep != proto.CodecH264 {
		c.now, c.why = h.pickCodecLocked(h.params.CodecPref)
	} else {
		c.now = proto.CodecH264 // 까닭도 그대로
	}
	c.kickedOld = false
	return c.now == proto.CodecH265
}

// failLocked 는 실패를 센다.
func (c *h265State) failLocked(now time.Time) int {
	recent := c.fails[:0]
	for _, t := range c.fails {
		if now.Sub(t) < h265FailWindow {
			recent = append(recent, t)
		}
	}
	c.fails = append(recent, now)
	c.blocked = true
	if len(c.fails) >= h265MaxFails {
		c.off = true
	}
	return len(c.fails)
}

// h265StartFailed 는 H.265 로 띄우다 실패했으면 true: 부른 쪽이 시청자를 둔 채 한 번 더 띄운다. 이제 H.264 로 뜬다.
// 도중에 adb 연결이 끊긴 것은 실패로 세지 않고, 코덱을 바꾸지 않은 채 한 번만 더 해 본다([lostN] 은 이 띄우기에서 끊긴 수).
func (h *Hub) h265StartFailed(ep int, why string, err error, took time.Duration, lostN *int) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	if ep != h.epoch || h.h265.now != proto.CodecH265 {
		return false
	}
	if errors.Is(err, errAdbLost) {
		*lostN++
		log.Printf("shared start_retry why=adb_lost start_why=%s ms=%d try=%d err=%q", why, took.Milliseconds(), *lostN, err.Error())
		return *lostN == 1
	}
	n := h.h265.failLocked(time.Now())
	log.Printf("codec_switch from=h265 to=h264 why=start_fail start_why=%s ms=%d fails=%d off=%t err=%q", why, took.Milliseconds(), n, h.h265.off, err.Error())
	return true
}

// h265FailedLocked 는 떠 있는 H.265 서버의 실패: 모두 닫고(디코더를 새로 만들어야 한다) H.264 로 다시 띄운다. 닫을 시청자를 돌려준다.
func (h *Hub) h265FailedLocked(s *sharedServer, why, detail string, now time.Time) []*Viewer {
	n := h.h265.failLocked(now)
	life := lifeOf(s)
	kick := h.dropOthersLocked(nil, len(h.viewers), now)
	log.Printf("codec_switch from=h265 to=h264 why=%s scid=%08x fails=%d off=%t kicked=%d %s%s", why, s.scid, n, h.h265.off, len(kick), detail, life)
	h.beginStart("codec")
	if len(kick) > 0 {
		h.armIdle() // 되붙지 않으면 60초 뒤 내린다
	}
	return kick
}

// noKeyLimit 동안 프레임이 오는데 키가 없으면 인코더가 키 간격을 지키지 않는 것이다.
func noKeyLimit() time.Duration { return max(minNoKeyLimit, 2*scrcpy.KeyInterval()) }

// noKeyFrames: 키 간격의 두 배를 60fps 로 센 프레임 수. 많은 인코더가 키 간격을 초가 아니라 이렇게 센다(scrcpy 가 늘 60fps 라고 알려 준다).
// 그래서 화면이 드문드문 바뀌면 키도 늦게 오는데, 그것은 고장이 아니다.
func noKeyFrames() int { return int(2 * scrcpy.KeyInterval().Seconds() * 60) }

// keyLateLocked 는 키 없이 흐른 시간과 프레임을 세고, 둘 다 한도를 막 넘었으면 true. 화면이 멈춰 프레임이 없던 동안은 세지 않는다.
// DEV_VIDEO_CODEC_OPTIONS 로 옵션을 통째로 정했으면 키 간격을 모르므로 보지 않는다.
func (s *sharedServer) keyLateLocked(at time.Time, key bool) bool {
	if !scrcpy.KeyIntervalKnown() {
		return false
	}
	gap := at.Sub(s.lastAt)
	s.lastAt = at
	if key {
		s.noKeyFor, s.noKeyN = 0, 0
		return false
	}
	was := s.noKeyFor > noKeyLimit() && s.noKeyN > noKeyFrames()
	s.noKeyN++
	if gap <= time.Second {
		s.noKeyFor += gap
	}
	return !was && s.noKeyFor > noKeyLimit() && s.noKeyN > noKeyFrames()
}

// checkFirstKey: 뜬 지 noKeyLimit 이 지나도 첫 키가 없으면 실패로 본다.
func (h *Hub) checkFirstKey(s *sharedServer) {
	h.mu.Lock()
	ok := h.cur != s || s.firstKey
	h.mu.Unlock()
	if !ok {
		h.serverGone(s, "no_key", "first=1")
	}
}

// adbLost 는 기기와의 연결 자체가 끊겼는지: 그때의 "exit" 는 인코더 탓이 아니다.
func (s *sharedServer) adbLost() bool {
	select {
	case <-s.adb.Closed():
		return true
	default:
		return false
	}
}

func codecName(c uint32) string {
	switch c {
	case proto.CodecH264:
		return "h264"
	case proto.CodecH265:
		return "h265"
	}
	return "unknown"
}
