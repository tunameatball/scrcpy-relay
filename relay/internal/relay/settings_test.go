package relay

import (
	"bufio"
	"encoding/hex"
	"net"
	"regexp"
	"strings"
	"testing"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/fakeadb"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
	"github.com/tunameatball/scrcpy-relay/relay/internal/testutil"
)

// rawHello 는 HELLO 바이트를 그대로 보내고 답 틀을 읽는다.
func rawHello(t *testing.T, srv *Server, hello string) (byte, []byte) {
	t.Helper()
	c, err := net.Dial("tcp", srv.cfg.Listen)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { c.Close() })
	b, _ := hex.DecodeString(strings.ReplaceAll(hello, " ", ""))
	_ = proto.WriteFrame(c, proto.TypeHello, b)
	_ = c.SetReadDeadline(time.Now().Add(10 * time.Second))
	typ, p, err := proto.ReadFrame(bufio.NewReader(c))
	if err != nil {
		t.Fatal(err)
	}
	return typ, p
}

// 0.2.1 앱이 보내는 바이트에는 0.2.1 과 같은 답(꼬리 없음), 0.3.0 앱에는 꼬리. 웹도 같다.
func TestSettingsTailOnlyWhenAsked(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	srv := startWebRelay(t, f.Addr(), Config{SharedIdle: 300 * time.Millisecond})
	typ, p := rawHello(t, srv, "53524c59 01 00000000 1234 76 3c 01 0000")
	if typ != proto.TypeOK || hex.EncodeToString(p[74:]) != "683236343c0100000101" {
		t.Fatalf("0.2.1 app: %d %x", typ, p[74:])
	}
	// 같은 기기가 0.3.0 으로 바꿔 붙는다(옛 세션은 닫힌다): 혼자라 own.
	typ, p = rawHello(t, srv, "53524c59 01 00000000 1234 f6 3c 01 0000 00000000 00 01 00 10")
	if want := "2b00001f400018" + hex.EncodeToString([]byte("OMX.redroid.h264.encoder")) + "00010000"; typ != proto.TypeOK || hex.EncodeToString(p[83:]) != want {
		t.Fatalf("0.3.0 app: %d\n got %x\nwant %s", typ, p[83:], want)
	}
	old := `{"ver":1,"prefix":7,"maxFps":60,"maxSize":0,"audio":"off","apply":false,"want":"ws"`
	for _, c := range []struct{ hello, tail string }{
		{old + `}`, `"shardSize":0,"features":1}`},
		{old + `,"codecs":2,"ownIfAlone":true}`, `"shardSize":0,"features":1}`}, // bitrateKbps 가 없으면 나머지는 보지 않는다
		{old + `,"bitrateKbps":99999}`, `"features":11,"bitrateKbps":8000,"capSupported":false,"encoder":"OMX.redroid.h264.encoder","codecPref":0,"codecAvail":1,"codecWhy":0}`},
		{old + `,"bitrateKbps":0,"ownIfAlone":true}`, `"codecAvail":1,"codecWhy":0,"pick":"follow"}`},
	} {
		ws := dialWS(t, srv, "/ws")
		wsSend(t, ws, proto.TypeWHello, []byte(c.hello))
		if got := string(wsFrame(t, ws, proto.TypeWOK)); !strings.HasSuffix(got, c.tail) {
			t.Fatalf("%s\n got %s\nwant …%s", c.hello, got, c.tail)
		}
	}
	if f.Instances() != 1 {
		t.Fatalf("instances %d", f.Instances())
	}
	if typ, p := rawHello(t, srv, "53524c59 01 00000000 1234 f6 3c 01 0000 00000000 00 02 00 10"); typ != proto.TypeErr || string(p) != "bad_settings" {
		t.Fatalf("no H.264: %d %q", typ, p)
	}
	if typ, p := rawHello(t, srv, "53524c59 01 00000000 1234 f6 3c 01 0000 0000"); typ != proto.TypeErr || string(p) != "short attach hello" {
		t.Fatalf("short: %d %q", typ, p)
	}
	for _, s := range []string{"audio_want=raw apply=false\n", "apply=false want_bitrate_kbps=0 want_codecs=1 want_codec_pref=0 own=true\n"} {
		if !strings.Contains(logs.String(), s) {
			t.Fatalf("no %q in\n%s", s, logs)
		}
	}
}

