package relay

// 웹 WebTransport 입구(protocol/PROTOCOL.md "웹 WebTransport"): HTTP/3(QUIC) 를 cfg.WTListen(기본 :27201/udp)에 연다.
// 리버스 프록시를 거치지 않는 길이라 중계기가 모두 검사한다:
//   - 출발 주소 ALLOW_CIDR: QUIC 핸드셰이크 전에 UDP 를 거른다(allowConn).
//   - Origin: CONNECT 의 Origin 이 WebOrigins 가운데 하나.
//   - token: W_OK 로 준 세션별 128비트, 한 번만, 10초 안에.
//   - 상한: 동시 WT 세션 wtMaxSessions, 세션당 받는 데이터그램 속도(media_wt.go).
// 인증서는 메모리에서 만든 ECDSA P-256 자체 서명(13일, 6일 남으면 새로). 디스크·로그에 남기지 않는다. 해시는 W_OK(/ws, 리버스 프록시의 TLS 위)로만 준다.

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"log"
	"math/big"
	"net"
	"net/http"
	"net/url"
	"strconv"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/quic-go/quic-go"
	"github.com/quic-go/quic-go/http3"
	"github.com/quic-go/webtransport-go"
)

const (
	// wtCertLife: 브라우저(serverCertificateHashes)는 유효 기간 14일 이하만 받는다.
	wtCertLife = 13 * 24 * time.Hour
	// wtCertRenew: 남은 기간이 이만큼 아래면 새로 만든다(새 W_OK 부터 새 해시).
	wtCertRenew = 6 * 24 * time.Hour
	// wtTokenLife: W_OK 뒤 WT 를 열 때까지.
	wtTokenLife = 10 * time.Second
	// wtMaxSessions: 동시 WT 세션(웹 세션은 접두마다 하나라 몇 개를 넘지 않는다).
	wtMaxSessions = 8
	wtPath        = "/wt"
)

// wtCert 는 지금 쓰는 인증서와 그 해시.
type wtCert struct {
	mu       sync.Mutex
	hosts    []string
	cert     *tls.Certificate
	hash     [32]byte
	notAfter time.Time
	now      func() time.Time // 시험용
}

func newWTCert(hosts []string) *wtCert { return &wtCert{hosts: hosts, now: time.Now} }

// current 는 인증서와 해시(필요하면 새로 만든다).
func (c *wtCert) current() (*tls.Certificate, [32]byte, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	now := c.now()
	if c.cert == nil || c.notAfter.Sub(now) < wtCertRenew {
		cert, hash, notAfter, err := makeWTCert(c.hosts, now)
		if err != nil {
			return nil, [32]byte{}, err
		}
		c.cert, c.hash, c.notAfter = cert, hash, notAfter
		log.Printf("wt cert new not_after=%s", notAfter.UTC().Format(time.RFC3339)) // 해시·키는 남기지 않는다
	}
	return c.cert, c.hash, nil
}

func makeWTCert(hosts []string, now time.Time) (*tls.Certificate, [32]byte, time.Time, error) {
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return nil, [32]byte{}, time.Time{}, err
	}
	serial, err := rand.Int(rand.Reader, new(big.Int).Lsh(big.NewInt(1), 120))
	if err != nil {
		return nil, [32]byte{}, time.Time{}, err
	}
	notBefore := now.Add(-time.Minute) // 시계 어긋남 조금. 합이 14일을 넘지 않게
	tpl := &x509.Certificate{
		SerialNumber: serial, Subject: pkix.Name{CommonName: "scrcpy-relay wt"},
		NotBefore: notBefore, NotAfter: notBefore.Add(wtCertLife),
		KeyUsage: x509.KeyUsageDigitalSignature, ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
	}
	for _, h := range hosts {
		if ip := net.ParseIP(h); ip != nil {
			tpl.IPAddresses = append(tpl.IPAddresses, ip)
		} else if h != "" {
			tpl.DNSNames = append(tpl.DNSNames, h)
		}
	}
	der, err := x509.CreateCertificate(rand.Reader, tpl, tpl, &key.PublicKey, key)
	if err != nil {
		return nil, [32]byte{}, time.Time{}, err
	}
	return &tls.Certificate{Certificate: [][]byte{der}, PrivateKey: key}, sha256.Sum256(der), tpl.NotAfter, nil
}

