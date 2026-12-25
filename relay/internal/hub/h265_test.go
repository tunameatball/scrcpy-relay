package hub

import (
	"errors"
	"fmt"
	"strings"
	"testing"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/fakeadb"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
	"github.com/tunameatball/scrcpy-relay/relay/internal/scrcpy"
	"github.com/tunameatball/scrcpy-relay/relay/internal/testutil"
)

const hwH265 = "c2.vendor.hevc.encoder" // fakeadb.PhoneEncoders

var (
	hevcConfig = []byte{0, 0, 0, 1, 0x40, 1, 1, 0, 0, 0, 1, 0x42, 1, 1, 0, 0, 0, 1, 0x44, 1, 1} // VPS·SPS·PPS
	hevcKey    = []byte{0, 0, 0, 1, 0x26, 1, 7}                                                 // IDR_W_RADL
	hevcP      = []byte{0, 0, 0, 1, 0x02, 1, 7}                                                 // TRAIL_R
)

func h265Viewer(name string, prefix uint16) *tviewer {
	tv := ownViewer(name, prefix)
	tv.v.SetCodecs(proto.CodecBitH264 | proto.CodecBitH265)
	return tv
}

func pref(p uint8) proto.ServerParams {
	return proto.ServerParams{MaxFps: 60, BitRateKbps: 8000, CodecPref: p}
}

func wantCodec(t *testing.T, info JoinInfo, f *fakeadb.Redroid, codec uint32, why, avail uint8, starts int) {
	t.Helper()
	if info.VideoCodec != codec || info.Settings.CodecWhy != why || info.Settings.CodecAvail != avail || f.Instances() != starts {
		t.Fatalf("codec=%s why=%d avail=%d starts=%d, want %s %d %d %d", codecName(info.VideoCodec), info.Settings.CodecWhy, info.Settings.CodecAvail, f.Instances(),
			codecName(codec), why, avail, starts)
	}
	if cmd := f.Instance(starts - 1).Cmd; !strings.Contains(cmd, " video_codec="+codecName(codec)+" ") || strings.Contains(cmd, " video_encoder="+hwH265+" ") != (codec == proto.CodecH265) {
		t.Fatalf("cmd %q", cmd)
	}
}

func eventually(t *testing.T, what string, ok func() bool) {
	t.Helper()
	for end := time.Now().Add(3 * time.Second); time.Now().Before(end); time.Sleep(5 * time.Millisecond) {
		if ok() {
			return
		}
	}
	t.Fatal("timeout: " + what)
}

func isUp(h *Hub, codec uint32) func() bool {
	return func() bool {
		h.mu.Lock()
		defer h.mu.Unlock()
		return h.cur != nil && h.cur.codec == codec
	}
}

// 기기·시청자·바람의 조합마다 고르는 코덱과 까닭.
func TestCodecChoice(t *testing.T) {
	const h264, h265 = proto.CodecH264, proto.CodecH265
	swOnly := strings.ReplaceAll(fakeadb.PhoneEncoders, hwH265+"          (hw)", hwH265+"          (sw)")
	redroidHw := fakeadb.RedroidEncoders + "    --video-codec=h265 --video-encoder=" + hwH265 + " (hw) [vendor]\n"
	for _, c := range []struct {
		name, list string
		bits, pref uint8
		codec      uint32
		why, avail uint8
	}{
		{"phone", fakeadb.PhoneEncoders, 3, proto.CodecPrefAuto, h265, proto.CodecWhyAuto, 3},
		{"phone_pick_h265", fakeadb.PhoneEncoders, 3, proto.CodecPrefH265, h265, proto.CodecWhyUser, 3},
		{"phone_pick_h264", fakeadb.PhoneEncoders, 3, proto.CodecPrefH264, h264, proto.CodecWhyUser, 3},
		{"phone_old_viewer", fakeadb.PhoneEncoders, 1, proto.CodecPrefAuto, h264, proto.CodecWhyFallback, 3},
		{"software_only", swOnly, 3, proto.CodecPrefAuto, h264, proto.CodecWhyAuto, 1},
		{"software_only_pick_h265", swOnly, 3, proto.CodecPrefH265, h264, proto.CodecWhyFallback, 1},
		{"redroid", fakeadb.RedroidEncoders, 3, proto.CodecPrefAuto, h264, proto.CodecWhyAuto, 1},
		{"redroid_with_hw_h265", redroidHw, 3, proto.CodecPrefH265, h264, proto.CodecWhyFallback, 1},
		{"list_unread", fakeadb.NoEncoders, 3, proto.CodecPrefAuto, h264, proto.CodecWhyAuto, 1},
		{"list_unread_pick_h265", fakeadb.NoEncoders, 3, proto.CodecPrefH265, h264, proto.CodecWhyFallback, 1},
	} {
		t.Run(c.name, func(t *testing.T) {
			h, f := ownHub(t)
			f.SetEncoders(c.list)
			tv := ownViewer("a", 1)
			tv.v.SetCodecs(c.bits)
			wantCodec(t, join(t, h, tv, pref(c.pref), false), f, c.codec, c.why, c.avail, 1)
		})
	}
}

