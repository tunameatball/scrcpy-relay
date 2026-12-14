package hub

import (
	"strings"
	"testing"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
	"github.com/tunameatball/scrcpy-relay/relay/internal/testutil"
)

// 원천 영상 수치: pts 틈·도착 틈·키 간격을 Hub 창·시청자 창·시청자 전체·서버 수명에 같게 센다.
func TestHubSrcStats(t *testing.T) {
	logs := testutil.CaptureLog(t)
	h := New(Config{})
	s := &sharedServer{scid: 0x7fff0001, startAt: time.Now().Add(-400 * time.Millisecond)}
	h.cur, h.state = s, StateUp
	tv := newTViewer("0000abcd", 1, false)
	tv.v.active = true
	h.viewers[tv.v] = struct{}{}

	t0 := time.Now()
	// at: 도착(ms), pts: ms
	pkt := func(atMs, ptsMs int64, key bool) proto.Packet {
		d := testutil.PFrame(1000 - 12 - 5)
		if key {
			d = testutil.IDRFrame(1000 - 12 - 5)
		}
		return proto.Packet{Head: uint64(ptsMs * 1000), N: uint32(len(d)), Data: d, At: t0.Add(time.Duration(atMs) * time.Millisecond)}
	}
	h.onVideo(s, proto.Packet{Head: proto.ScrcpySession, N: 720, At: t0}) // 세션 메타: 세지 않는다
	for _, p := range []proto.Packet{
		pkt(0, 0, true),       // 첫 키(first_key 줄)
		pkt(16, 16, false),    // 16ms
		pkt(33, 33, false),    // 17ms
		pkt(150, 140, false),  // pts 107ms → gap_n 1, arr 117
		pkt(700, 160, false),  // 도착 550ms(원천은 제때, 중계기 앞이 늦음) → big
		pkt(2700, 2160, true), // 키 간격 2700ms, pts 2000 → gap_n 2, big
	} {
		h.onVideo(s, p)
	}
	win, el := h.SrcStats()
	if el <= 0 {
		t.Fatalf("el %v", el)
	}
	want := SrcStat{Frames: 6, Bytes: 6000, GapN: 2, GapMaxMs: 2000, ArrMaxMs: 2000, BigN: 2, KeyN: 2, KeyIntMaxMs: 2700}
	if win != want {
		t.Fatalf("hub win\n got %+v\nwant %+v", win, want)
	}
	if again, _ := h.SrcStats(); again != (SrcStat{}) {
		t.Fatalf("window not cleared: %+v", again)
	}
	vw, va := h.ViewerSrc(tv.v)
	if vw != want || va != want {
		t.Fatalf("viewer win %+v all %+v", vw, va)
	}
	if vw2, va2 := h.ViewerSrc(tv.v); vw2 != (SrcStat{}) || va2 != want {
		t.Fatalf("viewer after take: win %+v all %+v", vw2, va2)
	}
	if s.src != want {
		t.Fatalf("server life %+v", s.src)
	}
	out := logs.String()
	for _, w := range []string{
		"shared first_key scid=7fff0001 ms=",
		"shared src_gap scid=7fff0001 arr_ms=550 pts_ms=20 after=p key=false",
		"shared src_gap scid=7fff0001 arr_ms=2000 pts_ms=2000 after=p key=true",
	} {
		if !strings.Contains(out, w) {
			t.Errorf("missing %q in\n%s", w, out)
		}
	}
	if strings.Count(out, "first_key") != 1 {
		t.Errorf("first_key once: %s", out)
	}
	f := want.Format(time.Second)
	if f != "src_fps=6.0 src_kbps=48 src_gap_n=2 src_gap_max_ms=2000 src_arr_max_ms=2000 src_big_n=2 key_n=2 key_int_max_ms=2700" {
		t.Errorf("format %q", f)
	}
	if l := lifeOf(s); !strings.Contains(l, " frames=6 key_n=2 src_gap_n=2 src_gap_max_ms=2000 src_arr_max_ms=2000") {
		t.Errorf("life %q", l)
	}
	// 새 영상(세션 메타) 뒤 첫 패킷은 틈으로 세지 않는다.
	h.onVideo(s, proto.Packet{Head: proto.ScrcpySession, N: 720, At: t0.Add(9 * time.Second)})
	h.onVideo(s, pkt(9000, 9000, true))
	if w, _ := h.SrcStats(); w.GapMaxMs > 0 || w.ArrMaxMs > 0 || w.KeyIntMaxMs > 0 || w.Frames != 1 {
		t.Fatalf("after meta: %+v", w)
	}
}

// 대기열 넘침: 넘친 때 한 줄, 10초 안의 넘침은 묶어 다음 줄 n= 에 센다.
func TestQueueOverflowLogGated(t *testing.T) {
	logs := testutil.CaptureLog(t)
	q := newPktQueue(true, 3100, time.Hour) // 패킷 하나 1017B: 넷째에서 넘친다
	q.owner = "0000beef"
	p := func(key bool) Item {
		d := testutil.PFrame(1000)
		if key {
			d = testutil.IDRFrame(1000)
		}
		return Item{kind: qVideo, key: key, p: proto.Packet{Head: 1, N: uint32(len(d)), Data: d}}
	}
	for i := 0; i < 3; i++ {
		q.push(p(i == 0))
	}
	q.push(p(false)) // 넘침 1: 건너뛰기 시작
	q.push(p(true))  // 키: 건너뛰기 끝
	for i := 0; i < 3; i++ {
		q.push(p(false))
	} // 넘침 2(10초 안: 줄 없음)
	out := logs.String()
	if n := strings.Count(out, "viewer_overflow"); n != 1 {
		t.Fatalf("lines=%d\n%s", n, out)
	}
	if !strings.Contains(out, "session id=0000beef viewer_overflow kind=video q_kb=3 q_age_ms=") || !strings.Contains(out, " n=1 drop_n=4 skip_to_key_n=1") {
		t.Fatalf("line: %s", out)
	}
	// 10초가 지난 것처럼: 다음 넘침이 사이의 것까지 n=2 로
	q.ov.Rewind(11 * time.Second)
	q.push(p(true))
	for i := 0; i < 3; i++ {
		q.push(p(false))
	}
	out = logs.String()
	if strings.Count(out, "viewer_overflow") != 2 || !strings.Contains(out, " n=2 ") {
		t.Fatalf("second: %s", out)
	}
	if v, _ := (&Viewer{vq: q}).QueuePeak(); v < 2 {
		t.Fatalf("peak kb %d", v)
	}
}
