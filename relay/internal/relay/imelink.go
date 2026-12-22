package relay

// Redroid 전용 입력기(RemoteIme)와의 길: adb `localabstract:rv-ime`(protocol/PROTOCOL.md "Remote input method").
// 중계기가 늘 붙어 있으려 하고(시청자가 없어도, 가볍다), 끊기면 0.5초 → 10초로 늘려 가며 다시 붙는다.
// 붙어 있으면(up) 시청자의 IME_EDIT 를 그대로 넘기고, up·down 이 바뀌면 시청자에게 IME_INFO 로 알린다.
// 글은 로그에 남기지 않는다: 편집 수·op 종류만.
//
// 이름 선점 대책: HELLO 를 받은 뒤 새 nonce 를 `am broadcast -n …/.NonceReceiver`(INJECT_EVENTS 로 막힌 받는 쪽,
// 명시 컴포넌트)로 보내고, 소켓으로 도전값을 보내 HMAC-SHA256(nonce, "rv-ime-auth-v1" ‖ 도전값) 답을 확인한다. 같은 셸에서
// default_input_method 가 우리 입력기인지도 본다. 답이 없거나 틀리면(옛 입력기·이름을 먼저 차지한 다른 앱) up 으로 두지 않고 끊는다.
// nonce·답은 로그에 남기지 않는다.

import (
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"log"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/adb"
)

const (
	imeSocket      = "localabstract:rv-ime"
	imeLinkMinWait = 500 * time.Millisecond
	imeLinkMaxWait = 10 * time.Second
	imeLinkPing    = 5 * time.Second
	imeLinkDead    = 15 * time.Second
	imeLinkOpen    = 3 * time.Second

	// IME 틀(android/ime Wire.kt 와 같다)
	imeTHello   = 0x01
	imeTState   = 0x02
	imeTAuthMac = 0x03
	imeTEdit    = 0x10
	imeTPing    = 0x11
	imeTPong    = 0x12
	imeTAuth    = 0x13

	// nonce 핸드셰이크. 셸 글은 고정(바뀌는 값은 nonce 16진 64자뿐). 출력은 default_input_method 한 줄.
	imeNonceCmd   = "am broadcast -n " + imeNonceID + " --es n %s >/dev/null 2>&1; " + imeDefaultCmd
	imeDefaultCmd = "settings get secure default_input_method"
	imeAuthLabel  = "rv-ime-auth-v1"
	imeNonceBytes = 32
	imeChalBytes  = 16
)

var errImeDown = errors.New("ime link down")

type imeLink struct {
	adbAddr  string
	onChange func(up bool) // up·down 이 바뀔 때(시청자에게 IME_INFO)
	stop     chan struct{}

	mu       sync.Mutex
	st       *adb.Stream
	conn     *adb.Conn
	up       bool
	hello    string
	state    string // IME 가 마지막으로 알린 STATE 한 줄(포커스·종류, 글 없음)
	ver      int64  // 붙은 입력기의 versionCode(HELLO vc=, 없으면 STATE ver=). 모르면 0
	lastPong atomic.Int64
	edits    atomic.Int64
	wmu      sync.Mutex // 쓰기 차례(편집·PING)

	// 누계(중계기 1분 stats 줄이 델타로 쓴다)
	upN, downN, rejectN, editsAll atomic.Int64
	lastReject                    atomic.Value // string: 마지막 거절 까닭(health·시험용)
}

func newImeLink(adbAddr string, onChange func(bool)) *imeLink {
	return &imeLink{adbAddr: adbAddr, onChange: onChange, stop: make(chan struct{})}
}

// isUp 은 지금 편집을 넘길 수 있는지.
func (l *imeLink) isUp() bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.up
}

// info 는 IME_INFO 한 줄. down 이면 `ime=down`, up 이면 `ime=up focus= show= kind= action= sid= ime_top= disp_h= comp=`
// (입력기 STATE 에서 이 칸들만 옮긴다 — 글·힌트는 원래 없다). 칸은 끝에만 더한다(받는 쪽은 모르는 칸을 넘긴다).
func (l *imeLink) info() []byte {
	l.mu.Lock()
	defer l.mu.Unlock()
	if !l.up {
		return []byte("ime=down")
	}
	return []byte("ime=up" + focusFields(l.state))
}

