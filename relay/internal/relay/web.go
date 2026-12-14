package relay

// 웹 입구(protocol/PROTOCOL.md "Web"): HTTP 하나(기본 :27280, TLS 를 끝내는 리버스 프록시만 부른다)에
//   - 정적 파일(go:embed, relay/webui): 해시 이름은 immutable, index.html 은 no-cache. gzip 은 미리 만들어 둔다.
//   - GET /api/health: HEALTH 와 같은 값(JSON). 시작 화면의 상태 줄.
//   - /ws: 조작 길(web_ctrl.go), /ws/media: 미디어 길(media_ws.go).
// 모든 답에 보안 헤더(CSP·COOP·COEP·CORP·Permissions-Policy·Referrer-Policy·nosniff)를 건다. /ws·/ws/media 는 Origin 이 허용 목록에
// 있어야 한다(교차 사이트 WebSocket 으로 기기를 조작하지 못하게).

import (
	"bytes"
	"compress/gzip"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io/fs"
	"log"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"path"
	"runtime"
	"strconv"
	"strings"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
)

// webCSP: 바깥 리소스가 없다. WS 는 같은 출처('self' 가 wss 도 덮는다, CSP3). WebTransport 는 포트가 달라 buildCSP 가
// connect-src 에 https://<웹 출처 이름>:<WT 포트> 를 더한다.
const webCSP = "default-src 'none'; script-src 'self'; worker-src 'self'; style-src 'self'; img-src 'self' data: blob:; " +
	"connect-src 'self'; manifest-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'"

// buildCSP 는 WT 포트가 있으면(0 이 아니면) connect-src 에 WT 주소들을 더한다.
func buildCSP(origins []string, wtPort int) string {
	if wtPort == 0 {
		return webCSP
	}
	extra := ""
	for _, o := range origins {
		if u, err := url.Parse(o); err == nil && u.Hostname() != "" {
			extra += " https://" + net.JoinHostPort(u.Hostname(), strconv.Itoa(wtPort))
		}
	}
	return strings.Replace(webCSP, "connect-src 'self';", "connect-src 'self'"+extra+";", 1)
}

func setSecurityHeaders(h http.Header, csp string) {
	h.Set("Content-Security-Policy", csp)
	h.Set("Cross-Origin-Opener-Policy", "same-origin")
	h.Set("Cross-Origin-Embedder-Policy", "require-corp")
	h.Set("Cross-Origin-Resource-Policy", "same-origin")
	h.Set("Permissions-Policy", "camera=(), microphone=(), geolocation=(), payment=(), usb=()")
	h.Set("Referrer-Policy", "no-referrer")
	h.Set("X-Content-Type-Options", "nosniff")
	h.Set("X-Frame-Options", "DENY")
}

// webFile 은 미리 읽어 둔 정적 파일 하나.
type webFile struct {
	body, gz []byte
	ctype    string
	etag     string
	cache    string
}

var webTypes = map[string]string{
	".html": "text/html; charset=utf-8", ".js": "text/javascript; charset=utf-8", ".css": "text/css; charset=utf-8",
	".svg": "image/svg+xml", ".png": "image/png", ".ico": "image/x-icon", ".json": "application/json",
	".webmanifest": "application/manifest+json", ".txt": "text/plain; charset=utf-8",
}

// loadWebFiles 는 [fsys] 의 파일을 모두 메모리에 올린다(점 파일 빼고). assets/ 아래는 이름에 해시가 있어 immutable.
func loadWebFiles(fsys fs.FS) (map[string]*webFile, error) {
	files := map[string]*webFile{}
	if fsys == nil {
		return files, nil
	}
	err := fs.WalkDir(fsys, ".", func(p string, d fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if strings.HasPrefix(d.Name(), ".") && p != "." {
			if d.IsDir() {
				return fs.SkipDir
			}
			return nil
		}
		if d.IsDir() {
			return nil
		}
		b, err := fs.ReadFile(fsys, p)
		if err != nil {
			return err
		}
		ct, ok := webTypes[path.Ext(p)]
		if !ok {
			ct = "application/octet-stream"
		}
		sum := sha256.Sum256(b)
		f := &webFile{body: b, ctype: ct, etag: `"` + hex.EncodeToString(sum[:8]) + `"`, cache: "no-cache"}
		if strings.HasPrefix(p, "assets/") {
			f.cache = "public, max-age=31536000, immutable"
		}
		if strings.HasPrefix(ct, "text/") || strings.Contains(ct, "svg") || strings.Contains(ct, "json") {
			var gz bytes.Buffer
			w, _ := gzip.NewWriterLevel(&gz, gzip.BestCompression)
			_, _ = w.Write(b)
			_ = w.Close()
			if gz.Len() < len(b) {
				f.gz = gz.Bytes()
			}
		}
		files[p] = f
		return nil
	})
	return files, err
}

// remoteIP 는 HTTP 요청의 TCP 출발 주소(리버스 프록시를 거치면 프록시의 주소).
func remoteIP(r *http.Request) net.IP {
	ap, err := netip.ParseAddrPort(r.RemoteAddr)
	if err != nil {
		return nil
	}
	return net.IP(ap.Addr().Unmap().AsSlice())
}

// webAddr 는 로그용 출발지: 프록시를 거쳤으면 X-Forwarded-For 의 첫 주소(브라우저), 아니면 TCP 주소.
type webAddr struct{ s string }

