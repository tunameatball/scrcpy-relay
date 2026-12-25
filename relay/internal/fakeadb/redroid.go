package fakeadb

// Redroid: 공유 서버·로그 올리기 시험용 adbd 흉내. shell v2(고정 명령만 알아듣는다), sync SEND, `shell:` 끝내기,
// localabstract:scrcpy_<scid> 를 흉내 낸다. 파일은 메모리(fs)에, scrcpy 서버는 Scrcpy(시험이 패킷·출력·종료를 넣는다).

import (
	"bufio"
	"bytes"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"fmt"
	"net"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
	"github.com/tunameatball/scrcpy-relay/relay/internal/testutil"
)

type Redroid struct {
	auth         fakeAuth
	encoders     string        // 인코더 목록(encoders.go)
	encodersHold chan struct{} // 닫힐 때까지 목록을 미룬다
	product      [3]string     // ro.product.name·model·device(SetProduct)
	hardware     string        // ro.hardware(SetHardware)
	serverHold   bool          // 띄운 서버가 아직 소켓을 열지 않았다(HoldServer)
	broken       string        // 목록에는 있으나 열리지 않는 인코더
	brokenFail   func(*Scrcpy)
	t            *testing.T
	ln           net.Listener

	mu        sync.Mutex
	fs        map[string][]byte
	shells    []string // shell v2 명령
	oldShells []string // `shell:` 명령(끝내기)
	pushes    []string // sync 로 쓴 경로
	insts     []*Scrcpy
	byScid    map[string]*Scrcpy
	failShell map[string]string // 이 글을 담은 shell v2 명령은 stderr 에 값을 내고 exit 1
	failSync  bool              // sync SEND 를 FAIL 로 답한다
	imeCmds   []string          // `shell:` 의 ime 명령(화면 키보드). 끝내기 명령 목록(KillCmds)에는 넣지 않는다
	imeAvail  map[string]bool   // 깔린 입력기(처음은 LatinIME 하나)
	imeOn     map[string]bool   // 켜진 입력기(처음은 Redroid 처럼 LatinIME 켜짐)
	imeDef    string            // 고른 입력기
	// 원격 입력기 소켓(localabstract:rv-ime). ServeRemoteIme 로 켠다. 받은 EDIT payload 를 모은다.
	imeServe  bool
	imeEdits  [][]byte
	imeStream *fStream
	imeNonce  []byte      // 마지막 am broadcast 로 받은 nonce
	imeAuth   ImeAuthMode // 도전값에 어떻게 답할지
	imeNonces []string    // 받은 nonce 모두(16진). 로그에 새지 않는지 시험이 견준다
	imeRefuse bool        // nonce 를 보내는 셸 거절(nonce_fail 시험)
}

// ImeAuthMode 는 흉내 입력기가 중계기의 도전값(0x13)에 답하는 방식.
type ImeAuthMode int

const (
	ImeAuthOK     ImeAuthMode = iota // 지금 입력기: 받은 nonce 로 바르게(한 번 쓰고 지움)
	ImeAuthEmpty                     // nonce 를 못 받은 입력기: 빈 답
	ImeAuthWrong                     // 이름을 차지한 다른 앱: 아무 값
	ImeAuthSilent                    // 옛 입력기(0.2.0 까지): HELLO v=1, 도전값을 모르는 틀로 넘긴다
)

// SetImeAuth 는 다음 연결부터 답하는 방식을 바꾼다.
func (f *Redroid) SetImeAuth(m ImeAuthMode) { f.mu.Lock(); f.imeAuth = m; f.mu.Unlock() }

// SetImeDefault 는 고른 입력기를 바꾼다(not_default 시험).
func (f *Redroid) SetImeDefault(id string) { f.mu.Lock(); f.imeInit(); f.imeDef = id; f.mu.Unlock() }

// ImeNonces 는 지금까지 받은 nonce(16진).
func (f *Redroid) ImeNonces() []string {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([]string(nil), f.imeNonces...)
}

// RefuseImeNonce 는 nonce 를 보내는 셸을 거절하게 한다(nonce_fail 시험). 거절한 명령의 nonce 도 ImeNonces 에 남긴다.
func (f *Redroid) RefuseImeNonce(on bool) { f.mu.Lock(); f.imeRefuse = on; f.mu.Unlock() }

// refuseNonce 는 이 서비스가 거절할 nonce 셸인지.
func (f *Redroid) refuseNonce(dest string) bool {
	w := strings.Fields(dest)
	f.mu.Lock()
	defer f.mu.Unlock()
	if !f.imeRefuse || len(w) < 7 || w[0] != "shell:am" {
		return false
	}
	f.imeNonces = append(f.imeNonces, w[6])
	return true
}

