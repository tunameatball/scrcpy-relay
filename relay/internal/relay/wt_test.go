package relay

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"errors"
	"net"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"syscall"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/quic-go/quic-go"
	"github.com/quic-go/webtransport-go"

	"github.com/tunameatball/scrcpy-relay/relay/internal/fakeadb"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
	"github.com/tunameatball/scrcpy-relay/relay/internal/testutil"
)

func startWTRelay(t *testing.T, adb string, cfg Config) *Server {
	t.Helper()
	cfg.WTListen = "127.0.0.1:0"
	return startWebRelay(t, adb, cfg)
}

// wtJoin 은 개발 출처(http://localhost:5173)로 /ws 에 want 로 붙는다(WT 주소의 이름이 localhost).
func wtJoin(t *testing.T, srv *Server, prefix int, audio, want string) (*websocket.Conn, wOK) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	c, _, err := websocket.Dial(ctx, "ws://"+srv.HTTPAddr()+"/ws", &websocket.DialOptions{HTTPHeader: http.Header{"Origin": {devOrigin}}})
	if err != nil {
		t.Fatal(err)
	}
	c.SetReadLimit(4 << 20)
	t.Cleanup(func() { c.CloseNow() })
	h := strings.Replace(string(helloJSON(prefix, audio)), `"want":"ws"`, `"want":"`+want+`"`, 1)
	wsSend(t, c, proto.TypeWHello, []byte(h))
	var ok wOK
	if err := json.Unmarshal(wsFrame(t, c, proto.TypeWOK), &ok); err != nil {
		t.Fatal(err)
	}
	return c, ok
}

// wtDial 은 W_OK 의 wt 로 연다. 인증서는 W_OK 의 해시와 같아야 한다(브라우저 serverCertificateHashes 와 같은 검사).
func wtDial(t *testing.T, w *wtOK, origin, token string) (*http.Response, *webtransport.Session, error) {
	t.Helper()
	want, err := base64.StdEncoding.DecodeString(w.Hash)
	if err != nil || len(want) != 32 {
		t.Fatalf("hash %q", w.Hash)
	}
	u, _ := url.Parse(w.URL)
	tr := &webtransport.Transport{
		TLSClientConfig: &tls.Config{InsecureSkipVerify: true, VerifyPeerCertificate: func(raw [][]byte, _ [][]*x509.Certificate) error {
			h := sha256.Sum256(raw[0])
			if !bytes.Equal(h[:], want) {
				return errors.New("cert hash mismatch")
			}
			return nil
		}},
		QUICConfig: &quic.Config{EnableDatagrams: true, EnableStreamResetPartialDelivery: true},
	}
	t.Cleanup(func() { _ = tr.Close() })
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	return tr.Dial(ctx, "https://"+net.JoinHostPort("127.0.0.1", u.Port())+u.RequestURI(), http.Header{"Origin": {origin}})
}

func wtURL(t *testing.T, ok wOK, token string) string {
	t.Helper()
	return ok.WT.URL + "?s=" + itoa(int(ok.Session)) + "&t=" + token
}

func dialOK(t *testing.T, ok wOK) *webtransport.Session {
	t.Helper()
	w := *ok.WT
	w.URL = wtURL(t, ok, ok.WT.Token)
	rsp, sess, err := wtDial(t, &w, devOrigin, ok.WT.Token)
	if err != nil {
		t.Fatalf("dial: %v (rsp %v)", err, rsp)
	}
	t.Cleanup(func() { _ = sess.CloseWithError(0, "") })
	return sess
}

func statusOf(rsp *http.Response) int {
	if rsp == nil {
		return 0
	}
	return rsp.StatusCode
}

// wtRecv 는 데이터그램을 모은다(손실 없는 localhost: 데이터 샤드를 이어 붙인다).
type wtRecv struct {
	mu       sync.Mutex
	frames   map[uint32][]byte
	heads    map[uint32]uint64
	metas    map[uint32]uint64
	parts    map[uint32]map[int][]byte
	resent   int
	maxLen   int
	pieces   map[uint32]map[int][]byte
	audio    map[uint32][]byte
	ack      bool
	pongs    int
	codecPkt uint32
}