// focusFields 는 입력기 STATE 한 줄에서 IME_INFO 로 옮길 칸(focus·show·kind·action·sid·ime_top·disp_h·comp)만, 정해진 차례로. 없는 칸은 기본값.
func focusFields(state string) string {
	kv := map[string]string{"focus": "0", "show": "0", "kind": "none", "action": "0", "sid": "0", "ime_top": "0", "disp_h": "0", "comp": "0"}
	for _, w := range strings.Fields(sanitizeState(state)) {
		k, v, ok := strings.Cut(w, "=")
		if _, want := kv[k]; ok && want && v != "" && len(v) <= 16 {
			kv[k] = v
		}
	}
	// ime_top·disp_h: 입력기 띠 윗변과 화면 높이(기기 px). 모르면 0. 클라이언트가 가로 화면에서 영상을 밀어 올릴 때 쓴다.
	return " focus=" + kv["focus"] + " show=" + kv["show"] + " kind=" + kv["kind"] + " action=" + kv["action"] + " sid=" + kv["sid"] +
		" ime_top=" + kv["ime_top"] + " disp_h=" + kv["disp_h"] + " comp=" + kv["comp"]
}

// send 는 시청자의 IME_EDIT payload 를 IME 로 넘긴다.
func (l *imeLink) send(p []byte) error {
	l.mu.Lock()
	st, up := l.st, l.up
	l.mu.Unlock()
	if !up || st == nil {
		return errImeDown
	}
	if err := l.write(st, imeTEdit, p); err != nil {
		return err
	}
	l.edits.Add(1)
	l.editsAll.Add(1)
	return nil
}

// version 은 붙은 입력기의 versionCode(내려가 있으면 마지막으로 본 값, 본 적 없으면 0).
func (l *imeLink) version() int64 {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.ver
}

// imeCounts 는 1분 stats 줄의 누계(시청자 STATS 는 지금 값만 쓴다).
type imeCounts struct{ up, down, reject, edits int64 }

func (l *imeLink) counts() imeCounts {
	return imeCounts{l.upN.Load(), l.downN.Load(), l.rejectN.Load(), l.editsAll.Load()}
}

func (l *imeLink) write(st *adb.Stream, typ byte, p []byte) error {
	b := make([]byte, 5+len(p))
	b[0] = typ
	binary.BigEndian.PutUint32(b[1:], uint32(len(p)))
	copy(b[5:], p)
	l.wmu.Lock()
	defer l.wmu.Unlock()
	_, err := st.Write(b)
	return err
}

func (l *imeLink) close() {
	select {
	case <-l.stop:
	default:
		close(l.stop)
	}
	l.mu.Lock()
	c := l.conn
	l.mu.Unlock()
	if c != nil {
		c.Close(nil)
	}
}

// run 은 붙기·다시 붙기 고리. Server 가 고루틴으로 돌린다.
func (l *imeLink) run() {
	wait := imeLinkMinWait
	lastErr := ""
	for {
		select {
		case <-l.stop:
			return
		default:
		}
		t0 := time.Now()
		err := l.once()
		if err != nil {
			// 입력기가 없을 때 10초마다 같은 줄이 쌓이지 않게: 까닭이 바뀔 때만 남긴다.
			if e := err.Error(); e != lastErr {
				if strings.HasPrefix(e, "reject ") {
					// nonce 핸드셰이크 거절: 까닭이 바뀔 때만 한 줄, 수는 1분 stats 의 ime_reject_n.
					log.Printf("ime_link %s reject_n=%d next_s=%.1f", e, l.rejectN.Load(), wait.Seconds())
				} else {
					log.Printf("ime_link absent err=%q next_s=%.1f", e, wait.Seconds())
				}
				lastErr = e
			}
		} else {
			lastErr = ""
		}
		if time.Since(t0) > imeLinkDead {
			wait = imeLinkMinWait // 오래 붙어 있다 끊겼으면 바로 다시
		}
		select {
		case <-l.stop:
			return
		case <-time.After(wait):
		}
		if wait *= 2; wait > imeLinkMaxWait {
			wait = imeLinkMaxWait
		}
	}
}