func asRedroid(f *fakeadb.Redroid) {
	f.SetEncoders(fakeadb.RedroidEncoders)
	f.SetProduct("redroid_x86_64", "redroid14_x86_64", "redroid_x86_64")
}

func wantStart(t *testing.T, f *fakeadb.Redroid, n int, encoder string) {
	t.Helper()
	cmd := f.Instance(f.Instances() - 1).Cmd
	if got := strings.Contains(cmd, " video_encoder="); f.Instances() != n || got != (encoder != "") || !strings.Contains(cmd, encoder) || strings.Contains(cmd, "i-frame-interval") == (encoder == redroidH264) {
		t.Fatalf("starts=%d (want %d %q) cmd=%q", f.Instances(), n, encoder, cmd)
	}
}

const redroidH264 = "OMX.redroid.h264.encoder"

// 목록이 늦으면 Redroid 라고 밝힌 기기는 그 이름으로, 다른 기기는 이름 없이 뜬다. 늦게 온 목록은 떠 있는 서버를 건드리지 않고 다음 띄우기부터 쓴다.
func TestLateEncoderList(t *testing.T) {
	for _, c := range []struct {
		name        string
		set         func(*fakeadb.Redroid)
		first, next string
		codec       uint32
	}{
		{"redroid", asRedroid, redroidH264, redroidH264, proto.CodecH264},
		{"redroid_renamed", func(f *fakeadb.Redroid) { f.SetEncoders(fakeadb.RedroidEncoders); f.SetHardware("redroid") }, redroidH264, redroidH264, proto.CodecH264},
		{"redroid_silent", func(f *fakeadb.Redroid) { f.SetEncoders(fakeadb.RedroidEncoders); f.SetHardware("") }, "", redroidH264, proto.CodecH264},
		{"phone", func(*fakeadb.Redroid) {}, "", hwH265, proto.CodecH265},
	} {
		t.Run(c.name, func(t *testing.T) {
			h, f := ownHub(t)
			c.set(f)
			h.encs.ListTimeout = 800 * time.Millisecond
			release := f.HoldEncoders()
			a := h265Viewer("a", 1)
			if info := join(t, h, a, pref(0), false); info.VideoCodec != proto.CodecH264 {
				t.Fatalf("codec=%s", codecName(info.VideoCodec))
			}
			wantStart(t, f, 1, c.first)
			release()
			time.Sleep(200 * time.Millisecond)
			select {
			case why := <-a.kicked:
				t.Fatalf("late list kicked the viewer: %s", why)
			default:
			}
			if f.Instances() != 1 {
				t.Fatalf("late list restarted the server: %d", f.Instances())
			}
			p := pref(0)
			p.MaxFps = 30
			if info := join(t, h, h265Viewer("a", 1), p, false); info.VideoCodec != c.codec { // 설정을 바꿔 다시 띄운다
				t.Fatalf("codec=%s", codecName(info.VideoCodec))
			}
			wantStart(t, f, 2, c.next)
			n := 0
			for _, cmd := range f.ShellCmds() {
				if strings.Contains(cmd, "list_encoders") {
					n++
				}
			}
			if n != 1 {
				t.Fatalf("asked %d times", n)
			}
		})
	}
}