// ServeRemoteIme 는 rv-ime 소켓을 연다(HELLO 를 보내고 EDIT 는 모으고 PING 엔 PONG, 도전값엔 SetImeAuth 대로).
// 켜면 입력기를 깔고 켜고 고른 것으로 둔다(실제로 소켓이 열리는 때와 같다).
func (f *Redroid) ServeRemoteIme(on bool) {
	f.mu.Lock()
	f.imeServe = on
	if on {
		f.imeInit()
		f.imeAvail[FakeRemoteIme] = true
		f.imeOn[FakeRemoteIme] = true
		f.imeDef = FakeRemoteIme
	}
	st := f.imeStream
	f.mu.Unlock()
	if !on && st != nil {
		st.close(true)
	}
}

// ImeState 는 흉내 입력기가 중계기로 STATE 한 줄을 보낸다(포커스 알림 시험).
func (f *Redroid) ImeState(line string) {
	f.mu.Lock()
	st := f.imeStream
	f.mu.Unlock()
	if st != nil {
		st.write(imeFrame(0x02, []byte(line)))
	}
}

// ImeEdits 는 rv-ime 로 받은 EDIT payload 들.
func (f *Redroid) ImeEdits() [][]byte {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([][]byte(nil), f.imeEdits...)
}

func imeFrame(t byte, p []byte) []byte {
	b := []byte{t, byte(len(p) >> 24), byte(len(p) >> 16), byte(len(p) >> 8), byte(len(p))}
	return append(b, p...)
}

func (f *Redroid) acceptRemoteIme(s *fStream) bool {
	f.mu.Lock()
	if !f.imeServe {
		f.mu.Unlock()
		return false
	}
	f.imeStream = s
	f.mu.Unlock()
	var buf []byte
	s.onData = func(d []byte) {
		buf = append(buf, d...)
		for len(buf) >= 5 {
			n := int(buf[1])<<24 | int(buf[2])<<16 | int(buf[3])<<8 | int(buf[4])
			if len(buf) < 5+n {
				return
			}
			t, p := buf[0], append([]byte(nil), buf[5:5+n]...)
			buf = buf[5+n:]
			switch t {
			case 0x10:
				f.mu.Lock()
				f.imeEdits = append(f.imeEdits, p)
				f.mu.Unlock()
			case 0x11:
				s.write(imeFrame(0x12, p))
			case 0x13:
				if r, ok := f.authReply(p); ok {
					s.write(imeFrame(0x03, r))
				}
			}
		}
	}
	f.mu.Lock()
	hello := "v=2 app=fake vc=9"
	if f.imeAuth == ImeAuthSilent {
		hello = "v=1 app=0.2.0"
	}
	f.mu.Unlock()
	s.write(imeFrame(0x01, []byte(hello)))
	// 진짜 입력기처럼 HELLO 바로 뒤 why=connect STATE(중계기가 답을 기다리는 동안 온다).
	s.write(imeFrame(0x02, []byte("why=connect sid=0 focus=0 show=0 kind=none comp=0 action=0 input_type=0x0 edits_n=0 drop_no_ic_n=0 commit_fail_n=0 stale_n=0 bad_n=0 ver=9 create_at=1700000000000")))
	return true
}

// authReply 는 도전값의 답(답하지 않으면 ok=false).
func (f *Redroid) authReply(chal []byte) ([]byte, bool) {
	f.mu.Lock()
	defer f.mu.Unlock()
	n := f.imeNonce
	f.imeNonce = nil
	switch f.imeAuth {
	case ImeAuthSilent:
		return nil, false
	case ImeAuthEmpty:
		return nil, true
	case ImeAuthWrong:
		return make([]byte, 32), true
	}
	if n == nil {
		return nil, true
	}
	m := hmac.New(sha256.New, n)
	m.Write([]byte("rv-ime-auth-v1"))
	m.Write(chal)
	return m.Sum(nil), true
}

// ImeCmds 는 받은 ime 명령들.
func (f *Redroid) ImeCmds() []string {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([]string(nil), f.imeCmds...)
}

func (f *Redroid) imeInit() {
	if f.imeAvail == nil {
		f.imeAvail = map[string]bool{fakeLatin: true}
		f.imeOn = map[string]bool{fakeLatin: true}
		f.imeDef = fakeLatin
	}
}

// ImeOn 은 흉내 기기의 LatinIME 이 켜져 있는지.
func (f *Redroid) ImeOn() bool {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.imeInit()
	return f.imeOn[fakeLatin]
}

// InstallRemoteIme 는 원격 입력기를 깐 것처럼 한다. ImeDefault 는 고른 입력기.
func (f *Redroid) InstallRemoteIme() {
	f.mu.Lock()
	f.imeInit()
	f.imeAvail[FakeRemoteIme] = true
	f.mu.Unlock()
}
func (f *Redroid) ImeDefault() string { f.mu.Lock(); defer f.mu.Unlock(); f.imeInit(); return f.imeDef }