// once 는 한 번 붙어 끊길 때까지. 붙지도 못했으면 그 오류, 붙었다 끊겼으면 nil.
func (l *imeLink) once() error {
	a, err := adb.Dial(l.adbAddr, imeLinkOpen)
	if err != nil {
		return fmt.Errorf("adb: %w", err)
	}
	defer a.Close(nil)
	st, err := a.Open(imeSocket, imeLinkOpen)
	if err != nil {
		return err
	}
	// HELLO 를 3초 안에(읽기에 기한이 없어 연결째 닫아 깨운다).
	timer := time.AfterFunc(imeLinkOpen, func() { a.Close(errors.New("hello timeout")) })
	typ, p, err := readImeFrame(st)
	timer.Stop()
	if err != nil || typ != imeTHello {
		return fmt.Errorf("hello: type=%d err=%v", typ, err)
	}
	hello := sanitizeHello(string(p))
	rej, early := l.auth(a, st)
	if rej != "" {
		l.rejectN.Add(1)
		l.lastReject.Store(rej)
		return fmt.Errorf("reject why=%s hello=%q%s", rej, hello, rejectHint(rej, hello))
	}
	t0 := time.Now()
	l.mu.Lock()
	l.st, l.conn, l.up, l.hello, l.state = st, a, true, hello, early
	if v := helloVC(hello); v > 0 {
		l.ver = v
	}
	l.mu.Unlock()
	l.upN.Add(1)
	l.lastPong.Store(time.Now().UnixMilli())
	l.edits.Store(0)
	log.Printf("ime_link up hello=%q", hello)
	l.onChange(true)

	done := make(chan struct{})
	go l.pinger(st, a, done)
	var slog imeStateLog // 링크(입력기 연결)마다 새로
	why := "eof"
	for {
		typ, p, err := readImeFrame(st)
		if err != nil {
			if !errors.Is(err, io.EOF) {
				why = err.Error()
			}
			break
		}
		switch typ {
		case imeTState:
			s := string(p)
			l.mu.Lock()
			before := focusFields(l.state)
			l.state = s
			if v := helloVC(stateMap(s)["ver"]); v > 0 && l.ver == 0 {
				l.ver = v // HELLO 에 vc 가 없으면 STATE 의 ver=
			}
			l.mu.Unlock()
			// 시청자(IME_INFO)에는 포커스 칸이 바뀌었을 때만 알린다(why 만 다른 STATE 는 넘긴다).
			// 로그는 그 밖에 입력기 사건(why=edit_drop·connect, 누계가 바뀜)도 남긴다(5초에 한 줄까지).
			changed := focusFields(s) != before
			if slog.want(s, changed, time.Now()) {
				log.Printf("ime_link state %s", sanitizeState(s))
			}
			if changed {
				l.onChange(true)
			}
		case imeTPong:
			l.lastPong.Store(time.Now().UnixMilli())
		}
	}
	close(done)
	l.mu.Lock()
	l.st, l.conn, l.up = nil, nil, false
	l.mu.Unlock()
	l.downN.Add(1)
	log.Printf("ime_link down why=%q secs=%.0f edits=%d", why, time.Since(t0).Seconds(), l.edits.Load())
	l.onChange(false)
	return nil
}