func (a webAddr) Network() string { return "ws" }
func (a webAddr) String() string  { return a.s }

func clientAddr(r *http.Request) net.Addr {
	if xff := r.Header.Get("X-Forwarded-For"); xff != "" {
		first := strings.TrimSpace(strings.Split(xff, ",")[0])
		if _, err := netip.ParseAddr(first); err == nil {
			return webAddr{first + " via " + r.RemoteAddr}
		}
	}
	return webAddr{r.RemoteAddr}
}

func (s *Server) originAllowed(o string) bool {
	if o == "" {
		return false
	}
	for _, a := range s.cfg.WebOrigins {
		if o == a {
			return true
		}
	}
	return false
}

// checkWS 는 /ws·/ws/media 의 Origin 을 본다. 아니면 403 을 쓰고 false.
func (s *Server) checkWS(w http.ResponseWriter, r *http.Request, what string) bool {
	o := r.Header.Get("Origin")
	if !s.originAllowed(o) {
		log.Printf("reject %s from=%s reason=origin origin=%q", what, clientAddr(r), o)
		http.Error(w, "forbidden origin", http.StatusForbidden)
		return false
	}
	return true
}

func (s *Server) webHandler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("/ws", s.serveWSCtrl)
	mux.HandleFunc("/ws/media", s.serveWSMedia)
	mux.HandleFunc("/api/health", s.serveHealthJSON)
	mux.HandleFunc("/", s.serveStatic)
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		setSecurityHeaders(w.Header(), s.csp)
		if !s.allowed(&net.TCPAddr{IP: remoteIP(r)}) {
			log.Printf("reject http from=%s reason=not_allowed", r.RemoteAddr)
			http.Error(w, "forbidden", http.StatusForbidden)
			return
		}
		mux.ServeHTTP(w, r)
	})
}

func (s *Server) serveStatic(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet && r.Method != http.MethodHead {
		w.Header().Set("Allow", "GET, HEAD")
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	p := strings.TrimPrefix(path.Clean("/"+r.URL.Path), "/")
	if p == "" {
		p = "index.html"
	}
	f := s.webFiles[p]
	if f == nil {
		if p == "index.html" {
			http.Error(w, "web ui not built", http.StatusServiceUnavailable)
			return
		}
		http.NotFound(w, r)
		return
	}
	h := w.Header()
	h.Set("Content-Type", f.ctype)
	h.Set("Cache-Control", f.cache)
	h.Set("ETag", f.etag)
	h.Add("Vary", "Accept-Encoding")
	if inm := r.Header.Get("If-None-Match"); inm != "" && inm == f.etag {
		w.WriteHeader(http.StatusNotModified)
		return
	}
	body := f.body
	if f.gz != nil && strings.Contains(r.Header.Get("Accept-Encoding"), "gzip") {
		h.Set("Content-Encoding", "gzip")
		body = f.gz
	}
	h.Set("Content-Length", strconv.Itoa(len(body)))
	if r.Method == http.MethodHead {
		return
	}
	_, _ = w.Write(body)
}

// healthJSON 은 HEALTH_OK 와 같은 칸.
type healthJSON struct {
	Proto      int    `json:"proto"`
	Adb        string `json:"adb"`
	Sessions   int    `json:"sessions"`
	AdbStreams int64  `json:"adb_streams"`
	Goroutines int    `json:"goroutines"`
	Viewers    int    `json:"viewers"`
	Shared     string `json:"shared"`
}

func (s *Server) serveHealthJSON(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	n, st := s.Counts()
	vn, shared := s.hub.Status()
	b, _ := json.Marshal(healthJSON{Proto: proto.Version, Adb: s.adbState(), Sessions: n, AdbStreams: st, Goroutines: runtime.NumGoroutine(), Viewers: vn, Shared: shared})
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	_, _ = w.Write(b)
}

// startHTTP 는 웹 입구를 연다(cfg.HTTPListen 이 비면 열지 않는다).
func (s *Server) startHTTP() error {
	if s.cfg.HTTPListen == "" {
		return nil
	}
	files, err := loadWebFiles(s.cfg.WebFS)
	if err != nil {
		return err
	}
	s.webFiles = files
	ln, err := net.Listen("tcp", s.cfg.HTTPListen)
	if err != nil {
		return err
	}
	s.httpLn = ln
	s.httpSrv = &http.Server{Handler: s.webHandler(), ReadHeaderTimeout: 10 * time.Second, IdleTimeout: 120 * time.Second,
		ErrorLog: log.New(log.Writer(), "http: ", log.LstdFlags|log.Lmicroseconds)}
	return nil
}

func (s *Server) serveHTTP() {
	if s.httpSrv == nil {
		return
	}
	if err := s.httpSrv.Serve(s.httpLn); err != nil && !errors.Is(err, http.ErrServerClosed) {
		log.Printf("http serve err=%v", err)
	}
}

// HTTPAddr 는 웹 입구 주소(시험용, 없으면 "").
func (s *Server) HTTPAddr() string {
	if s.httpLn == nil {
		return ""
	}
	return s.httpLn.Addr().String()
}

// SharedPrefix 는 공유 서버 scid 접두(시작 줄).
func (s *Server) SharedPrefix() uint16 { return s.hub.Prefix() }

// WebFileCount 는 올린 정적 파일 수(시작 줄).
func (s *Server) WebFileCount() int { return len(s.webFiles) }