// 느린 Redroid 에서 그 이름의 인코더가 열리지 않으면 다음에는 기기의 기본으로 뜬다. 목록을 읽게 되면 다시 그 이름을 쓴다.
func TestUnreadRedroidEncoderBroken(t *testing.T) {
	h, f := ownHub(t)
	asRedroid(f)
	f.SetEncoders(fakeadb.NoEncoders)
	f.BreakEncoder(redroidH264)
	if _, err := h.Join(ownViewer("a", 1).v, pref(0), false, 5*time.Second); err == nil {
		t.Fatal("started with a broken encoder")
	}
	wantStart(t, f, 1, redroidH264)
	a := ownViewer("a", 1)
	join(t, h, a, pref(0), false)
	wantStart(t, f, 2, "")
	f.BreakEncoder("")
	p := pref(0)
	p.MaxFps = 30
	join(t, h, ownViewer("a", 1), p, false)
	wantStart(t, f, 3, "") // 아직 못 읽었다: 실패한 이름을 되풀이하지 않는다
	asRedroid(f)
	join(t, h, ownViewer("a", 1), pref(0), false)
	wantStart(t, f, 4, redroidH264)
}

// 띄운 서버가 소켓을 열기 전에 끝나면 기다리는 시간을 다 쓰지 않고 바로 실패한다.
func TestServerExitsBeforeOpen(t *testing.T) {
	h, f := ownHub(t)
	defer f.HoldServer()()
	go func() {
		for end := time.Now().Add(3 * time.Second); f.Instances() == 0 && time.Now().Before(end); time.Sleep(5 * time.Millisecond) {
		}
		time.Sleep(50 * time.Millisecond)
		f.Instance(0).Kill(1)
	}()
	t0 := time.Now()
	_, err := h.Join(ownViewer("a", 1).v, pref(0), false, 5*time.Second)
	if err == nil || !strings.HasPrefix(err.Error(), "shared_start: ") || time.Since(t0) > 2*time.Second {
		t.Fatalf("err=%v after %v", err, time.Since(t0))
	}
}

// VIDEO_CODEC·VIDEO_ENCODER_H265.
func TestCodecEnv(t *testing.T) {
	t.Cleanup(func() { _ = scrcpy.SetH265("", "") })
	if scrcpy.SetH265("h265", "") == nil || scrcpy.SetH265("", "a b") == nil {
		t.Fatal("bad values accepted")
	}
	_ = scrcpy.SetH265("h264", hwH265)
	h, f := ownHub(t)
	wantCodec(t, join(t, h, h265Viewer("a", 1), pref(0), false), f, proto.CodecH264, proto.CodecWhyAuto, 1, 1)
	_ = scrcpy.SetH265("auto", "c2.android.hevc.encoder") // Redroid 에서도 이름을 정하면 쓴다
	h, f = ownHub(t)
	f.SetEncoders(fakeadb.RedroidEncoders)
	if info := join(t, h, h265Viewer("a", 1), pref(0), false); info.VideoCodec != proto.CodecH265 || !strings.Contains(f.Instance(0).Cmd, " video_encoder=c2.android.hevc.encoder video_codec=h265 ") {
		t.Fatalf("codec=%x cmd=%q", info.VideoCodec, f.Instance(0).Cmd)
	}
}

// H.265 중에 못 받는 시청자가 붙으면 H.264 로 바뀌고 다른 시청자는 되붙는다. 그가 나가도, 캡처가 다시 시작돼도 H.264 그대로다.
func TestOldViewerJoinsH265(t *testing.T) {
	h, f := ownHub(t)
	a := h265Viewer("a", 1)
	wantCodec(t, join(t, h, a, pref(0), false), f, proto.CodecH265, proto.CodecWhyAuto, 3, 1)
	old := newTViewer("old", 2, false)
	wantCodec(t, join(t, h, old, proto.ServerParams{MaxFps: 60}, false), f, proto.CodecH264, proto.CodecWhyFallback, 3, 2)
	wantKicked(t, a)
	a2 := h265Viewer("a2", 1)
	wantCodec(t, join(t, h, a2, pref(0), false), f, proto.CodecH264, proto.CodecWhyFallback, 3, 2)
	h.Leave(old.v)
	f.Instance(1).Kill(0)
	eventually(t, "restart", func() bool { return f.Instances() == 3 })
	eventually(t, "up", isUp(h, proto.CodecH264))
	select {
	case why := <-a2.kicked:
		t.Fatalf("kicked %q", why)
	default:
	}
}

