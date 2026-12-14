package hub

import (
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/fakeadb"
	"github.com/tunameatball/scrcpy-relay/relay/internal/testutil"
)

// Join 전에 세션이 닫혔으면 붙지 않고 서버도 띄우지 않는다(자리·60초 멈춤이 새지 않게).
func TestHubJoinAfterViewerClosed(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	h := newTestHub(t, f.Addr(), 0)
	tv := newTViewer("a", 0x254f, false)
	tv.close()
	if _, err := h.Join(tv.v, defParams, false, time.Second); err == nil {
		t.Fatal("closed viewer joined")
	}
	if n, st := h.Status(); n != 0 || st != StateDown {
		t.Fatalf("viewers=%d state=%s", n, st)
	}
}

// Shutdown 뒤의 Join 은 서버를 띄우지 않는다.
func TestHubJoinAfterShutdown(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	h := newTestHub(t, f.Addr(), 0)
	h.Shutdown()
	if _, err := h.Join(newTViewer("a", 0x254f, false).v, defParams, false, time.Second); err == nil {
		t.Fatal("joined after shutdown")
	}
	if n, st := h.Status(); n != 0 || st != StateDown {
		t.Fatalf("viewers=%d state=%s", n, st)
	}
}

// 새 중계기가 시작할 때 앞 중계기가 남긴 공유 서버(7fff····)를 쓸고, 그 뒤에 띄운 것은 살린다.
func TestSweepSharedOrphans(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	old := newTestHub(t, f.Addr(), 0)
	tv := newTViewer("a", 0x254f, false)
	tv.drain()
	join(t, old, tv, defParams, false)
	var orig string
	for _, sc := range f.LiveScids() {
		orig = sc
	}
	n := len(f.LiveScids())
	if n != 1 {
		t.Fatalf("servers=%d", n)
	}
	// 앞 프로세스가 끝내지 못하고 죽은 셈: Hub 가 그 서버를 잊게 한다(다시 띄우지도 끝내지도 않는다).
	old.mu.Lock()
	old.cur, old.state, old.closed = nil, StateDown, true
	old.epoch++
	old.mu.Unlock()
	fresh := newTestHub(t, f.Addr(), 0)
	fresh.SweepOrphans()
	tv2 := newTViewer("b", 0x3410, false)
	tv2.drain()
	join(t, fresh, tv2, defParams, false) // 쓸기 뒤에 띄운다(startMu)
	lives := f.LiveScids()
	origLive := slices.Contains(lives, orig)
	live := len(lives)
	if origLive || live != 1 || !strings.Contains(logs.String(), "shared orphan_kill why=start result=ok n=1") {
		t.Fatalf("orig_live=%v live=%d log=%s", origLive, live, logs.String())
	}
}
