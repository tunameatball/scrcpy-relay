package hub

import (
	"bytes"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/adb"
	"github.com/tunameatball/scrcpy-relay/relay/internal/fakeadb"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
	"github.com/tunameatball/scrcpy-relay/relay/internal/testutil"
)

// tviewer 는 시험용 시청자: 대기열을 꺼내 모은다(drain 을 부르기 전에는 꺼내지 않는다 = 느린 시청자).
type tviewer struct {
	v      *Viewer
	done   chan struct{}
	once   sync.Once
	kicked chan string
	mu     sync.Mutex
	video  []Item
	audio  []Item
}

func newTViewer(name string, prefix uint16, audio bool) *tviewer {
	tv := &tviewer{done: make(chan struct{}), kicked: make(chan string, 4)}
	tv.v = NewViewer(name, prefix, audio, proto.AudioCodecRaw, tv.done, func(why string) { tv.kicked <- why; tv.close() })
	return tv
}

func (tv *tviewer) close() { tv.once.Do(func() { close(tv.done) }) }

func (tv *tviewer) drain() {
	go func() {
		for {
			it, ok := tv.v.vq.pop(tv.done)
			if !ok {
				return
			}
			tv.mu.Lock()
			tv.video = append(tv.video, it)
			tv.mu.Unlock()
		}
	}()
	if tv.v.aq != nil {
		go func() {
			for {
				it, ok := tv.v.aq.pop(tv.done)
				if !ok {
					return
				}
				tv.mu.Lock()
				tv.audio = append(tv.audio, it)
				tv.mu.Unlock()
			}
		}()
	}
}

func (tv *tviewer) videos() []Item {
	tv.mu.Lock()
	defer tv.mu.Unlock()
	return append([]Item(nil), tv.video...)
}

func (tv *tviewer) audios() []Item {
	tv.mu.Lock()
	defer tv.mu.Unlock()
	return append([]Item(nil), tv.audio...)
}

func (tv *tviewer) waitVideo(t *testing.T, n int) []Item {
	t.Helper()
	testutil.WaitFor(t, fmt.Sprintf("%d video items", n), 5*time.Second, func() bool { return len(tv.videos()) >= n })
	return tv.videos()
}

var defParams = proto.ServerParams{MaxFps: 60, MaxSize: 0}

// newTestHub 는 adbd 흉내([adbAddr])에 붙는 Hub. 시험이 끝나면 서버를 끝내고 끝내기를 기다린다(중계기 Shutdown 과 같다).
func newTestHub(t *testing.T, adbAddr string, idle time.Duration) *Hub {
	h := New(Config{AdbAddr: adbAddr, Idle: idle})
	t.Cleanup(func() {
		h.Shutdown()
		deadline := time.Now().Add(h.cfg.KillTimeout + time.Second)
		for h.Pending() > 0 && time.Now().Before(deadline) {
			time.Sleep(20 * time.Millisecond)
		}
	})
	return h
}

func join(t *testing.T, h *Hub, tv *tviewer, p proto.ServerParams, apply bool) JoinInfo {
	t.Helper()
	info, err := h.Join(tv.v, p, apply, 10*time.Second)
	if err != nil {
		t.Fatalf("join %s: %v", tv.v.name, err)
	}
	return info
}

