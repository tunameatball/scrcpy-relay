package scrcpy

import (
	"errors"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/adb"
	"github.com/tunameatball/scrcpy-relay/relay/internal/fakeadb"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
	"github.com/tunameatball/scrcpy-relay/relay/internal/testutil"
)

var p60 = proto.ServerParams{MaxFps: 60}

func reset(t *testing.T) {
	t.Cleanup(func() { _ = SetVideoEncoder(""); _ = SetKeyInterval(""); _ = SetDevVideoCodecOptions("") })
}

func command(t *testing.T, e Encoder) string {
	t.Helper()
	cmd, err := startCommandHex("7ffe0001", p60, e)
	if err != nil {
		t.Fatal(err)
	}
	return cmd
}

// Redroid 가 아니면 이름 칸이 없고(기기의 기본) 키 간격이 들어간다. 나머지는 Redroid 명령과 같다.
func TestDefaultEncoderCommand(t *testing.T) {
	red := command(t, Encoder{Name: redroidEncoder})
	want := strings.Replace(red, "video_encoder=OMX.redroid.h264.encoder ", "", 1)
	want = strings.Replace(want, "video_bit_rate=8000000 ", "video_bit_rate=8000000 video_codec_options=i-frame-interval:float=2.5 ", 1)
	if got := command(t, Encoder{}); got != want {
		t.Fatalf("\n got %q\nwant %q", got, want)
	}
}

func TestEncoderSettings(t *testing.T) {
	reset(t)
	red := command(t, Encoder{Name: redroidEncoder})
	for _, c := range []struct {
		interval, dev, want string
		enc                 Encoder
	}{
		{"", "", "", Encoder{Name: redroidEncoder}},
		{"4", "", "video_codec_options=i-frame-interval:float=4 ", Encoder{Name: redroidEncoder}},
		{"1.5", "", "video_codec_options=i-frame-interval:float=1.5 ", Encoder{Name: "c2.x"}},
		{"4", "bitrate-mode=1", "video_codec_options=bitrate-mode=1 ", Encoder{}},
	} {
		if err := SetKeyInterval(c.interval); err != nil {
			t.Fatal(err)
		}
		if err := SetDevVideoCodecOptions(c.dev); err != nil {
			t.Fatal(err)
		}
		if got := c.enc.optionsArg(); got != c.want {
			t.Errorf("%+v: %q", c, got)
		}
	}
	for _, bad := range []string{"0", "0.4", "8.1", "-1", "x", "NaN", "Inf", "2.5;id"} {
		if SetKeyInterval(bad) == nil {
			t.Errorf("accepted key interval %q", bad)
		}
	}
	for _, bad := range []string{"a b", "x;reboot", "$(id)", strings.Repeat("a", 65)} {
		if SetVideoEncoder(bad) == nil {
			t.Errorf("accepted encoder %q", bad)
		}
	}
	for _, bad := range []string{"a b", "x;rm", "$(id)"} {
		if SetDevVideoCodecOptions(bad) == nil {
			t.Errorf("accepted options %q", bad)
		}
	}
	_, _, _ = SetVideoEncoder(""), SetKeyInterval(""), SetDevVideoCodecOptions("")
	if command(t, Encoder{Name: redroidEncoder}) != red {
		t.Error("not restored")
	}
}

func TestParseEncoders(t *testing.T) {
	got := parseEncoders(fakeadb.RedroidEncoders)
	want := []EncoderInfo{{"h264", redroidEncoder, "hybrid"}, {"h264", "c2.android.avc.encoder", "sw"}, {"h264", "OMX.google.h264.encoder", "sw"}, {"h265", "c2.android.hevc.encoder", "sw"}}
	if !slices.Equal(got, want) {
		t.Fatalf("%+v", got)
	}
	// 안드로이드 9 이하는 (hw|sw) 가 없다. 이상한 이름은 버린다.
	got = parseEncoders("    --video-codec=h264 --video-encoder=OMX.a.avc\r\n    --video-codec=h264 --video-encoder=x;reboot (hw)\n --audio-codec=aac --audio-encoder=b (sw)")
	if !slices.Equal(got, []EncoderInfo{{"h264", "OMX.a.avc", ""}}) {
		t.Fatalf("%+v", got)
	}
}

