package relay

// Redroid 화면 키보드(AOSP LatinIME) 켜기·끄기(기본은 끔, 문제가 생기면 사용자가 손으로 켠다).
// protocol/PROTOCOL.md "화면 키보드". 원하는 상태(want)는 STATE_DIR/ime 에 두고(없으면 off), 공유 서버가 뜰 때마다 `ime list -s` 로 보고
// 다르면 맞춘다(Redroid 재시작 뒤 LatinIME 이 되살아나도 다시 꺼지게). 시청자는 IME_SET 으로 want 를 바꾸고, 결과는 IME_STATE 로
// 붙어 있는 attach 시청자 모두에게 간다. 셸 명령은 아래 고정 글뿐이다(허용 IME 하나, 바뀌는 값 없음).

import (
	"errors"
	"fmt"
	"log"
	"net"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/adb"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
)

// 규약의 뜻은 "Redroid 화면 키보드 보이기" 켬/끔이다. 켬 = AOSP LatinIME(imeID)을 켜고 고른다.
// 끔 = LatinIME 을 끄고, 우리 원격 입력기(RemoteIme)가 깔려 있으면 그것을 켜고 고른다(imeOffRemoteCmd).
// 깔려 있지 않으면 LatinIME 을 끄기만 한다(imeOffCmd). 규약·파일 값(on|off)은 그대로다.
const (
	imeID       = "com.android.inputmethod.latin/.LatinIME"
	imeRemoteID = "io.github.tunameatball.scrcpyrelay.ime/.RemoteIme"
	// 보기: 깔린 것 --- 켜진 것 --- 고른 것(한 셸에서).
	imeLookCmd      = "ime list -a -s; echo ---; ime list -s; echo ---; settings get secure default_input_method"
	imeOnCmd        = "ime enable " + imeID + " && ime set " + imeID
	imeOffCmd       = "ime disable " + imeID
	imeOffRemoteCmd = "ime disable " + imeID + "; ime enable " + imeRemoteID + " && ime set " + imeRemoteID
	// 셸 한 번(연결 포함)의 상한, 그리고 일 하나(보기 → 바꾸기 → 다시 보기) 전체의 상한. 상한을 넘어도 IME_STATE(err=timeout)는 꼭 한 번 간다.
	imeTimeout   = 5 * time.Second
	imeOpTimeout = 10 * time.Second
	imeFile      = "ime"
)

// imeState 는 IME_STATE 한 줄: `state=on|off|unknown want=on|off by=… err=-|…`.
type imeState struct {
	state string // 실제(ime list -s): on|off|unknown(아직 못 봄·adb 실패)
	want  string // 원하는 상태: on|off
	by    string // want 를 마지막으로 바꾼 쪽: default|app:<접두>|web:<접두>
	err   string // 마지막 일의 오류: -|adb_fail|timeout
	// 원격 입력기: selected(골라 둠)|available(깔렸지만 안 고름)|absent(없음)|unknown. 칸은 끝에 더했다(받는 쪽은 모르는 칸을 넘긴다).
	remote string
}

func (s imeState) encode() []byte {
	r := s.remote
	if r == "" {
		r = "unknown"
	}
	return []byte(fmt.Sprintf("state=%s want=%s by=%s err=%s remote=%s", s.state, s.want, s.by, s.err, r))
}

// imeKeeper 는 want 를 지키고 바꾼다. 명령은 하나씩(run). shell 은 시험에서 바꾼다.
type imeKeeper struct {
	dir       string // STATE_DIR(비면 기억하지 않는다: 중계기를 다시 띄우면 off)
	shell     func(cmd string, d time.Duration) (string, error)
	broadcast func(p []byte)

	run sync.Mutex // 명령 차례
	mu  sync.Mutex // cur
	cur imeState
}

func newImeKeeper(adbAddr, dir string, broadcast func([]byte)) *imeKeeper {
	k := &imeKeeper{dir: dir, broadcast: broadcast, cur: imeState{state: "unknown", want: "off", by: "default", err: "-"}}
	k.shell = func(cmd string, d time.Duration) (string, error) {
		end := time.Now().Add(d)
		a, err := adb.Dial(adbAddr, d)
		if err != nil {
			return "", err
		}
		defer a.Close(nil)
		return a.Shell(cmd, time.Until(end))
	}
	k.load()
	log.Printf("ime start want=%s by=%s state_dir=%q", k.cur.want, k.cur.by, dir)
	return k
}