// 늦게 붙는 시청자는 세션 메타 → 설정 → GOP(마지막 키프레임부터) 를 먼저, 그다음 지금 패킷을 받는다. 소리는 코덱 → 설정.
func TestHubLateJoinGetsGOPFirst(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	h := newTestHub(t, f.Addr(), 0)
	a := newTViewer("a", 1, true)
	info := join(t, h, a, defParams, false)
	if info.Name != "redroid14_x86_64" || info.VideoCodec != 0x68323634 || info.Viewers != 1 || info.Params != (proto.ServerParams{MaxFps: 60, BitRateKbps: proto.DefaultBitRateKbps}) {
		t.Fatalf("%+v", info)
	}
	a.drain()
	inst := f.Instance(0)
	inst.SendVideo(proto.ScrcpyConfig, testutil.SPSPPS())
	inst.SendVideo(1000, testutil.PFrame(100)) // 키프레임 전: GOP 에 들지 않는다
	inst.SendVideo(16667, testutil.IDRFrame(5000))
	inst.SendVideo(33334, testutil.PFrame(800))
	inst.SendVideo(50000, testutil.PFrame(900))
	inst.SendAudio(proto.ScrcpyConfig, []byte{0x11, 0x90}) // raw 에는 없지만 트랙의 설정 기억을 본다
	inst.SendAudio(21333, bytes.Repeat([]byte{7}, 300))
	// 첫 시청자도 키프레임 전 P 프레임은 받지 않는다(풀 수 없다): 메타·설정·키·P·P.
	if got := a.waitVideo(t, 5); got[2].p.Head != 16667 {
		t.Fatalf("first viewer got %x before key", got[2].p.Head)
	}

	testutil.WaitFor(t, "a audio", 3*time.Second, func() bool { return len(a.audios()) >= 3 })
	b := newTViewer("b", 2, true)
	info = join(t, h, b, defParams, false)
	if info.Viewers != 2 || info.AudioCodec != proto.AudioCodecRaw {
		t.Fatalf("viewers %d", info.Viewers)
	}
	b.drain()
	inst.SendVideo(66667, testutil.PFrame(700))
	got := b.waitVideo(t, 6)
	wantHeads := []uint64{proto.ScrcpySession | 1536, proto.ScrcpyConfig, 16667, 33334, 50000, 66667}
	for i, h := range wantHeads {
		if got[i].p.Head != h {
			t.Fatalf("item %d head %x want %x (all %d)", i, got[i].p.Head, h, len(got))
		}
	}
	if got[0].p.N != 720 || !bytes.Equal(got[1].p.Data, testutil.SPSPPS()) || !bytes.Equal(got[2].p.Data, testutil.IDRFrame(5000)) {
		t.Fatal("prefill content differs")
	}
	if b.v.GopMs() < 0 {
		t.Fatalf("gop_ms %d", b.v.GopMs())
	}
	testutil.WaitFor(t, "audio prefill", 3*time.Second, func() bool { return len(b.audios()) >= 2 })
	au := b.audios()
	if au[0].kind != qAudioCodec || au[0].codec != proto.CodecRaw || au[1].p.Head != proto.ScrcpyConfig || !bytes.Equal(au[1].p.Data, []byte{0x11, 0x90}) {
		t.Fatalf("audio prefill %+v", au[:2])
	}
	for _, x := range au {
		if x.p.Head == 21333 {
			t.Fatal("old audio frame replayed to late joiner")
		}
	}
	if !strings.Contains(logs.String(), "shared start scid=7fff") || !strings.Contains(logs.String(), "fps=60 audio_codec=raw max_size=0") {
		t.Fatalf("no start line:\n%s", logs)
	}
	if n, st := h.Status(); n != 2 || st != StateUp {
		t.Fatalf("status %d %s", n, st)
	}
}