func listed(f *fakeadb.Redroid) (n int) {
	for _, c := range f.ShellCmds() {
		if strings.Contains(c, "list_encoders") {
			n++
		}
	}
	return n
}

func TestPickEncoder(t *testing.T) {
	reset(t)
	f := fakeadb.NewRedroid(t)
	a, err := adb.Dial(f.Addr(), time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer a.Close(nil)
	if _, err := EnsureJar(a, time.Second); err != nil {
		t.Fatal(err)
	}
	m := &Encoders{}
	check := func(what, list, name string, asked int) {
		t.Helper()
		f.SetEncoders(list)
		if got := m.pick(a); got.Name != name || listed(f) != asked {
			t.Fatalf("%s: %q (asked %d), want %q (%d)", what, got.Name, listed(f), name, asked)
		}
	}
	check("부팅 중인 Redroid, 기억하지 않는다", fakeadb.NoEncoders, redroidEncoder, 1)
	check("다시 묻는다", fakeadb.PhoneEncoders, "", 2)
	check("기억한다", fakeadb.RedroidEncoders, "", 2)
	m.Started(false)
	check("잊으면 다시", fakeadb.RedroidEncoders, redroidEncoder, 3)
	if err := SetVideoEncoder("c2.my.encoder"); err != nil {
		t.Fatal(err)
	}
	m.Started(false)
	check("이름을 정하면 묻지 않는다", fakeadb.RedroidEncoders, "c2.my.encoder", 3)
	// 목록을 물어도 기기의 jar 는 그대로다
	if pushed, err := EnsureJar(a, time.Second); err != nil || pushed {
		t.Fatalf("pushed=%t err=%v", pushed, err)
	}
}

// 목록을 못 읽으면 본 적 없는 이름을 짐작하지 않는다. 이 기기의 목록에서 본 이름은 한 번 더 쓰고, 그것으로도 못 뜨면 버린다.
func TestPickEncoderUnread(t *testing.T) {
	reset(t)
	f := fakeadb.NewRedroid(t)
	f.SetProduct("oriole", "Phone", "oriole")
	f.SetHardware("oriole")
	dial := func() *adb.Conn {
		a, err := adb.Dial(f.Addr(), time.Second)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { a.Close(nil) })
		return a
	}
	a := dial()
	if _, err := EnsureJar(a, time.Second); err != nil {
		t.Fatal(err)
	}
	m := &Encoders{ListTimeout: 50 * time.Millisecond}
	check := func(what, name, h265 string, asked int) {
		t.Helper()
		if got := m.pick(a); got.Name != name || m.h265() != h265 || listed(f) != asked {
			t.Fatalf("%s: %q h265=%q (asked %d), want %q %q (%d)", what, got.Name, m.h265(), listed(f), name, h265, asked)
		}
	}
	f.SetEncoders(fakeadb.RedroidEncoders)
	release := f.HoldEncoders()
	check("8초 안에 안 온다", "", "", 1)
	release()
	testutil.WaitFor(t, "late list", time.Second, func() bool { return len(m.late) == 1 })
	m.Started(false) // 늦게 온 목록은 아직 쓰지 않았으니 띄우기가 실패해도 남는다
	check("늦게 온 목록을 다음에 쓴다", redroidEncoder, "", 1)

	m.Started(false)
	f.SetEncoders(fakeadb.NoEncoders)
	check("다시 부팅 중: 이 기기에서 본 이름", redroidEncoder, "", 2)
	m.Started(false)
	check("그 이름으로 못 떴다", "", "", 3)

	f.SetEncoders(fakeadb.RedroidEncoders)
	check("다시 읽는다", redroidEncoder, "", 4)
	m.Started(true)
	check("떠 있는 동안 기억한다", redroidEncoder, "", 4)
	m.Started(false)
	f.SetEncoders(fakeadb.NoEncoders)
	check("본 이름", redroidEncoder, "", 5)
	m.Started(true)
	m.Started(false) // 그 이름으로 떴다가, 다음에는 기기에 닿지 못했다
	check("그 이름은 떴었으니 남는다", redroidEncoder, "", 6)
	m.Started(false)

	f.SetEncoders(fakeadb.PhoneEncoders)
	check("폰", "", "c2.vendor.hevc.encoder", 7)
	m.Started(false)
	release = f.HoldEncoders()
	check("폰: 본 것", "", "c2.vendor.hevc.encoder", 8)
	a.Close(nil) // 서버와 함께 연결이 닫히면 늦은 목록도 없다
	m.Started(false)
	a = dial()
	check("연결이 바뀌면 다시 묻는다", "", "", 9)
	release()
}

