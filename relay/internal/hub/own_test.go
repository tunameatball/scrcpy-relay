package hub

import (
	"strings"
	"testing"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/fakeadb"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
	"github.com/tunameatball/scrcpy-relay/relay/internal/testutil"
)

// 기기마다 다른 설정 셋.
var (
	ownA = proto.ServerParams{MaxFps: 60, BitRateKbps: 12000}
	ownB = proto.ServerParams{MaxFps: 30, BitRateKbps: 4000}
	ownC = proto.ServerParams{MaxFps: 60, MaxSize: 1280, BitRateKbps: 20000, CodecPref: proto.CodecPrefH264}
)

// ownHub 는 비트레이트를 지키는 인코더의 기기.
func ownHub(t *testing.T) (*Hub, *fakeadb.Redroid) {
	f := fakeadb.NewRedroid(t)
	f.SetEncoders(fakeadb.PhoneEncoders)
	f.SetProduct("oriole", "Phone", "oriole")
	f.SetHardware("oriole")
	return newTestHub(t, f.Addr(), 0), f
}

func ownViewer(name string, prefix uint16) *tviewer {
	tv := newTViewer(name, prefix, false)
	tv.v.SetOwn(false, true)
	return tv
}

func wantPick(t *testing.T, h *Hub, info JoinInfo, pick uint8, params proto.ServerParams, starts int, f *fakeadb.Redroid) {
	t.Helper()
	if info.Settings.Pick != pick || info.Params != params || int(info.Settings.BitRateKbps) != params.BitRateKbps || f.Instances() != starts {
		t.Fatalf("pick=%s params=%s starts=%d, want %s %s %d", proto.PickName(info.Settings.Pick), info.Params, f.Instances(), proto.PickName(pick), params, starts)
	}
}

func wantKicked(t *testing.T, tv *tviewer) {
	t.Helper()
	select {
	case why := <-tv.kicked:
		if why != "settings_changed" {
			t.Fatalf("kicked %q", why)
		}
	case <-time.After(2 * time.Second):
		t.Fatalf("%s not kicked", tv.v.name)
	}
}

// 서버가 없으면 own, 다른 기기가 있으면 follow. 한 기기가 바꾸면(apply) 닫힌 기기는 자기 값으로 되붙어도 따른다: 다시 띄우기는 바꾼 한 번뿐.
func TestOwnFollowsOthers(t *testing.T) {
	logs := testutil.CaptureLog(t)
	h, f := ownHub(t)
	a := ownViewer("a", 1)
	wantPick(t, h, join(t, h, a, ownA, false), proto.PickOwn, ownA, 1, f)
	if cmd := f.Instance(0).Cmd; !strings.Contains(cmd, " video_bit_rate=12000000 ") {
		t.Fatalf("cmd %q", cmd)
	}
	b := ownViewer("b", 2)
	wantPick(t, h, join(t, h, b, ownB, false), proto.PickFollow, ownA, 1, f)
	wantPick(t, h, join(t, h, newTViewer("a2", 1, false), ownC, true), proto.PickApply, ownC, 2, f)
	wantKicked(t, b)
	wantPick(t, h, join(t, h, ownViewer("b2", 2), ownB, false), proto.PickFollow, ownC, 2, f)
	if s := `mine="fps=30 max_size=0 bitrate_kbps=4000 codec_pref=auto" used="fps=60 max_size=1280 bitrate_kbps=20000 codec_pref=h264" restart=false`; !strings.Contains(logs.String(), s) {
		t.Fatalf("no %q:\n%s", s, logs)
	}
}

// 바꾼 기기가 곧바로 나가도, 닫혔다가 혼자 되붙은 기기는 changeGuard 동안 바뀐 값을 따른다. 지나면 자기 값.
func TestOwnRecentChange(t *testing.T) {
	h, f := ownHub(t)
	a, b, a2 := ownViewer("a", 1), ownViewer("b", 2), newTViewer("a2", 1, false)
	join(t, h, a, ownA, false)
	join(t, h, b, ownB, false)
	join(t, h, a2, ownC, true)
	wantKicked(t, b)
	h.Leave(a2.v)
	b2 := ownViewer("b2", 2)
	wantPick(t, h, join(t, h, b2, ownB, false), proto.PickRecentChange, ownC, 2, f)
	h.Leave(b2.v)
	h.mu.Lock()
	h.changeAt = time.Now().Add(-changeGuard - time.Second)
	h.mu.Unlock()
	wantPick(t, h, join(t, h, ownViewer("b3", 2), ownB, false), proto.PickOwn, ownB, 3, f)
}

// 다른 기기를 닫지 않은 바꾸기는 changeGuard 를 켜지 않는다.
func TestOwnChangeAloneNoGuard(t *testing.T) {
	h, f := ownHub(t)
	a, a2 := ownViewer("a", 1), newTViewer("a2", 1, false)
	join(t, h, a, ownA, false)
	join(t, h, a2, ownC, true)
	h.Leave(a2.v)
	wantPick(t, h, join(t, h, ownViewer("b", 2), ownB, false), proto.PickOwn, ownB, 3, f)
}

