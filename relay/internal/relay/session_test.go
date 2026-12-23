package relay

import (
	"bufio"
	"bytes"
	"encoding/binary"
	"net"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"

	"github.com/klauspost/reedsolomon"

	"github.com/tunameatball/scrcpy-relay/relay/internal/adb"
	"github.com/tunameatball/scrcpy-relay/relay/internal/fakeadb"
	"github.com/tunameatball/scrcpy-relay/relay/internal/hub"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
	"github.com/tunameatball/scrcpy-relay/relay/internal/testutil"
)

func startRelay(t *testing.T, adb string, cfg Config) *Server {
	_, all, _ := net.ParseCIDR("127.0.0.0/8")
	cfg.Listen = "127.0.0.1:0"
	cfg.AdbAddr = adb
	if !cfg.denyAll {
		cfg.Allow = []*net.IPNet{all}
	}
	// 원격 입력기 길은 그 시험에서만(다른 시험의 고루틴 셈에 끼지 않게).
	cfg.ImeLinkOff = !cfg.imeLinkWanted
	if cfg.IdleAfter == 0 {
		cfg.IdleAfter = 3 * time.Second
	}
	// TCP·UDP 같은 포트: 빈 TCP 포트를 잡고 UDP 도 같은 번호로.
	for i := 0; i < 20; i++ {
		l, _ := net.Listen("tcp", "127.0.0.1:0")
		cfg.Listen = l.Addr().String()
		l.Close()
		srv, err := NewServer(cfg)
		if err == nil {
			go srv.Serve()
			t.Cleanup(srv.Shutdown)
			return srv
		}
	}
	t.Fatal("no port")
	return nil
}

func hello(t *testing.T, srv *Server, h proto.Hello) (net.Conn, *bufio.Reader, proto.OK) {
	c, err := net.Dial("tcp", srv.cfg.Listen)
	if err != nil {
		t.Fatal(err)
	}
	if err := proto.WriteFrame(c, proto.TypeHello, h.Encode()); err != nil {
		t.Fatal(err)
	}
	r := bufio.NewReader(c)
	typ, p, err := proto.ReadFrame(r)
	if err != nil || typ != proto.TypeOK {
		t.Fatalf("want OK, got %x %q %v", typ, p, err)
	}
	ok := proto.OK{Session: binary.BigEndian.Uint32(p), Token: binary.BigEndian.Uint32(p[4:]), UDPPort: binary.BigEndian.Uint16(p[8:]),
		Name: string(bytes.TrimRight(p[10:74], "\x00")), VideoCodec: binary.BigEndian.Uint32(p[74:])}
	return c, r, ok
}

func waitZero(t *testing.T, srv *Server, baseGoroutines int) {
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		n, st := srv.Counts()
		if n == 0 && st == 0 && runtime.NumGoroutine() <= baseGoroutines+3 {
			return
		}
		time.Sleep(50 * time.Millisecond)
	}
	n, st := srv.Counts()
	t.Fatalf("leak: sessions=%d adb_streams=%d goroutines=%d (base %d)", n, st, runtime.NumGoroutine(), baseGoroutines)
}

