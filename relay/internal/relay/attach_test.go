package relay

import (
	"bufio"
	"bytes"
	"encoding/binary"
	"fmt"
	"io"
	"net"
	"strings"
	"testing"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/audioenc"
	"github.com/tunameatball/scrcpy-relay/relay/internal/fakeadb"
	"github.com/tunameatball/scrcpy-relay/relay/internal/hub"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
	"github.com/tunameatball/scrcpy-relay/relay/internal/testutil"
)

func attachHello(t *testing.T, srv *Server, h proto.Hello) (net.Conn, *bufio.Reader, proto.AttachOK) {
	t.Helper()
	c, err := net.Dial("tcp", srv.cfg.Listen)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { c.Close() })
	if err := proto.WriteFrame(c, proto.TypeHello, h.Encode()); err != nil {
		t.Fatal(err)
	}
	r := bufio.NewReader(c)
	_ = c.SetReadDeadline(time.Now().Add(10 * time.Second))
	typ, p, err := proto.ReadFrame(r)
	_ = c.SetReadDeadline(time.Time{})
	// 83바이트(viewers 까지) + features u8(bit0 = RESYNC 를 받는다). RESYNC=off 면 features 가 0 이라 83바이트로 끝난다.
	wantLen, resyncOn := 84, !srv.cfg.ResyncOff
	if !resyncOn {
		wantLen = 83
	}
	if err != nil || typ != proto.TypeOK || len(p) != wantLen || (resyncOn && p[83]&proto.OKFeatureResync == 0) {
		t.Fatalf("want attach OK, got %x %q %v", typ, p, err)
	}
	ok := proto.AttachOK{OK: proto.OK{Session: binary.BigEndian.Uint32(p), Token: binary.BigEndian.Uint32(p[4:]), UDPPort: binary.BigEndian.Uint16(p[8:]),
		Name: string(bytes.TrimRight(p[10:74], "\x00")), VideoCodec: binary.BigEndian.Uint32(p[74:])},
		MaxFps: p[78], AudioCodec: p[79], MaxSize: binary.BigEndian.Uint16(p[80:]), Viewers: p[82]}
	if len(p) > 83 {
		ok.Features = p[83]
	}
	return c, r, ok
}

func helloErr(t *testing.T, srv *Server, h proto.Hello) string {
	t.Helper()
	c, err := net.Dial("tcp", srv.cfg.Listen)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	_ = proto.WriteFrame(c, proto.TypeHello, h.Encode())
	_ = c.SetReadDeadline(time.Now().Add(10 * time.Second))
	typ, p, err := proto.ReadFrame(c)
	if err != nil || typ != proto.TypeErr {
		t.Fatalf("want ERR, got %x %q %v", typ, p, err)
	}
	return string(p)
}

// waitErr 는 조작 연결에서 ERR 를 기다린다(그 밖의 틀은 넘긴다). 그 뒤 연결이 닫혀야 한다.
func waitErr(t *testing.T, c net.Conn, r *bufio.Reader) string {
	t.Helper()
	_ = c.SetReadDeadline(time.Now().Add(5 * time.Second))
	for {
		typ, p, err := proto.ReadFrame(r)
		if err != nil {
			t.Fatalf("no ERR: %v", err)
		}
		if typ == proto.TypeErr {
			if _, _, err := proto.ReadFrame(r); err == nil {
				t.Fatal("connection still open after ERR")
			}
			return string(p)
		}
	}
}

func attachConn(t *testing.T, srv *Server, ok proto.AttachOK, stream byte) net.Conn {
	t.Helper()
	c, err := net.Dial("tcp", srv.cfg.Listen)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { c.Close() })
	_ = proto.WriteFrame(c, proto.TypeAttach, proto.Attach{Session: ok.Session, Token: ok.Token, Stream: stream}.Encode())
	return c
}