// auth 는 nonce 핸드셰이크. 통과하면 "", 아니면 거절 까닭. 답을 기다리는 동안 온 STATE(입력기는 HELLO 바로 뒤
// why=connect 를 보낸다)는 마지막 것을 early 로 돌려준다(up 뒤 첫 상태). 거절 까닭:
//   - nonce_fail: nonce 를 보내는 셸이 실패(adb)
//   - not_default: default_input_method 가 우리 입력기가 아니다
//   - no_mac: 3초 안에 답이 없거나 빈 답(옛 입력기·nonce 를 받지 못함)
//   - mac_bad: 답이 틀림(이름을 먼저 차지한 다른 앱 등)
//   - write_fail·rand_fail: 소켓 쓰기·난수 오류
//
// 셸은 이 adb 연결에 새 길로 연다(5초 넘으면 연결째 닫힌다: 어차피 거절이다).
func (l *imeLink) auth(a *adb.Conn, st *adb.Stream) (why, early string) {
	nonce := make([]byte, imeNonceBytes)
	chal := make([]byte, imeChalBytes)
	if _, err := rand.Read(nonce); err != nil {
		return "rand_fail", ""
	}
	if _, err := rand.Read(chal); err != nil {
		return "rand_fail", ""
	}
	out, err := a.Shell(fmt.Sprintf(imeNonceCmd, hex.EncodeToString(nonce)), imeTimeout)
	if err != nil {
		return "nonce_fail", "" // 오류 글에 명령(nonce)이 섞이지 않게 까닭만
	}
	if def := strings.TrimSpace(out); def != imeRemoteID {
		return "not_default", ""
	}
	if l.write(st, imeTAuth, chal) != nil {
		return "write_fail", ""
	}
	// 답(AUTH_MAC)이 올 때까지 3초. 그 사이 STATE 는 모아 두고 다른 틀은 넘긴다. 옛 입력기는 도전값을 모르는 틀로 넘겨 답이 없다.
	timer := time.AfterFunc(imeLinkOpen, func() { a.Close(errors.New("auth timeout")) })
	defer timer.Stop()
	for {
		typ, p, err := readImeFrame(st)
		switch {
		case err != nil:
			return "no_mac", ""
		case typ == imeTState:
			early = string(p)
			continue
		case typ != imeTAuthMac:
			continue
		case len(p) == 0:
			return "no_mac", ""
		case !hmac.Equal(p, imeAuthMAC(nonce, chal)):
			return "mac_bad", ""
		}
		return "", early
	}
}

// rejectHint 는 거절 줄 끝에 붙이는 "무엇을 하면 되나". 핸드셰이크를 모르는 옛 입력기(HELLO 에 vc 가 없다)는 답하지 않아 no_mac 이 된다:
// 이때 글은 예전 길(키 주입·클립보드)로 들어가 겉으로 까닭을 알 수 없으니 로그에 적는다.
func rejectHint(why, hello string) string {
	if why == "no_mac" && helloVC(hello) == 0 {
		return ` hint="old input method: install the new android/ime build (0.2.1 or later), text uses key injection until then"`
	}
	return ""
}

// imeAuthMAC = HMAC-SHA256(key=nonce, "rv-ime-auth-v1" ‖ 도전값)(protocol/ime_vectors.json "auth", 입력기 ImeAuth 와 같다).
func imeAuthMAC(nonce, chal []byte) []byte {
	m := hmac.New(sha256.New, nonce)
	m.Write([]byte(imeAuthLabel))
	m.Write(chal)
	return m.Sum(nil)
}

// sanitizeHello 는 HELLO 를 로그에 싣기 전에 k=v 낱말(영숫자·_·.·=)만 남긴다.
func sanitizeHello(s string) string {
	f := strings.Fields(s)
	out := f[:0]
	for _, w := range f {
		if len(w) <= 40 && strings.Trim(w, "abcdefghijklmnopqrstuvwxyz0123456789_.=") == "" {
			out = append(out, w)
		}
	}
	return strings.Join(out, " ")
}

// helloVC 는 HELLO 의 vc= 값(또는 숫자 글 하나). 없거나 틀리면 0.
func helloVC(s string) int64 {
	for _, w := range strings.Fields(s) {
		if v, ok := strings.CutPrefix(w, "vc="); ok {
			s = v
			break
		}
	}
	var n int64
	if s == "" || len(s) > 9 {
		return 0
	}
	for _, c := range s {
		if c < '0' || c > '9' {
			return 0
		}
		n = n*10 + int64(c-'0')
	}
	return n
}

func (l *imeLink) pinger(st *adb.Stream, a *adb.Conn, done chan struct{}) {
	t := time.NewTicker(imeLinkPing)
	defer t.Stop()
	for {
		select {
		case <-done:
			return
		case <-t.C:
			if time.Since(time.UnixMilli(l.lastPong.Load())) > imeLinkDead {
				a.Close(errors.New("no pong"))
				return
			}
			var b [8]byte
			binary.BigEndian.PutUint64(b[:], uint64(time.Now().UnixMilli()))
			if l.write(st, imeTPing, b[:]) != nil {
				a.Close(errors.New("ping write"))
				return
			}
		}
	}
}