// 범위 밖의 비트레이트는 끝 값으로 자르고 한 줄 남긴다. 설정 비교는 자른 값으로: 같은 값을 되풀이해 청해도 다시 띄우지 않는다.
func TestBitRateClampNoRestart(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	f.SetEncoders(fakeadb.PhoneEncoders)
	srv := startRelay(t, f.Addr(), Config{SharedIdle: 300 * time.Millisecond})
	for i, h := range []string{"fe 3c 01 0000 0000ea60", "fe 3c 01 0000 0000ea60", "fe 3c 01 0000 000061a8", "f6 3c 01 0000 ffffffff"} { // 60000 두 번, 25000, 가장 큰 값
		typ, p := rawHello(t, srv, "53524c59 01 00000000 1234 "+h+" 00 01 00 10")
		if typ != proto.TypeOK || hex.EncodeToString(p[84:91]) != "000061a8"+"01"+"00"+"00" { // 25000, 지킴, 이름 없음, 바람 자동
			t.Fatalf("%d: %d %x", i, typ, p[83:])
		}
	}
	if f.Instances() != 1 || !strings.Contains(f.Instance(0).Cmd, " video_bit_rate=25000000 ") {
		t.Fatalf("instances %d %q", f.Instances(), f.Instance(0).Cmd)
	}
	if l := logs.String(); strings.Count(l, "bitrate clamp ") != 3 || !strings.Contains(l, " prefix=1234 want_kbps=60000 used_kbps=25000\n") {
		t.Fatalf("clamp lines:\n%s", l)
	}
}

// 0.2.1 이 답하던 W_OK 와 글자까지 같다(세션·토큰만 그때그때 다르다).
func TestOldWebOKExact(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	srv := startWebRelay(t, f.Addr(), Config{SharedIdle: 300 * time.Millisecond})
	ws := dialWS(t, srv, "/ws")
	wsSend(t, ws, proto.TypeWHello, []byte(`{"ver":1,"prefix":7,"maxFps":60,"maxSize":0,"audio":"raw","apply":false,"want":"ws","maxDatagram":0,"client":"web/0.2.1","resync":true}`))
	got := regexp.MustCompile(`"(session|token)":[0-9]+`).ReplaceAllString(string(wsFrame(t, ws, proto.TypeWOK)), `"$1":0`)
	if want := `{"session":0,"token":0,"name":"redroid14_x86_64","codec":1748121140,"maxFps":60,"maxSize":0,"audio":"raw","viewers":1,"shardSize":0,"features":1}`; got != want {
		t.Fatalf("got  %s\nwant %s", got, want)
	}
}

// 뒤에 더 붙은 U_PING(왕복 꼬리)은 그대로 되돌아온다.
func TestLongPingEchoed(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	srv := startRelay(t, f.Addr(), Config{SharedIdle: 300 * time.Millisecond})
	_, _, ok := attachHello(t, srv, proto.Hello{Prefix: 5, UDP: true, Attach: true, MaxFps: 60})
	uc, raddr := udpHello(t, ok)
	ping, _ := hex.DecodeString("012400000000000000 00019b4a01f1800000019b4a01ed980030"[:18] + "00019b4a01f1800000019b4a01ed980030")
	copy(ping[4:8], []byte{byte(ok.Session >> 24), byte(ok.Session >> 16), byte(ok.Session >> 8), byte(ok.Session)})
	buf := make([]byte, 2048)
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		_, _ = uc.WriteToUDP(ping, raddr) // U_HELLO 가 먼저 닿기 전이면 버려진다
		_ = uc.SetReadDeadline(time.Now().Add(200 * time.Millisecond))
		for {
			n, _, err := uc.ReadFromUDP(buf)
			if err != nil {
				break
			}
			if buf[1] == proto.UDPPong {
				if n != 26 || string(buf[2:n]) != string(ping[2:]) {
					t.Fatalf("pong %x", buf[:n])
				}
				return
			}
		}
	}
	t.Fatal("no pong")
}