func udpHello(t *testing.T, ok proto.AttachOK) (*net.UDPConn, *net.UDPAddr) {
	t.Helper()
	uc, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { uc.Close() })
	raddr := &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: int(ok.UDPPort)}
	uh := make([]byte, 12)
	uh[0], uh[1] = proto.Version, proto.UDPHello
	binary.BigEndian.PutUint32(uh[4:], ok.Session)
	binary.BigEndian.PutUint32(uh[8:], ok.Token)
	_, _ = uc.WriteToUDP(uh, raddr)
	return uc, raddr
}

// udpRecv 는 UDP VIDEO 를 프레임으로 모으고(손실 없는 localhost: 데이터 샤드를 이어 붙인다) AUDIO 를 모은다.
type udpRecv struct {
	frames map[uint32][]byte
	metas  map[uint32]uint64
	parts  map[uint32]map[int][]byte
	audio  []proto.AudioPacket
	pieces []proto.AudioPiece
}

func (u *udpRecv) read(t *testing.T, uc *net.UDPConn, until func() bool) {
	t.Helper()
	buf := make([]byte, 2048)
	deadline := time.Now().Add(5 * time.Second)
	for !until() {
		if time.Now().After(deadline) {
			t.Fatalf("udp: timeout (frames %d audio %d)", len(u.frames), len(u.audio))
		}
		_ = uc.SetReadDeadline(time.Now().Add(200 * time.Millisecond))
		n, _, err := uc.ReadFromUDP(buf)
		if err != nil {
			continue
		}
		b := buf[:n]
		switch b[1] {
		case proto.UDPVideo:
			frame := binary.BigEndian.Uint32(b[8:])
			data := int(b[15])
			if data == 0 {
				u.metas[frame] = binary.BigEndian.Uint64(b[24:])
				continue
			}
			if int(b[14]) >= data || b[12] != 0 || b[13] != 1 {
				continue // 패리티(시험 프레임은 블록 하나)
			}
			if u.parts[frame] == nil {
				u.parts[frame] = map[int][]byte{}
			}
			u.parts[frame][int(b[14])] = append([]byte(nil), b[proto.VideoHeaderLen:]...)
			if len(u.parts[frame]) == data {
				var all []byte
				for i := 0; i < data; i++ {
					all = append(all, u.parts[frame][i]...)
				}
				u.frames[frame] = all[:binary.BigEndian.Uint32(b[20:])]
			}
		case proto.UDPAudioPiece:
			u.pieces = append(u.pieces, proto.AudioPiece{Seq: binary.BigEndian.Uint32(b[8:]), Codec: binary.BigEndian.Uint32(b[12:]),
				Head: binary.BigEndian.Uint64(b[16:]), Piece: b[28], Data: b[29], Parity: b[30]})
		case proto.UDPAudio:
			a := proto.AudioPacket{Flags: binary.BigEndian.Uint16(b[2:]), Seq: binary.BigEndian.Uint32(b[8:]), Codec: binary.BigEndian.Uint32(b[12:]),
				Head: binary.BigEndian.Uint64(b[16:])}
			a.Data = append([]byte(nil), b[proto.AudioHeaderLen:proto.AudioHeaderLen+int(binary.BigEndian.Uint16(b[24:]))]...)
			u.audio = append(u.audio, a)
		}
	}
}

func readPkt(t *testing.T, r io.Reader) proto.Packet {
	t.Helper()
	p, err := proto.ReadVideoPacket(r)
	if err != nil {
		t.Fatal(err)
	}
	return p
}

