package relay

import (
	"encoding/hex"
	"encoding/json"
	"os"
	"regexp"
	"strings"
	"testing"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/fakeadb"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
	"github.com/tunameatball/scrcpy-relay/relay/internal/testutil"
)

// HMAC 답은 protocol/ime_vectors.json "auth" 와 같다(입력기 ImeAuthTest 도 같은 표를 본다).
func TestImeAuthVector(t *testing.T) {
	b, err := os.ReadFile(testutil.ProtocolDir + "/ime_vectors.json")
	if err != nil {
		t.Fatal(err)
	}
	var v struct {
		Auth struct{ Nonce, Challenge, Label, Mac string } `json:"auth"`
	}
	if err := json.Unmarshal(b, &v); err != nil {
		t.Fatal(err)
	}
	if v.Auth.Label != imeAuthLabel {
		t.Fatalf("label %q", v.Auth.Label)
	}
	n, _ := hex.DecodeString(v.Auth.Nonce)
	c, _ := hex.DecodeString(v.Auth.Challenge)
	if got := hex.EncodeToString(imeAuthMAC(n, c)); got != v.Auth.Mac || len(n) != imeNonceBytes || len(c) != imeChalBytes {
		t.Fatalf("mac %s want %s", got, v.Auth.Mac)
	}
}

// 32바이트 값(nonce·답)의 16진 꼴.
var hex64 = regexp.MustCompile(`(?i)[0-9a-f]{64}`)

// noNonceIn 은 중계기가 보낸 nonce 가(앞 8바이트만이라도) out 에 없고, nonce·답 꼴의 값도 없는지 본다.
func noNonceIn(t *testing.T, f *fakeadb.Redroid, where, out string) {
	t.Helper()
	ns := f.ImeNonces()
	if len(ns) == 0 {
		t.Fatal("no nonce sent")
	}
	for _, n := range ns {
		if raw, _ := hex.DecodeString(n); len(raw) != imeNonceBytes || strings.Contains(strings.ToLower(out), n[:16]) || strings.Contains(out, string(raw)) {
			t.Fatalf("nonce in %s (or bad nonce)", where)
		}
	}
	if hex64.MatchString(out) {
		t.Fatalf("nonce or mac shaped value in %s", where)
	}
}

// 거절: nonce 를 못 받은(빈 답)·틀린 답·옛 입력기(답 없음)·고른 입력기가 다름 → up 이 되지 않고 편집도 넘기지 않는다.
// 같은 소켓에서 바른 답이 오면 그때 up.
func TestImeLinkRejectsWithoutNonce(t *testing.T) {
	cases := []struct {
		name string
		set  func(f *fakeadb.Redroid)
		why  string
	}{
		{"empty", func(f *fakeadb.Redroid) { f.SetImeAuth(fakeadb.ImeAuthEmpty) }, "no_mac"},
		{"wrong", func(f *fakeadb.Redroid) { f.SetImeAuth(fakeadb.ImeAuthWrong) }, "mac_bad"},
		{"old_ime", func(f *fakeadb.Redroid) { f.SetImeAuth(fakeadb.ImeAuthSilent) }, "no_mac"},
		{"shell_refused", func(f *fakeadb.Redroid) { f.RefuseImeNonce(true) }, "nonce_fail"},
		{"not_default", func(f *fakeadb.Redroid) { f.SetImeDefault("com.android.inputmethod.latin/.LatinIME") }, "not_default"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			logs := testutil.CaptureLog(t)
			f := fakeadb.NewRedroid(t)
			f.ServeRemoteIme(true)
			tc.set(f)
			srv := startRelay(t, f.Addr(), Config{imeLinkWanted: true})
			testutil.WaitFor(t, "reject", 5*time.Second, func() bool { return srv.imeLink.rejectN.Load() >= 1 })
			if srv.imeLink.isUp() {
				t.Fatal("link up after reject")
			}
			if why, _ := srv.imeLink.lastReject.Load().(string); why != tc.why {
				t.Fatalf("why %q want %q", why, tc.why)
			}
			testutil.WaitFor(t, "reject line", 2*time.Second, func() bool {
				return strings.Contains(logs.String(), "ime_link reject why="+tc.why+" hello=")
			})
			// 거절된 링크로는 편집이 가지 않는다(시청자 쪽은 ime=down 이라 예전 길).
			c, r, _ := attachHello(t, srv, proto.Hello{Prefix: 0x5151, Attach: true, MaxFps: 60, Ime: true, RemoteIme: true})
			if got := nextFrame(t, r, c, proto.TypeImeInfo); got != "ime=down" {
				t.Fatalf("info %q", got)
			}
			_ = proto.WriteFrame(c, proto.TypeImeEdit, []byte{1, 0, 0, 0, 0, 0, 0, 0, 1, 'x'})
			testutil.WaitFor(t, "drop", 2*time.Second, func() bool { return strings.Contains(logs.String(), "ime_edit_drop why=\"ime link down\"") })
			if len(f.ImeEdits()) != 0 {
				t.Fatal("edit forwarded to unauthenticated ime")
			}
			// 옛 입력기일 때만 "입력기를 먼저 올리라" 는 말이 붙는다.
			if got := strings.Contains(logs.String(), `hint="old input method: install the new android/ime build`); got != (tc.name == "old_ime") {
				t.Fatalf("hint=%v:\n%s", got, logs)
			}
			if h := health(t, srv); !strings.Contains(h, "ime_link=down") {
				t.Fatalf("health %q", h)
			}
			line, _ := srv.ImeStats(ImeCounts{})
			noNonceIn(t, f, "log", logs.String())
			noNonceIn(t, f, "health or stats", health(t, srv)+line)
			if !strings.Contains(line, "ime_link=down") || strings.Contains(line, "ime_reject_n=0") || !strings.Contains(line, "ime_up_n=0") {
				t.Fatalf("stats %q", line)
			}
		})
	}
}

