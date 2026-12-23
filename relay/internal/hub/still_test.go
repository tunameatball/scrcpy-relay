package hub

import (
	"strings"
	"testing"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/testutil"
)

// 멈춘 화면: 인코더가 프레임을 그치면 다음 키가 오지 않는다. 키를 기다리면 옛 그림이 남는다.

// gopFeed 는 키(keyAt 에) 하나와 P [n] 장(17ms 간격)을 넣는다.
func gopFeed(h *Hub, s *sharedServer, keyAt time.Time, n, size int) {
	feed(h, s, hMeta, nil, keyAt)
	feed(h, s, hConf, testutil.SPSPPS(), keyAt)
	feed(h, s, 1000, testutil.IDRFrame(150_000), keyAt)
	for i := 1; i <= n; i++ {
		feed(h, s, uint64(1000+i), testutil.PFrame(size), keyAt.Add(time.Duration(i)*17*time.Millisecond))
	}
	h.mu.Lock()
	h.keyIntMs = 2500
	h.mu.Unlock()
}

// fresh 는 GOP 의 끝 세 프레임이 방금 온 것으로 맞춘다(움직이는 화면). 느린 기계에서 넣기가 길어져 멈춘 것으로 보이지 않게도 쓴다.
func fresh(h *Hub) {
	h.mu.Lock()
	defer h.mu.Unlock()
	for i := max(len(h.gop)-3, 0); i < len(h.gop); i++ {
		h.gop[i].At = time.Now()
	}
}

func stillViewer(h *Hub) *tviewer {
	a := newTViewer("0000000a", 1, false)
	addViewer(h, a, true)
	return a
}

func emptyQueue(tv *tviewer) {
	q := tv.v.vq
	q.mu.Lock()
	q.items, q.bytes, q.preBytes, q.preN, q.preStart = nil, 0, 0, 0, time.Time{}
	q.mu.Unlock()
}

// 미디어 길만 다시 붙기: 키 간격이 지났어도, GOP 가 젊어 키가 먼저라고 셈해도 곧바로 GOP 를 준다.
func TestStillReattachSendsNow(t *testing.T) {
	for _, age := range []time.Duration{4000 * time.Millisecond, 1500 * time.Millisecond} {
		logs := testutil.CaptureLog(t)
		h, s := offlineHub()
		a := stillViewer(h)
		gopFeed(h, s, time.Now().Add(-age), 30, 3000)
		emptyQueue(a)
		if out := h.Resync(a.v, "request:reattach"); !out.Send || out.Reason != ResyncStill {
			t.Fatalf("age %v: %+v", age, out)
		}
		if q := queued(a.v.vq); !strings.HasSuffix(q, " 406p") { // 1000 + 30
			t.Fatalf("age %v queue %q", age, q)
		}
		if l := logs.String(); !strings.Contains(l, "resync why=request:reattach decision=send reason=still gop_ms=") {
			t.Fatalf("log:\n%s", l)
		}
	}
}

// 시청자 대기열 상한을 넘는 GOP 도 멈춘 화면이면 한 번 보내고 끝난다(되풀이해 묻지 않는다).
func TestStillBigGop(t *testing.T) {
	testutil.CaptureLog(t)
	h, s := offlineHub()
	gopFeed(h, s, time.Now().Add(-1500*time.Millisecond), 50, 100_000)
	a := stillViewer(h) // 넣은 뒤에 붙인다: 이 크기는 시청자 대기열을 넘겨 그 자리에서 다시 맞춘다
	h.mu.Lock()
	gb := h.gopBytes
	h.mu.Unlock()
	if out := h.Resync(a.v, "request:decoder"); gb <= viewerQueueBytes || !out.Send || out.Reason != ResyncStill {
		t.Fatalf("gop %d: %+v", gb, out)
	}
	emptyQueue(a)
	time.Sleep(resyncBusy + 2*stillPoll)
	if n, w, _ := a.v.ResyncCounts(); n != 1 || w != 0 {
		t.Fatalf("resync=%d wait=%d", n, w)
	}
}

