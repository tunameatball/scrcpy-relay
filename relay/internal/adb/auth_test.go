package adb

import (
	"bytes"
	"encoding/hex"
	"errors"
	"io"
	"log"
	"net"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/fakeadb"
)

const wait = 3 * time.Second

type syncBuf struct {
	mu sync.Mutex
	b  bytes.Buffer
}

func (s *syncBuf) Write(p []byte) (int, error) { s.mu.Lock(); defer s.mu.Unlock(); return s.b.Write(p) }
func (s *syncBuf) String() string              { s.mu.Lock(); defer s.mu.Unlock(); return s.b.String() }

// setup 은 키 폴더를 비우고 로그를 모은다.
func setup(t *testing.T) (dir string, logs *syncBuf) {
	dir, logs = t.TempDir(), &syncBuf{}
	SetKeyDir(dir)
	log.SetOutput(io.MultiWriter(logs, os.Stderr))
	t.Cleanup(func() { log.SetOutput(os.Stderr); SetKeyDir("") })
	return dir, logs
}

func eventually(t *testing.T, what string, ok func() bool) {
	t.Helper()
	for end := time.Now().Add(5 * time.Second); !ok(); time.Sleep(10 * time.Millisecond) {
		if time.Now().After(end) {
			t.Fatalf("기다렸지만 안 됨: %s", what)
		}
	}
}

func mustDial(t *testing.T, addr string) {
	t.Helper()
	a, err := Dial(addr, wait)
	if err != nil {
		t.Fatal(err)
	}
	defer a.Close(nil)
	if s, err := a.Open("localabstract:none", wait); err == nil {
		s.Close()
	}
}

func denied(t *testing.T, addr string, dial func(string, time.Duration) (*Conn, error)) {
	t.Helper()
	if a, err := dial(addr, wait); !errors.Is(err, ErrUnauthorized) {
		if a != nil {
			a.Close(nil)
		}
		t.Fatalf("err=%v", err)
	}
}

// 인증을 요구하지 않는 기기(ro.adb.secure=0)에는 첫 틀(CNXN) 말고 아무것도 보내지 않고, 그 바이트는 0.2.1 과 같다. 키도 만들지 않는다.
func TestNoAuthBytesUnchanged(t *testing.T) {
	dir, _ := setup(t)
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	got := make(chan []byte, 1)
	go func() {
		c, err := ln.Accept()
		if err != nil {
			return
		}
		defer c.Close()
		b := make([]byte, 48)
		_, _ = io.ReadFull(c, b)
		_ = writeMsg(c, adbMsg{cmd: aCNXN, arg0: adbVersion, arg1: MaxData, data: []byte("device::\x00")})
		rest, _ := io.ReadAll(c)
		got <- append(b, rest...)
	}()
	a, err := Dial(ln.Addr().String(), wait)
	if err != nil {
		t.Fatal(err)
	}
	time.Sleep(50 * time.Millisecond)
	a.Close(nil)
	const want = "434e584e" + "01000001" + "00000400" + "18000000" + "ed080000" + "bcb1a7b1" + "686f73743a3a66656174757265733d7368656c6c5f763200"
	if h := hex.EncodeToString(<-got); h != want {
		t.Fatalf("보낸 바이트\n %s\n %s", h, want)
	}
	if e, _ := os.ReadDir(dir); len(e) != 0 {
		t.Fatalf("키를 만들었다: %v", e)
	}
}

func TestAuthAllowAlways(t *testing.T) {
	dir, logs := setup(t)
	f := fakeadb.NewRedroid(t)
	f.RequireAuth()
	denied(t, f.Addr(), Dial)
	eventually(t, "허용 창", func() bool { return len(f.AuthPrompts()) == 1 })
	f.Allow(true)
	eventually(t, "허용 로그", func() bool { return strings.Contains(logs.String(), "adb auth allowed addr=") })
	mustDial(t, f.Addr())

	// 키 파일: 0600, 다시 띄워도 같은 키라 다시 묻지 않는다
	path := filepath.Join(dir, keyFile)
	fi, err := os.Stat(path)
	if err != nil || fi.Mode().Perm() != 0o600 {
		t.Fatalf("key %v %v", fi, err)
	}
	if e, _ := os.ReadDir(dir); len(e) != 1 {
		t.Fatalf("남은 임시 파일: %v", e)
	}
	SetKeyDir(dir)
	mustDial(t, f.Addr())
	if n := len(f.AuthPrompts()); n != 1 {
		t.Fatalf("prompts %d", n)
	}

	// 로그의 지문은 창에 뜬 것과 같고, 키는 어떤 꼴로도 로그에 없다
	finger, label, _ := strings.Cut(f.AuthPrompts()[0], " ")
	if label != keyLabel || !strings.Contains(logs.String(), "fingerprint="+finger) {
		t.Fatalf("창 %q", f.AuthPrompts()[0])
	}
	pemText, _ := os.ReadFile(path)
	for _, l := range strings.Split(strings.TrimSpace(string(pemText)), "\n") {
		if strings.Contains(logs.String(), l) {
			t.Fatal("키가 로그에 있다")
		}
	}
	if strings.Contains(logs.String(), auth.key.D.String()) || strings.Contains(logs.String(), hex.EncodeToString(auth.key.D.Bytes())) {
		t.Fatal("키가 로그에 있다")
	}
}

