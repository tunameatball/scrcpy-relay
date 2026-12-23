package relay

// 로그 줄: 세션 1분 줄, 끝 줄 뒤 칸(실제 까닭·세션 최대·UDP 셈), UDP 사건 줄, ATTACH 거절 줄.

import (
	"bytes"
	"encoding/binary"
	"net"
	"regexp"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/fakeadb"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
	"github.com/tunameatball/scrcpy-relay/relay/internal/testutil"
)

func TestSessionLogLinesUDP(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	srv := startRelay(t, f.Addr(), Config{PaceMbps: 200, StatsEvery: 100 * time.Millisecond, StatsLogEvery: 300 * time.Millisecond, SharedIdle: 300 * time.Millisecond})
	ca, _, ok := attachHello(t, srv, proto.Hello{Prefix: 0x0c03, UDP: true, Attach: true, MaxFps: 60, AudioCodec: proto.AudioCodecRaw})
	raddr := &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: int(ok.UDPPort)}

	// 토큰 틀린 U_HELLO → hello_reject(토큰 값은 남기지 않는다)
	bad, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer bad.Close()
	uh := make([]byte, 12)
	uh[0], uh[1] = proto.Version, proto.UDPHello
	binary.BigEndian.PutUint32(uh[4:], ok.Session)
	binary.BigEndian.PutUint32(uh[8:], ok.Token+1)
	_, _ = bad.WriteToUDP(uh, raddr)
	testutil.WaitFor(t, "hello_reject", 2*time.Second, func() bool { return strings.Contains(logs.String(), "udp hello_reject from=") })

	uc, _ := udpHello(t, ok)
	inst := f.Instance(0)
	idr := testutil.IDRFrame(13000)
	inst.SendVideo(proto.ScrcpyConfig, testutil.SPSPPS())
	inst.SendVideo(16667, idr)
	for i := 1; i <= 5; i++ {
		inst.SendVideo(uint64(16667+i*16667), testutil.PFrame(900+i))
	}
	ua := &udpRecv{frames: map[uint32][]byte{}, metas: map[uint32]uint64{}, parts: map[uint32]map[int][]byte{}}
	ua.read(t, uc, func() bool { return len(ua.frames) >= 6 })

	// 기억에 없는 프레임 NACK → nack_miss_n
	_, _ = uc.WriteToUDP(proto.Nack{Session: ok.Session, Frame: 9999, Block: 0}.Encode(), raddr)
	// 다른 주소에서 다시 U_HELLO(망 바뀜) → addr_change, 그 뒤 옛 주소의 PING → stray
	uc2, _ := udpHello(t, ok)
	testutil.WaitFor(t, "addr_change", 2*time.Second, func() bool { return strings.Contains(logs.String(), "udp addr_change from=") })
	ping := make([]byte, 16)
	ping[0], ping[1] = proto.Version, proto.UDPPing
	binary.BigEndian.PutUint32(ping[4:], ok.Session)
	// 꼬리가 있는 핑: 왕복을 한 번 세고, 받은 바이트를 그대로 돌려준다. 꼬리가 없으면 세지 않는다.
	tail := binary.BigEndian.AppendUint16(binary.BigEndian.AppendUint64(bytes.Clone(ping), 1766473199000), 48)
	for _, p := range [][]byte{ping, tail, tail} {
		_, _ = uc2.WriteToUDP(p, raddr)
		pong := bytes.Clone(p)
		pong[1] = proto.UDPPong
		buf := make([]byte, 2048)
		_ = uc2.SetReadDeadline(time.Now().Add(2 * time.Second))
		for {
			n, _, err := uc2.ReadFromUDP(buf)
			if err != nil {
				t.Fatalf("no pong: %v", err)
			}
			if n > 1 && buf[1] == proto.UDPPong {
				if !bytes.Equal(buf[:n], pong) {
					t.Fatalf("pong %x want %x", buf[:n], pong)
				}
				break
			}
		}
	}
	_, _ = uc.WriteToUDP(ping, raddr)
	testutil.WaitFor(t, "stray", 2*time.Second, func() bool { return strings.Contains(logs.String(), "udp stray from=") })

	// 1분 줄(시험은 300ms)
	testutil.WaitFor(t, "stats line", 3*time.Second, func() bool {
		return regexp.MustCompile(`session id=[0-9a-f]{8} stats mode=udp secs=\d+ kbps=\d+ pkts=\d+ .* ctrl_n=\d+ rtt_n=\d+ rtt_min_ms=(-|\d+) rtt_avg_ms=(-|\d+) rtt_max_ms=(-|\d+) drop_n=.* src_fps=`).MatchString(logs.String())
	})

	// 끝난 세션의 ATTACH → reject attach reason=no_session
	gone := attachConn(t, srv, proto.AttachOK{OK: proto.OK{Session: 0x12345679, Token: 1}}, 0)
	_ = gone
	testutil.WaitFor(t, "reject attach", 2*time.Second, func() bool {
		return strings.Contains(logs.String(), "reject attach from=127.0.0.1:") && strings.Contains(logs.String(), "session=12345679 stream=0 reason=no_session n=1")
	})

	ca.Close()
	testutil.WaitFor(t, "end line", 3*time.Second, func() bool { return strings.Contains(logs.String(), " end reason=app_closed mode=udp") })
	out := logs.String()
	var end string
	for _, ln := range strings.Split(out, "\n") {
		if strings.Contains(ln, " end reason=app_closed mode=udp") {
			end = ln
		}
	}
	for _, want := range []string{" attach=1 skip_to_key_n=0 drop_n=0 gop_ms=", " prefix=0c03 ctrl_err=\"", " ctrl_n=0 nack_miss_n=1 nack_bad_n=0 pace_wait_ms=",
		" udp_stray_n=1 udp_hello_bad_n=1 udp_addr_change_n=1 ime_edit_n=0 ime_edit_drop_n=0 rtt_n=1 rtt_min_ms=48 rtt_avg_ms=48 rtt_max_ms=48 src_fps=", " key_n=1 "} {
		if !strings.Contains(end, want) {
			t.Errorf("end line lacks %q:\n%s", want, end)
		}
	}
	// 받지 않은 STATS 가 남은 채 닫으면 RST(connection reset), 아니면 EOF: 어느 쪽이든 실제 까닭이 남는다
	if !regexp.MustCompile(`ctrl_err="(EOF|.*connection reset by peer)" idle_ms=\d+ `).MatchString(end) {
		t.Errorf("ctrl_err: %s", end)
	}
	// UDP 길도 중계기 안 나이를 잰다, 끝 줄은 세션 전체 최대(5초 창 값이 아니다)
	m := regexp.MustCompile(` age_max_ms=(\d+) `).FindStringSubmatch(end)
	if m == nil {
		t.Fatalf("no age: %s", end)
	}
	if n, _ := strconv.Atoi(m[1]); n < 0 {
		t.Fatalf("age %d", n)
	}
	if !regexp.MustCompile(` last_udp_ms=\d+ `).MatchString(end) || !regexp.MustCompile(` last_ctrl_ms=-1 `).MatchString(end) {
		t.Errorf("last_*: %s", end)
	}
}

