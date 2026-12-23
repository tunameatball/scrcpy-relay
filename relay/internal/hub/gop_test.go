package hub

import (
	"testing"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/fakeadb"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
	"github.com/tunameatball/scrcpy-relay/relay/internal/testutil"
)

// 키 간격 2.5초 × 8~11.5Mbps 면 GOP 가 2.5~3.6MB 다. 늦게 붙은 시청자는 그것을 넘침 없이 통째로 먼저 받고
// (건너뛰기 0), 12MB 를 넘는 GOP 만 버린다(gop_overflow_n).
func TestHubBigGOPPrefillAndOverflow(t *testing.T) {
	testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	h := newTestHub(t, f.Addr(), 0)
	a := newTViewer("a", 1, false)
	join(t, h, a, defParams, false)
	a.drain()
	inst := f.Instance(0)
	inst.SendVideo(proto.ScrcpyConfig, testutil.SPSPPS())
	inst.SendVideo(1, testutil.IDRFrame(200_000))
	const n, size = 150, 23_000 // 키 + 150 × 23KB ≈ 3.65MB
	for i := 1; i <= n; i++ {
		inst.SendVideo(uint64(1+i*16667), testutil.PFrame(size))
	}
	a.waitVideo(t, 3+n)
	if gb, _ := h.Gop(); gb < 3_500_000 {
		t.Fatalf("gop_bytes=%d", gb)
	}

	// 늦게 붙은 느린 시청자: 아직 꺼내지 않는다. 실시간 패킷 하나가 와도 넘치지 않아야 한다.
	b := newTViewer("b", 2, false)
	join(t, h, b, defParams, false)
	inst.SendVideo(uint64(1+(n+1)*16667), testutil.PFrame(size))
	testutil.WaitFor(t, "a live", 3*time.Second, func() bool { return len(a.videos()) >= 3+n+1 })
	if skip, drop := b.v.Counts(); skip != 0 || drop != 0 {
		t.Fatalf("late joiner skipped: skip=%d drop=%d", skip, drop)
	}
	b.drain()
	got := b.waitVideo(t, 3+n+1) // 메타·설정·키·P×150·실시간 P
	if got[2].p.Head != 1 || got[len(got)-1].p.Head != uint64(1+(n+1)*16667) {
		t.Fatalf("prefill order head[2]=%d last=%d", got[2].p.Head, got[len(got)-1].p.Head)
	}

	// 12MB 를 넘기면 GOP 를 버리고 센다(다음 키까지).
	for i := n + 2; i <= n+2+410; i++ { // 합계 약 13.1MB > 12MiB
		inst.SendVideo(uint64(1+i*16667), testutil.PFrame(size))
	}
	testutil.WaitFor(t, "overflow", 3*time.Second, func() bool { gb, ov := h.Gop(); return ov == 1 && gb == 0 })
}