const (
	fakeLatin     = "com.android.inputmethod.latin/.LatinIME"
	FakeRemoteIme = "io.github.tunameatball.scrcpyrelay.ime/.RemoteIme"
)

// imeShell 은 ime·settings 명령을 `;`·`&&` 로 이어 쓴 셸 한 줄로 흉내 낸다(enable 은 깔린 것만, set 은 켜진 것만 성공).
func (f *Redroid) imeShell(cmd string, s *fStream) {
	f.mu.Lock()
	f.imeInit()
	f.imeCmds = append(f.imeCmds, cmd)
	var out strings.Builder
	list := func(m map[string]bool) {
		for _, id := range []string{fakeLatin, FakeRemoteIme} {
			if m[id] {
				out.WriteString(id + "\n")
			}
		}
	}
	for _, seq := range strings.Split(cmd, ";") {
		for _, c := range strings.Split(seq, "&&") {
			c = strings.TrimSpace(c)
			ok := true
			w := strings.Fields(c)
			switch {
			case c == "ime list -a -s":
				list(f.imeAvail)
			case c == "ime list -s":
				list(f.imeOn)
			case c == "echo ---":
				out.WriteString("---\n")
			case len(w) == 9 && w[0] == "am" && w[1] == "broadcast" && w[2] == "-n" && w[3] == "io.github.tunameatball.scrcpyrelay.ime/.NonceReceiver" &&
				w[4] == "--es" && w[5] == "n" && w[7] == ">/dev/null":
				// 입력기가 깔려 있을 때만 받는다(명시 컴포넌트). 출력은 >/dev/null 2>&1 로 버린다.
				if f.imeAvail[FakeRemoteIme] {
					if b, err := hex.DecodeString(w[6]); err == nil {
						f.imeNonce = b
						f.imeNonces = append(f.imeNonces, w[6])
					}
				}
			case c == "settings get secure default_input_method":
				if f.imeDef == "" {
					out.WriteString("null\n")
				} else {
					out.WriteString(f.imeDef + "\n")
				}
			case len(w) == 3 && w[0] == "ime" && w[1] == "enable":
				if ok = f.imeAvail[w[2]]; ok {
					f.imeOn[w[2]] = true
					out.WriteString("Input method " + w[2] + ": now enabled\n")
				} else {
					out.WriteString("Unknown input method " + w[2] + " cannot be enabled\n")
				}
			case len(w) == 3 && w[0] == "ime" && w[1] == "disable":
				delete(f.imeOn, w[2])
				if f.imeDef == w[2] {
					f.imeDef = ""
				}
				out.WriteString("Input method " + w[2] + ": now disabled\n")
			case len(w) == 3 && w[0] == "ime" && w[1] == "set":
				if ok = f.imeOn[w[2]]; ok {
					f.imeDef = w[2]
					out.WriteString("Input method " + w[2] + " selected\n")
				} else {
					out.WriteString("Unknown input method " + w[2] + "\n")
				}
			default:
				ok = false
				out.WriteString("Error: unknown\n")
			}
			if !ok {
				break
			}
		}
	}
	f.mu.Unlock()
	s.write([]byte(out.String()))
	s.finish()
}

// banner 는 adbd 가 CNXN 에 싣는 글. 진짜 adbd 처럼 ro.product.* 셋 뒤에 features 가 온다. 처음 값은 redroid 14 x86_64 이미지의 것이다.
func (f *Redroid) banner() []byte {
	f.mu.Lock()
	defer f.mu.Unlock()
	return []byte("device::ro.product.name=" + f.product[0] + ";ro.product.model=" + f.product[1] + ";ro.product.device=" + f.product[2] + ";features=shell_v2,cmd,stat_v2\x00")
}

// SetProduct 는 기기가 스스로 밝히는 이름(ro.product.name·model·device)을 바꾼다.
func (f *Redroid) SetProduct(name, model, device string) {
	f.mu.Lock()
	f.product = [3]string{name, model, device}
	f.mu.Unlock()
}

// SetHardware 는 `getprop ro.hardware` 의 답을 바꾼다. 빈 글이면 답하지 않는다.
func (f *Redroid) SetHardware(name string) { f.mu.Lock(); f.hardware = name; f.mu.Unlock() }

// HoldServer 는 아주 느린 기기처럼, 띄운 서버가 소켓을 여는 것을 돌려준 함수를 부를 때까지 미룬다.
func (f *Redroid) HoldServer() (release func()) {
	set := func(on bool) { f.mu.Lock(); f.serverHold = on; f.mu.Unlock() }
	set(true)
	return func() { set(false) }
}