// 세션 전체 최대: statsLoop 가 5초 창을 비워도 끝 줄은 세션에서 가장 큰 값.
func TestEndLineSessionMax(t *testing.T) {
	ss := &session{}
	ss.ageMaxMs.Store(900)
	// statsLoop 가 하는 일
	age := ss.ageMaxMs.Swap(0)
	if age != 900 {
		t.Fatal(age)
	}
	foldMax(ss, age, 7)
	ss.ageMaxMs.Store(40)
	if got := max(ss.ageAll.Load(), ss.ageMaxMs.Load()); got != 900 {
		t.Fatalf("session max %d", got)
	}
	if ss.unsentAll.Load() != 7 || ss.ageMin.Load() != 900 {
		t.Fatalf("unsent %d ageMin %d", ss.unsentAll.Load(), ss.ageMin.Load())
	}
}

// 아무 바이트 없이 닫힌 TCP(앱의 닿기 확인)는 거절이 아니라 `probe tcp`(분당 한 줄), 틀이 반쯤 오다 끊긴 것은 그대로 `reject tcp`.
func TestEmptyTCPIsProbe(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	srv := startRelay(t, f.Addr(), Config{})
	for i := 0; i < 3; i++ {
		c, err := net.Dial("tcp", srv.cfg.Listen)
		if err != nil {
			t.Fatal(err)
		}
		c.Close()
	}
	testutil.WaitFor(t, "probe", 3*time.Second, func() bool { return strings.Contains(logs.String(), "probe tcp from=") })
	c, err := net.Dial("tcp", srv.cfg.Listen)
	if err != nil {
		t.Fatal(err)
	}
	_, _ = c.Write([]byte{proto.TypeHealth, 0, 0}) // 머리 반쪽
	c.Close()
	testutil.WaitFor(t, "reject", 3*time.Second, func() bool { return strings.Contains(logs.String(), "reject tcp from=") })
	l := logs.String()
	if n := strings.Count(l, "probe tcp"); n != 1 {
		t.Fatalf("probe lines=%d, want 1 per minute:\n%s", n, l)
	}
	if strings.Contains(l, `reject tcp from=127.0.0.1`) && !strings.Contains(l, "reason=first_frame") {
		t.Fatalf("half frame should be a first_frame reject:\n%s", l)
	}
}