// 설정을 바꿔 닫은 시청자가 H.265 를 못 받으면, 바꾼 기기가 혼자로 보여도 H.265 로 올리지 않는다(되붙으면 곧 다시 내려야 한다).
func TestSettingChangeCountsKickedViewers(t *testing.T) {
	h, f := ownHub(t)
	old := newTViewer("old", 2, false)
	join(t, h, old, proto.ServerParams{MaxFps: 60}, false)
	join(t, h, h265Viewer("a", 1), pref(0), false)
	p := pref(0)
	p.MaxFps = 30
	wantCodec(t, join(t, h, h265Viewer("a2", 1), p, true), f, proto.CodecH264, proto.CodecWhyFallback, 3, 2)
	wantKicked(t, old)
	p.MaxFps = 60 // 되붙지 않았다: 다음에 바꿀 때는 H.265
	wantCodec(t, join(t, h, h265Viewer("a3", 1), p, true), f, proto.CodecH265, proto.CodecWhyAuto, 3, 3)
}

// 바람만 바꾸면 코덱이 달라질 때만 다시 띄운다.
func TestCodecPrefRestart(t *testing.T) {
	h, f := ownHub(t)
	join(t, h, h265Viewer("a", 1), pref(proto.CodecPrefAuto), false)
	wantCodec(t, join(t, h, h265Viewer("a2", 1), pref(proto.CodecPrefH265), true), f, proto.CodecH265, proto.CodecWhyUser, 3, 1)
	wantCodec(t, join(t, h, h265Viewer("a3", 1), pref(proto.CodecPrefH264), true), f, proto.CodecH264, proto.CodecWhyUser, 3, 2)
	wantCodec(t, join(t, h, h265Viewer("a4", 1), pref(proto.CodecPrefAuto), true), f, proto.CodecH265, proto.CodecWhyAuto, 3, 3)
}

// 인코더를 열지 못하면 붙는 시청자는 닫히지 않고 H.264 로 붙는다. 두 번이면 서버가 내려갔다 떠도 H.265 를 쓰지 않는다.
func TestH265StartFails(t *testing.T) {
	logs := testutil.CaptureLog(t)
	h, f := ownHub(t)
	f.BreakEncoder(hwH265)
	a := h265Viewer("a", 1)
	wantCodec(t, join(t, h, a, pref(0), false), f, proto.CodecH264, proto.CodecWhyFallback, 3, 2)
	down := func(v *tviewer) {
		h.Leave(v.v)
		h.mu.Lock()
		old := h.stopLocked()
		h.mu.Unlock()
		h.retire(old)
	}
	down(a)
	b := h265Viewer("b", 1)
	wantCodec(t, join(t, h, b, pref(0), false), f, proto.CodecH264, proto.CodecWhyFallback, 3, 4)
	down(b)
	f.BreakEncoder("")
	wantCodec(t, join(t, h, h265Viewer("c", 1), pref(0), false), f, proto.CodecH264, proto.CodecWhyFallback, 3, 5)
	if s := logs.String(); !strings.Contains(s, "why=start_fail") || !strings.Contains(s, "fails=2 off=true") {
		t.Fatal(s)
	}
}