// imeStateGap: 포커스가 바뀌지 않은 STATE 줄(why=edit_drop, 누계 바뀜)은 링크마다 5초에 한 줄까지.
const imeStateGap = 5 * time.Second

// imeCounterKeys 는 입력기 STATE 끝의 문제 누계 칸(입력기 ImeCounters). 지난 로그 줄 뒤로 바뀌면 남긴다.
// edits_n(보통 입력 수)은 넣지 않는다: 치는 동안 5초마다 줄이 나지 않게(문제가 생기면 그 줄에 edits_n 도 함께 실린다).
var imeCounterKeys = []string{"drop_no_ic_n", "commit_fail_n", "stale_n", "bad_n"}

// imeStateLog 는 STATE 줄을 중계기 로그에 남길지 정한다(once 고루틴 하나만 쓴다). 줄은 받은 그대로(sanitizeState).
//   - 포커스 칸이 바뀜: 늘(5초 셈에 넣지 않는다).
//   - why=connect 이고 create_at 이 앞과 다름(입력기 프로세스가 새로 떴다): 늘.
//   - why=edit_drop(입력기가 5초에 한 번까지 보낸다)·why=connect·누계가 바뀜: 앞 줄(이 갈래) 뒤로 5초가 지났을 때만.
type imeStateLog struct {
	lastAt     time.Time // 이 갈래로 마지막 쓴 때
	lastCnt    string    // 마지막으로 쓴 줄의 누계 칸
	lastCreate string    // 마지막으로 쓴 줄의 create_at
}

func (g *imeStateLog) want(s string, focusChanged bool, now time.Time) bool {
	f := stateMap(s)
	cnt := fieldsOf(f, imeCounterKeys)
	why, create := f["why"], f["create_at"]
	ok := focusChanged || (why == "connect" && create != "" && create != g.lastCreate)
	if !ok && (why == "edit_drop" || why == "connect" || cnt != g.lastCnt) && now.Sub(g.lastAt) >= imeStateGap {
		ok = true
		g.lastAt = now
	}
	if ok {
		g.lastCnt = cnt
		if create != "" {
			g.lastCreate = create
		}
	}
	return ok
}

// stateMap 은 STATE 줄(sanitizeState 뒤)의 k=v 칸.
func stateMap(s string) map[string]string {
	m := map[string]string{}
	for _, w := range strings.Fields(sanitizeState(s)) {
		if k, v, ok := strings.Cut(w, "="); ok {
			m[k] = v
		}
	}
	return m
}

// fieldsOf 는 [keys] 칸을 정한 차례로 "k=v k=v"(없는 칸은 뺀다).
func fieldsOf(m map[string]string, keys []string) string {
	var b strings.Builder
	for _, k := range keys {
		if v, ok := m[k]; ok {
			b.WriteString(k + "=" + v + " ")
		}
	}
	return b.String()
}

// sanitizeState 는 IME STATE 한 줄을 로그에 싣기 전에 k=v 낱말(영숫자·_·=·x)만 남긴다(글이 섞여 오지 않게 한 번 더).
func sanitizeState(s string) string {
	f := strings.Fields(s)
	out := f[:0]
	for _, w := range f {
		if len(w) <= 40 && strings.Trim(w, "abcdefghijklmnopqrstuvwxyz0123456789_=x") == "" {
			out = append(out, w)
		}
	}
	return strings.Join(out, " ")
}

func readImeFrame(r io.Reader) (byte, []byte, error) {
	var h [5]byte
	if _, err := io.ReadFull(r, h[:]); err != nil {
		return 0, nil, err
	}
	n := binary.BigEndian.Uint32(h[1:])
	if n > 1<<20 {
		return 0, nil, fmt.Errorf("ime frame too large: %d", n)
	}
	p := make([]byte, n)
	if _, err := io.ReadFull(r, p); err != nil {
		return 0, nil, err
	}
	return h[0], p, nil
}