// NewRedroid 는 127.0.0.1 의 빈 포트에서 흉내를 띄운다. 시험이 끝나면 닫는다.
func NewRedroid(t *testing.T) *Redroid {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	f := &Redroid{t: t, ln: ln, fs: map[string][]byte{}, byScid: map[string]*Scrcpy{}, failShell: map[string]string{},
		product: [3]string{"redroid_x86_64", "redroid14_x86_64", "redroid_x86_64"}, hardware: "redroid"}
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go f.conn(c)
		}
	}()
	t.Cleanup(func() { ln.Close() })
	return f
}

func (f *Redroid) Addr() string { return f.ln.Addr().String() }

// FailShell 은 [substr] 을 담은 shell v2 명령이 stderr 에 [stderr] 를 내고 exit 1 로 끝나게 한다.
func (f *Redroid) FailShell(substr, stderr string) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.failShell[substr] = stderr
}

// FailSync 는 sync SEND 를 FAIL 로 답하게 한다.
func (f *Redroid) FailSync() {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.failSync = true
}

func (f *Redroid) File(path string) ([]byte, bool) {
	f.mu.Lock()
	defer f.mu.Unlock()
	b, ok := f.fs[path]
	return append([]byte(nil), b...), ok
}

func (f *Redroid) SetFile(path string, b []byte) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.fs[path] = append([]byte(nil), b...)
}

// ShareFile 은 [b] 를 베끼지 않고 둔다(큰 파일 여럿이 바이트를 함께 쓴다). 시험은 [b] 를 바꾸지 않는다.
func (f *Redroid) ShareFile(path string, b []byte) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.fs[path] = b
}

func (f *Redroid) RemoveFile(path string) {
	f.mu.Lock()
	defer f.mu.Unlock()
	delete(f.fs, path)
}

func (f *Redroid) ShellCmds() []string {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([]string(nil), f.shells...)
}

func (f *Redroid) KillCmds() []string {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([]string(nil), f.oldShells...)
}

func (f *Redroid) Pushed() []string {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([]string(nil), f.pushes...)
}

// LiveScids 는 지금 떠 있는 서버의 scid(16진 8자리).
func (f *Redroid) LiveScids() []string {
	f.mu.Lock()
	defer f.mu.Unlock()
	var out []string
	for sc := range f.byScid {
		out = append(out, sc)
	}
	sort.Strings(out)
	return out
}

// Instance 는 n 번째(0부터)로 띄운 서버를 기다린다.
func (f *Redroid) Instance(n int) *Scrcpy {
	f.t.Helper()
	var s *Scrcpy
	testutil.WaitFor(f.t, fmt.Sprintf("server #%d", n), 5*time.Second, func() bool {
		f.mu.Lock()
		defer f.mu.Unlock()
		if len(f.insts) > n {
			s = f.insts[n]
			return true
		}
		return false
	})
	return s
}

func (f *Redroid) Instances() int {
	f.mu.Lock()
	defer f.mu.Unlock()
	return len(f.insts)
}

// ── 스트림 ──

type fStream struct {
	f          *Redroid
	local, rem uint32
	send       func(msg)
	drop       func() // adb 연결을 끊는다
	acks       chan struct{}
	out        chan []byte // nil 항목 = 다 보낸 뒤 닫기
	onData     func([]byte)
	onClose    func()
	closeOnce  sync.Once
	closed     chan struct{}
	writerOnce sync.Once
}

func (s *fStream) startWriter() {
	s.writerOnce.Do(func() {
		go func() {
			for {
				select {
				case d := <-s.out:
					if d == nil {
						s.close(true)
						return
					}
					for len(d) > 0 {
						n := min(len(d), MaxData)
						s.send(msg{cmd: aWRTE, arg0: s.local, arg1: s.rem, data: d[:n]})
						select {
						case <-s.acks:
						case <-s.closed:
							return
						case <-time.After(10 * time.Second):
							return
						}
						d = d[n:]
					}
				case <-s.closed:
					return
				}
			}
		}()
	})
}

func (s *fStream) write(d []byte) {
	select {
	case s.out <- append([]byte(nil), d...):
	case <-s.closed:
	}
}

// finish 는 쌓인 것을 다 보낸 뒤 CLSE.
func (s *fStream) finish() {
	select {
	case s.out <- nil:
	case <-s.closed:
	}
}

func (s *fStream) close(sendClse bool) {
	s.closeOnce.Do(func() {
		close(s.closed)
		if sendClse {
			s.send(msg{cmd: aCLSE, arg0: s.local, arg1: s.rem})
		}
		if s.onClose != nil {
			s.onClose()
		}
	})
}