// 떠 있는 H.265 가 실패하는 네 가지: 시청자를 닫고 H.264 로. 서버가 내려갔다 다시 뜨면 한 번은 H.265 를 다시 해 본다.
func TestH265Fails(t *testing.T) {
	for name, fail := range map[string]func(*Hub, *fakeadb.Scrcpy){
		"encoder_error": func(_ *Hub, s *fakeadb.Scrcpy) {
			s.ErrOut("[server] ERROR: Capture/encoding error: java.lang.IllegalStateException: null")
		},
		"exit":      func(_ *Hub, s *fakeadb.Scrcpy) { s.Kill(1) },
		"first_key": func(h *Hub, _ *fakeadb.Scrcpy) { h.mu.Lock(); s := h.cur; h.mu.Unlock(); h.checkFirstKey(s) },
		"no_key": func(h *Hub, _ *fakeadb.Scrcpy) {
			h.mu.Lock()
			s := h.cur
			h.mu.Unlock()
			at := time.Now()
			for i := 0; i < 330; i++ {
				at = at.Add(17 * time.Millisecond)
				h.onVideo(s, proto.Packet{Head: uint64(i), N: uint32(len(hevcP)), Data: hevcP, At: at})
			}
		},
	} {
		t.Run(name, func(t *testing.T) {
			h, f := ownHub(t)
			a := h265Viewer("a", 1)
			join(t, h, a, pref(0), false)
			fail(h, f.Instance(0))
			wantKicked(t, a)
			a2 := h265Viewer("a2", 1)
			wantCodec(t, join(t, h, a2, pref(0), false), f, proto.CodecH264, proto.CodecWhyFallback, 3, 2)
			h.Leave(a2.v)
			h.mu.Lock()
			old := h.stopLocked()
			h.mu.Unlock()
			h.retire(old)
			wantCodec(t, join(t, h, h265Viewer("a3", 1), pref(0), false), f, proto.CodecH265, proto.CodecWhyAuto, 3, 3)
		})
	}
}

// 화면이 멈춰 프레임이 없던 동안은 키가 늦은 것으로 세지 않는다. 드문드문 바뀌는 화면에서도 인코더가 프레임 수로 간격을 재면 키가 늦다. 캡처 다시 시작은 실패가 아니다: 시청자를 둔 채 H.265 로 다시 뜬다.
func TestH265StillAndCaptureReset(t *testing.T) {
	h, f := ownHub(t)
	a := h265Viewer("a", 1)
	join(t, h, a, pref(0), false)
	h.mu.Lock()
	s := h.cur
	h.mu.Unlock()
	at := time.Now()
	h.onVideo(s, proto.Packet{N: 1, Data: hevcKey, At: at})
	for i := 1; i < 20; i++ {
		h.onVideo(s, proto.Packet{N: 1, Data: hevcP, At: at.Add(time.Duration(i) * 10 * time.Second)})
	}
	at = at.Add(200 * time.Second)
	for i := 1; i < 150; i++ { // 10fps 로 15초: 60fps 의 2.5초치(150 프레임) 앞이다
		h.onVideo(s, proto.Packet{N: 1, Data: hevcP, At: at.Add(time.Duration(i) * 100 * time.Millisecond)})
	}
	h.serverGone(s, "capture_reset", "")
	eventually(t, "restart", func() bool { return f.Instances() == 2 })
	eventually(t, "up", isUp(h, proto.CodecH265))
	select {
	case why := <-a.kicked:
		t.Fatalf("kicked %q", why)
	default:
	}
}

// 기기와의 연결만 끊긴 것은 H.265 의 실패로 세지 않는다: 시청자를 둔 채 H.265 로 다시 뜬다.
func TestH265AdbLost(t *testing.T) {
	h, f := ownHub(t)
	a := h265Viewer("a", 1)
	join(t, h, a, pref(0), false)
	for n := 2; n <= 4; n++ {
		h.mu.Lock()
		s := h.cur
		h.mu.Unlock()
		s.adb.Close(errors.New("network down"))
		eventually(t, "restart", func() bool { return f.Instances() == n && isUp(h, proto.CodecH265)() })
	}
	select {
	case why := <-a.kicked:
		t.Fatalf("kicked %q", why)
	default:
	}
}

// H.265 로 띄우는 도중 adb 가 끊긴 것도 실패로 세지 않는다: 한 번 더 해서 H.265 로 붙는다. 거듭 끊기면 못 뜨지만 다음에는 다시 H.265 다.
func TestH265AdbLostWhileStarting(t *testing.T) {
	logs := testutil.CaptureLog(t)
	h, f := ownHub(t)
	drop := func(times int) {
		n := 0
		f.BreakEncoderAs(hwH265, func(s *fakeadb.Scrcpy) {
			if n++; n == times {
				f.BreakEncoder("")
			}
			s.DropAdb()
		})
	}
	drop(1)
	a := h265Viewer("a", 1)
	wantCodec(t, join(t, h, a, pref(0), false), f, proto.CodecH265, proto.CodecWhyAuto, 3, 2)
	h.Leave(a.v)
	h.mu.Lock()
	old := h.stopLocked()
	h.mu.Unlock()
	h.retire(old)
	drop(2)
	if _, err := h.Join(h265Viewer("b", 1).v, pref(0), false, 5*time.Second); err == nil || !strings.Contains(err.Error(), "adb connection lost") {
		t.Fatalf("err %v", err)
	}
	wantCodec(t, join(t, h, h265Viewer("c", 1), pref(0), false), f, proto.CodecH265, proto.CodecWhyAuto, 3, 5)
	if s := logs.String(); strings.Contains(s, "codec_switch") || strings.Count(s, "shared start_retry why=adb_lost") != 3 {
		t.Fatal(s)
	}
}

