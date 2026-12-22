package relay

import (
	"bufio"
	"errors"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/fakeadb"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
	"github.com/tunameatball/scrcpy-relay/relay/internal/testutil"
)

// nextImeState 는 조작 길에서 다음 IME_STATE 를 읽는다(STATS·PONG 등은 넘긴다).
func nextImeState(t *testing.T, r *bufio.Reader, c interface{ SetReadDeadline(time.Time) error }) string {
	t.Helper()
	_ = c.SetReadDeadline(time.Now().Add(5 * time.Second))
	defer c.SetReadDeadline(time.Time{})
	for {
		typ, p, err := proto.ReadFrame(r)
		if err != nil {
			t.Fatalf("no IME_STATE: %v", err)
		}
		if typ == proto.TypeImeState {
			return string(p)
		}
	}
}

// 공유 서버가 뜨면 want(off, 기본)로 맞추고, IME_SET 은 모든 시청자에게 퍼지고 STATE_DIR 에 남는다.
func TestImeSyncSetBroadcast(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	dir := t.TempDir()
	srv := startRelay(t, f.Addr(), Config{StateDir: dir})
	c1, r1, _ := attachHello(t, srv, proto.Hello{Prefix: 0x1111, Attach: true, MaxFps: 60, Ime: true})

	// ready 직후 한 번(아직 맞추는 중이면 unknown), 맞춘 뒤 다시: 켜져 있던 LatinIME 을 끈다.
	testutil.WaitFor(t, "sync", 3*time.Second, func() bool {
		return strings.Contains(logs.String(), "ime sync why=first want=off was=on now=off remote=absent result=ok")
	})
	if f.ImeOn() {
		t.Fatal("LatinIME still on after sync")
	}
	var st string
	for i := 0; i < 3 && !strings.HasPrefix(st, "state=off"); i++ {
		st = nextImeState(t, r1, c1)
	}
	if st != "state=off want=off by=default err=- remote=absent" {
		t.Fatalf("state %q", st)
	}

	c2, r2, _ := attachHello(t, srv, proto.Hello{Prefix: 0x2222, Attach: true, MaxFps: 60, Ime: true})
	if st := nextImeState(t, r2, c2); st != "state=off want=off by=default err=- remote=absent" {
		t.Fatalf("late viewer state %q", st)
	}

	// 켜기: 두 시청자 모두 받는다. 파일에 남는다.
	if err := proto.WriteFrame(c2, proto.TypeImeSet, []byte{1}); err != nil {
		t.Fatal(err)
	}
	want := "state=on want=on by=app:2222 err=- remote=absent"
	if st := nextImeState(t, r1, c1); st != want {
		t.Fatalf("viewer1 %q", st)
	}
	if st := nextImeState(t, r2, c2); st != want {
		t.Fatalf("viewer2 %q", st)
	}
	if !f.ImeOn() {
		t.Fatal("LatinIME not on")
	}
	b, _ := os.ReadFile(filepath.Join(dir, "ime"))
	if string(b) != "on by=app:2222\n" {
		t.Fatalf("file %q", b)
	}
	if !strings.Contains(logs.String(), "ime set want=on by=app:2222 was=off now=on remote=absent result=ok") {
		t.Fatal("set log")
	}
	// HELLO bit4 가 없는 클라이언트에는 보내지 않는다(받은 IME_SET 도 버린다).
	c3, r3, _ := attachHello(t, srv, proto.Hello{Prefix: 0x3333, Attach: true, MaxFps: 60})
	_ = proto.WriteFrame(c3, proto.TypeImeSet, []byte{0})
	testutil.WaitFor(t, "old drop", 2*time.Second, func() bool { return strings.Contains(logs.String(), "ime_set_drop len=1 attach=true ready=false") })
	_ = proto.WriteFrame(c2, proto.TypeImeSet, []byte{1}) // 같은 값: 셸은 보기만, 그래도 모두에게 알린다
	if st := nextImeState(t, r1, c1); st != want {
		t.Fatalf("viewer1 again %q", st)
	}
	_ = c3.SetReadDeadline(time.Now().Add(700 * time.Millisecond))
	for {
		typ, _, err := proto.ReadFrame(r3)
		if err != nil {
			break
		}
		if typ == proto.TypeImeState {
			t.Fatal("old app got IME_STATE")
		}
	}

	// 틀린 꼴은 버린다.
	_ = proto.WriteFrame(c1, proto.TypeImeSet, []byte{7})
	testutil.WaitFor(t, "drop", 2*time.Second, func() bool { return strings.Count(logs.String(), "ime_set_drop len=1") >= 2 })

	// 명령은 고정 셋뿐이고 끝내기 목록에 섞이지 않는다.
	for _, c := range f.ImeCmds() {
		if c != imeLookCmd && c != imeOnCmd && c != imeOffCmd && c != imeOffRemoteCmd {
			t.Fatalf("cmd %q", c)
		}
	}
}

