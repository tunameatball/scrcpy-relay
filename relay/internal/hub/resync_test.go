package hub

import (
	"encoding/json"
	"fmt"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
	"github.com/tunameatball/scrcpy-relay/relay/internal/testutil"
)

// protocol/resync_vectors.json decide: 중계기·앱·웹이 같은 표를 돈다(est_ms 는 내림, ±1).
func TestDecideResyncVectors(t *testing.T) {
	raw, err := os.ReadFile(testutil.ProtocolDir + "/resync_vectors.json")
	if err != nil {
		t.Fatal(err)
	}
	var v struct {
		Decide []struct {
			Name string `json:"name"`
			In   struct {
				GopOK         bool  `json:"gop_ok"`
				Busy          bool  `json:"busy"`
				GopBytes      int64 `json:"gop_bytes"`
				GopAgeMs      int64 `json:"gop_age_ms"`
				KeyIntervalMs int64 `json:"key_interval_ms"`
				CapBps        int64 `json:"cap_bps"`
				PaceBps       int64 `json:"pace_bps"`
				Still         bool  `json:"still"`
				Overflow      bool  `json:"overflow"`
			} `json:"in"`
			Want struct {
				Decision string `json:"decision"`
				Reason   string `json:"reason"`
				EstMs    *int64 `json:"est_ms"`
			} `json:"want"`
		} `json:"decide"`
	}
	if err := json.Unmarshal(raw, &v); err != nil {
		t.Fatal(err)
	}
	if len(v.Decide) < 10 {
		t.Fatalf("decide cases %d", len(v.Decide))
	}
	for _, c := range v.Decide {
		in := c.In
		got := DecideResync(ResyncIn{GopOK: in.GopOK, Busy: in.Busy, GopBytes: in.GopBytes, GopAgeMs: in.GopAgeMs,
			KeyIntervalMs: in.KeyIntervalMs, CapBps: in.CapBps, PaceBps: in.PaceBps,
			Still: in.Still, Overflow: in.Overflow})
		dec := "wait"
		if got.Send {
			dec = "send"
		}
		if dec != c.Want.Decision || got.Reason != c.Want.Reason {
			t.Errorf("%s: got %s/%s want %s/%s (%+v)", c.Name, dec, got.Reason, c.Want.Decision, c.Want.Reason, got)
			continue
		}
		if c.Want.EstMs != nil {
			if d := got.EstMs - *c.Want.EstMs; d < -1 || d > 1 {
				t.Errorf("%s: est_ms %d want %d", c.Name, got.EstMs, *c.Want.EstMs)
			}
		}
	}
}

// ── 서버 없이 Hub 를 돌리는 도우미: onVideo 를 곧바로 부른다 ──

func offlineHub() (*Hub, *sharedServer) {
	h := New(Config{})
	s := &sharedServer{scid: 0x7fff0001}
	h.cur, h.state = s, StateUp
	return h, s
}

func addViewer(h *Hub, tv *tviewer, auto bool) {
	tv.v.SetResync(auto, nil)
	h.mu.Lock()
	h.viewers[tv.v] = struct{}{}
	tv.v.active = true
	h.mu.Unlock()
}

func feed(h *Hub, s *sharedServer, head uint64, data []byte, at time.Time) {
	n := uint32(len(data))
	if head&proto.ScrcpySession != 0 {
		n = 720
	}
	h.onVideo(s, proto.Packet{Head: head, N: n, Data: data, At: at})
}

// queued 는 대기열의 머리·pre·key 를 한 줄로(꺼내지 않는다).
func queued(q *pktQueue) string {
	q.mu.Lock()
	defer q.mu.Unlock()
	var b strings.Builder
	for _, it := range q.items {
		fmt.Fprintf(&b, "%x", it.p.Head)
		if it.pre {
			b.WriteString("p")
		}
		if it.key {
			b.WriteString("k")
		}
		b.WriteString(" ")
	}
	return strings.TrimSpace(b.String())
}

const (
	hMeta = proto.ScrcpySession | 720
	hConf = proto.ScrcpyConfig
)