// allowConn 은 ALLOW_CIDR 밖에서 온 UDP 를 QUIC 에 넘기기 전에 버린다. net.PacketConn 만 드러내
// quic-go 가 ReadMsgUDP 로 이 거르기를 건너뛰지 못하게 한다(대신 GSO·ECN 없이 보통 길로 돈다).
type allowConn struct {
	net.PacketConn
	ok    func(net.Addr) bool
	drops atomic.Int64
}

// 받기·보내기 버퍼는 quic-go 가 키울 수 있게 드러낸다(없으면 시작 때 "doesn't allow setting of receive buffer size" 경고).
// SyscallConn 은 크기를 재고 RCVBUFFORCE 를 해 보는 데만 쓴다. ReadMsgUDP·WriteMsgUDP 는 드러내지 않으므로 quic-go 는 여전히 ReadFrom(거르기)을 쓴다.
func (c *allowConn) SetReadBuffer(n int) error  { return c.udp().SetReadBuffer(n) }
func (c *allowConn) SetWriteBuffer(n int) error { return c.udp().SetWriteBuffer(n) }
func (c *allowConn) SyscallConn() (syscall.RawConn, error) {
	if u := c.udp(); u != nil {
		return u.SyscallConn()
	}
	return nil, errors.New("not udp")
}

func (c *allowConn) udp() *net.UDPConn { u, _ := c.PacketConn.(*net.UDPConn); return u }

// sockBufs 는 커널이 실제로 준 받기·보내기 버퍼(바이트, 리눅스는 요청의 두 배로 알린다). 모르면 −1.
func sockBufs(u *net.UDPConn) (rcv, snd int) {
	rcv, snd = -1, -1
	rc, err := u.SyscallConn()
	if err != nil {
		return
	}
	_ = rc.Control(func(fd uintptr) {
		if v, err := syscall.GetsockoptInt(int(fd), syscall.SOL_SOCKET, syscall.SO_RCVBUF); err == nil {
			rcv = v
		}
		if v, err := syscall.GetsockoptInt(int(fd), syscall.SOL_SOCKET, syscall.SO_SNDBUF); err == nil {
			snd = v
		}
	})
	return
}

func (c *allowConn) ReadFrom(b []byte) (int, net.Addr, error) {
	for {
		n, a, err := c.PacketConn.ReadFrom(b)
		if err != nil || c.ok(a) {
			return n, a, err
		}
		c.drops.Add(1)
	}
}

// wtServer 는 WT 입구 하나.
type wtServer struct {
	s      *Server
	conn   *allowConn
	cert   *wtCert
	port   int
	srv    *webtransport.Server
	active atomic.Int32
}