func newWTRecv() *wtRecv {
	return &wtRecv{frames: map[uint32][]byte{}, heads: map[uint32]uint64{}, metas: map[uint32]uint64{}, parts: map[uint32]map[int][]byte{},
		pieces: map[uint32]map[int][]byte{}, audio: map[uint32][]byte{}}
}

func (r *wtRecv) run(sess *webtransport.Session) {
	for {
		b, err := sess.ReceiveDatagram(context.Background())
		if err != nil {
			return
		}
		r.mu.Lock()
		if len(b) > r.maxLen {
			r.maxLen = len(b)
		}
		switch b[1] {
		case proto.UDPHelloAck:
			r.ack = true
		case proto.UDPPong:
			r.pongs++
		case proto.UDPVideo:
			if binary.BigEndian.Uint16(b[2:])&proto.FlagResent != 0 {
				r.resent++
			}
			frame := binary.BigEndian.Uint32(b[8:])
			data := int(b[15])
			if data == 0 {
				r.metas[frame] = binary.BigEndian.Uint64(b[24:])
				break
			}
			if int(b[14]) >= data || b[13] != 1 {
				break
			}
			if r.parts[frame] == nil {
				r.parts[frame] = map[int][]byte{}
			}
			r.parts[frame][int(b[14])] = append([]byte(nil), b[proto.VideoHeaderLen:]...)
			if len(r.parts[frame]) == data {
				var all []byte
				for i := 0; i < data; i++ {
					all = append(all, r.parts[frame][i]...)
				}
				r.frames[frame] = all[:binary.BigEndian.Uint32(b[20:])]
				r.heads[frame] = binary.BigEndian.Uint64(b[24:])
			}
		case proto.UDPAudioPiece:
			seq, data := binary.BigEndian.Uint32(b[8:]), int(b[29])
			r.codecPkt = binary.BigEndian.Uint32(b[12:])
			if int(b[28]) >= data {
				break
			}
			if r.pieces[seq] == nil {
				r.pieces[seq] = map[int][]byte{}
			}
			r.pieces[seq][int(b[28])] = append([]byte(nil), b[proto.PieceHeaderLen:]...)
			if len(r.pieces[seq]) == data {
				var all []byte
				for i := 0; i < data; i++ {
					all = append(all, r.pieces[seq][i]...)
				}
				r.audio[seq] = all[:binary.BigEndian.Uint32(b[24:])]
			}
		}
		r.mu.Unlock()
	}
}

func (r *wtRecv) has(f func(*wtRecv) bool) func() bool {
	return func() bool {
		r.mu.Lock()
		defer r.mu.Unlock()
		return f(r)
	}
}

func dgram(typ byte, session uint32, rest []byte) []byte {
	b := make([]byte, 8+len(rest))
	b[0], b[1] = proto.Version, typ
	binary.BigEndian.PutUint32(b[4:], session)
	copy(b[8:], rest)
	return b
}