// RESYNC: 메타·설정은 두고 나머지 영상을 [설정 · GOP](pre, 첫 것 key)로 바꾸고 건너뛰기를 그친다. 버림 셈에는 넣지 않는다.
// GOP 를 다 보내기 전·앞 다시 맞추기 뒤 300ms 안은 busy.
func TestResyncReplacesQueue(t *testing.T) {
	logs := testutil.CaptureLog(t)
	h, s := offlineHub()
	a := newTViewer("0000000a", 1, false)
	addViewer(h, a, false)
	now := time.Now()
	feed(h, s, hMeta, nil, now)
	feed(h, s, hConf, testutil.SPSPPS(), now)
	feed(h, s, 1, testutil.PFrame(50), now) // 키 전: GOP 밖
	feed(h, s, 2, testutil.IDRFrame(500), now)
	feed(h, s, 3, testutil.PFrame(100), now)
	feed(h, s, 4, testutil.PFrame(100), now)
	if got := queued(a.v.vq); got != "80000000000002d0 4000000000000000 1 2k 3 4" {
		t.Fatalf("before %q", got)
	}
	a.v.vq.mu.Lock()
	a.v.vq.skipping = true // 앞서 넘쳐 키를 기다리는 중이었다고 치자
	a.v.vq.mu.Unlock()

	out := h.Resync(a.v, "request:decoder")
	if !out.Send || out.Reason != ResyncOK {
		t.Fatalf("%+v", out)
	}
	if got := queued(a.v.vq); got != "80000000000002d0 4000000000000000 4000000000000000p 2pk 3p 4p" {
		t.Fatalf("after %q", got)
	}
	q := a.v.vq
	q.mu.Lock()
	skipping, replN, dropN, skipN, bytes, preBytes := q.skipping, q.replN, q.dropN, q.skipN, q.bytes, q.preBytes
	q.mu.Unlock()
	want := len(testutil.SPSPPS()) + len(testutil.IDRFrame(500)) + 2*len(testutil.PFrame(100)) + 4*12
	if skipping || replN != 4 || dropN != 0 || skipN != 0 || preBytes != want || bytes != 12+12+len(testutil.SPSPPS()) {
		t.Fatalf("skipping=%t repl=%d drop=%d skip=%d bytes=%d pre=%d want pre %d", skipping, replN, dropN, skipN, bytes, preBytes, want)
	}
	if n, w, b := a.v.ResyncCounts(); n != 1 || w != 0 || b != int64(want) {
		t.Fatalf("counts %d %d %d", n, w, b)
	}
	if !strings.Contains(logs.String(), "session id=0000000a resync why=request:decoder decision=send reason=ok gop_ms=") ||
		!strings.Contains(logs.String(), " cap_kbps=- src_kbps=") || !strings.Contains(logs.String(), " n=1\n") {
		t.Fatalf("log:\n%s", logs)
	}

	// GOP 가 남았다: busy
	if out := h.Resync(a.v, "request:udp_loss"); out.Send || out.Reason != ResyncBusy {
		t.Fatalf("pre left: %+v", out)
	}
	// 다 꺼내도 300ms 안이면 busy
	for {
		q.mu.Lock()
		n := len(q.items)
		q.mu.Unlock()
		if n == 0 {
			break
		}
		q.pop(nil)
	}
	if q.preLeft() {
		t.Fatal("pre still left")
	}
	if out := h.Resync(a.v, "request:udp_loss"); out.Send || out.Reason != ResyncBusy {
		t.Fatalf("within 300ms: %+v", out)
	}
	h.mu.Lock()
	a.v.lastResync = time.Now().Add(-400 * time.Millisecond)
	h.mu.Unlock()
	if out := h.Resync(a.v, "request:udp_loss"); !out.Send {
		t.Fatalf("after 300ms: %+v", out)
	}
	if n, w, _ := a.v.ResyncCounts(); n != 2 || w != 2 || a.v.resyncWaitBy[ResyncBusy] != 2 {
		t.Fatalf("counts %d %d %v", n, w, a.v.resyncWaitBy)
	}
	// 10초에 한 줄: 넷 중 첫 줄만
	if c := strings.Count(logs.String(), " resync why="); c != 1 {
		t.Fatalf("resync lines %d:\n%s", c, logs)
	}
	// 붙어 있지 않은 시청자는 건드리지 않는다
	b := newTViewer("0000000b", 2, false)
	if out := h.Resync(b.v, "request:other"); out.Send || out.Reason != "" {
		t.Fatalf("not joined: %+v", out)
	}
}

// overflowFeed 는 1MB 대기열을 넘기는 영상: 메타·설정·키(at 에) 뒤 200KB P 를 여섯(지금).
func overflowFeed(h *Hub, s *sharedServer, keyAt time.Time) {
	now := time.Now()
	feed(h, s, hMeta, nil, now)
	feed(h, s, hConf, testutil.SPSPPS(), now)
	feed(h, s, 10, testutil.IDRFrame(1000), keyAt)
	for i := 0; i < 6; i++ {
		feed(h, s, uint64(11+i), testutil.PFrame(200_000), now)
	}
}