// 두 시청자(udp 와 tcp-relay)가 동시에 공유 서버를 본다. 늦게 붙은 tcp 시청자는 GOP 를 먼저 받는다. 조작은 둘 다 들어간다.
func TestAttachUDPAndTCPTogether(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	srv := startRelay(t, f.Addr(), Config{PaceMbps: 200, StatsEvery: 150 * time.Millisecond, SharedIdle: 300 * time.Millisecond})
	ca, _, oka := attachHello(t, srv, proto.Hello{Prefix: 0x0a01, Audio: true, UDP: true, Attach: true, MaxFps: 60, AudioCodec: proto.AudioCodecRaw})
	if oka.Name != "redroid14_x86_64" || oka.VideoCodec != 0x68323634 || oka.MaxFps != 60 || oka.AudioCodec != proto.AudioCodecRaw || oka.MaxSize != 0 || oka.Viewers != 1 {
		t.Fatalf("%+v", oka)
	}
	uc, _ := udpHello(t, oka)
	inst := f.Instance(0)
	idr := testutil.IDRFrame(13000)
	ps := [][]byte{testutil.PFrame(900), testutil.PFrame(1900), testutil.PFrame(2900)}
	inst.SendVideo(proto.ScrcpyConfig, testutil.SPSPPS())
	inst.SendVideo(16667, idr)
	inst.SendVideo(33334, ps[0])
	inst.SendAudio(20000, testutil.PatternData(3840))
	ua := &udpRecv{frames: map[uint32][]byte{}, metas: map[uint32]uint64{}, parts: map[uint32]map[int][]byte{}}
	has := func(d []byte) bool {
		for _, x := range ua.frames {
			if bytes.Equal(x, d) {
				return true
			}
		}
		return false
	}
	ua.read(t, uc, func() bool { return has(idr) && has(ps[0]) && len(ua.pieces) >= 5 })

	// 늦게 붙는 tcp-relay 시청자(raw). flac·opus 는 attach_audio_test.go.
	cb, rb, okb := attachHello(t, srv, proto.Hello{Prefix: 0x0b02, Audio: true, Attach: true, MaxFps: 60, AudioCodec: proto.AudioCodecRaw})
	if okb.Viewers != 2 || okb.AudioCodec != proto.AudioCodecRaw {
		t.Fatalf("viewers %d", okb.Viewers)
	}
	vc := attachConn(t, srv, okb, 0)
	ac := attachConn(t, srv, okb, 1)
	inst.SendVideo(50000, ps[1])
	vr := bufio.NewReader(vc)
	_ = vc.SetReadDeadline(time.Now().Add(5 * time.Second))
	wantHeads := []uint64{proto.ScrcpySession | 1536, proto.ScrcpyConfig, 16667, 33334, 50000}
	for i, h := range wantHeads {
		if p := readPkt(t, vr); p.Head != h {
			t.Fatalf("tcp viewer packet %d head %x want %x", i, p.Head, h)
		} else if h == 16667 && !bytes.Equal(p.Data, idr) {
			t.Fatal("keyframe bytes differ")
		}
	}
	var codec [4]byte
	_ = ac.SetReadDeadline(time.Now().Add(5 * time.Second))
	if _, err := io.ReadFull(ac, codec[:]); err != nil || string(codec[1:]) != "raw" {
		t.Fatalf("audio codec %q %v", codec, err)
	}
	inst.SendAudio(40000, testutil.PatternData(3841))
	if p, err := proto.ReadAudioPacket(ac); err != nil || p.Head != 40000 || !bytes.Equal(p.Data, testutil.PatternData(3841)) {
		t.Fatalf("audio frame %+v %v", p.Head, err)
	}
	// udp 시청자도 그 뒤 프레임을 받는다.
	inst.SendVideo(66667, ps[2])
	ua.read(t, uc, func() bool { return has(ps[1]) && has(ps[2]) })
	if _, ok := ua.metas[1]; !ok {
		t.Fatal("udp viewer: no session meta as frame 1")
	}
	// raw 소리는 AUDIO_PIECE(3840B → 데이터 4 + 패리티 1), AUDIO 는 없다.
	if len(ua.audio) != 0 || ua.pieces[0].Codec != proto.CodecRaw || ua.pieces[0].Data != 4 || ua.pieces[0].Parity != 1 || ua.pieces[0].Head != 20000 {
		t.Fatalf("udp audio: audio=%d piece=%+v", len(ua.audio), ua.pieces[0])
	}

	// 조작: 둘 다 들어간다. 기기 메시지는 어느 시청자에게도 가지 않는다.
	_ = proto.WriteFrame(ca, proto.TypeCtrl, []byte("from-a"))
	_ = proto.WriteFrame(cb, proto.TypeCtrl, []byte("from-b"))
	testutil.WaitFor(t, "ctrl from both", 3*time.Second, func() bool {
		c := string(inst.Ctrl())
		return strings.Contains(c, "from-a") && strings.Contains(c, "from-b")
	})
	inst.SendDevice([]byte("clipboard"))
	_ = cb.SetReadDeadline(time.Now().Add(3 * time.Second))
	for {
		typ, p, err := proto.ReadFrame(rb)
		if err != nil {
			t.Fatal(err)
		}
		if typ == proto.TypeCtrl {
			t.Fatalf("device message forwarded: %q", p)
		}
		if typ == proto.TypeStats && strings.Contains(string(p), "viewers=2 skip_to_key_n=0 gop_ms=") {
			if !strings.HasPrefix(string(p), "relay_mode=tcp ") {
				t.Fatalf("stats %q", p)
			}
			break
		}
	}
	if h := health(t, srv); !strings.HasSuffix(h, "viewers=2 shared=up ime_link=down ime_ver=0") {
		t.Fatalf("health %q", h)
	}
	// 시청자가 끊어도 세션은 서버를 끝내지 않는다. 둘 다 나가면 SharedIdle 뒤 Hub 가 끝낸다.
	ca.Close()
	cb.Close()
	testutil.WaitFor(t, "idle stop", 3*time.Second, inst.IsDead)
	if got := f.KillCmds(); len(got) != 1 || got[0] != fmt.Sprintf(fakeadb.KillTemplate, inst.Scid) {
		t.Fatalf("kills %q", got)
	}
	for _, want := range []string{"attach=1 fps=60 max_size=0 audio_want=raw apply=false", "attach=1 fps=60 max_size=0 audio=raw viewers=2", "end reason=app_closed mode=udp", "attach=1 skip_to_key_n=0"} {
		if !strings.Contains(logs.String(), want) {
			t.Fatalf("no %q in log:\n%s", want, logs)
		}
	}
}

