package scrcpy

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"regexp"
	"strings"
	"testing"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/adb"
	"github.com/tunameatball/scrcpy-relay/relay/internal/fakeadb"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
)

// 공유 서버 명령은 아래 글과 글자까지 같다(max_size 0 이면 칸이 없다). 소리는 늘 raw, raw 라 audio_bit_rate 가 없다.
func TestStartCommandExact(t *testing.T) {
	for _, c := range []struct {
		p    proto.ServerParams
		want string
	}{
		{proto.ServerParams{MaxFps: 60, MaxSize: 0}, "CLASSPATH=/data/local/tmp/scrcpy-server-v5.jar app_process / com.genymobile.scrcpy.Server 5.0.1 " +
			"scid=7fff1234 log_level=verbose tunnel_forward=true audio=true audio_codec=raw audio_source=output control=true " +
			"video_encoder=OMX.redroid.h264.encoder video_codec=h264 max_fps=60 video_bit_rate=8000000 " +
			"clipboard_autosync=false power_off_on_close=false cleanup=false"},
		{proto.ServerParams{MaxFps: 30, MaxSize: 0}, "CLASSPATH=/data/local/tmp/scrcpy-server-v5.jar app_process / com.genymobile.scrcpy.Server 5.0.1 " +
			"scid=7fff1234 log_level=verbose tunnel_forward=true audio=true audio_codec=raw audio_source=output control=true " +
			"video_encoder=OMX.redroid.h264.encoder video_codec=h264 max_fps=30 video_bit_rate=8000000 " +
			"clipboard_autosync=false power_off_on_close=false cleanup=false"},
		{proto.ServerParams{MaxFps: 60, MaxSize: 1280}, "CLASSPATH=/data/local/tmp/scrcpy-server-v5.jar app_process / com.genymobile.scrcpy.Server 5.0.1 " +
			"scid=7fff1234 log_level=verbose tunnel_forward=true audio=true audio_codec=raw audio_source=output control=true " +
			"video_encoder=OMX.redroid.h264.encoder video_codec=h264 max_fps=60 video_bit_rate=8000000 max_size=1280 " +
			"clipboard_autosync=false power_off_on_close=false cleanup=false"},
	} {
		// Redroid 의 인코더는 비트레이트를 무시한다: 무엇을 청해도 0.2.1 과 글자까지 같다.
		for _, kbps := range []int{0, 2000, proto.DefaultBitRateKbps, 25000} {
			c.p.BitRateKbps, c.p.CodecPref = kbps, uint8(kbps%3)
			got, err := startCommandHex("7fff1234", c.p, Encoder{Name: redroidEncoder})
			if err != nil || got != c.want {
				t.Fatalf("%v: %v\n got %q\nwant %q", c.p, err, got, c.want)
			}
		}
	}
}

// 허용 목록 밖의 값과 이상한 scid 로는 명령을 만들지 않는다.
func TestStartCommandAllowlist(t *testing.T) {
	ok := proto.ServerParams{MaxFps: 60, MaxSize: 0}
	for _, bad := range []proto.ServerParams{{MaxFps: 45, MaxSize: 0}, {MaxFps: 0, MaxSize: 0}, {MaxFps: -60, MaxSize: 0}, {MaxFps: 60, MaxSize: 720}, {MaxFps: 60, MaxSize: -1}, {MaxFps: 60, MaxSize: 1920}} {
		if c, err := startCommandHex("7fff1234", bad, Encoder{Name: redroidEncoder}); err == nil {
			t.Errorf("accepted %v → %q", bad, c)
		}
	}
	for _, bad := range []string{"", "7fff123", "7FFF1234", "7fff1234 x", "7fff'; x"} {
		if c, err := startCommandHex(bad, ok, Encoder{Name: redroidEncoder}); err == nil {
			t.Errorf("accepted scid %q → %q", bad, c)
		}
	}
	for _, fps := range []int{30, 60} {
		for _, ms := range []int{0, 1280, 960} {
			if _, err := startCommandHex("00000001", proto.ServerParams{MaxFps: fps, MaxSize: ms}, Encoder{Name: redroidEncoder}); err != nil {
				t.Errorf("rejected %d %d: %v", fps, ms, err)
			}
		}
	}
}

func TestEmbeddedJar(t *testing.T) {
	h := sha256.Sum256(scrcpyJar)
	if hex.EncodeToString(h[:]) != JarSHA {
		t.Fatalf("embedded jar sha256 %x", h)
	}
}