// 느린 시청자는 자기 대기열만 넘쳐 다음 키프레임까지 건너뛴다. 빠른 시청자는 모두 받는다.
func TestHubSlowViewerSkipsToKey(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	h := newTestHub(t, f.Addr(), 0)
	slow := newTViewer("slow", 1, false)
	fast := newTViewer("fast", 2, false)
	join(t, h, slow, defParams, false)
	join(t, h, fast, defParams, false)
	slow.v.vq.mu.Lock()
	slow.v.vq.maxBytes = 1 << 20 // 시험은 1MB 로(규칙은 같다)
	slow.v.vq.mu.Unlock()
	fast.drain()
	inst := f.Instance(0)
	inst.SendVideo(1, testutil.IDRFrame(1000))
	for i := 0; i < 10; i++ {
		inst.SendVideo(uint64(100+i), testutil.PFrame(200_000))
	}
	inst.SendVideo(999, testutil.IDRFrame(1000))
	inst.SendVideo(1000, testutil.PFrame(10))
	got := fast.waitVideo(t, 1+1+10+2)
	if got[len(got)-1].p.Head != 1000 {
		t.Fatalf("fast viewer last %d", got[len(got)-1].p.Head)
	}
	skipN, dropN := slow.v.vq.counts()
	if skipN != 1 || dropN < 5 {
		t.Fatalf("slow skip_to_key_n=%d drop=%d", skipN, dropN)
	}
	slow.drain()
	sg := slow.waitVideo(t, 3)
	// 세션 메타는 남고, 그다음 새 키프레임부터.
	if sg[0].p.Head != proto.ScrcpySession|1536 || sg[1].p.Head != 999 || sg[2].p.Head != 1000 {
		heads := []uint64{}
		for _, x := range sg {
			heads = append(heads, x.p.Head)
		}
		t.Fatalf("slow viewer got %v", heads)
	}
}

// 대기열 나이(2초 규칙)로도 건너뛴다.
func TestPktQueueAgeSkip(t *testing.T) {
	q := newPktQueue(true, 1<<30, 50*time.Millisecond)
	q.push(Item{p: proto.Packet{Head: proto.ScrcpySession}})
	q.push(Item{p: proto.Packet{Head: 1, Data: testutil.IDRFrame(10)}, key: true})
	time.Sleep(80 * time.Millisecond)
	q.push(Item{p: proto.Packet{Head: 2, Data: testutil.PFrame(10)}})
	q.push(Item{p: proto.Packet{Head: 3, Data: testutil.PFrame(10)}}) // 건너뛰는 중: 버린다
	q.push(Item{p: proto.Packet{Head: 4, Data: testutil.IDRFrame(10)}, key: true})
	var heads []uint64
	for len(q.items) > 0 {
		it, _ := q.pop(nil)
		heads = append(heads, it.p.Head)
	}
	if fmt.Sprint(heads) != fmt.Sprint([]uint64{proto.ScrcpySession, 4}) || q.skipN != 1 || q.dropN != 3 {
		t.Fatalf("heads %v skip %d drop %d", heads, q.skipN, q.dropN)
	}
	// 소리: 넘치면 오래된 것부터 버리고 코덱·설정은 남긴다.
	aq := newPktQueue(false, 100, time.Hour)
	aq.push(Item{kind: qAudioCodec, codec: 1})
	aq.push(Item{kind: qAudio, p: proto.Packet{Head: proto.ScrcpyConfig, Data: []byte{1}}})
	for i := 0; i < 5; i++ {
		aq.push(Item{kind: qAudio, p: proto.Packet{Head: uint64(10 + i), Data: make([]byte, 30)}})
	}
	var kinds []string
	for len(aq.items) > 0 {
		it, _ := aq.pop(nil)
		kinds = append(kinds, fmt.Sprintf("%d:%x", it.kind, it.p.Head))
	}
	// 코덱 4 + 설정 13 = 17 은 남고, 42B 프레임은 83B 안에 하나만 든다.
	if got := strings.Join(kinds, " "); got != "2:0 1:4000000000000000 1:e" || aq.dropN != 4 {
		t.Fatalf("audio queue %q drop %d", got, aq.dropN)
	}
}