// 거절 뒤 바른 입력기(nonce 를 받아 바르게 답함)로 바뀌면 다시 붙는다. 붙을 때마다 nonce 는 새것이다.
func TestImeLinkAuthRecovers(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	f.ServeRemoteIme(true)
	f.SetImeAuth(fakeadb.ImeAuthWrong)
	srv := startRelay(t, f.Addr(), Config{imeLinkWanted: true})
	testutil.WaitFor(t, "reject", 5*time.Second, func() bool { return srv.imeLink.rejectN.Load() >= 1 })
	f.SetImeAuth(fakeadb.ImeAuthOK)
	testutil.WaitFor(t, "up", 15*time.Second, srv.imeLink.isUp)
	if !strings.Contains(logs.String(), `ime_link up hello="v=2 app=fake vc=9"`) {
		t.Fatalf("up line missing:\n%s", logs.String())
	}
	if v := srv.imeLink.version(); v != 9 {
		t.Fatalf("ver %d", v)
	}
	line, c := srv.ImeStats(ImeCounts{})
	if !strings.HasPrefix(line, "ime_link=up ime_ver=9 ime_up_n=1 ime_down_n=0 ime_reject_n=") {
		t.Fatalf("stats %q", line)
	}
	if line2, _ := srv.ImeStats(c); line2 != "ime_link=up ime_ver=9 ime_up_n=0 ime_down_n=0 ime_reject_n=0 ime_edits_n=0" {
		t.Fatalf("delta %q", line2)
	}
	noNonceIn(t, f, "log", logs.String())
	if ns := f.ImeNonces(); len(ns) < 2 || ns[0] == ns[1] {
		t.Fatal("nonce reused")
	}
}

// STATS(5초, attach 시청자) 끝의 ime_* 칸.
func TestStatsImeFields(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	f.ServeRemoteIme(true)
	srv := startRelay(t, f.Addr(), Config{imeLinkWanted: true, PaceMbps: 200, StatsEvery: 100 * time.Millisecond, SharedIdle: 300 * time.Millisecond})
	testutil.WaitFor(t, "link up", 3*time.Second, srv.imeLink.isUp)
	c, r, _ := attachHello(t, srv, proto.Hello{Prefix: 0x5252, Attach: true, MaxFps: 60, Ime: true, RemoteIme: true})
	nextFrame(t, r, c, proto.TypeImeInfo)
	_ = proto.WriteFrame(c, proto.TypeImeEdit, []byte{1, 0, 0, 0, 0, 0, 0, 0, 1, 'x'})
	testutil.WaitFor(t, "edit", 2*time.Second, func() bool { return len(f.ImeEdits()) == 1 })
	for i := 0; i < 20; i++ {
		st := nextFrame(t, r, c, proto.TypeStats)
		if strings.HasSuffix(st, " ime_link=up ime_ver=9 ime_edit_n=1 ime_edit_drop_n=0") {
			return
		}
	}
	t.Fatal("no STATS with ime fields")
}