// load 는 STATE_DIR/ime(`on by=app:68f0` 꼴)를 읽는다. 없거나 틀리면 off.
func (k *imeKeeper) load() {
	if k.dir == "" {
		return
	}
	b, err := os.ReadFile(filepath.Join(k.dir, imeFile))
	if err != nil {
		if !errors.Is(err, os.ErrNotExist) {
			log.Printf("ime load_fail err=%q", err.Error())
		}
		return
	}
	f := strings.Fields(string(b))
	if len(f) >= 1 && (f[0] == "on" || f[0] == "off") {
		k.cur.want = f[0]
		if len(f) >= 2 && strings.HasPrefix(f[1], "by=") && validBy(f[1][3:]) {
			k.cur.by = f[1][3:]
		}
	}
}

func validBy(s string) bool {
	if s == "default" {
		return true
	}
	src, p, ok := strings.Cut(s, ":")
	return ok && (src == "app" || src == "web") && len(p) == 4 && strings.Trim(p, "0123456789abcdef") == ""
}

// save 는 want 를 STATE_DIR/ime 에 쓴다(임시 파일 → 이름 바꾸기).
func (k *imeKeeper) save(want, by string) {
	if k.dir == "" {
		return
	}
	tmp := filepath.Join(k.dir, imeFile+".tmp")
	if err := os.WriteFile(tmp, []byte(want+" by="+by+"\n"), 0o600); err != nil {
		log.Printf("ime save_fail err=%q", err.Error())
		return
	}
	if err := os.Rename(tmp, filepath.Join(k.dir, imeFile)); err != nil {
		log.Printf("ime save_fail err=%q", err.Error())
	}
}

func (k *imeKeeper) snapshot() imeState {
	k.mu.Lock()
	defer k.mu.Unlock()
	return k.cur
}

// parseImeList 는 `ime list -s` 출력에서 LatinIME 이 켜져 있는지.
func parseImeList(out string) bool { return hasLine(out, imeID) }

func hasLine(out, want string) bool {
	for _, l := range strings.Split(out, "\n") {
		if strings.TrimSpace(l) == want {
			return true
		}
	}
	return false
}

// imeLook 은 imeLookCmd 의 출력: 깔린 것 --- 켜진 것 --- 고른 것.
type imeLook struct {
	latinOn     bool
	remoteAvail bool
	remoteSel   bool
}

func parseImeLook(out string) (imeLook, error) {
	// `---` 줄로 셋으로 나눈다(목록이 비어 있어도).
	parts := []string{""}
	for _, l := range strings.Split(strings.ReplaceAll(out, "\r", ""), "\n") {
		if strings.TrimSpace(l) == "---" {
			parts = append(parts, "")
			continue
		}
		parts[len(parts)-1] += l + "\n"
	}
	if len(parts) != 3 {
		return imeLook{}, fmt.Errorf("ime look: %d parts", len(parts))
	}
	return imeLook{latinOn: hasLine(parts[1], imeID), remoteAvail: hasLine(parts[0], imeRemoteID),
		remoteSel: strings.TrimSpace(parts[2]) == imeRemoteID}, nil
}

func (l imeLook) remote() string {
	switch {
	case l.remoteSel:
		return "selected"
	case l.remoteAvail:
		return "available"
	}
	return "absent"
}

// fits 는 지금이 want 와 맞는지(끔이면 깔린 원격 입력기가 골라져 있어야 한다).
func (l imeLook) fits(want string) bool {
	if want == "on" {
		return l.latinOn
	}
	return !l.latinOn && (!l.remoteAvail || l.remoteSel)
}

func onOff(b bool) string {
	if b {
		return "on"
	}
	return "off"
}

func imeErr(err error) string {
	var ne net.Error
	if errors.As(err, &ne) && ne.Timeout() {
		return "timeout"
	}
	return "adb_fail"
}

// errImeDeadline: 일 하나의 상한(imeOpTimeout)을 넘었다.
var errImeDeadline = timeoutErr{}

type timeoutErr struct{}

func (timeoutErr) Error() string   { return "ime op deadline" }
func (timeoutErr) Timeout() bool   { return true }
func (timeoutErr) Temporary() bool { return true }