// udp 손실: 받는 쪽에서 샤드 일부를 일부러 버리고, 남은 것과 NACK 다시 보내기로 모든 프레임을 되살린다.
func TestUDPRelayLossFECAndNack(t *testing.T) {
	frames := testutil.TestFrames()
	f := fakeadb.NewRedroid(t)
	base := runtime.NumGoroutine()
	srv := startRelay(t, f.Addr(), Config{PaceMbps: 200, SharedIdle: 300 * time.Millisecond})
	c, _, oka := attachHello(t, srv, proto.Hello{Prefix: 0x7ffd, UDP: true, Attach: true, MaxFps: 60})
	ok := oka.OK
	uc, raddr := udpHello(t, oka)
	// 느린 환경(-race)에서 시험 고루틴이 늦게 읽어도 루프백 받기 버퍼가 넘쳐 진짜로 잃지 않게.
	_ = uc.SetReadBuffer(8 << 20)
	inst := f.Instance(0)
	inst.SendVideo(proto.ScrcpyConfig, testutil.SPSPPS())
	for i, d := range frames {
		inst.SendVideo(uint64(16667*(i+1)), d)
	}

	type fr struct {
		data, parity int
		size         int
		len          uint32
		shards       map[int][]byte
	}
	got := map[uint32]*fr{}
	done := map[uint32][]byte{}
	nacked := map[uint32]int{}
	dropCount := 0
	var maxSeen uint32
	buf := make([]byte, 2048)
	deadline := time.Now().Add(5 * time.Second)
	recovered := func() int {
		n := 0
		for _, want := range frames {
			for _, d := range done {
				if bytes.Equal(d, want) {
					n++
					break
				}
			}
		}
		return n
	}
	for recovered() < len(frames) && time.Now().Before(deadline) {
		uc.SetReadDeadline(time.Now().Add(300 * time.Millisecond))
		n, _, err := uc.ReadFromUDP(buf)
		if err != nil {
			// 조용하면 아직 못 끝낸 프레임을 통째로 NACK.
			// 조용하면 아직 못 끝낸 프레임을 통째로 NACK(한 샤드도 못 받은 프레임은 번호 빈틈으로 안다).
			for f := uint32(1); f <= maxSeen; f++ {
				if _, fin := done[f]; !fin && nacked[f] < 3 {
					nacked[f]++
					uc.WriteToUDP(proto.Nack{Session: ok.Session, Frame: f, Block: 0}.Encode(), raddr)
				}
			}
			continue
		}
		b := buf[:n]
		if b[1] != proto.UDPVideo {
			continue
		}
		frame := binary.BigEndian.Uint32(b[8:])
		if frame > maxSeen {
			maxSeen = frame
		}
		shard, data, parity := int(b[14]), int(b[15]), int(b[16])
		resent := binary.BigEndian.Uint16(b[2:])&proto.FlagResent != 0
		if data == 0 {
			done[frame] = nil
			continue
		}
		// 처음 보낸 것 중 프레임마다 데이터 샤드 0·1 과 패리티 전부를 버린다: 패리티 1개짜리 프레임은 FEC 로 못 살려 NACK 가 필요하다.
		if !resent && (shard <= 1 || shard >= data) && frame%2 == 0 {
			dropCount++
			continue
		}
		x := got[frame]
		if x == nil {
			x = &fr{data: data, parity: parity, size: int(binary.BigEndian.Uint16(b[18:])), len: binary.BigEndian.Uint32(b[20:]), shards: map[int][]byte{}}
			got[frame] = x
		}
		x.shards[shard] = append([]byte(nil), b[proto.VideoHeaderLen:]...)
		if _, fin := done[frame]; fin || len(x.shards) < x.data {
			continue
		}
		in := make([][]byte, x.data+x.parity)
		for i, s := range x.shards {
			in[i] = s
		}
		enc, _ := reedsolomon.New(x.data, x.parity)
		if err := enc.ReconstructData(in); err != nil {
			t.Fatal(err)
		}
		var all []byte
		for i := 0; i < x.data; i++ {
			all = append(all, in[i]...)
		}
		done[frame] = all[:x.len]
	}
	if n := recovered(); n != len(frames) {
		t.Fatalf("recovered %d/%d frames (dropped %d shards)", n, len(frames), dropCount)
	}
	c.Close()
	waitZero(t, srv, base)
}

// 조용한 세션은 닫힌다(IDLE): adb 스트림까지 0 으로.
func TestIdleSessionClosed(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	base := runtime.NumGoroutine()
	srv := startRelay(t, f.Addr(), Config{IdleAfter: 500 * time.Millisecond, SharedIdle: 300 * time.Millisecond})
	c, _, _ := attachHello(t, srv, proto.Hello{Prefix: 0x7ffc, Attach: true, MaxFps: 60})
	defer c.Close()
	waitZero(t, srv, base+2) // 앱 쪽 연결은 열린 채
}

func TestHealth(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	srv := startRelay(t, f.Addr(), Config{})
	c, _ := net.Dial("tcp", srv.cfg.Listen)
	defer c.Close()
	_ = proto.WriteFrame(c, proto.TypeHealth, nil)
	typ, p, err := proto.ReadFrame(c)
	if err != nil || typ != proto.TypeHealthOK || !bytes.HasPrefix(p, []byte("proto=1 adb=ok sessions=0")) {
		t.Fatalf("%x %q %v", typ, p, err)
	}
}

// 첫 틀이 LOG_* 면 로그 올리기(logup)가 그 연결을 맡는다. 자세한 시험은 logup 패키지에.
func TestLogFramesGoToLogup(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	srv := startRelay(t, f.Addr(), Config{LogUpload: true})
	c, err := net.Dial("tcp", srv.cfg.Listen)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	_ = proto.WriteFrame(c, proto.TypeLogStat, proto.EncodeLog(proto.TypeLogStat, proto.LogReq{Prefix: 0x254f, Name: "active.log.gz"}))
	_ = c.SetReadDeadline(time.Now().Add(5 * time.Second))
	typ, p, err := proto.ReadFrame(c)
	if err != nil || typ != proto.TypeLogInfo {
		t.Fatalf("%x %q %v", typ, p, err)
	}
	if info, err := proto.DecodeLogInfo(p); err != nil || info.Size != -1 || info.DirTotal != 0 {
		t.Fatalf("%+v %v", info, err)
	}
}