// bit3(설정 적용)으로 다른 값이 오면 다른 시청자는 ERR settings_changed 로 닫히고, 서버는 그 값으로 다시 뜬다.
func TestAttachApplySettingsClosesOthers(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	srv := startRelay(t, f.Addr(), Config{})
	ca, ra, _ := attachHello(t, srv, proto.Hello{Prefix: 1, Attach: true, MaxFps: 60, AudioCodec: proto.AudioCodecRaw})
	_, _, okb := attachHello(t, srv, proto.Hello{Prefix: 2, Audio: true, Attach: true, Apply: true, MaxFps: 30, MaxSize: 960, AudioCodec: proto.AudioCodecRaw})
	if okb.MaxFps != 30 || okb.MaxSize != 960 || okb.AudioCodec != proto.AudioCodecRaw || okb.Viewers != 1 {
		t.Fatalf("%+v", okb)
	}
	if why := waitErr(t, ca, ra); why != "settings_changed" {
		t.Fatalf("ERR %q", why)
	}
	if inst := f.Instance(1); !strings.Contains(inst.Cmd, "max_fps=30") || !strings.Contains(inst.Cmd, "max_size=960") {
		t.Fatalf("cmd %q", inst.Cmd)
	}
	testutil.WaitFor(t, "end line", 2*time.Second, func() bool { return strings.Contains(logs.String(), "end reason=settings_changed") })
	// bit3 없이 다른 값: 지금 서버 값을 알려 준다.
	_, _, okc := attachHello(t, srv, proto.Hello{Prefix: 3, Attach: true, MaxFps: 60, AudioCodec: proto.AudioCodecRaw})
	if okc.MaxFps != 30 || okc.MaxSize != 960 || okc.Viewers != 2 || f.Instances() != 2 {
		t.Fatalf("%+v instances=%d", okc, f.Instances())
	}
	// 소리 꼴만 다른 bit3 은 서버를 다시 띄우지 않는다(소리는 시청자마다).
	_, _, okd := attachHello(t, srv, proto.Hello{Prefix: 4, Audio: true, Attach: true, Apply: true, MaxFps: 30, MaxSize: 960, AudioCodec: proto.AudioCodecFlac})
	if okd.AudioCodec != flacOrRaw() || okd.Viewers != 3 || f.Instances() != 2 {
		t.Fatalf("%+v instances=%d", okd, f.Instances())
	}
}