// 중계기를 다시 띄우면 파일의 want 를 지킨다(켜 둔 채면 켬 그대로, by 도).
func TestImeLoadKeepsWant(t *testing.T) {
	dir := t.TempDir()
	_ = os.WriteFile(filepath.Join(dir, "ime"), []byte("on by=web:0abc\n"), 0o600)
	k := newImeKeeper("127.0.0.1:1", dir, nil)
	if s := k.snapshot(); s.want != "on" || s.by != "web:0abc" || s.state != "unknown" {
		t.Fatalf("%+v", s)
	}
	_ = os.WriteFile(filepath.Join(dir, "ime"), []byte("maybe by=;rm\n"), 0o600)
	if s := newImeKeeper("127.0.0.1:1", dir, nil).snapshot(); s.want != "off" || s.by != "default" {
		t.Fatalf("bad file %+v", s)
	}
	if s := newImeKeeper("127.0.0.1:1", "", nil).snapshot(); s.want != "off" {
		t.Fatalf("no dir %+v", s)
	}
}

func TestParseImeList(t *testing.T) {
	if !parseImeList("com.example/.X\r\n" + imeID + "\r\n") {
		t.Fatal("on")
	}
	if parseImeList("") || parseImeList(imeID+"Extra\n") {
		t.Fatal("off")
	}
}

// 셸이 시간 초과·adb 실패여도 IME_STATE(err=…)는 꼭 한 번 간다. 같은 값을 다시 보내도 한 번 간다.
func TestImeFailureStillBroadcasts(t *testing.T) {
	_ = testutil.CaptureLog(t)
	var got []string
	k := newImeKeeper("127.0.0.1:1", "", func(p []byte) { got = append(got, string(p)) })
	k.shell = func(string, time.Duration) (string, error) { return "", timeoutErr{} }
	k.set(true, "web:5683")
	k.shell = func(string, time.Duration) (string, error) { return "", errors.New("adb: closed") }
	k.set(true, "web:5683")
	k.shell = func(cmd string, _ time.Duration) (string, error) { return "x\n---\n---\nnull\n", nil } // 꺼져 있음, 끔 → 보기만
	k.set(false, "app:1234")
	k.set(false, "app:1234")
	want := []string{
		"state=unknown want=on by=web:5683 err=timeout remote=unknown",
		"state=unknown want=on by=web:5683 err=adb_fail remote=unknown",
		"state=off want=off by=app:1234 err=- remote=absent",
		"state=off want=off by=app:1234 err=- remote=absent",
	}
	if strings.Join(got, "|") != strings.Join(want, "|") {
		t.Fatalf("%q", got)
	}
}

// 웹 세션은 W_HELLO 에 칸이 없어도 IME_STATE 를 받는다(Hello.Ime).
func TestWebHelloGetsIme(t *testing.T) {
	h, err := parseWHello([]byte(`{"ver":1,"prefix":22147,"maxFps":60,"maxSize":0,"audio":"raw","apply":false,"want":"ws","maxDatagram":0,"client":"t"}`))
	if err != nil || !h.hello.Ime {
		t.Fatalf("%v %+v", err, h.hello)
	}
}

// 원격 입력기가 깔려 있으면 끔 = 그것을 켜고 고른다. 켬 = LatinIME. 공유 서버가 뜰 때도 맞춘다.
func TestImeOffSelectsRemoteIme(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	f.InstallRemoteIme()
	srv := startRelay(t, f.Addr(), Config{StateDir: t.TempDir()})
	c, r, _ := attachHello(t, srv, proto.Hello{Prefix: 0x4444, Attach: true, MaxFps: 60, Ime: true})
	testutil.WaitFor(t, "sync", 3*time.Second, func() bool {
		return strings.Contains(logs.String(), "ime sync why=first want=off was=on now=off remote=selected result=ok")
	})
	if f.ImeOn() || f.ImeDefault() != fakeadb.FakeRemoteIme {
		t.Fatalf("on=%t default=%q", f.ImeOn(), f.ImeDefault())
	}
	for st := ""; !strings.HasSuffix(st, "remote=selected"); st = nextImeState(t, r, c) {
	}
	_ = proto.WriteFrame(c, proto.TypeImeSet, []byte{1})
	for st := ""; !strings.HasPrefix(st, "state=on"); st = nextImeState(t, r, c) {
	}
	if f.ImeDefault() != "com.android.inputmethod.latin/.LatinIME" {
		t.Fatalf("default %q", f.ImeDefault())
	}
	_ = proto.WriteFrame(c, proto.TypeImeSet, []byte{0})
	if st := nextImeState(t, r, c); st != "state=off want=off by=app:4444 err=- remote=selected" {
		t.Fatalf("off %q", st)
	}
}