// ALLOW_CIDR 가 비면 모두 거절한다. 루프백의 HEALTH(이미지 healthcheck)만 받는다.
func TestEmptyAllowRefusesAllButLoopbackHealth(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	srv := startRelay(t, f.Addr(), Config{denyAll: true})
	c, err := net.Dial("tcp", srv.cfg.Listen)
	if err != nil {
		t.Fatal(err)
	}
	_ = proto.WriteFrame(c, proto.TypeHealth, nil)
	_ = c.SetReadDeadline(time.Now().Add(5 * time.Second))
	if typ, p, err := proto.ReadFrame(c); err != nil || typ != proto.TypeHealthOK {
		t.Fatalf("health %x %q %v", typ, p, err)
	}
	c.Close()
	c2, err := net.Dial("tcp", srv.cfg.Listen)
	if err != nil {
		t.Fatal(err)
	}
	defer c2.Close()
	_ = proto.WriteFrame(c2, proto.TypeLogStat, proto.EncodeLog(proto.TypeLogStat, proto.LogReq{Prefix: 0x254f, Name: "active.log.gz"}))
	_ = c2.SetReadDeadline(time.Now().Add(5 * time.Second))
	if typ, p, err := proto.ReadFrame(c2); err == nil {
		t.Fatalf("not refused: %x %q", typ, p)
	}
}

// LOG_UPLOAD 가 꺼져 있으면(기본) LOG_* 는 ERR 로 거절하고 연결을 닫는다.
func TestLogFramesRejectedWhenOff(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	srv := startRelay(t, f.Addr(), Config{})
	c, err := net.Dial("tcp", srv.cfg.Listen)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	_ = proto.WriteFrame(c, proto.TypeLogStat, proto.EncodeLog(proto.TypeLogStat, proto.LogReq{Prefix: 0x254f, Name: "active.log.gz"}))
	_ = c.SetReadDeadline(time.Now().Add(5 * time.Second))
	typ, p, err := proto.ReadFrame(c)
	if err != nil || typ != proto.TypeErr || string(p) != "log upload disabled" {
		t.Fatalf("%x %q %v", typ, p, err)
	}
}

func TestHealthHasViewers(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	srv := startRelay(t, f.Addr(), Config{})
	p := health(t, srv)
	if !strings.HasSuffix(p, " viewers=0 shared=down ime_link=down ime_ver=0") {
		t.Fatalf("%q", p)
	}
	v := hub.NewViewer("a", 1, false, proto.AudioCodecRaw, make(chan struct{}), func(string) {})
	if _, err := srv.hub.Join(v, proto.ServerParams{MaxFps: 60, MaxSize: 0}, false, 10*time.Second); err != nil {
		t.Fatalf("join a: %v", err)
	}
	if p := health(t, srv); !strings.HasSuffix(p, " viewers=1 shared=up ime_link=down ime_ver=0") {
		t.Fatalf("%q", p)
	}
}

func health(t *testing.T, srv *Server) string {
	t.Helper()
	c, err := net.Dial("tcp", srv.cfg.Listen)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	_ = proto.WriteFrame(c, proto.TypeHealth, nil)
	typ, p, err := proto.ReadFrame(c)
	if err != nil || typ != proto.TypeHealthOK {
		t.Fatalf("%x %q %v", typ, p, err)
	}
	return string(p)
}

// ── raw PCM 소리 over UDP(AUDIO_PIECE) ──

// HEALTH 의 adb=: 기기가 답하지 않는 것(unreachable)과 이 중계기를 허용하지 않은 것(unauthorized), 중계기가 자기 키를 못 읽는 것(key_error)을 가른다.
func TestHealthAdbState(t *testing.T) {
	adb.SetKeyDir(t.TempDir())
	defer adb.SetKeyDir("")
	f := fakeadb.NewRedroid(t)
	f.RequireAuth()
	for _, c := range []struct{ addr, want string }{{f.Addr(), "unauthorized"}, {"127.0.0.1:1", "unreachable"}} {
		if got := (&Server{cfg: Config{AdbAddr: c.addr}}).adbState(); got != c.want {
			t.Errorf("%s: adb=%s, want %s", c.addr, got, c.want)
		}
	}
	dir := t.TempDir()
	if err := os.WriteFile(filepath.Join(dir, "adbkey"), []byte("not a key"), 0o600); err != nil {
		t.Fatal(err)
	}
	adb.SetKeyDir(dir)
	if got := (&Server{cfg: Config{AdbAddr: f.Addr()}}).adbState(); got != "key_error" {
		t.Errorf("unreadable key: adb=%s", got)
	}
}