func (f *Redroid) conn(c net.Conn) {
	defer c.Close()
	r := bufio.NewReader(c)
	var wmu sync.Mutex
	send := func(m msg) { wmu.Lock(); _ = writeMsg(c, m); wmu.Unlock() }
	m, err := readMsg(r)
	if err != nil || m.cmd != aCNXN {
		return
	}
	if !f.authorize(c, r, send) {
		return
	}
	send(msg{cmd: aCNXN, arg0: adbVersion, arg1: MaxData, data: f.banner()})
	var smu sync.Mutex
	streams := map[uint32]*fStream{}
	var next uint32 = 1000
	defer func() {
		smu.Lock()
		all := make([]*fStream, 0, len(streams))
		for _, s := range streams {
			all = append(all, s)
		}
		smu.Unlock()
		for _, s := range all {
			s.close(false)
		}
	}()
	for {
		m, err := readMsg(r)
		if err != nil {
			return
		}
		switch m.cmd {
		case aOPEN:
			dest := strings.TrimRight(string(m.data), "\x00")
			next++
			s := &fStream{f: f, local: next, rem: m.arg0, send: send, drop: func() { c.Close() }, acks: make(chan struct{}, 1), out: make(chan []byte, 8192), closed: make(chan struct{})}
			id := next
			s.onClose = func() { smu.Lock(); delete(streams, id); smu.Unlock() }
			if !f.open(dest, s) {
				send(msg{cmd: aCLSE, arg0: 0, arg1: m.arg0})
				continue
			}
			smu.Lock()
			streams[id] = s
			smu.Unlock()
			send(msg{cmd: aOKAY, arg0: id, arg1: m.arg0})
			s.startWriter()
		case aOKAY:
			smu.Lock()
			s := streams[m.arg1]
			smu.Unlock()
			if s != nil {
				select {
				case s.acks <- struct{}{}:
				default:
				}
			}
		case aWRTE:
			smu.Lock()
			s := streams[m.arg1]
			smu.Unlock()
			if s == nil {
				continue
			}
			if s.onData != nil {
				s.onData(m.data)
			}
			send(msg{cmd: aOKAY, arg0: s.local, arg1: s.rem})
		case aCLSE:
			smu.Lock()
			s := streams[m.arg1]
			smu.Unlock()
			if s != nil {
				s.close(false)
			}
		}
	}
}

var scrcpySockRe = regexp.MustCompile(`^localabstract:scrcpy_([0-9a-f]{8})$`)

// open 은 서비스마다 스트림을 맡는다. false 면 거절(CLSE).
func (f *Redroid) open(dest string, s *fStream) bool {
	switch {
	case strings.HasPrefix(dest, "shell,v2,raw:"):
		f.shellV2(strings.TrimPrefix(dest, "shell,v2,raw:"), s)
		return true
	case f.refuseNonce(dest):
		return false
	case strings.HasPrefix(dest, "shell:"):
		f.oldShell(strings.TrimPrefix(dest, "shell:"), s)
		return true
	case dest == "sync:":
		f.syncStream(s)
		return true
	case dest == "localabstract:rv-ime":
		return f.acceptRemoteIme(s)
	}
	if m := scrcpySockRe.FindStringSubmatch(dest); m != nil {
		f.mu.Lock()
		inst, hold := f.byScid[m[1]], f.serverHold
		f.mu.Unlock()
		if inst == nil || hold {
			return false
		}
		return inst.accept(s)
	}
	return false
}

func (s *fStream) writeShell(id byte, d []byte) { s.write(shellPacket(id, d)) }

var killScidRe = regexp.MustCompile(`\[s\]cid=([0-9a-f]{8})'`)

// oldShell: 끝내기 명령(KillTemplate)만 안다. 그 scid 의 서버를 끝내고 "n=<개수> exit=<0|1>".
var orphanRe = regexp.MustCompile(`\[s\]cid=([0-9a-f]{4})\[0-9a-f\]\{4\}`)

func (f *Redroid) oldShell(cmd string, s *fStream) {
	if strings.HasPrefix(cmd, "ime ") || strings.HasPrefix(cmd, "am broadcast ") {
		f.imeShell(cmd, s)
		return
	}
	f.mu.Lock()
	f.oldShells = append(f.oldShells, cmd)
	f.mu.Unlock()
	reply := "?\n"
	if m := orphanRe.FindStringSubmatch(cmd); m != nil && cmd == fmt.Sprintf(SharedOrphanCommand, m[1]) { // 그 접두의 서버를 모두
		f.mu.Lock()
		var victims []*Scrcpy
		for sc, inst := range f.byScid {
			if strings.HasPrefix(sc, m[1]) {
				victims = append(victims, inst)
			}
		}
		f.mu.Unlock()
		for _, inst := range victims {
			inst.Kill(143)
		}
		if len(victims) > 0 {
			reply = fmt.Sprintf("n=%d exit=0\n", len(victims))
		} else {
			reply = "n=0 exit=1\n"
		}
	} else if m := killScidRe.FindStringSubmatch(cmd); m != nil && cmd == fmt.Sprintf(KillTemplate, m[1]) {
		f.mu.Lock()
		inst := f.byScid[m[1]]
		delete(f.byScid, m[1])
		f.mu.Unlock()
		if inst != nil && inst.Kill(143) {
			reply = "n=1 exit=0\n"
		} else {
			reply = "n=0 exit=1\n"
		}
	}
	s.write([]byte(reply))
	s.finish()
}