func smallQueue(tv *tviewer) {
	tv.v.vq.mu.Lock()
	tv.v.vq.maxBytes = 1 << 20
	tv.v.vq.mu.Unlock()
}

// bit6 시청자의 영상 대기열이 넘치고 판단이 보내기면: 건너뛰지 않고 [설정 · GOP(방금 넣은 것까지)] 로 바꾼다.
func TestResyncOnOverflowSend(t *testing.T) {
	logs := testutil.CaptureLog(t)
	h, s := offlineHub()
	a := newTViewer("0000000a", 1, false)
	addViewer(h, a, true)
	smallQueue(a)
	overflowFeed(h, s, time.Now())
	skipN, dropN := a.v.Counts()
	if skipN != 0 || dropN != 0 {
		t.Fatalf("skip=%d drop=%d", skipN, dropN)
	}
	// GOP 는 키부터, 넘치게 한 바로 그 패킷(0x10)까지
	if got := queued(a.v.vq); got != "80000000000002d0 4000000000000000 4000000000000000p apk bp cp dp ep fp 10p" {
		t.Fatalf("queue %q", got)
	}
	if n, _, _ := a.v.ResyncCounts(); n != 1 {
		t.Fatalf("resync_n %d", n)
	}
	if !strings.Contains(logs.String(), "resync why=overflow decision=send reason=ok") || strings.Contains(logs.String(), "viewer_overflow") {
		t.Fatalf("log:\n%s", logs)
	}
	// 실시간 패킷은 GOP 뒤로 이어진다(넘침 셈 밖이라 곧바로 넘치지 않는다)
	feed(h, s, 0x20, testutil.PFrame(100), time.Now())
	if got := queued(a.v.vq); !strings.HasSuffix(got, "10p 20") {
		t.Fatalf("live after gop %q", got)
	}
}

// 판단이 기다리기(key_soon)면 bit6 시청자도 지금까지와 똑같이 건너뛴다. bit6 이 없는 시청자는 다시 맞추기를 해 보지도 않는다.
func TestResyncOnOverflowWaitSkipsLikeBefore(t *testing.T) {
	logs := testutil.CaptureLog(t)
	h, s := offlineHub()
	a := newTViewer("0000000a", 1, false) // bit6
	b := newTViewer("0000000b", 2, false) // 옛 앱
	addViewer(h, a, true)
	addViewer(h, b, false)
	smallQueue(a)
	smallQueue(b)
	overflowFeed(h, s, time.Now().Add(-2450*time.Millisecond)) // remain 50ms ≤ 150: key_soon
	qa, qb := queued(a.v.vq), queued(b.v.vq)
	if qa != qb || qa != "80000000000002d0 4000000000000000" {
		t.Fatalf("a %q b %q", qa, qb)
	}
	sa, da := a.v.Counts()
	sb, db := b.v.Counts()
	if sa != 1 || sa != sb || da != db || da != 7 {
		t.Fatalf("a skip=%d drop=%d, b skip=%d drop=%d", sa, da, sb, db)
	}
	// 건너뛰는 중: P 는 버리고 키에서 다시
	feed(h, s, 0x30, testutil.PFrame(10), time.Now())
	feed(h, s, 0x31, testutil.IDRFrame(10), time.Now())
	if qa, qb := queued(a.v.vq), queued(b.v.vq); qa != qb || !strings.HasSuffix(qa, " 31k") {
		t.Fatalf("after key a %q b %q", qa, qb)
	}
	if _, w, _ := a.v.ResyncCounts(); w != 1 {
		t.Fatalf("a wait %d", w)
	}
	if n, w, _ := b.v.ResyncCounts(); n != 0 || w != 0 {
		t.Fatalf("b resync %d %d", n, w)
	}
	l := logs.String()
	if !strings.Contains(l, "session id=0000000a resync why=overflow decision=wait reason=key_soon gop_ms=") || strings.Contains(l, "session id=0000000b resync") {
		t.Fatalf("log:\n%s", l)
	}
	// 넘침 줄은 둘 다 지금처럼
	if !strings.Contains(l, "session id=0000000a viewer_overflow kind=video") || !strings.Contains(l, "session id=0000000b viewer_overflow kind=video") {
		t.Fatalf("overflow lines:\n%s", l)
	}
}