// 끝내 답이 없으면 더 읽던 스트림도 닫는다.
func TestLateListGivesUp(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	a, err := adb.Dial(f.Addr(), time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer a.Close(nil)
	defer f.HoldEncoders()()
	before := adb.OpenStreams()
	_, err = a.ShellV2RunLate(listCommand, 20*time.Millisecond, 20*time.Millisecond, func(adb.ShellResult) { t.Error("late called") })
	if !errors.Is(err, adb.ErrShellTimeout) {
		t.Fatal(err)
	}
	testutil.WaitFor(t, "stream closed", time.Second, func() bool { return adb.OpenStreams() == before })
}

// 지난 목록에서 고른 Redroid 이름이 실패하면, Redroid 라고 밝혀도 그 이름을 되풀이하지 않는다.
func TestUnreadRedroidOnce(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	a, err := adb.Dial(f.Addr(), time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer a.Close(nil)
	if _, err := EnsureJar(a, time.Second); err != nil {
		t.Fatal(err)
	}
	m := &Encoders{}
	for i, c := range []struct {
		list, want string
		ok         bool
	}{
		{fakeadb.RedroidEncoders, redroidEncoder, true},
		{fakeadb.RedroidEncoders, redroidEncoder, false}, // 기기가 다시 켜지는 중
		{fakeadb.NoEncoders, redroidEncoder, false},
		{fakeadb.NoEncoders, "", true},
		{fakeadb.NoEncoders, "", false},
		{fakeadb.RedroidEncoders, redroidEncoder, false},
		{fakeadb.NoEncoders, redroidEncoder, true},
		{fakeadb.NoEncoders, redroidEncoder, true},
	} {
		f.SetEncoders(c.list)
		if got := m.pick(a); got.Name != c.want {
			t.Fatalf("%d: %q, want %q", i, got.Name, c.want)
		}
		m.Started(c.ok)
	}
}

func asked(f *fakeadb.Redroid, what string) (n int) {
	for _, c := range f.ShellCmds() {
		if strings.Contains(c, what) {
			n++
		}
	}
	return n
}

// ro.hardware 는 목록을 못 읽었고 연결 답으로도 모를 때만 한 번 묻는다. 어느 때나 정한 시간 안에 고른다.
func TestPickEncoderHardware(t *testing.T) {
	const total = 800 * time.Millisecond
	for _, c := range []struct {
		name, product, hardware, want string
		hold                          bool
		getprop                       int
		max                           time.Duration
	}{
		{"read", "oriole", "oriole", "", false, 0, total / 2},
		{"redroid", "redroid_x86_64", "redroid", redroidEncoder, true, 0, total / 2}, // 이름을 아니 짧게만 기다린다
		{"renamed", "oriole", "redroid", redroidEncoder, true, 1, total + total/4},
		{"phone", "oriole", "oriole", "", true, 1, total + total/4},
		{"silent", "oriole", "", "", true, 1, total + total/4},
	} {
		t.Run(c.name, func(t *testing.T) {
			f := fakeadb.NewRedroid(t)
			f.SetEncoders(fakeadb.PhoneEncoders)
			f.SetProduct(c.product, "x", c.product)
			f.SetHardware(c.hardware)
			a, err := adb.Dial(f.Addr(), time.Second)
			if err != nil {
				t.Fatal(err)
			}
			defer a.Close(nil)
			if _, err := EnsureJar(a, time.Second); err != nil {
				t.Fatal(err)
			}
			if c.hold {
				defer f.HoldEncoders()()
			}
			t0 := time.Now()
			got := (&Encoders{ListTimeout: total}).pick(a)
			if took := time.Since(t0); got.Name != c.want || asked(f, "getprop") != c.getprop || took > c.max {
				t.Fatalf("%q getprop=%d took=%v, want %q %d <%v", got.Name, asked(f, "getprop"), took, c.want, c.getprop, c.max)
			}
		})
	}
}