// run1 은 셸 한 번: 남은 시간과 imeTimeout 가운데 작은 것.
func (k *imeKeeper) run1(cmd string, end time.Time) (string, error) {
	d := time.Until(end)
	if d <= 0 {
		return "", errImeDeadline
	}
	if d > imeTimeout {
		d = imeTimeout
	}
	return k.shell(cmd, d)
}

// look 은 지금 상태를 본다(run 을 쥔 채).
func (k *imeKeeper) look(end time.Time) (imeLook, error) {
	out, err := k.run1(imeLookCmd, end)
	if err != nil {
		return imeLook{}, err
	}
	return parseImeLook(out)
}

// apply 는 want 로 맞추고(다르면) 다시 본다. was·now 는 앞뒤 상태.
func (k *imeKeeper) apply(want string) (was, now string, remote string, err error) {
	end := time.Now().Add(imeOpTimeout)
	l, err := k.look(end)
	if err != nil {
		return "unknown", "unknown", "unknown", err
	}
	was = onOff(l.latinOn)
	if l.fits(want) {
		return was, was, l.remote(), nil
	}
	cmd := imeOffCmd
	switch {
	case want == "on":
		cmd = imeOnCmd
	case l.remoteAvail:
		cmd = imeOffRemoteCmd
	}
	if _, err = k.run1(cmd, end); err != nil {
		return was, "unknown", "unknown", err
	}
	l, err = k.look(end)
	if err != nil {
		return was, "unknown", "unknown", err
	}
	return was, onOff(l.latinOn), l.remote(), nil
}

func (k *imeKeeper) finish(want, by, now, remote string, err error) imeState {
	k.mu.Lock()
	k.cur = imeState{state: now, want: want, by: by, err: "-", remote: remote}
	if err != nil {
		k.cur.err = imeErr(err)
	}
	st := k.cur
	k.mu.Unlock()
	if k.broadcast != nil {
		k.broadcast(st.encode())
	}
	return st
}

// sync 는 공유 서버가 뜰 때: want 와 다르면 맞춘다. 로그 `ime sync why=… want=… was=… now=… result=ok|fail ms=… err=…`.
func (k *imeKeeper) sync(why string) {
	k.run.Lock()
	defer k.run.Unlock()
	cur := k.snapshot()
	t0 := time.Now()
	was, now, remote, err := k.apply(cur.want)
	st := k.finish(cur.want, cur.by, now, remote, err)
	log.Printf("ime sync why=%s want=%s was=%s now=%s remote=%s result=%s ms=%d err=%s", why, st.want, was, now, remote, result(err, now == st.want),
		time.Since(t0).Milliseconds(), errText(err))
}

// set 은 시청자의 IME_SET: want 를 바꿔 저장하고 맞춘다. 로그 `ime set want=… by=… was=… now=… result=… ms=… err=…`.
func (k *imeKeeper) set(on bool, by string) {
	k.run.Lock()
	defer k.run.Unlock()
	want := onOff(on)
	k.save(want, by)
	t0 := time.Now()
	was, now, remote, err := k.apply(want)
	k.finish(want, by, now, remote, err)
	log.Printf("ime set want=%s by=%s was=%s now=%s remote=%s result=%s ms=%d err=%s", want, by, was, now, remote, result(err, now == want),
		time.Since(t0).Milliseconds(), errText(err))
}

func result(err error, match bool) string {
	if err != nil || !match {
		return "fail"
	}
	return "ok"
}

func errText(err error) string {
	if err == nil {
		return "-"
	}
	return fmt.Sprintf("%q", err.Error())
}

// ── 세션·서버 이음매 ──

// imeBy 는 IME_SET 을 보낸 쪽 이름(app:<접두>|web:<접두>).
func (ss *session) imeBy() string {
	if ss.web != nil {
		return fmt.Sprintf("web:%04x", ss.hello.Prefix)
	}
	return fmt.Sprintf("app:%04x", ss.hello.Prefix)
}

// onImeSet 은 조작 길의 IME_SET. attach 세션이 ready 된 뒤 1바이트(0 끔, 1 켬)만 받는다.
func (ss *session) onImeSet(p []byte) {
	if ss.viewer == nil || !ss.imeReady.Load() || len(p) != 1 || p[0] > 1 {
		ss.logf("ime_set_drop len=%d attach=%t ready=%t", len(p), ss.viewer != nil, ss.imeReady.Load())
		return
	}
	go ss.srv.ime.set(p[0] == 1, ss.imeBy())
}