func (f *Redroid) shellV2(cmd string, s *fStream) {
	f.mu.Lock()
	f.shells = append(f.shells, cmd)
	var fail string
	for k, v := range f.failShell {
		if strings.Contains(cmd, k) {
			fail = v
		}
	}
	f.mu.Unlock()
	if fail != "" {
		s.writeShell(shellStderr, []byte(fail))
		s.writeShell(shellExit, []byte{1})
		s.finish()
		return
	}
	if strings.HasPrefix(cmd, "CLASSPATH=") && strings.Contains(cmd, " list_encoders=true") {
		f.listEncoders(cmd, s)
		return
	}
	if strings.HasPrefix(cmd, "CLASSPATH=") {
		f.startServer(cmd, s)
		return
	}
	f.mu.Lock()
	silent := f.hardware == "" && cmd == "getprop ro.hardware"
	f.mu.Unlock()
	if silent {
		return
	}
	out, code := f.runFS(cmd)
	if out != "" {
		s.writeShell(shellStdout, []byte(out))
	}
	s.writeShell(shellExit, []byte{byte(code)})
	s.finish()
}

// ── 파일 명령 흉내(고정 틀만) ──

var (
	fsQuoted = `'([^']*)'`
	fsCmds   = []struct {
		re *regexp.Regexp
		do func(f *Redroid, m []string, out *strings.Builder) bool
	}{
		{regexp.MustCompile(`^sha256sum (\S+) 2>/dev/null$`), func(f *Redroid, m []string, out *strings.Builder) bool {
			b, ok := f.fs[m[1]]
			if !ok {
				return false
			}
			h := sha256.Sum256(b)
			fmt.Fprintf(out, "%s  %s\n", hex.EncodeToString(h[:]), m[1])
			return true
		}},
		{regexp.MustCompile(`^getprop ro\.hardware$`), func(f *Redroid, m []string, out *strings.Builder) bool {
			out.WriteString(f.hardware + "\n")
			return true
		}},
		{regexp.MustCompile(`^mkdir -p ` + fsQuoted + `$`), func(f *Redroid, m []string, out *strings.Builder) bool {
			f.fs[m[1]+"/"] = nil
			return true
		}},
		{regexp.MustCompile(`^stat -c '%s %n' ` + fsQuoted + `/\* 2>/dev/null; echo end$`), func(f *Redroid, m []string, out *strings.Builder) bool {
			var names []string
			for p := range f.fs {
				if strings.HasPrefix(p, m[1]+"/") && !strings.HasSuffix(p, "/") && !strings.Contains(p[len(m[1])+1:], "/") {
					names = append(names, p)
				}
			}
			sort.Strings(names)
			for _, p := range names {
				fmt.Fprintf(out, "%d %s\n", len(f.fs[p]), p)
			}
			out.WriteString("end\n")
			return true
		}},
		{regexp.MustCompile(`^du -sk ` + fsQuoted + `/web-\* 2>/dev/null; echo end$`), func(f *Redroid, m []string, out *strings.Builder) bool {
			// 웹 로그 폴더마다 KiB(올림). 경로 순.
			sums := map[string]int{}
			for p, b := range f.fs {
				rest, ok := strings.CutPrefix(p, m[1]+"/web-")
				if !ok || strings.HasSuffix(p, "/") {
					continue
				}
				d, _, _ := strings.Cut(rest, "/")
				sums[m[1]+"/web-"+d] += len(b)
			}
			var dirs []string
			for d := range sums {
				dirs = append(dirs, d)
			}
			sort.Strings(dirs)
			for _, d := range dirs {
				fmt.Fprintf(out, "%d\t%s\n", (sums[d]+1023)/1024, d)
			}
			out.WriteString("end\n")
			return true
		}},
		{regexp.MustCompile(`^stat -c %s ` + fsQuoted + `$`), func(f *Redroid, m []string, out *strings.Builder) bool {
			b, ok := f.fs[m[1]]
			if !ok {
				return false
			}
			fmt.Fprintf(out, "%d\n", len(b))
			return true
		}},
		{regexp.MustCompile(`^mv ` + fsQuoted + ` ` + fsQuoted + `$`), func(f *Redroid, m []string, out *strings.Builder) bool {
			b, ok := f.fs[m[1]]
			if !ok {
				return false
			}
			delete(f.fs, m[1])
			f.fs[m[2]] = b
			return true
		}},
		{regexp.MustCompile(`^cat ` + fsQuoted + ` >> ` + fsQuoted + `$`), func(f *Redroid, m []string, out *strings.Builder) bool {
			b, ok := f.fs[m[1]]
			if !ok {
				return false
			}
			f.fs[m[2]] = append(append([]byte(nil), f.fs[m[2]]...), b...)
			return true
		}},
		{regexp.MustCompile(`^rm -f ` + fsQuoted + `$`), func(f *Redroid, m []string, out *strings.Builder) bool {
			delete(f.fs, m[1])
			return true
		}},
		{regexp.MustCompile(`^truncate -s (\d+) ` + fsQuoted + `$`), func(f *Redroid, m []string, out *strings.Builder) bool {
			n, _ := strconv.Atoi(m[1])
			b := f.fs[m[2]]
			if n <= len(b) {
				f.fs[m[2]] = append([]byte(nil), b[:n]...)
			} else {
				f.fs[m[2]] = append(append([]byte(nil), b...), make([]byte, n-len(b))...)
			}
			return true
		}},
	}
)