// 기다리기로 정한 바로 뒤 화면이 멈추면(키가 오지 않는다) 1초 안에 GOP 를 준다. 넘침으로 건너뛰던 시청자도 같다.
func TestStillAfterWait(t *testing.T) {
	for _, overflow := range []bool{false, true} {
		logs := testutil.CaptureLog(t)
		h, s := offlineHub()
		a := stillViewer(h)
		why := "request:reattach"
		if overflow {
			why = "overflow"
			smallQueue(a)
			overflowFeed(h, s, time.Now().Add(-2450*time.Millisecond))
		} else {
			gopFeed(h, s, time.Now().Add(-1500*time.Millisecond), 88, 3000)
			fresh(h)
			emptyQueue(a)
			if out := h.Resync(a.v, why); out.Send || out.Reason != ResyncKeySooner {
				t.Fatalf("%+v", out)
			}
		}
		testutil.WaitFor(t, "still resync", time.Second, func() bool { n, _, _ := a.v.ResyncCounts(); return n == 1 })
		if !strings.Contains(logs.String(), "resync why="+why+" decision=send reason=still") {
			t.Fatalf("log:\n%s", logs)
		}
		q := a.v.vq
		q.mu.Lock()
		skipping := q.skipping
		q.mu.Unlock()
		if skipping || !strings.Contains(queued(q), "pk ") {
			t.Fatalf("skipping=%t queue %q", skipping, queued(q))
		}
	}
}

// 움직이는 화면은 그대로다: 기다리기로 정했으면 키가 올 때까지 GOP 를 주지 않고, 키가 오면 지켜보기도 끝난다.
func TestStillMovingUnchanged(t *testing.T) {
	testutil.CaptureLog(t)
	h, s := offlineHub()
	a := stillViewer(h)
	gopFeed(h, s, time.Now().Add(-1700*time.Millisecond), 99, 3000)
	fresh(h)
	emptyQueue(a)
	if out := h.Resync(a.v, "request:reattach"); out.Send {
		t.Fatalf("%+v", out)
	}
	for i := 0; i < 30; i++ { // 약 0.5초
		time.Sleep(16 * time.Millisecond)
		feed(h, s, uint64(3000+i), testutil.PFrame(3000), time.Now().Add(100*time.Millisecond)) // 앞선 시각: 느린 기계의 여유
	}
	feed(h, s, 4000, testutil.IDRFrame(3000), time.Now())
	h.mu.Lock()
	wait := a.v.stillWait
	h.mu.Unlock()
	time.Sleep(400 * time.Millisecond) // 키 뒤에 멈춰도 기다리는 것이 없으니 아무것도 하지 않는다
	if n, w, _ := a.v.ResyncCounts(); n != 0 || w != 1 || wait != "" {
		t.Fatalf("resync=%d wait=%d stillWait=%q", n, w, wait)
	}
}

// 기다리던 시청자가 떠나면 지켜보기도 끝난다.
func TestStillWatchEndsWithViewer(t *testing.T) {
	testutil.CaptureLog(t)
	h, s := offlineHub()
	a := stillViewer(h)
	gopFeed(h, s, time.Now().Add(-1500*time.Millisecond), 88, 3000)
	fresh(h)
	emptyQueue(a)
	if out := h.Resync(a.v, "request:reattach"); out.Send {
		t.Fatalf("%+v", out)
	}
	h.mu.Lock()
	delete(h.viewers, a.v)
	h.mu.Unlock()
	testutil.WaitFor(t, "watch end", time.Second, func() bool {
		h.mu.Lock()
		defer h.mu.Unlock()
		return a.v.stillWait == "" && !a.v.stillArmed
	})
	if n, _, _ := a.v.ResyncCounts(); n != 0 {
		t.Fatalf("resync=%d", n)
	}
}