// imeReadyNow 는 attach OK·W_OK 를 보낸 뒤: 이제부터 IME_STATE 를 받는다. 지금 상태를 먼저 한 번 보낸다.
// 앱은 HELLO bit4(1.0.2~)가 있을 때만: 옛 앱(1.0.1 이하)은 OK 를 따로 감싼 버퍼로 읽어 바로 뒤 틀을 잃고 어긋날 수 있다.
func (ss *session) imeReadyNow() {
	if !ss.hello.Ime {
		return
	}
	ss.imeReady.Store(true)
	_ = ss.sendCtrl(proto.TypeImeState, ss.srv.ime.snapshot().encode())
	if ss.hello.RemoteIme {
		ss.sendImeInfoLatest()
	}
}

// broadcastIme 는 ready 된 attach 시청자 모두에게 IME_STATE 를 보낸다(느린 시청자가 다른 시청자를 막지 않게 따로).
func (s *Server) broadcastIme(p []byte) {
	s.mu.Lock()
	targets := make([]*session, 0, len(s.sessions))
	for _, ss := range s.sessions {
		if ss.viewer != nil && ss.imeReady.Load() {
			targets = append(targets, ss)
		}
	}
	s.mu.Unlock()
	for _, ss := range targets {
		go func(ss *session) { _ = ss.sendCtrl(proto.TypeImeState, p) }(ss)
	}
}

// ── 원격 입력기: IME_EDIT 넘기기·IME_INFO 알리기 ──

func upDown(b bool) string {
	if b {
		return "up"
	}
	return "down"
}

// imeInfoOK 는 이 세션이 IME_INFO 를 받고 IME_EDIT 를 보낼 수 있는지(attach ready + 앱 HELLO bit5, 웹은 늘).
func (ss *session) imeInfoOK() bool {
	return ss.viewer != nil && ss.imeReady.Load() && ss.hello.RemoteIme
}

// onImeEdit 는 조작 길의 IME_EDIT: 입력기가 붙어 있으면 그대로 넘긴다. 글은 남기지 않는다(넘기지 못한 수만, 세션마다 첫 번만 줄).
func (ss *session) onImeEdit(p []byte) {
	ss.imeEditN.Add(1)
	if !ss.imeInfoOK() || len(p) < 5 {
		ss.imeEditNotReady.Add(1)
		ss.logf("ime_edit_drop why=not_ready len=%d", len(p))
		return
	}
	if err := ss.srv.imeLink.send(p); err != nil {
		if ss.imeDropN.Add(1) == 1 {
			ss.logf("ime_edit_drop why=%q op=%d", err.Error(), p[0])
		}
	}
}

// broadcastImeInfo 는 입력기 길이 up·down 으로 바뀔 때 받을 수 있는 시청자 모두에게.
func (s *Server) broadcastImeInfo() {
	p := s.imeLink.info()
	s.mu.Lock()
	targets := make([]*session, 0, len(s.sessions))
	for _, ss := range s.sessions {
		if ss.imeInfoOK() {
			targets = append(targets, ss)
		}
	}
	s.mu.Unlock()
	_ = p
	for _, ss := range targets {
		go ss.sendImeInfoLatest()
	}
}

// sendImeInfoLatest 는 지금(보낼 때) 의 IME_INFO 를 보낸다. 세션마다 한 번에 하나씩, 보낼 때 마지막 값을 다시 읽으므로 여러 번 바뀐 것이
// 뒤섞여 도착해도 시청자가 마지막으로 받는 것은 늘 마지막 값이다(포커스 줄이 순서가 바뀌어 앱이 칸을 닫았다, 에뮬레이터에서 봤다).
// 앞서 보낸 것과 같으면 보내지 않는다.
func (ss *session) sendImeInfoLatest() {
	ss.imeInfoMu.Lock()
	defer ss.imeInfoMu.Unlock()
	p := ss.srv.imeLink.info()
	if string(p) == ss.imeInfoLast {
		return
	}
	if ss.sendCtrl(proto.TypeImeInfo, p) == nil {
		ss.imeInfoLast = string(p)
	}
}