// runFS 는 ` && ` 로 이은 고정 명령을 차례로 흉내 낸다. 모르는 명령은 127.
func (f *Redroid) runFS(cmd string) (string, int) {
	f.mu.Lock()
	defer f.mu.Unlock()
	var out strings.Builder
	for _, part := range strings.Split(cmd, " && ") {
		known := false
		for _, c := range fsCmds {
			if m := c.re.FindStringSubmatch(part); m != nil {
				known = true
				if !c.do(f, m, &out) {
					return out.String(), 1
				}
				break
			}
		}
		if !known {
			f.t.Errorf("fake shell: unknown command %q (in %q)", part, cmd)
			return out.String(), 127
		}
	}
	return out.String(), 0
}

// syncStream: SEND·DATA·DONE 를 모아 파일로 쓴다.
func (f *Redroid) syncStream(s *fStream) {
	var buf []byte
	var path string
	var data []byte
	var mu sync.Mutex
	s.onData = func(d []byte) {
		mu.Lock()
		defer mu.Unlock()
		buf = append(buf, d...)
		for len(buf) >= 8 {
			id := string(buf[:4])
			n := int(binary.LittleEndian.Uint32(buf[4:]))
			switch id {
			case "SEND", "DATA":
				if len(buf) < 8+n {
					return
				}
				if id == "SEND" {
					spec := string(buf[8 : 8+n])
					path = spec[:strings.LastIndex(spec, ",")]
					data = nil
				} else {
					data = append(data, buf[8:8+n]...)
				}
				buf = buf[8+n:]
			case "DONE":
				buf = buf[8:]
				f.mu.Lock()
				if f.failSync {
					f.mu.Unlock()
					s.write(append(syncHeader("FAIL", 9), "read-only"...))
					continue
				}
				f.fs[path] = data
				f.pushes = append(f.pushes, path)
				f.mu.Unlock()
				s.write(syncHeader("OKAY", 0))
			case "QUIT":
				buf = buf[8:]
				s.finish()
			default:
				f.t.Errorf("fake sync: unknown %q", id)
				buf = nil
			}
		}
	}
}

// ── scrcpy 서버 흉내 ──

var startScidRe = regexp.MustCompile(` scid=([0-9a-f]{8}) `)

// Scrcpy 는 띄운 scrcpy 서버 하나. Cmd·Scid 는 띄울 때 정해져 바뀌지 않는다.
type Scrcpy struct {
	f         *Redroid
	Cmd       string // 띄운 명령(shell v2)
	Scid      string // 16진 8자리
	shell     *fStream
	mu        sync.Mutex
	socks     []*fStream // 영상·소리·조작 순서
	video     chan []byte
	audio     chan []byte
	ctrlIn    bytes.Buffer
	dead      bool
	noEncoder string // 명령이 고른 인코더가 이 기기에 없다(encoders.go)
	fail      func(*Scrcpy)
}