// startWT 는 cfg.WTListen 에 WT 입구를 연다(비면 열지 않는다). 서빙은 Serve 에서.
func (s *Server) startWT() error {
	if s.cfg.WTListen == "" {
		return nil
	}
	ua, err := net.ResolveUDPAddr("udp", s.cfg.WTListen)
	if err != nil {
		return err
	}
	uc, err := net.ListenUDP("udp", ua)
	if err != nil {
		return err
	}
	_ = uc.SetReadBuffer(2 << 20)
	_ = uc.SetWriteBuffer(4 << 20)
	hosts := []string{}
	if ua.IP != nil && !ua.IP.IsUnspecified() {
		hosts = append(hosts, ua.IP.String())
	}
	for _, o := range s.cfg.WebOrigins {
		if u, err := url.Parse(o); err == nil && u.Hostname() != "" {
			hosts = append(hosts, u.Hostname())
		}
	}
	w := &wtServer{s: s, conn: &allowConn{PacketConn: uc, ok: s.allowed}, cert: newWTCert(hosts), port: uc.LocalAddr().(*net.UDPAddr).Port}
	if _, _, err := w.cert.current(); err != nil {
		uc.Close()
		return err
	}
	tlsConf := http3.ConfigureTLSConfig(&tls.Config{MinVersion: tls.VersionTLS13,
		GetCertificate: func(*tls.ClientHelloInfo) (*tls.Certificate, error) {
			c, _, err := w.cert.current()
			return c, err
		}})
	mux := http.NewServeMux()
	mux.HandleFunc(wtPath, w.serve)
	h3 := &http3.Server{TLSConfig: tlsConf, Handler: mux,
		// QUIC 연결을 요청 문맥에 둔다: WT 를 버릴 때 연결째 닫아야 데이터그램 줄에서 기다리던 보내기가 풀린다(wtSink.close).
		ConnContext: func(ctx context.Context, c *quic.Conn) context.Context { return context.WithValue(ctx, wtConnKey{}, c) },
		QUICConfig: &quic.Config{EnableDatagrams: true, EnableStreamResetPartialDelivery: true,
			HandshakeIdleTimeout: 5 * time.Second, MaxIdleTimeout: 15 * time.Second, KeepAlivePeriod: 5 * time.Second,
			MaxIncomingStreams: 16, MaxIncomingUniStreams: 16}}
	w.srv = &webtransport.Server{H3: h3, CheckOrigin: s.originOK}
	s.wt = w
	return nil
}

func (w *wtServer) run() {
	// quic-go 가 Serve 를 시작하며 버퍼를 키워 본 뒤의 실제 크기(커널 rmem_max·wmem_max 에 묶인다)
	time.AfterFunc(time.Second, func() {
		if u := w.conn.udp(); u != nil {
			rcv, snd := sockBufs(u)
			log.Printf("wt udp rcvbuf_kb=%d sndbuf_kb=%d", rcv/1024, snd/1024)
		}
	})
	err := w.srv.Serve(w.conn)
	switch {
	case err == nil:
	case errors.Is(err, quic.ErrServerClosed) || errors.Is(err, net.ErrClosed) || errors.Is(err, context.Canceled):
		// 닫는 중(SIGTERM·시험 끝): 오류가 아니다('wt serve err=context canceled' 가 오류처럼 남았다)
		log.Printf("wt serve stopped why=shutdown")
	default:
		log.Printf("wt serve err=%v", err)
	}
}

func (w *wtServer) close() {
	_ = w.srv.Close()
	_ = w.conn.Close()
}

// originOK: Origin 이 웹 출처 가운데 하나.
func (s *Server) originOK(r *http.Request) bool {
	o := r.Header.Get("Origin")
	for _, x := range s.cfg.WebOrigins {
		if o == x {
			return true
		}
	}
	return false
}

// serve 는 CONNECT /wt?s=<session>&t=<token hex>. 검사를 모두 통과하면 세션 미디어 길에 건넨다.
func (w *wtServer) serve(rw http.ResponseWriter, r *http.Request) {
	s := w.s
	reject := func(code int, why string) {
		log.Printf("reject wt from=%s reason=%s", r.RemoteAddr, why)
		rw.WriteHeader(code)
	}
	if !s.originOK(r) {
		reject(http.StatusForbidden, "origin")
		return
	}
	q := r.URL.Query()
	id64, err := strconv.ParseUint(q.Get("s"), 10, 32)
	tok, terr := hex.DecodeString(q.Get("t"))
	if err != nil || terr != nil || len(tok) != 16 {
		reject(http.StatusBadRequest, "bad_query")
		return
	}
	s.mu.Lock()
	ss := s.sessions[uint32(id64)]
	s.mu.Unlock()
	if ss == nil || ss.web == nil || ss.wm == nil || ss.isClosed() {
		reject(http.StatusNotFound, "no_session")
		return
	}
	if !ss.takeWTToken(tok) {
		reject(http.StatusUnauthorized, "token")
		return
	}
	if w.active.Add(1) > wtMaxSessions {
		w.active.Add(-1)
		reject(http.StatusServiceUnavailable, "cap")
		return
	}
	sess, err := w.srv.Upgrade(rw, r)
	if err != nil {
		w.active.Add(-1)
		log.Printf("reject wt from=%s reason=upgrade err=%q", r.RemoteAddr, err.Error())
		return
	}
	sink := newWTSink(ss, sess, s.cfg.PaceMbps)
	sink.qc, _ = r.Context().Value(wtConnKey{}).(*quic.Conn)
	if !ss.wm.attachWT(sink) {
		w.active.Add(-1)
		ss.logf("wt reject reason=media_already_attached")
		_ = sess.CloseWithError(1, "media already attached")
		return
	}
	ss.logf("wt open from=%s", r.RemoteAddr)
	go func() {
		defer w.active.Add(-1)
		sink.recvLoop()
	}()
}

