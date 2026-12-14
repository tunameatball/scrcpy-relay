package hub

// 영상 원천 수치: 공유 서버가 낸 영상 패킷의 pts 틈·도착 틈·키프레임 간격을 중계기에서 잰다. 웹 Stats 의
// src_gap_n·src_max_ms(pts 틈 > 100ms)와 같은 정의라, 늦음이 Redroid 부호기(원천) 탓인지 중계기·망 탓인지 중계기 로그만으로 가른다.
// 패킷마다 한 번 재고(hub.mu 안, onVideo) Hub 1분 창·시청자 창·시청자 전체·서버 수명에 더한다(정수 몇 개).

import (
	"fmt"
	"log"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
)

const (
	// SrcGapMs 는 원천 틈으로 세는 pts 간격(웹 worker SRC_GAP_MS 와 같다). scrcpy 는 화면이 그대로면 100ms 마다 앞 프레임을 다시 낸다.
	SrcGapMs = 100
	// srcBigMs 를 넘는 틈(pts 또는 도착)은 사건 줄 `shared src_gap` 으로도 남긴다(1분에 srcBigLogMax 줄까지, 나머지는 셈만).
	srcBigMs     = 500
	srcBigLogMax = 5
)

// SrcStat 은 원천 영상 수치 한 창(또는 합). 영상 데이터 패킷만 센다(세션 메타·설정 제외).
type SrcStat struct {
	Frames, Bytes int64
	GapN          int64 // pts 틈 > SrcGapMs
	GapMaxMs      int64 // pts 틈 최대
	ArrMaxMs      int64 // 도착(adb 에서 읽은 때) 틈 최대
	BigN          int64 // pts 또는 도착 틈 > srcBigMs
	KeyN          int64
	KeyIntMaxMs   int64 // 키프레임 도착 간격 최대
}

// srcObs 는 패킷 하나에서 잰 것(-1 은 앞 패킷이 없음).
type srcObs struct {
	bytes                  int64
	gapMs, arrMs, keyIntMs int64
	key, big               bool
}

func (s *SrcStat) add(o srcObs) {
	s.Frames++
	s.Bytes += o.bytes
	if o.gapMs > SrcGapMs {
		s.GapN++
	}
	s.GapMaxMs = max(s.GapMaxMs, o.gapMs)
	s.ArrMaxMs = max(s.ArrMaxMs, o.arrMs)
	if o.big {
		s.BigN++
	}
	if o.key {
		s.KeyN++
		s.KeyIntMaxMs = max(s.KeyIntMaxMs, o.keyIntMs)
	}
}

// Format 은 로그 칸: `src_fps=… src_kbps=… src_gap_n=… src_gap_max_ms=… src_arr_max_ms=… src_big_n=… key_n=… key_int_max_ms=…`.
// [el] 은 이 창의 길이(fps·kbps 의 분모).
func (s SrcStat) Format(el time.Duration) string {
	var fps float64
	var kbps int64
	if ms := el.Milliseconds(); ms > 0 {
		fps = float64(s.Frames) * 1000 / float64(ms)
		kbps = s.Bytes * 8 / ms
	}
	return fmt.Sprintf("src_fps=%.1f src_kbps=%d src_gap_n=%d src_gap_max_ms=%d src_arr_max_ms=%d src_big_n=%d key_n=%d key_int_max_ms=%d",
		fps, kbps, s.GapN, s.GapMaxMs, s.ArrMaxMs, s.BigN, s.KeyN, s.KeyIntMaxMs)
}

// srcTrack 은 Hub 의 원천 재기 상태(hub.mu).
type srcTrack struct {
	lastAt, lastKeyAt time.Time
	lastPts           int64
	lastWasKey        bool
	win               SrcStat
	winFrom           time.Time
	bigLogged         int // 이 창에서 남긴 src_gap 줄
}

// reset 은 새 영상(세션 메타·새 서버)에서 앞 패킷을 잊는다: 서버 사이의 틈은 원천 틈이 아니다(다시 띄우기 줄이 따로 있다).
func (t *srcTrack) reset() {
	t.lastAt, t.lastKeyAt, t.lastPts, t.lastWasKey = time.Time{}, time.Time{}, -1, false
}

// observe 는 영상 데이터 패킷 하나를 잰다(hub.mu).
func (t *srcTrack) observe(s *sharedServer, p proto.Packet, key bool) srcObs {
	o := srcObs{bytes: int64(p.WireLen()), gapMs: -1, arrMs: -1, keyIntMs: -1, key: key}
	pts := int64(p.Head & ptsMask)
	if !t.lastAt.IsZero() {
		o.arrMs = p.At.Sub(t.lastAt).Milliseconds()
		if t.lastPts >= 0 && pts >= t.lastPts {
			o.gapMs = (pts - t.lastPts) / 1000
		}
	}
	if key && !t.lastKeyAt.IsZero() {
		o.keyIntMs = p.At.Sub(t.lastKeyAt).Milliseconds()
	}
	o.big = o.gapMs > srcBigMs || o.arrMs > srcBigMs
	if o.big {
		if t.bigLogged < srcBigLogMax {
			t.bigLogged++
			after := "p"
			if t.lastWasKey {
				after = "key"
			}
			log.Printf("shared src_gap scid=%08x arr_ms=%d pts_ms=%d after=%s key=%t", s.scid, o.arrMs, o.gapMs, after, key)
		}
	}
	t.lastAt, t.lastPts, t.lastWasKey = p.At, pts, key
	if key {
		t.lastKeyAt = p.At
	}
	t.win.add(o)
	return o
}

// SrcStats 는 지난번 부른 뒤로의 원천 수치와 그 창 길이(1분 stats 줄). 창을 비운다.
func (h *Hub) SrcStats() (SrcStat, time.Duration) {
	h.mu.Lock()
	defer h.mu.Unlock()
	now := time.Now()
	w, el := h.src.win, now.Sub(h.src.winFrom)
	if h.src.winFrom.IsZero() {
		el = 0
	}
	h.src.win, h.src.winFrom, h.src.bigLogged = SrcStat{}, now, 0
	return w, el
}

// ViewerSrc 는 시청자 [v] 가 붙어 받는 동안의 원천 수치: 지난번 부른 뒤로(창, 비운다)와 붙은 뒤 전체.
func (h *Hub) ViewerSrc(v *Viewer) (win, all SrcStat) {
	h.mu.Lock()
	defer h.mu.Unlock()
	win, all = v.srcWin, v.srcAll
	v.srcWin = SrcStat{}
	return win, all
}

// lifeLocked 는 서버 수명 요약(stop·restart 줄 끝): `up_s=… frames=… key_n=… src_gap_n=… src_gap_max_ms=… src_arr_max_ms=…`.
func (s *sharedServer) lifeLocked() string {
	up := 0.0
	if !s.startAt.IsZero() {
		up = time.Since(s.startAt).Seconds()
	}
	return fmt.Sprintf("up_s=%.0f frames=%d key_n=%d src_gap_n=%d src_gap_max_ms=%d src_arr_max_ms=%d",
		up, s.src.Frames, s.src.KeyN, s.src.GapN, s.src.GapMaxMs, s.src.ArrMaxMs)
}