// 여러 시청자의 CTRL 은 조작 소켓 하나에 틀 하나씩 통째로 들어간다(adb WRTE 둘로 나뉘는 큰 틀도).
func TestHubCtrlSerialized(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	h := newTestHub(t, f.Addr(), 0)
	a := newTViewer("a", 1, false)
	b := newTViewer("b", 2, false)
	join(t, h, a, defParams, false)
	join(t, h, b, defParams, false)
	inst := f.Instance(0)
	const size = adb.MaxData + 1000
	var wg sync.WaitGroup
	for g := 0; g < 2; g++ {
		wg.Add(1)
		go func(g int) {
			defer wg.Done()
			for i := 0; i < 8; i++ {
				if err := h.Ctrl(bytes.Repeat([]byte{byte(g*16 + i + 1)}, size)); err != nil {
					t.Error(err)
				}
			}
		}(g)
	}
	wg.Wait()
	inst.SendDevice([]byte("clipboard")) // 기기 메시지는 버린다(막히지 않는다)
	testutil.WaitFor(t, "ctrl bytes", 5*time.Second, func() bool { return len(inst.Ctrl()) == 16*size })
	c := inst.Ctrl()
	seen := map[byte]bool{}
	for off := 0; off < len(c); off += size {
		v := c[off]
		if seen[v] || !bytes.Equal(c[off:off+size], bytes.Repeat([]byte{v}, size)) {
			t.Fatalf("frame at %d mixed or repeated (%d)", off, v)
		}
		seen[v] = true
	}
}

// 마지막 시청자가 나가면 SharedIdle 뒤 서버를 끝낸다. 그 사이 다시 붙으면 같은 서버를 쓴다.
func TestHubIdleStop(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	h := newTestHub(t, f.Addr(), 300*time.Millisecond)
	a := newTViewer("a", 1, false)
	join(t, h, a, defParams, false)
	inst := f.Instance(0)
	h.Leave(a.v)
	time.Sleep(100 * time.Millisecond)
	b := newTViewer("b", 2, false)
	join(t, h, b, defParams, false)
	time.Sleep(400 * time.Millisecond)
	if f.Instances() != 1 || inst.IsDead() || strings.Contains(logs.String(), "shared stop") {
		t.Fatal("server stopped while a viewer was back")
	}
	h.Leave(b.v)
	testutil.WaitFor(t, "idle stop", 3*time.Second, func() bool { return inst.IsDead() })
	if !strings.Contains(logs.String(), "shared stop why=idle idle_s=0") {
		t.Fatalf("no stop line:\n%s", logs)
	}
	if got := f.KillCmds(); len(got) != 1 || got[0] != fmt.Sprintf(fakeadb.KillTemplate, inst.Scid) {
		t.Fatalf("kills %q", got)
	}
	testutil.WaitFor(t, "kill line", 3*time.Second, func() bool {
		return strings.Contains(logs.String(), "shared server_kill scid="+inst.Scid+" result=ok n=1")
	})
	if n, st := h.Status(); n != 0 || st != StateDown {
		t.Fatalf("status %d %s", n, st)
	}
	// 다음 시청자는 새 서버를 띄운다.
	c := newTViewer("c", 3, false)
	join(t, h, c, defParams, false)
	if f.Instances() != 2 {
		t.Fatalf("instances %d", f.Instances())
	}
}

// 캡처 리셋(서버 출력)이면 서버만 다시 띄운다: 시청자는 그대로 두고 새 서버의 메타·키프레임을 이어서 받는다.
func TestHubCaptureResetRestartsKeepingViewers(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	h := newTestHub(t, f.Addr(), 0)
	a := newTViewer("a", 1, true)
	b := newTViewer("b", 2, false)
	join(t, h, a, defParams, false)
	join(t, h, b, defParams, false)
	a.drain()
	b.drain()
	inst0 := f.Instance(0)
	inst0.SendVideo(1, testutil.IDRFrame(100))
	a.waitVideo(t, 2)
	inst0.Out("[server] VERBOSE: DisplayMonitor: DisplayInfo{1536x720} -> DisplayInfo{720x1536}")
	inst1 := f.Instance(1)
	testutil.WaitFor(t, "old server killed", 3*time.Second, inst0.IsDead)
	inst1.SendVideo(2, testutil.IDRFrame(100))
	for _, v := range []*tviewer{a, b} {
		got := v.waitVideo(t, 4)
		if got[2].p.Head != proto.ScrcpySession|1536 || got[3].p.Head != 2 {
			t.Fatalf("%s after restart: %x %x", v.v.name, got[2].p.Head, got[3].p.Head)
		}
	}
	if !strings.Contains(logs.String(), "shared restart why=capture_reset scid="+inst0.Scid) {
		t.Fatalf("no restart line:\n%s", logs)
	}
	if n, st := h.Status(); n != 2 || st != StateUp {
		t.Fatalf("status %d %s", n, st)
	}
	// 소리: 같은 코덱이 다시 온다(보내는 쪽이 같은 코덱이면 넘긴다).
	testutil.WaitFor(t, "audio codec twice", 3*time.Second, func() bool {
		n := 0
		for _, x := range a.audios() {
			if x.kind == qAudioCodec {
				n++
			}
		}
		return n == 2
	})
	// 서버가 스스로 끝나도(크래시) 다시 띄운다.
	inst1.Kill(1)
	f.Instance(2)
	testutil.WaitFor(t, "exit restart line", 3*time.Second, func() bool {
		return strings.Contains(logs.String(), "shared restart why=exit scid="+inst1.Scid)
	})
}