type wtConnKey struct{}

// wtOK 는 W_OK 의 wt 칸.
type wtOK struct {
	URL   string `json:"url"`
	Hash  string `json:"hash"`  // 인증서 DER 의 SHA-256, base64
	Token string `json:"token"` // 16바이트 hex
}

// webWT 는 이 웹 세션의 W_OK wt 칸(WT 가 꺼졌거나 브라우저가 원하지 않으면 nil). 부르면 새 token 을 만든다.
func (ss *session) webWT() *wtOK {
	w := ss.srv.wt
	// W_OK 에 wt 칸을 실었는지와 까닭: `wt offer=1` / `wt offer=0 why=want_ws|off|bad_origin|cert_err|rand_err`
	no := func(why string) *wtOK { ss.logf("wt offer=0 why=%s", why); return nil }
	if ss.web == nil {
		return nil
	}
	if !ss.web.wantWT {
		return no("want_ws")
	}
	if w == nil {
		return no("off")
	}
	u, err := url.Parse(ss.web.origin)
	if err != nil || u.Hostname() == "" {
		return no("bad_origin")
	}
	_, hash, err := w.cert.current()
	if err != nil {
		ss.logf("wt cert err=%q", err.Error())
		return no("cert_err")
	}
	var tok [16]byte
	if _, err := rand.Read(tok[:]); err != nil {
		return no("rand_err")
	}
	ss.logf("wt offer=1")
	ss.wtMu.Lock()
	ss.wtTok, ss.wtTokAt, ss.wtTokUsed = tok, time.Now(), false
	ss.wtMu.Unlock()
	return &wtOK{URL: fmt.Sprintf("https://%s%s", net.JoinHostPort(u.Hostname(), strconv.Itoa(w.port)), wtPath),
		Hash: base64.StdEncoding.EncodeToString(hash[:]), Token: hex.EncodeToString(tok[:])}
}

// takeWTToken 은 token 이 맞고 아직 안 썼고 10초 안이면 쓴 것으로 표시하고 true. 틀려도 남은 token 은 그대로(한 번만은 맞을 때 센다).
func (ss *session) takeWTToken(t []byte) bool {
	ss.wtMu.Lock()
	defer ss.wtMu.Unlock()
	if ss.wtTokAt.IsZero() || ss.wtTokUsed || time.Since(ss.wtTokAt) > wtTokenLife {
		return false
	}
	if subtle.ConstantTimeCompare(t, ss.wtTok[:]) != 1 {
		return false
	}
	ss.wtTokUsed = true
	return true
}

// WTPort 는 WT 입구 포트(없으면 0, 시작 줄·시험).
func (s *Server) WTPort() int {
	if s.wt == nil {
		return 0
	}
	return s.wt.port
}

// wmWT 는 지금 WT 로 보내고 있으면 그 연결.
func (ss *session) wmWT() *wtSink {
	if ss.wm == nil {
		return nil
	}
	return ss.wm.curWT.Load()
}