// WebTransport: want "wt" → W_OK wt(주소·해시·token) → WT 로 영상·소리 데이터그램(앱 UDP 꼴), U_HELLO_ACK·U_PONG, NACK 다시 보내기, STATS relay_mode=wt.
func TestWTFlow(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	srv := startWTRelay(t, f.Addr(), Config{StatsEvery: 150 * time.Millisecond, SharedIdle: 300 * time.Millisecond})
	c, ok := wtJoin(t, srv, 0x0222, "raw", "wt")
	if ok.WT == nil || !strings.HasPrefix(ok.WT.URL, "https://localhost:") || !strings.HasSuffix(ok.WT.URL, ":"+itoa(srv.WTPort())+"/wt") || len(ok.WT.Token) != 32 {
		t.Fatalf("wt %+v", ok.WT)
	}
	if h, _ := base64.StdEncoding.DecodeString(ok.WT.Hash); len(h) != 32 {
		t.Fatalf("hash %q", ok.WT.Hash)
	}
	inst := f.Instance(0)
	idr := testutil.IDRFrame(13000)
	pf := testutil.PFrame(900)
	inst.SendVideo(proto.ScrcpyConfig, testutil.SPSPPS())
	inst.SendVideo(16667, idr)
	sess := dialOK(t, ok)
	r := newWTRecv()
	go r.run(sess)
	tok := make([]byte, 4)
	binary.BigEndian.PutUint32(tok, ok.Token)
	if err := sess.SendDatagram(dgram(proto.UDPHello, ok.Session, tok)); err != nil {
		t.Fatal(err)
	}
	inst.SendVideo(33334, pf)
	inst.SendAudio(20000, testutil.PatternData(3840))
	testutil.WaitFor(t, "frames", 5*time.Second, r.has(func(r *wtRecv) bool { return len(r.frames) >= 3 && len(r.audio) >= 1 && r.ack }))
	r.mu.Lock()
	var gotIDR, gotP, gotConf bool
	var pFrame uint32
	for fr, d := range r.frames {
		switch {
		case bytes.Equal(d, idr):
			gotIDR = true
		case bytes.Equal(d, pf):
			gotP, pFrame = true, fr
		case r.heads[fr] == proto.ScrcpyConfig:
			gotConf = true
		}
	}
	gotMeta := len(r.metas) > 0
	aud := r.audio[1]
	maxLen := r.maxLen
	r.mu.Unlock()
	if !gotIDR || !gotP || !gotConf || !gotMeta || !bytes.Equal(aud, testutil.PatternData(3840)) {
		t.Fatalf("idr=%t p=%t conf=%t meta=%t audio=%d", gotIDR, gotP, gotConf, gotMeta, len(aud))
	}
	t.Logf("max datagram %d", maxLen)
	if maxLen > proto.VideoHeaderLen+proto.MaxShard {
		t.Fatalf("datagram %d", maxLen)
	}
	// NACK: P 프레임 데이터 샤드 0 을 다시
	nack := proto.Nack{Session: ok.Session, Frame: pFrame, Block: 0, Shards: []uint16{0}}.Encode()
	if err := sess.SendDatagram(nack); err != nil {
		t.Fatal(err)
	}
	testutil.WaitFor(t, "resent", 3*time.Second, r.has(func(r *wtRecv) bool { return r.resent >= 1 }))
	ping := make([]byte, 8)
	binary.BigEndian.PutUint64(ping, 123)
	_ = sess.SendDatagram(dgram(proto.UDPPing, ok.Session, ping))
	testutil.WaitFor(t, "pong", 3*time.Second, r.has(func(r *wtRecv) bool { return r.pongs >= 1 }))
	// STATS 는 150ms 마다 /ws 에 쌓인다: WT 가 붙기 전(relay_mode=ws) 것이 읽지 않은 채 남아 있을 수 있어 wt 가 나올 때까지 넘긴다.
	var p []byte
	for i := 0; i < 40; i++ {
		if p = wsFrame(t, c, proto.TypeStats); strings.HasPrefix(string(p), "relay_mode=wt ") {
			break
		}
	}
	if !strings.HasPrefix(string(p), "relay_mode=wt ") || !strings.Contains(string(p), " wt_shard=") {
		t.Fatalf("stats %q", p)
	}
	c.CloseNow()
	testutil.WaitFor(t, "wt end", 3*time.Second, func() bool { return strings.Contains(logs.String(), " wt end ") })
	for _, want := range []string{" wt open from=127.0.0.1:", " wt hello ms=", "nack_n=1 resent_n=1"} {
		if !strings.Contains(logs.String(), want) {
			t.Fatalf("no %q in log:\n%s", want, logs)
		}
	}
	// 인증서·키·해시·token 은 로그에 없다
	for _, secret := range []string{ok.WT.Hash, ok.WT.Token, "PRIVATE KEY"} {
		if strings.Contains(logs.String(), secret) {
			t.Fatalf("secret %q in log", secret)
		}
	}
}