// 아무 말 없이 멈춘 H.265 인코더: 시청자가 기다리는 시간 안에 H.264 로 붙는다.
func TestH265StartHangs(t *testing.T) {
	for _, c := range []struct{ spent, want time.Duration }{{0, 5}, {3, 5}, {4, 4}, {7, 2}, {20, 2}} {
		if got := h265StartLimit(c.spent * time.Second); got != c.want*time.Second {
			t.Errorf("spent %ds: %v", c.spent, got)
		}
	}
	logs := testutil.CaptureLog(t)
	h, f := ownHub(t)
	f.BreakEncoderAs(hwH265, func(*fakeadb.Scrcpy) {})
	t0 := time.Now()
	info, err := h.Join(h265Viewer("a", 1).v, pref(0), false, 11*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	wantCodec(t, info, f, proto.CodecH264, proto.CodecWhyFallback, 3, 2)
	if d := time.Since(t0); d > 8*time.Second {
		t.Fatalf("took %v", d)
	}
	if s := logs.String(); !strings.Contains(s, "why=start_fail") || !strings.Contains(s, "h265 start timeout") {
		t.Fatal(s)
	}
}

// DEV_VIDEO_CODEC_OPTIONS 가 있으면 키 간격을 모르므로 키가 늦다고 실패로 보지 않는다.
func TestH265KeyLateDevOptions(t *testing.T) {
	if err := scrcpy.SetDevVideoCodecOptions("i-frame-interval=60"); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = scrcpy.SetDevVideoCodecOptions("") })
	s, at := &sharedServer{}, time.Now()
	for i := 0; i < 1000; i++ {
		at = at.Add(17 * time.Millisecond)
		if s.keyLateLocked(at, false) {
			t.Fatalf("late at frame %d", i)
		}
	}
}

// 시청자를 둔 채 다시 띄우다 H.265 를 열지 못하면: 받던 코덱이 달라지므로 되붙게 한다.
func TestCaptureResetFallsBack(t *testing.T) {
	h, f := ownHub(t)
	a := h265Viewer("a", 1)
	join(t, h, a, pref(0), false)
	f.BreakEncoder(hwH265)
	h.mu.Lock()
	s := h.cur
	h.mu.Unlock()
	h.serverGone(s, "capture_reset", "")
	wantKicked(t, a)
	wantCodec(t, join(t, h, h265Viewer("a2", 1), pref(0), false), f, proto.CodecH264, proto.CodecWhyFallback, 3, 3)
}

// 키 플래그 없는 H.265 도 NAL 로 키를 알고, 그 키부터 GOP 를 기억한다.
func TestH265Gop(t *testing.T) {
	h, f := ownHub(t)
	join(t, h, h265Viewer("a", 1), pref(0), false)
	in := f.Instance(0)
	in.SendVideo(proto.ScrcpyConfig, hevcConfig)
	for _, d := range [][]byte{hevcP, hevcKey, hevcP, hevcP} {
		in.SendVideo(1, d)
	}
	eventually(t, "gop", func() bool {
		h.mu.Lock()
		defer h.mu.Unlock()
		return len(h.gop) == 3 && h.gop[0].IsKey() && len(h.vconf) == 1
	})
	p := proto.Packet{Data: hevcConfig, H265: true}
	if !p.HasSPS() || p.IsKey() || (proto.Packet{Data: hevcP, H265: true}).IsKey() || (proto.Packet{Data: hevcKey}).IsKey() {
		t.Fatal(fmt.Sprint(p.HasSPS(), p.IsKey()))
	}
}