func (f *Redroid) startServer(cmd string, sh *fStream) {
	m := startScidRe.FindStringSubmatch(cmd)
	if m == nil {
		f.t.Errorf("fake: no scid in %q", cmd)
		sh.writeShell(shellExit, []byte{1})
		sh.finish()
		return
	}
	f.mu.Lock()
	inst := &Scrcpy{f: f, Cmd: cmd, Scid: m[1], shell: sh, video: make(chan []byte, 8192), audio: make(chan []byte, 8192)}
	f.insts = append(f.insts, inst)
	f.byScid[m[1]] = inst
	f.mu.Unlock()
	// 서버 jar 가 처음 찍는 줄(흉내).
	inst.Out("[server] INFO: Device: [redroid] redroid redroid14_x86_64 (Android 14)")
	if m := videoEncoderRe.FindStringSubmatch(cmd); m != nil {
		broken, fail := f.isBroken(m[1])
		if broken || !strings.Contains(f.encoderList(), "--video-encoder="+m[1]+" ") {
			inst.mu.Lock()
			inst.noEncoder = m[1]
			if broken {
				inst.fail = fail
			}
			inst.mu.Unlock()
			inst.video <- make([]byte, 1+64)
			return
		}
	}
	// 영상 머리: 더미 0 · 이름 64B · 코덱 h264. 그다음 세션 메타(1536x720 이라 치자).
	hdr := make([]byte, 1+64+4)
	copy(hdr[1:], "redroid14_x86_64")
	binary.BigEndian.PutUint32(hdr[65:], proto.CodecH264)
	if strings.Contains(cmd, " video_codec=h265 ") {
		binary.BigEndian.PutUint32(hdr[65:], proto.CodecH265)
	}
	inst.video <- hdr
	// 세션 메타: 머리만, 길이 칸은 높이(720).
	meta := make([]byte, 12)
	binary.BigEndian.PutUint64(meta, proto.ScrcpySession|1536)
	binary.BigEndian.PutUint32(meta[8:], 720)
	inst.video <- meta
	codec := []byte{0, 'a', 'a', 'c'}
	if strings.Contains(cmd, "audio_codec=raw") {
		codec = []byte{0, 'r', 'a', 'w'}
	}
	inst.audio <- codec
	if !strings.Contains(cmd, "audio_codec=raw") {
		inst.audio <- pkt(proto.ScrcpyConfig, []byte{0x11, 0x90})
	}
}

// Out 은 서버 출력 한 줄(stdout).
func (s *Scrcpy) Out(line string) { s.shell.writeShell(shellStdout, []byte(line+"\n")) }

// ErrOut 은 stderr 한 줄.
func (s *Scrcpy) ErrOut(line string) { s.shell.writeShell(shellStderr, []byte(line+"\n")) }

// SendVideo 는 영상 패킷 하나(머리 head, 데이터 d).
func (s *Scrcpy) SendVideo(head uint64, d []byte) { s.video <- pkt(head, d) }

func (s *Scrcpy) SendAudio(head uint64, d []byte) { s.audio <- pkt(head, d) }

// SendDevice 는 기기→앱 조작 메시지(중계기는 버려야 한다).
func (s *Scrcpy) SendDevice(d []byte) {
	s.mu.Lock()
	var c *fStream
	if len(s.socks) == 3 {
		c = s.socks[2]
	}
	s.mu.Unlock()
	if c != nil {
		c.write(d)
	}
}

// Ctrl 은 조작 소켓으로 받은 바이트 모두.
func (s *Scrcpy) Ctrl() []byte {
	s.mu.Lock()
	defer s.mu.Unlock()
	return append([]byte(nil), s.ctrlIn.Bytes()...)
}

func (s *Scrcpy) IsDead() bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.dead
}

func (s *Scrcpy) accept(st *fStream) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.dead || len(s.socks) >= 3 {
		return false
	}
	s.socks = append(s.socks, st)
	switch len(s.socks) {
	case 1:
		go s.pump(st, s.video)
	case 2:
		go s.pump(st, s.audio)
	case 3:
		st.onData = func(d []byte) {
			s.mu.Lock()
			s.ctrlIn.Write(d)
			s.mu.Unlock()
		}
		if s.noEncoder != "" { // 진짜 서버는 소켓 셋을 받은 뒤에 인코더를 만들고, 없으면 코덱을 보내기 전에 끝난다
			fail := s.fail
			go func() {
				if fail != nil {
					fail(s)
					return
				}
				s.ErrOut("[server] ERROR: Video encoder '" + s.noEncoder + "' for h264 not found")
				s.Kill(1)
			}()
		}
	}
	return true
}

func (s *Scrcpy) pump(st *fStream, ch chan []byte) {
	for {
		select {
		case d := <-ch:
			st.write(d)
		case <-st.closed:
			return
		}
	}
}

// Kill 은 서버 프로세스가 끝난 것처럼: 소켓을 닫고 shell 에 종료 코드. 이미 끝났으면 false.
func (s *Scrcpy) Kill(code byte) bool {
	s.mu.Lock()
	if s.dead {
		s.mu.Unlock()
		return false
	}
	s.dead = true
	socks := append([]*fStream(nil), s.socks...)
	s.mu.Unlock()
	s.f.mu.Lock()
	if s.f.byScid[s.Scid] == s {
		delete(s.f.byScid, s.Scid)
	}
	s.f.mu.Unlock()
	for _, st := range socks {
		st.close(true)
	}
	s.shell.writeShell(shellExit, []byte{code})
	s.shell.finish()
	return true
}