// token 은 한 번만, 10초 안에, 그 세션에만. Origin 이 틀리면 403. 실패해도 남은 token 은 맞는 한 번에 쓸 수 있다.
func TestWTTokenAndOrigin(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	srv := startWTRelay(t, f.Addr(), Config{})
	_, ok := wtJoin(t, srv, 0x0223, "off", "wt")
	try := func(origin, token string, session uint32) int {
		w := *ok.WT
		w.URL = ok.WT.URL + "?s=" + itoa(int(session)) + "&t=" + token
		rsp, sess, err := wtDial(t, &w, origin, token)
		if err == nil {
			_ = sess.CloseWithError(0, "")
			return 200
		}
		return statusOf(rsp)
	}
	bad := strings.Repeat("0", 32)
	if c := try(devOrigin, bad, ok.Session); c != http.StatusUnauthorized {
		t.Fatalf("bad token: %d", c)
	}
	if c := try("https://evil.example", ok.WT.Token, ok.Session); c != http.StatusForbidden {
		t.Fatalf("bad origin: %d", c)
	}
	if c := try(devOrigin, ok.WT.Token, ok.Session+2); c != http.StatusNotFound {
		t.Fatalf("other session: %d", c)
	}
	if c := try(devOrigin, ok.WT.Token, ok.Session); c != 200 {
		t.Fatalf("good: %d", c)
	}
	if c := try(devOrigin, ok.WT.Token, ok.Session); c != http.StatusUnauthorized {
		t.Fatalf("reuse: %d", c)
	}
	for _, want := range []string{"reason=token", "reason=origin", "reason=no_session"} {
		if !strings.Contains(logs.String(), want) {
			t.Fatalf("no %q in log", want)
		}
	}
	// 10초 지난 token
	_, ok2 := wtJoin(t, srv, 0x0224, "off", "wt")
	srv.mu.Lock()
	ss := srv.sessions[ok2.Session]
	srv.mu.Unlock()
	ss.wtMu.Lock()
	ss.wtTokAt = time.Now().Add(-wtTokenLife - time.Second)
	ss.wtMu.Unlock()
	w := *ok2.WT
	w.URL = wtURL(t, ok2, ok2.WT.Token)
	if rsp, _, err := wtDial(t, &w, devOrigin, ok2.WT.Token); err == nil || statusOf(rsp) != http.StatusUnauthorized {
		t.Fatalf("expired token: %v %d", err, statusOf(rsp))
	}
}

// W_OK 에 wt 가 없는 때: want "ws", 또는 WT 입구가 꺼짐. CSP 는 WT 포트를 connect-src 에 둔다(꺼지면 'self' 만).
func TestWTOffAndCSP(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	srv := startWTRelay(t, f.Addr(), Config{})
	if _, ok := wtJoin(t, srv, 0x0225, "off", "ws"); ok.WT != nil {
		t.Fatalf("want ws gave wt %+v", ok.WT)
	}
	csp := get(t, srv, "/", nil).Header.Get("Content-Security-Policy")
	if !strings.Contains(csp, "connect-src 'self' https://relay.example.com:"+itoa(srv.WTPort())+" https://localhost:"+itoa(srv.WTPort())+";") {
		t.Fatalf("csp %q", csp)
	}
	f2 := fakeadb.NewRedroid(t)
	off := startWebRelay(t, f2.Addr(), Config{})
	if _, ok := wtJoin(t, off, 0x0226, "off", "wt"); ok.WT != nil {
		t.Fatalf("wt off gave %+v", ok.WT)
	}
	if csp := get(t, off, "/", nil).Header.Get("Content-Security-Policy"); csp != webCSP {
		t.Fatalf("csp %q", csp)
	}
}