// "항상 허용"을 고르지 않으면 그 연결만 된다: 로그가 그것을 알려 준다.
func TestAuthAllowOnce(t *testing.T) {
	_, logs := setup(t)
	f := fakeadb.NewRedroid(t)
	f.RequireAuth()
	denied(t, f.Addr(), DialViewer)
	eventually(t, "허용 창", func() bool { return len(f.AuthPrompts()) == 1 })
	f.Allow(false)
	eventually(t, "한 번만 허용 로그", func() bool { return strings.Contains(logs.String(), "adb auth allowed_once ") })
	denied(t, f.Addr(), Dial)
}

// 창은 처음 한 번, 그 뒤로는 시청자가 붙으려 할 때만(간격을 두고) 뜬다. 답을 기다리는 동안에는 더 띄우지 않는다.
func TestAuthAskNotRepeated(t *testing.T) {
	_, logs := setup(t)
	defer func(w, g time.Duration) { askWait, askGap = w, g }(askWait, askGap)
	askWait, askGap = 300*time.Millisecond, 0
	f := fakeadb.NewRedroid(t)
	f.RequireAuth()
	denied(t, f.Addr(), Dial)
	eventually(t, "허용 창", func() bool { return len(f.AuthPrompts()) == 1 })
	denied(t, f.Addr(), DialViewer)
	eventually(t, "답 없음 로그", func() bool { return strings.Contains(logs.String(), "adb auth not_allowed ") })
	time.Sleep(30 * time.Millisecond)
	for range 3 {
		denied(t, f.Addr(), Dial)
	}
	time.Sleep(100 * time.Millisecond)
	if n := len(f.AuthPrompts()); n != 1 {
		t.Fatalf("상태 확인이 창을 띄웠다: %d", n)
	}
	denied(t, f.Addr(), DialViewer)
	eventually(t, "시청자가 붙으려 하면 다시", func() bool { return len(f.AuthPrompts()) == 2 })
	eventually(t, "답 없음 로그 둘", func() bool { return strings.Count(logs.String(), "adb auth not_allowed ") == 2 })
	time.Sleep(30 * time.Millisecond)
	askGap = time.Hour
	denied(t, f.Addr(), DialViewer)
	time.Sleep(100 * time.Millisecond)
	if n := len(f.AuthPrompts()); n != 2 {
		t.Fatalf("간격 안에 다시 띄웠다: %d", n)
	}
}

func TestAuthRevoked(t *testing.T) {
	_, logs := setup(t)
	f := fakeadb.NewRedroid(t)
	f.RequireAuth()
	denied(t, f.Addr(), Dial)
	eventually(t, "허용 창", func() bool { return len(f.AuthPrompts()) == 1 })
	f.Allow(true)
	eventually(t, "허용 로그", func() bool { return strings.Contains(logs.String(), "adb auth allowed addr=") })
	f.ForgetKeys()
	denied(t, f.Addr(), Dial)
}

// 있는데 못 읽는 키는 덮어쓰지 않고, 까닭은 로그에만 말하되 내용은 넣지 않는다. 남이 읽을 수 있는 키는 0600 으로 고친다.
func TestAuthKeyFile(t *testing.T) {
	dir, logs := setup(t)
	path := filepath.Join(dir, keyFile)
	f := fakeadb.NewRedroid(t)
	f.RequireAuth()
	if err := os.WriteFile(path, []byte("SECRET-LOOKING TEXT"), 0o600); err != nil {
		t.Fatal(err)
	}
	_, err := Dial(f.Addr(), wait)
	if !errors.Is(err, ErrKey) || errors.Is(err, ErrUnauthorized) || strings.Contains(err.Error(), dir) {
		t.Fatalf("err=%v", err)
	}
	_, _ = Dial(f.Addr(), wait) // 상태 확인이 되풀이돼도 까닭은 1분에 한 줄
	if s := logs.String(); strings.Count(s, "adb key read_fail ") != 1 || !strings.Contains(s, "not a PEM file") || strings.Contains(s, "SECRET") {
		t.Fatal(s)
	}
	if b, _ := os.ReadFile(path); string(b) != "SECRET-LOOKING TEXT" {
		t.Fatal("덮어썼다")
	}
	if n := len(f.AuthPrompts()); n != 0 {
		t.Fatalf("prompts %d", n)
	}
	os.Remove(path)
	denied(t, f.Addr(), Dial)
	eventually(t, "허용 창", func() bool { return len(f.AuthPrompts()) == 1 })
	f.Allow(true)
	if err := os.Chmod(path, 0o644); err != nil {
		t.Fatal(err)
	}
	SetKeyDir(dir)
	mustDial(t, f.Addr())
	if fi, _ := os.Stat(path); fi.Mode().Perm() != 0o600 {
		t.Fatalf("mode %v", fi.Mode())
	}
}

// 답이 없는 기기와 무선 디버깅(TLS) 포트는 ErrUnauthorized 가 아니다.
func TestDialOtherFailures(t *testing.T) {
	setup(t)
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	if _, err := Dial(ln.Addr().String(), 200*time.Millisecond); err == nil || errors.Is(err, ErrUnauthorized) {
		t.Fatalf("silent err=%v", err)
	}
	f := fakeadb.NewRedroid(t)
	f.RequireTLS()
	if _, err := Dial(f.Addr(), wait); !errors.Is(err, errTLS) {
		t.Fatalf("tls err=%v", err)
	}
}