// 시청자는 셋까지.
func TestHubMaxViewers(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	h := newTestHub(t, f.Addr(), 0)
	for i := 0; i < MaxViewers; i++ {
		join(t, h, newTViewer(fmt.Sprint(i), uint16(i), false), defParams, false)
	}
	if _, err := h.Join(newTViewer("x", 9, false).v, defParams, false, time.Second); err != ErrTooManyViewers {
		t.Fatalf("4th viewer: %v", err)
	}
	if _, err := h.Join(newTViewer("y", 9, false).v, proto.ServerParams{MaxFps: 45, MaxSize: 0}, false, time.Second); err != ErrBadSettings {
		t.Fatalf("bad settings: %v", err)
	}
}

// bit3(설정 적용)과 다른 값이면 다른 시청자를 닫고(settings_changed) 그 값으로 다시 띄운다. bit3 이 없으면 지금 값을 쓴다.
func TestHubApplySettings(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	h := newTestHub(t, f.Addr(), 0)
	a := newTViewer("a", 1, false)
	join(t, h, a, defParams, false)
	want := proto.ServerParams{MaxFps: 30, MaxSize: 1280}
	b := newTViewer("b", 2, false)
	info := join(t, h, b, want, true)
	want.BitRateKbps = proto.DefaultBitRateKbps // 0.2.x 시청자가 말하지 않은 값은 Hub 가 채운다
	if info.Params != want || info.Viewers != 1 {
		t.Fatalf("%+v", info)
	}
	select {
	case why := <-a.kicked:
		if why != "settings_changed" {
			t.Fatalf("kicked %q", why)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("other viewer not closed")
	}
	inst1 := f.Instance(1)
	if !strings.Contains(inst1.Cmd, "max_fps=30") || !strings.Contains(inst1.Cmd, "max_size=1280") {
		t.Fatalf("restart cmd %q", inst1.Cmd)
	}
	if !f.Instance(0).IsDead() {
		testutil.WaitFor(t, "old killed", 3*time.Second, f.Instance(0).IsDead)
	}
	c := newTViewer("c", 3, false)
	if info := join(t, h, c, defParams, false); info.Params != want {
		t.Fatalf("without bit3 settings must stay: %+v", info)
	}
	if !strings.Contains(logs.String(), "shared restart why=settings") {
		t.Fatalf("no settings restart line:\n%s", logs)
	}
	// 같은 값의 bit3 은 다시 띄우지 않는다.
	d := newTViewer("d", 4, false)
	join(t, h, d, want, true)
	if f.Instances() != 2 {
		t.Fatalf("instances %d", f.Instances())
	}
}

// 중계기가 자기 키를 못 읽는 것은 기기에서 허용할 일이 아니다: 다른 까닭으로 알리고, 창을 띄우지 않고, 시청자에게 경로를 알리지 않는다.
func TestHubAdbKeyError(t *testing.T) {
	dir := t.TempDir()
	if err := os.WriteFile(filepath.Join(dir, "adbkey"), []byte("not a key"), 0o600); err != nil {
		t.Fatal(err)
	}
	adb.SetKeyDir(dir)
	defer adb.SetKeyDir("")
	f := fakeadb.NewRedroid(t)
	f.RequireAuth()
	h := newTestHub(t, f.Addr(), 0)
	_, err := h.Join(newTViewer("a", 1, false).v, defParams, false, 5*time.Second)
	if err == nil || !strings.HasPrefix(err.Error(), "shared_start: adb_key: ") || strings.Contains(err.Error(), dir) {
		t.Fatalf("err %v", err)
	}
	if n := len(f.AuthPrompts()); n != 0 {
		t.Fatalf("prompts %d", n)
	}
}

// 기기가 이 중계기를 허용하지 않은 것과 기기가 답하지 않는 것은 다른 까닭이다. 허용하면 다음 시청자부터 붙는다.
func TestHubAdbUnauthorized(t *testing.T) {
	adb.SetKeyDir(t.TempDir())
	defer adb.SetKeyDir("")
	f := fakeadb.NewRedroid(t)
	f.RequireAuth()
	h := newTestHub(t, f.Addr(), 0)
	t0 := time.Now()
	_, err := h.Join(newTViewer("a", 1, false).v, defParams, false, 5*time.Second)
	if err == nil || !strings.HasPrefix(err.Error(), "shared_start: adb_unauthorized: ") {
		t.Fatalf("err %v", err)
	}
	if d := time.Since(t0); d > 3*time.Second {
		t.Fatalf("허용되지 않았는데 되풀이했다: %v", d)
	}
	for end := time.Now().Add(5 * time.Second); len(f.AuthPrompts()) == 0; time.Sleep(10 * time.Millisecond) {
		if time.Now().After(end) {
			t.Fatal("허용 창이 뜨지 않았다")
		}
	}
	f.Allow(true)
	join(t, h, newTViewer("b", 2, false), defParams, false)

	h2 := newTestHub(t, "127.0.0.1:1", 0)
	if _, err := h2.Join(newTViewer("c", 3, false).v, defParams, false, 5*time.Second); err == nil || !strings.HasPrefix(err.Error(), "shared_start: adb_unreachable: ") {
		t.Fatalf("err %v", err)
	}
}

// 인코더: 보통 기기에서는 이름 없이 띄우고, 기기가 바뀌어 못 띄우면 다음 시청자 때 다시 묻는다.
func TestHubEncoderPick(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	h := newTestHub(t, f.Addr(), 0)
	a := newTViewer("a", 1, false)
	join(t, h, a, defParams, false)
	if cmd := f.Instance(0).Cmd; !strings.Contains(cmd, " video_encoder=OMX.redroid.h264.encoder ") || strings.Contains(cmd, "video_codec_options") {
		t.Fatalf("redroid cmd %q", cmd)
	}
	f.SetEncoders(fakeadb.PhoneEncoders)
	want := defParams
	want.MaxFps = 30
	if _, err := h.Join(newTViewer("b", 2, false).v, want, true, 5*time.Second); err == nil {
		t.Fatal("없는 인코더로 떴다")
	}
	join(t, h, newTViewer("c", 3, false), want, true)
	if cmd := f.Instance(f.Instances() - 1).Cmd; strings.Contains(cmd, "video_encoder=") || !strings.Contains(cmd, " video_codec_options=i-frame-interval:float=2.5 ") {
		t.Fatalf("phone cmd %q", cmd)
	}
}

// 서버를 못 띄우면 붙으려던 시청자는 오류를 받고 Hub 는 down.
func TestHubStartFailure(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	f.FailSync()
	h := newTestHub(t, f.Addr(), 0)
	a := newTViewer("a", 1, false)
	_, err := h.Join(a.v, defParams, false, 5*time.Second)
	if err == nil || !strings.Contains(err.Error(), "shared_start") {
		t.Fatalf("err %v", err)
	}
	if n, st := h.Status(); n != 0 || st != StateDown {
		t.Fatalf("status %d %s", n, st)
	}
}