// WT 로 보내는 중에 /ws/media 가 붙으면 WT 를 연결째 닫고 WS 로 바꾼다: 메타·설정 먼저, 다음 키프레임까지 건너뜀.
func TestWTFallbackToWS(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	// 조작 길에 아무것도 보내지 않으므로 시험 기본 IdleAfter(3초)면 부하가 클 때 세션이 idle 로 닫힌다.
	// WT→WS 는 GOP 를 다시 넣으므로(TestWTFallbackResync) 이 시험은 옛 동작(다음 키부터)을 RESYNC=off 로 본다.
	srv := startWTRelay(t, f.Addr(), Config{IdleAfter: 30 * time.Second, ResyncOff: true})
	_, ok := wtJoin(t, srv, 0x0227, "off", "wt")
	inst := f.Instance(0)
	inst.SendVideo(proto.ScrcpyConfig, testutil.SPSPPS())
	inst.SendVideo(16667, testutil.IDRFrame(5000))
	sess := dialOK(t, ok)
	r := newWTRecv()
	go r.run(sess)
	testutil.WaitFor(t, "wt frames", 5*time.Second, r.has(func(r *wtRecv) bool { return len(r.frames) >= 2 }))
	m := webAttach(t, srv, ok)
	// webAttach 는 ATTACH 를 보내기만 한다. 중계기가 그것을 받아 WT 를 닫기 전에 다음 프레임을 보내면 그 프레임은 WT 로 나가고,
	// 그 뒤 영상이 더 없으니 WS 로 바꾸기(다음 보내기에서 일어난다)가 끝내 일어나지 않는다. WT 를 놓친 것(media_lost)을 본 뒤 보낸다.
	testutil.WaitFor(t, "wt switch", 5*time.Second, func() bool { return strings.Contains(logs.String(), "media_switch from=wt to=ws why=ws_attach") })
	inst.SendVideo(33334, testutil.PFrame(700)) // 키프레임 전이라 WS 에서는 건너뜀
	idr2 := testutil.IDRFrame(6000)
	inst.SendVideo(50001, idr2)
	var heads []uint64
	for len(heads) < 3 {
		x := readMedia(t, m)
		heads = append(heads, x.head)
	}
	if heads[0] != proto.ScrcpySession|1536 || heads[1] != proto.ScrcpyConfig || heads[2] != 50001 {
		t.Fatalf("ws heads %x", heads)
	}
	testutil.WaitFor(t, "wt closed", 3*time.Second, func() bool {
		select {
		case <-sess.Context().Done():
			return true
		default:
			return false
		}
	})
	// WS 가 붙으면 곧바로 WT 를 연결째 닫는다(보내기가 데이터그램 줄에 묶여 있어도 풀리게).
	if !strings.Contains(logs.String(), "wt close why=ws_attach") {
		t.Fatalf("log:\n%s", logs)
	}
	// 같은 세션에 WT 를 다시 열 수 없다(처음 붙기만, token 도 썼다)
	w := *ok.WT
	w.URL = wtURL(t, ok, ok.WT.Token)
	if _, _, err := wtDial(t, &w, devOrigin, ok.WT.Token); err == nil {
		t.Fatal("second wt accepted")
	}
}

// WT 가 닫히면(브라우저가 코드 0 으로 닫음) media_wt_closed by=client(잃음 아님), 그 뒤 /ws/media 로 이어 붙는다.
func TestWTClosedThenWS(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	srv := startWTRelay(t, f.Addr(), Config{})
	_, ok := wtJoin(t, srv, 0x0228, "off", "wt")
	inst := f.Instance(0)
	inst.SendVideo(proto.ScrcpyConfig, testutil.SPSPPS())
	inst.SendVideo(16667, testutil.IDRFrame(5000))
	sess := dialOK(t, ok)
	r := newWTRecv()
	go r.run(sess)
	testutil.WaitFor(t, "wt frames", 5*time.Second, r.has(func(r *wtRecv) bool { return len(r.frames) >= 2 }))
	_ = sess.CloseWithError(0, "bye")
	testutil.WaitFor(t, "wt closed", 3*time.Second, func() bool { return strings.Contains(logs.String(), "media_wt_closed by=client") })
	m := webAttach(t, srv, ok)
	inst.SendVideo(33334, testutil.IDRFrame(4000))
	var heads []uint64
	for len(heads) < 3 {
		heads = append(heads, readMedia(t, m).head)
	}
	if heads[0] != proto.ScrcpySession|1536 || heads[1] != proto.ScrcpyConfig || heads[2] != 33334 {
		t.Fatalf("ws heads %x", heads)
	}
}

// 받는 데이터그램 속도 상한: 넘치면 버리고 wt end 에 in_drop_n 으로 센다.
func TestWTInboundLimit(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	srv := startWTRelay(t, f.Addr(), Config{})
	c, ok := wtJoin(t, srv, 0x0229, "off", "wt")
	sess := dialOK(t, ok)
	go newWTRecv().run(sess)
	ping := dgram(proto.UDPPing, ok.Session, make([]byte, 8))
	// quic-go 는 받는 줄(128)이 차면 스스로 버린다. 그보다 느리게(초당 약 4000) 보내 이 상한(초당 400)이 버리는지 본다.
	for i := 0; i < 2000; i++ {
		_ = sess.SendDatagram(ping)
		if i%20 == 19 {
			time.Sleep(5 * time.Millisecond)
		}
	}
	_ = sess.SendDatagram(dgram(proto.UDPPing, ok.Session+1, make([]byte, 8)))
	time.Sleep(300 * time.Millisecond)
	c.CloseNow()
	testutil.WaitFor(t, "wt end", 3*time.Second, func() bool { return strings.Contains(logs.String(), " wt end ") })
	i := strings.Index(logs.String(), "in_drop_n=")
	if i < 0 || strings.HasPrefix(logs.String()[i:], "in_drop_n=0") {
		t.Fatalf("no drops:\n%s", logs)
	}
}