// jar 가 없거나 다르면 올리고, 같으면 올리지 않는다.
func TestEnsureJarPushesWhenHashDiffers(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	a, err := adb.Dial(f.Addr(), time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer a.Close(nil)
	pushed, err := EnsureJar(a, 3*time.Second)
	if err != nil || !pushed {
		t.Fatalf("missing jar: pushed=%v err=%v", pushed, err)
	}
	if b, _ := f.File(scrcpyJarPath); !bytes.Equal(b, scrcpyJar) {
		t.Fatalf("pushed %d bytes, want %d", len(b), len(scrcpyJar))
	}
	if pushed, err := EnsureJar(a, 3*time.Second); err != nil || pushed {
		t.Fatalf("same jar: pushed=%v err=%v", pushed, err)
	}
	f.SetFile(scrcpyJarPath, []byte("old jar"))
	if pushed, err := EnsureJar(a, 3*time.Second); err != nil || !pushed {
		t.Fatalf("different jar: pushed=%v err=%v", pushed, err)
	}
	if got := f.Pushed(); len(got) != 2 || got[0] != scrcpyJarPath {
		t.Fatalf("pushes %q", got)
	}
	for _, c := range f.ShellCmds() {
		if c != "sha256sum /data/local/tmp/scrcpy-server-v5.jar 2>/dev/null" {
			t.Fatalf("unexpected shell %q", c)
		}
	}
}

// shell v2: stdout·stderr·종료 코드가 따로 온다.
func TestShellV2SplitsStreams(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	f.FailShell("sha256sum", "boom\n")
	a, err := adb.Dial(f.Addr(), time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer a.Close(nil)
	r, err := a.ShellV2Run(jarHashCommand, time.Second)
	if err != nil || r.Exit != 1 || r.Stderr != "boom\n" || r.Stdout != "" {
		t.Fatalf("%+v %v", r, err)
	}
	if _, err := EnsureJar(a, time.Second); err != nil {
		t.Fatalf("hash failure must lead to push, got %v", err)
	}
}

// 띄우기: 고정 명령으로 shell v2 를 열고, 서버 출력·종료 코드를 읽는다.
func TestStartScrcpyServer(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	a, err := adb.Dial(f.Addr(), time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer a.Close(nil)
	res, err := StartServer(a, 0x7fffabcd, proto.ServerParams{MaxFps: 60, MaxSize: 0}, &Encoders{}, nil, 3*time.Second)
	if err != nil || !res.Pushed {
		t.Fatalf("%+v %v", res, err)
	}
	inst := f.Instance(0)
	want, _ := startCommandHex("7fffabcd", proto.ServerParams{MaxFps: 60, MaxSize: 0}, Encoder{Name: redroidEncoder})
	if inst.Cmd != want {
		t.Fatalf("cmd %q", inst.Cmd)
	}
	inst.ErrOut("[server] ERROR: x")
	inst.Kill(0)
	var out, errs string
	exit := -1
	for {
		id, d, err := res.Shell.ReadPacket()
		if err != nil {
			break
		}
		switch id {
		case adb.ShellStdout:
			out += string(d)
		case adb.ShellStderr:
			errs += string(d)
		case adb.ShellExit:
			exit = int(d[0])
		}
	}
	if !strings.Contains(out, "Device: [redroid]") || errs != "[server] ERROR: x\n" || exit != 0 {
		t.Fatalf("out=%q err=%q exit=%d", out, errs, exit)
	}
	if _, err := StartServer(a, 1, proto.ServerParams{MaxFps: 45, MaxSize: 0}, &Encoders{}, nil, time.Second); err == nil {
		t.Fatal("bad params accepted")
	}
}

// 캡처 다시 시작 줄 판단(DisplayMonitor 는 앞뒤가 다를 때만).
func TestCaptureResetLine(t *testing.T) {
	for line, want := range map[string]bool{
		"[server] DEBUG: Video capture reset":                                              true,
		"[server] VERBOSE: DisplayMonitor: DisplayInfo{1536x720} -> DisplayInfo{720x1536}": true,
		"[server] VERBOSE: DisplayMonitor: DisplayInfo{1536x720} -> DisplayInfo{1536x720}": false,
		"[server] VERBOSE: DisplayMonitor:  a  ->  a ":                                     false,
		"[server] VERBOSE: DisplayMonitor: started":                                        false,
		"[server] INFO: Device: x":                                                         false,
		"":                                                                                 false,
	} {
		if got := IsCaptureResetLine(line); got != want {
			t.Errorf("%q: got %v", line, got)
		}
	}
}

// ── 끝내기 명령 ──

// 시험용 adbd 흉내(fakeadb)는 끝내기 명령을 글자 그대로 따로 갖는다: 중계기 틀과 같아야 흉내가 알아듣는다.
func TestFakeAdbKnowsKillCommands(t *testing.T) {
	if fakeadb.KillTemplate != killTemplate || fmt.Sprintf(fakeadb.SharedOrphanCommand, "7fff") != SharedOrphanCommand(0x7fff) ||
		SharedOrphanCommand(0x7fff) != "n=$(pgrep -f '[s]cid=7fff[0-9a-f]{4}' | wc -l); pkill -f '[s]cid=7fff[0-9a-f]{4}'; echo n=$n exit=$?" {
		t.Fatal("fakeadb 의 끝내기 명령이 중계기 틀과 다르다")
	}
	if fakeadb.KillCmd(0x7fffabcd) != killCommand(0x7fffabcd) {
		t.Fatalf("%q", fakeadb.KillCmd(0x7fffabcd))
	}
}

func TestKillCommandMatchesOnlyItsScid(t *testing.T) {
	const scid = 0x4fa61fc6
	cmd := killCommand(scid)
	if want := `n=$(pgrep -f '[s]cid=4fa61fc6' | wc -l); pkill -f '[s]cid=4fa61fc6'; echo n=$n exit=$?`; cmd != want {
		t.Fatalf("cmd %q", cmd)
	}
	if killPattern(0x1) != "[s]cid=00000001" {
		t.Fatalf("pattern must be 8 hex digits: %q", killPattern(0x1))
	}
	// 패턴은 POSIX ERE 와 RE2 에서 뜻이 같다(문자 묶음 하나와 글자들).
	re := regexp.MustCompile(killPattern(scid))
	server := func(sc string) string {
		return "app_process / com.genymobile.scrcpy.Server 5.0.1 scid=" + sc + " log_level=verbose tunnel_forward=true audio=false control=true"
	}
	if !re.MatchString(server("4fa61fc6")) {
		t.Fatal("own server must match")
	}
	for _, other := range []string{
		server("4fa61fc7"), server("4fa60000"), server("0fa61fc6"), server("4fa61fc"), server("ffffffff"),
		"app_process / com.genymobile.scrcpy.Server 1.19-ws8 web ERROR 8886 true", // scid= 없는 다른 서버
		"/system/bin/sh -c " + cmd,                                   // 이 명령을 실행하는 sh 자신
		"/system/bin/sh -c pkill -f '[s]cid=4fa61fc6'; echo exit=$?", // 같은 패턴을 글로 가진 다른 sh
		`/system/bin/sh -c n=$(pgrep -f '^app_process / [c]om\.genymobile\.scrcpy\.Server 5\.0\.1 scid=4fa6' | wc -l)`, // 앞 4자리만 맞는 패턴
	} {
		if re.MatchString(other) {
			t.Fatalf("pattern %q matches %q", killPattern(scid), other)
		}
	}
}

func TestParseKill(t *testing.T) {
	for out, want := range map[string]string{
		"n=1 exit=0\n":        "ok 1",
		"n=       1 exit=0\n": "ok 1",
		"n=0 exit=1\n":        "none 0",
		"n=1 exit=2\n":        "fail 1",
		"pkill: not found\n":  "fail -",
		"":                    "fail -",
	} {
		r := parseKill(out)
		if r.Result+" "+r.N != want {
			t.Errorf("parseKill(%q)=%s %s want %s", out, r.Result, r.N, want)
		}
	}
}

// 명령 틀에 들어가는 값은 16진 8자리 scid 뿐이다.
func TestKillCommandRejectsBadScid(t *testing.T) {
	for _, bad := range []string{"", "4fa61fc", "4fa61fc6a", "4FA61FC6", "4fa61fcg", "4fa6'; x", "4fa61fc6\n", "........"} {
		if c, err := killCommandHex(bad); err == nil {
			t.Errorf("accepted %q → %q", bad, c)
		}
	}
	if c, err := killCommandHex("0000abcd"); err != nil || c != killCommand(0xabcd) {
		t.Fatalf("%q %v", c, err)
	}
}