// 키 간격은 키 도착 틈의 EWMA(1/4). 새 영상(세션 메타)이면 모른다(0).
func TestKeyIntervalObserved(t *testing.T) {
	h, s := offlineHub()
	t0 := time.Now()
	feed(h, s, hMeta, nil, t0)
	feed(h, s, 1, testutil.IDRFrame(10), t0)
	if ki := h.KeyIntervalMs(); ki != 0 {
		t.Fatalf("one key %d", ki)
	}
	feed(h, s, 2, testutil.PFrame(10), t0.Add(time.Second))
	feed(h, s, 3, testutil.IDRFrame(10), t0.Add(2000*time.Millisecond))
	if ki := h.KeyIntervalMs(); ki != 2000 {
		t.Fatalf("first gap %d", ki)
	}
	feed(h, s, 4, testutil.IDRFrame(10), t0.Add(5000*time.Millisecond))
	if ki := h.KeyIntervalMs(); ki != 2250 {
		t.Fatalf("ewma %d", ki)
	}
	feed(h, s, hMeta, nil, t0.Add(5100*time.Millisecond))
	if ki := h.KeyIntervalMs(); ki != 0 {
		t.Fatalf("after meta %d", ki)
	}
	feed(h, s, 5, testutil.IDRFrame(10), t0.Add(5200*time.Millisecond))
	if ki := h.KeyIntervalMs(); ki != 0 {
		t.Fatalf("first key after meta %d", ki)
	}
}

// cap_bps: 먼저 넣은 것의 바이트 ÷ 넣고서 마지막 것을 꺼내기까지. 50ms 안에 비우면 앞 값을 둔다.
func TestCapMeasuredFromPrefillDrain(t *testing.T) {
	q := newPktQueue(true, viewerQueueBytes, viewerQueueAge)
	items := []Item{{kind: qVideo, p: proto.Packet{Head: hConf, Data: make([]byte, 988)}},
		{kind: qVideo, p: proto.Packet{Head: 1, Data: make([]byte, 99_988)}, key: true}}
	q.prefill(items, false)
	q.pop(nil)
	if q.capBps() != 0 {
		t.Fatal("measured before the last pre item")
	}
	time.Sleep(100 * time.Millisecond)
	q.pop(nil) // 101000 B 를 ~100ms 에: ~8 Mbps
	c := q.capBps()
	if c < 2_000_000 || c > 8_100_000 {
		t.Fatalf("cap %d", c)
	}
	// 실시간 패킷은 재기에 들지 않는다
	q.push(Item{kind: qVideo, p: proto.Packet{Head: 2, Data: make([]byte, 10)}})
	q.pop(nil)
	// 곧바로 비운 작은 GOP(다시 맞추기): 앞 값을 둔다
	q.replace([]Item{{kind: qVideo, p: proto.Packet{Head: 3, Data: make([]byte, 10)}, key: true}})
	if !q.preLeft() {
		t.Fatal("pre left after replace")
	}
	q.pop(nil)
	if q.capBps() != c || q.preLeft() {
		t.Fatalf("fast drain changed cap %d → %d", c, q.capBps())
	}
	// 다시 맞춘 GOP 를 천천히 비우면 새로 잰다
	q.replace([]Item{{kind: qVideo, p: proto.Packet{Head: 4, Data: make([]byte, 49_988)}, key: true}})
	time.Sleep(60 * time.Millisecond)
	q.pop(nil)
	if c2 := q.capBps(); c2 == c || c2 <= 0 || c2 > 6_700_000 {
		t.Fatalf("re-measure %d (old %d)", c2, c)
	}
}

// 판단은 시청자의 잰 cap·보내기 상한(pace)을 쓴다: 잰 값이 원천보다 느리면 no_headroom.
func TestResyncUsesViewerCapAndPace(t *testing.T) {
	h, s := offlineHub()
	a := newTViewer("0000000a", 1, false)
	addViewer(h, a, false)
	a.v.SetResync(false, func() int64 { return 1000 }) // 1 kbps 상한
	now := time.Now()
	feed(h, s, hMeta, nil, now)
	feed(h, s, 1, testutil.IDRFrame(100_000), now)
	a.v.vq.mu.Lock()
	a.v.vq.items, a.v.vq.preN = nil, 0
	a.v.vq.mu.Unlock()
	if out := h.Resync(a.v, "request:other"); out.Send || out.Reason != ResyncNoHeadroom || out.CapBps != 1000 {
		t.Fatalf("pace: %+v", out)
	}
	a.v.SetResync(false, nil)
	a.v.vq.mu.Lock()
	a.v.vq.cap = 1000
	a.v.vq.mu.Unlock()
	if out := h.Resync(a.v, "request:other"); out.Send || out.Reason != ResyncNoHeadroom || out.CapBps != 1000 {
		t.Fatalf("cap: %+v", out)
	}
}
