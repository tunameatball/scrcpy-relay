package relay

// 다시 맞추기: attach 시청자의 RESYNC 틀 → Hub 가 GOP 를 다시 넣는다.

import (
	"bufio"
	"bytes"
	"regexp"
	"testing"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/fakeadb"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
	"github.com/tunameatball/scrcpy-relay/relay/internal/testutil"
)

func TestAttachResyncRequest(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	srv := startRelay(t, f.Addr(), Config{StatsLogEvery: 200 * time.Millisecond, SharedIdle: 300 * time.Millisecond})
	c, _, ok := attachHello(t, srv, proto.Hello{Prefix: 0x0d04, Attach: true, Resync: true, MaxFps: 60, AudioCodec: proto.AudioCodecRaw})
	if ok.Features != proto.OKFeatureResync {
		t.Fatalf("features %d", ok.Features)
	}
	vc := attachConn(t, srv, ok, 0)
	vr := bufio.NewReader(vc)
	_ = vc.SetReadDeadline(time.Now().Add(5 * time.Second))
	if p := readPkt(t, vr); !p.IsMeta() {
		t.Fatalf("first %x", p.Head)
	}
	inst := f.Instance(0)
	idr, pf := testutil.IDRFrame(3000), testutil.PFrame(700)
	inst.SendVideo(proto.ScrcpyConfig, testutil.SPSPPS())
	inst.SendVideo(16667, idr)
	inst.SendVideo(33334, pf)
	for _, h := range []uint64{proto.ScrcpyConfig, 16667, 33334} {
		if p := readPkt(t, vr); p.Head != h {
			t.Fatalf("live head %x want %x", p.Head, h)
		}
	}
	// why 2 = decoder: 설정 · GOP(키 · P) 가 다시 온다
	if err := proto.WriteFrame(c, proto.TypeResync, []byte{proto.ResyncWhyDecoder}); err != nil {
		t.Fatal(err)
	}
	for _, h := range []uint64{proto.ScrcpyConfig, 16667, 33334} {
		p := readPkt(t, vr)
		if p.Head != h {
			t.Fatalf("resync head %x want %x", p.Head, h)
		}
		if h == 16667 && !bytes.Equal(p.Data, idr) {
			t.Fatal("key bytes differ")
		}
	}
	testutil.WaitFor(t, "resync line", 2*time.Second, func() bool {
		return regexp.MustCompile(`session id=[0-9a-f]{8} resync why=request:decoder decision=send reason=ok gop_ms=\d+ gop_kb=\d+ est_ms=\d+ cap_kbps=- src_kbps=\d+ n=1`).MatchString(logs.String())
	})
	// payload 가 비었으면 other. 바로 뒤라 busy 로 기다린다.
	_ = proto.WriteFrame(c, proto.TypeResync, nil)
	testutil.WaitFor(t, "1-minute line", 3*time.Second, func() bool {
		return regexp.MustCompile(` stats mode=tcp .* resync_n=1 resync_wait_n=1 resync_kb=\d+`).MatchString(logs.String())
	})
	c.Close()
	testutil.WaitFor(t, "end line", 3*time.Second, func() bool {
		return regexp.MustCompile(` end reason=app_closed mode=tcp .* attach=1 skip_to_key_n=0 .* resync_n=1 resync_wait_n=1 resync_kb=\d+\n`).MatchString(logs.String())
	})
}

// RESYNC=off(되돌리기 스위치): features bit0 을 알리지 않고 RESYNC 를 버린다(다시 오는 GOP 가 없다).
func TestResyncOffSwitch(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	srv := startRelay(t, f.Addr(), Config{SharedIdle: 300 * time.Millisecond, ResyncOff: true})
	c, _, ok := attachHello(t, srv, proto.Hello{Prefix: 0x0d05, Attach: true, Resync: true, MaxFps: 60, AudioCodec: proto.AudioCodecRaw})
	if ok.Features != 0 {
		t.Fatalf("features %d", ok.Features)
	}
	vc := attachConn(t, srv, ok, 0)
	vr := bufio.NewReader(vc)
	_ = vc.SetReadDeadline(time.Now().Add(5 * time.Second))
	if p := readPkt(t, vr); !p.IsMeta() {
		t.Fatalf("first %x", p.Head)
	}
	inst := f.Instance(0)
	inst.SendVideo(proto.ScrcpyConfig, testutil.SPSPPS())
	inst.SendVideo(16667, testutil.IDRFrame(3000))
	for _, h := range []uint64{proto.ScrcpyConfig, 16667} {
		if p := readPkt(t, vr); p.Head != h {
			t.Fatalf("live head %x want %x", p.Head, h)
		}
	}
	_ = proto.WriteFrame(c, proto.TypeResync, []byte{proto.ResyncWhyUDPLoss})
	inst.SendVideo(33334, testutil.PFrame(500))
	// 다음은 다시 온 설정이 아니라 실시간 P 다.
	if p := readPkt(t, vr); p.Head != 33334 {
		t.Fatalf("got %x, want live 33334 (no resync)", p.Head)
	}
	if regexp.MustCompile(`resync why=`).MatchString(logs.String()) {
		t.Fatal("resync line while off")
	}
}