// 원격 입력기 길: 중계기가 rv-ime 에 붙으면 IME_INFO ime=up 을 알리고, 시청자의 IME_EDIT 를 그대로 넘긴다.
// bit5 가 없는 앱의 IME_EDIT 는 버린다. 입력기가 사라지면 ime=down.
func TestImeLinkForwardsEdits(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	f.ServeRemoteIme(true)
	srv := startRelay(t, f.Addr(), Config{imeLinkWanted: true})
	testutil.WaitFor(t, "link up", 3*time.Second, srv.imeLink.isUp)
	c, r, _ := attachHello(t, srv, proto.Hello{Prefix: 0x5555, Attach: true, MaxFps: 60, Ime: true, RemoteIme: true})
	if got := nextFrame(t, r, c, proto.TypeImeInfo); got != "ime=up focus=0 show=0 kind=none action=0 sid=0 ime_top=0 disp_h=0 comp=0" {
		t.Fatalf("info %q", got)
	}
	// 포커스 알림: 입력기 STATE 가 오면 IME_INFO 로 알린다(바뀐 칸만, 글은 없다).
	f.ImeState("why=show sid=3 focus=1 show=1 kind=text action=6 input_type=0x80001")
	if got := nextFrame(t, r, c, proto.TypeImeInfo); got != "ime=up focus=1 show=1 kind=text action=6 sid=3 ime_top=0 disp_h=0 comp=0" {
		t.Fatalf("focus info %q", got)
	}
	f.ImeState("why=connect sid=3 focus=1 show=1 kind=text action=6 input_type=0x80001") // why 만 다름 → 알리지 않음
	f.ImeState("why=insets sid=3 focus=1 show=1 kind=text action=6 input_type=0x80001 ime_top=650 disp_h=720 comp=0")
	if got := nextFrame(t, r, c, proto.TypeImeInfo); got != "ime=up focus=1 show=1 kind=text action=6 sid=3 ime_top=650 disp_h=720 comp=0" {
		t.Fatalf("insets info %q", got)
	}
	f.ImeState("why=hide sid=3 focus=1 show=0 kind=text action=6 input_type=0x80001")
	if got := nextFrame(t, r, c, proto.TypeImeInfo); got != "ime=up focus=1 show=0 kind=text action=6 sid=3 ime_top=0 disp_h=0 comp=0" {
		t.Fatalf("hide info %q", got)
	}
	edit := []byte{1, 0, 0, 0, 1, 0, 0, 0, 3, 'a', 'b', 'c'}
	_ = proto.WriteFrame(c, proto.TypeImeEdit, edit)
	testutil.WaitFor(t, "edit", 2*time.Second, func() bool { return len(f.ImeEdits()) == 1 })
	if string(f.ImeEdits()[0]) != string(edit) {
		t.Fatalf("edit % x", f.ImeEdits()[0])
	}
	old, _, _ := attachHello(t, srv, proto.Hello{Prefix: 0x6666, Attach: true, MaxFps: 60, Ime: true})
	_ = proto.WriteFrame(old, proto.TypeImeEdit, edit)
	testutil.WaitFor(t, "old drop", 2*time.Second, func() bool { return strings.Contains(logs.String(), "ime_edit_drop why=not_ready") })
	if len(f.ImeEdits()) != 1 {
		t.Fatal("old app edit forwarded")
	}
	for _, l := range strings.Split(logs.String(), "\n") {
		if strings.Contains(l, "abc") {
			t.Fatalf("text in log: %s", l)
		}
	}
	f.ServeRemoteIme(false)
	if got := nextFrame(t, r, c, proto.TypeImeInfo); got != "ime=down" {
		t.Fatalf("info %q", got)
	}
	if h := health(t, srv); !strings.HasSuffix(h, "ime_link=down ime_ver=9") {
		t.Fatalf("health %q", h)
	}
}