// 인증서: ECDSA P-256, 유효 기간 14일 이하, 6일 남으면 새로(해시가 바뀐다).
func TestWTCert(t *testing.T) {
	now := time.Date(2026, 12, 12, 0, 0, 0, 0, time.UTC)
	c := newWTCert([]string{"192.0.2.10", "relay.example.com"})
	c.now = func() time.Time { return now }
	cert, h1, err := c.current()
	if err != nil {
		t.Fatal(err)
	}
	x, _ := x509.ParseCertificate(cert.Certificate[0])
	if k, ok := x.PublicKey.(*ecdsa.PublicKey); !ok || k.Curve != elliptic.P256() {
		t.Fatal("not P-256")
	}
	if d := x.NotAfter.Sub(x.NotBefore); d > 14*24*time.Hour {
		t.Fatalf("life %s", d)
	}
	if len(x.DNSNames) != 1 || x.DNSNames[0] != "relay.example.com" || len(x.IPAddresses) != 1 || !x.IPAddresses[0].Equal(net.ParseIP("192.0.2.10")) {
		t.Fatalf("names %v %v", x.DNSNames, x.IPAddresses)
	}
	if sha256.Sum256(cert.Certificate[0]) != h1 {
		t.Fatal("hash")
	}
	now = now.Add(6 * 24 * time.Hour)
	if _, h, _ := c.current(); h != h1 {
		t.Fatal("renewed too early")
	}
	now = now.Add(2 * 24 * time.Hour)
	if _, h, _ := c.current(); h == h1 {
		t.Fatal("not renewed")
	}
}

// ALLOW_CIDR 밖의 UDP 는 QUIC 에 넘기지 않는다.
func TestWTAllowConn(t *testing.T) {
	a, _ := net.ListenPacket("udp", "127.0.0.1:0")
	b, _ := net.ListenPacket("udp", "127.0.0.1:0")
	defer a.Close()
	defer b.Close()
	ac := &allowConn{PacketConn: a, ok: func(x net.Addr) bool { return x.String() != b.LocalAddr().String() }}
	_, _ = b.WriteTo([]byte("no"), a.LocalAddr())
	c, _ := net.ListenPacket("udp", "127.0.0.1:0")
	defer c.Close()
	_, _ = c.WriteTo([]byte("yes"), a.LocalAddr())
	buf := make([]byte, 16)
	_ = a.SetReadDeadline(time.Now().Add(2 * time.Second))
	n, from, err := ac.ReadFrom(buf)
	if err != nil || string(buf[:n]) != "yes" || from.String() != c.LocalAddr().String() || ac.drops.Load() != 1 {
		t.Fatalf("%q %v %v drops=%d", buf[:n], from, err, ac.drops.Load())
	}
}

// quic-go 가 버퍼를 키울 수 있되(SetReadBuffer·SetWriteBuffer·SyscallConn) ReadMsgUDP 로 거르기를 건너뛰지 못해야 한다.
func TestWTAllowConnBuffers(t *testing.T) {
	uc, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer uc.Close()
	var pc net.PacketConn = &allowConn{PacketConn: uc, ok: func(net.Addr) bool { return true }}
	if _, ok := pc.(interface{ SetReadBuffer(int) error }); !ok {
		t.Fatal("no SetReadBuffer")
	}
	if _, ok := pc.(interface{ SetWriteBuffer(int) error }); !ok {
		t.Fatal("no SetWriteBuffer")
	}
	if _, ok := pc.(interface {
		SyscallConn() (syscall.RawConn, error)
	}); !ok {
		t.Fatal("no SyscallConn")
	}
	if _, ok := pc.(interface {
		ReadMsgUDP(b, oob []byte) (n, oobn, flags int, addr *net.UDPAddr, err error)
	}); ok {
		t.Fatal("ReadMsgUDP exposed: quic-go would bypass the CIDR filter")
	}
	if err := pc.(*allowConn).SetReadBuffer(1 << 20); err != nil {
		t.Fatal(err)
	}
	if rcv, snd := sockBufs(uc); rcv <= 0 || snd <= 0 {
		t.Fatalf("sockBufs %d %d", rcv, snd)
	}
}