// 같은 기기의 옛 세션은 다른 기기로 세지 않는다. 같은 값이면 다시 띄우지 않는다. 접두가 같아도 앱과 웹은 다른 기기다.
func TestOwnSameDevice(t *testing.T) {
	h, f := ownHub(t)
	join(t, h, ownViewer("a", 1), ownA, false)
	wantPick(t, h, join(t, h, ownViewer("a2", 1), ownB, false), proto.PickOwn, ownB, 2, f)
	wantPick(t, h, join(t, h, ownViewer("a3", 1), ownB, false), proto.PickOwn, ownB, 2, f)
	w := newTViewer("w", 1, false)
	w.v.SetOwn(true, true)
	wantPick(t, h, join(t, h, w, ownC, false), proto.PickFollow, ownB, 2, f)
}

// 0.2.x 시청자(비트레이트를 말하지 않는다): 서버가 없으면 자기 fps 와 기본값, 있으면 따르고, fps 를 바꿔도 비트레이트와 코덱 바람은 그대로다.
func TestOldViewerKeepsBitRate(t *testing.T) {
	h, f := ownHub(t)
	old30, old60 := proto.ServerParams{MaxFps: 30}, proto.ServerParams{MaxFps: 60}
	a := newTViewer("old", 1, false)
	wantPick(t, h, join(t, h, a, old30, false), proto.PickOwn, proto.ServerParams{MaxFps: 30, BitRateKbps: proto.DefaultBitRateKbps}, 1, f)
	if cmd := f.Instance(0).Cmd; !strings.Contains(cmd, " video_bit_rate=8000000 ") {
		t.Fatalf("cmd %q", cmd)
	}
	b := newTViewer("new", 2, false)
	join(t, h, b, ownC, true)
	wantKicked(t, a)
	wantPick(t, h, join(t, h, newTViewer("old2", 1, false), old60, false), proto.PickFollow, ownC, 2, f)
	want := ownC
	want.MaxFps, want.MaxSize = 30, 0
	wantPick(t, h, join(t, h, newTViewer("old3", 1, false), old30, true), proto.PickApply, want, 3, f)
	h.Leave(b.v)
	// 혼자여도 "혼자면 적용" 을 말하지 않았으면 따른다(0.2.1 과 같다).
	h2, f2 := ownHub(t)
	c := newTViewer("c", 3, false)
	join(t, h2, c, ownA, false)
	h2.Leave(c.v)
	wantPick(t, h2, join(t, h2, newTViewer("d", 4, false), old30, false), proto.PickFollow, ownA, 1, f2)
}

// Redroid 의 인코더는 비트레이트를 무시한다: 명령은 0.2.1 그대로고, 그 값만 바꾸면 다시 띄우지 않는다. 코덱 바람만 다를 때도 같다.
func TestBitRateIgnoredByRedroid(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	h := newTestHub(t, f.Addr(), 0)
	a := newTViewer("a", 1, false)
	info := join(t, h, a, ownA, false)
	if s := info.Settings; s.BitRateKbps != 8000 || s.CapSupported || s.Encoder != "OMX.redroid.h264.encoder" || !strings.Contains(f.Instance(0).Cmd, " video_bit_rate=8000000 ") {
		t.Fatalf("%+v %q", s, f.Instance(0).Cmd)
	}
	p := ownA
	p.BitRateKbps, p.CodecPref = 20000, proto.CodecPrefH265
	info = join(t, h, newTViewer("b", 2, false), p, true)
	if s := info.Settings; f.Instances() != 1 || info.Viewers != 2 || s.BitRateKbps != 8000 || s.CodecPref != proto.CodecPrefH265 || s.CodecAvail != proto.CodecBitH264 || s.CodecWhy != proto.CodecWhyFallback {
		t.Fatalf("instances=%d %+v", f.Instances(), info)
	}
}

func TestDefaultBitRate(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	f.SetEncoders(fakeadb.PhoneEncoders)
	h := New(Config{AdbAddr: f.Addr(), BitRateKbps: 6000})
	t.Cleanup(func() {
		h.Shutdown()
		testutil.WaitFor(t, "stopped", 5*time.Second, func() bool { return h.Pending() == 0 })
	})
	if info := join(t, h, newTViewer("a", 1, false), defParams, false); info.Settings.BitRateKbps != 6000 || !info.Settings.CapSupported || info.Settings.Encoder != "" ||
		!strings.Contains(f.Instance(0).Cmd, " video_bit_rate=6000000 video_codec_options=") {
		t.Fatalf("%+v %q", info.Settings, f.Instance(0).Cmd)
	}
}