func nextFrame(t *testing.T, r *bufio.Reader, c interface{ SetReadDeadline(time.Time) error }, want byte) string {
	t.Helper()
	_ = c.SetReadDeadline(time.Now().Add(5 * time.Second))
	defer c.SetReadDeadline(time.Time{})
	for {
		typ, p, err := proto.ReadFrame(r)
		if err != nil {
			t.Fatalf("no frame %x: %v", want, err)
		}
		if typ == want {
			return string(p)
		}
	}
}

// 포커스가 그대로여도 입력기 사건(why=edit_drop·connect, 누계 바뀜)은 로그에 남긴다(링크마다 5초에 한 줄까지). IME_INFO 는 그대로.
func TestImeStateLogCounters(t *testing.T) {
	var g imeStateLog
	t0 := time.Unix(1000, 0)
	at := func(ms int) time.Time { return t0.Add(time.Duration(ms) * time.Millisecond) }
	base := "sid=3 focus=1 show=1 kind=text action=6"
	cnt := func(edits, noIC int) string {
		return " edits_n=" + strconv.Itoa(edits) + " drop_no_ic_n=" + strconv.Itoa(noIC) + " commit_fail_n=0 stale_n=0 bad_n=0 ver=1"
	}
	steps := []struct {
		s     string
		focus bool
		ms    int
		want  bool
	}{
		{"why=show " + base + cnt(0, 0), true, 0, true},                                     // 포커스: 늘
		{"why=connect " + base + cnt(0, 0) + " create_at=1700000000000", false, 100, true},  // 입력기가 새로 떴다: 늘
		{"why=connect " + base + cnt(0, 0) + " create_at=1700000000000", false, 200, true},  // 같은 create_at: 5초 갈래(처음이라 됨)
		{"why=state " + base + cnt(1, 0), false, 300, false},                                // 누계 바뀜, 5초 안
		{"why=edit_drop " + base + cnt(1, 1), false, 4000, false},                           // 5초 안
		{"why=edit_drop " + base + cnt(1, 1), false, 5300, true},                            // 5초 지남
		{"why=state " + base + cnt(1, 1), false, 20000, false},                              // 누계 그대로·사건 아님
		{"why=hide sid=3 focus=1 show=0 kind=text action=6" + cnt(2, 1), true, 20100, true}, // 포커스: 5초 셈 밖
		{"why=state " + base + cnt(2, 1), false, 20200, false},                              // 앞 포커스 줄에 이미 실린 누계
		{"why=state " + base + cnt(3, 1), false, 20300, false},                              // 보통 입력 수(edits_n)만 바뀜: 남기지 않음
		{"why=state " + base + cnt(3, 2), false, 20400, true},                               // 문제 누계 바뀜, 이 갈래는 5초 지남
	}
	for i, st := range steps {
		if got := g.want(st.s, st.focus, at(st.ms)); got != st.want {
			t.Fatalf("step %d (%q): want %v got %v", i, st.s, st.want, got)
		}
	}
	// 누계 칸이 없는 STATE: 포커스가 그대로면 남기지 않는다.
	var old imeStateLog
	if old.want("why=state "+base, false, at(9000)) {
		t.Fatal("old ime line without counters logged")
	}
}

func TestImeLinkLogsEditDrop(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	f.ServeRemoteIme(true)
	srv := startRelay(t, f.Addr(), Config{imeLinkWanted: true})
	testutil.WaitFor(t, "link up", 3*time.Second, srv.imeLink.isUp)
	f.ImeState("why=show sid=3 focus=1 show=1 kind=text action=6 edits_n=4 drop_no_ic_n=0 commit_fail_n=0 stale_n=0 bad_n=0 ver=1")
	f.ImeState("why=edit_drop sid=3 focus=1 show=1 kind=text action=6 edits_n=5 drop_no_ic_n=1 commit_fail_n=0 stale_n=0 bad_n=0 ver=1")
	testutil.WaitFor(t, "edit_drop line", 2*time.Second, func() bool {
		return strings.Contains(logs.String(), "ime_link state why=edit_drop sid=3 focus=1 show=1 kind=text action=6 edits_n=5 drop_no_ic_n=1 commit_fail_n=0 stale_n=0 bad_n=0 ver=1")
	})
	// 시청자에게 가는 IME_INFO 는 포커스 칸뿐(누계 칸이 섞이지 않는다)
	if info := string(srv.imeLink.info()); strings.Contains(info, "edits_n") || !strings.HasPrefix(info, "ime=up focus=1 show=1") {
		t.Fatalf("info %q", info)
	}
}