// flacOrRaw 는 flac 을 바란 시청자가 실제로 받는 꼴: 이 빌드에 부호기가 있으면 flac, 없으면(cgo 꺼짐·noaudioenc) raw.
func flacOrRaw() uint8 {
	e, err := audioenc.NewFlac()
	if err != nil {
		return proto.AudioCodecRaw
	}
	e.Close()
	return proto.AudioCodecFlac
}

// 같은 접두의 attach 는 옛 시청자를 닫는다. 서버는 그대로.
func TestAttachSamePrefixReplaces(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	srv := startRelay(t, f.Addr(), Config{})
	c1, r1, _ := attachHello(t, srv, proto.Hello{Prefix: 0x1234, Attach: true, MaxFps: 60})
	_, _, ok2 := attachHello(t, srv, proto.Hello{Prefix: 0x1234, Attach: true, MaxFps: 60})
	if ok2.Viewers != 1 {
		t.Fatalf("viewers %d", ok2.Viewers)
	}
	_ = c1.SetReadDeadline(time.Now().Add(3 * time.Second))
	for {
		if _, _, err := proto.ReadFrame(r1); err != nil {
			break
		}
	}
	testutil.WaitFor(t, "replaced", 2*time.Second, func() bool { return strings.Contains(logs.String(), "end reason=replaced_by_new_session") })
	if n, st := srv.hub.Status(); n != 1 || st != hub.StateUp || f.Instances() != 1 || len(f.KillCmds()) != 0 {
		t.Fatalf("viewers=%d %s instances=%d kills=%q", n, st, f.Instances(), f.KillCmds())
	}
}

// 넷째 시청자는 too_many_viewers, 허용 목록 밖 설정은 bad_settings.
func TestAttachLimits(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	srv := startRelay(t, f.Addr(), Config{})
	for i := 0; i < hub.MaxViewers; i++ {
		attachHello(t, srv, proto.Hello{Prefix: uint16(10 + i), Attach: true, MaxFps: 60})
	}
	if why := helloErr(t, srv, proto.Hello{Prefix: 99, Attach: true, MaxFps: 60}); why != "too_many_viewers" {
		t.Fatalf("%q", why)
	}
	for _, h := range []proto.Hello{
		{Prefix: 98, Attach: true, MaxFps: 45},
		{Prefix: 98, Attach: true, MaxFps: 60, AudioCodec: 4},
		{Prefix: 98, Attach: true, MaxFps: 60, MaxSize: 720},
	} {
		if why := helloErr(t, srv, h); why != "bad_settings" {
			t.Fatalf("%+v: %q", h, why)
		}
	}
	if n, _ := srv.hub.Status(); n != hub.MaxViewers {
		t.Fatalf("viewers %d", n)
	}
}

// attach 가 아닌 HELLO 는 받지 않는다: ERR 로 답하고 닫는다.
func TestNonAttachHelloRejected(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	srv := startRelay(t, f.Addr(), Config{})
	if why := helloErr(t, srv, proto.Hello{Scid: 0x12340009, Prefix: 0x1234}); why != "attach required" {
		t.Fatalf("why=%q", why)
	}
	if n, _ := srv.Counts(); n != 0 {
		t.Fatalf("sessions=%d", n)
	}
}
