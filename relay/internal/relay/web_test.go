package relay

import (
	"bytes"
	"compress/gzip"
	"context"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"os"
	"strings"
	"testing"
	"testing/fstest"
	"time"

	"github.com/coder/websocket"

	"github.com/tunameatball/scrcpy-relay/relay/internal/fakeadb"
	"github.com/tunameatball/scrcpy-relay/relay/internal/hub"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
	"github.com/tunameatball/scrcpy-relay/relay/internal/testutil"
)

const devOrigin = "http://localhost:5173"

var testWebFS = fstest.MapFS{
	"index.html":            {Data: []byte("<!doctype html><title>scrcpy-relay</title>" + strings.Repeat("<p>안녕</p>", 50))},
	"assets/main-AB12.js":   {Data: []byte(strings.Repeat("console.log(1);", 40))},
	"assets/style-CD34.css": {Data: []byte("body{}")},
	".hidden":               {Data: []byte("x")},
}

// WebOrigin 은 시험용 웹 주소(실제 값은 WEB_ORIGINS 환경 변수).
const WebOrigin = "https://relay.example.com"

func startWebRelay(t *testing.T, adb string, cfg Config) *Server {
	t.Helper()
	cfg.HTTPListen = "127.0.0.1:0"
	if cfg.WebOrigins == nil {
		cfg.WebOrigins = []string{WebOrigin, devOrigin}
	}
	if cfg.WebFS == nil {
		cfg.WebFS = testWebFS
	}
	// 웹·WT 시험은 조작 길에 PING 을 보내지 않는다: 시험 기본 IdleAfter(3초)면 느린 기계(-race)에서 세션이 idle 로 닫혀
	// 흔들린다. idle 을 시험하는 곳은 값을 직접 준다.
	if cfg.IdleAfter == 0 {
		cfg.IdleAfter = 30 * time.Second
	}
	return startRelay(t, adb, cfg)
}

func webVectors(t *testing.T) map[string]map[string]any {
	t.Helper()
	b, err := os.ReadFile(testutil.ProtocolDir + "/web_vectors.json")
	if err != nil {
		t.Fatal(err)
	}
	var raw map[string]json.RawMessage
	if err := json.Unmarshal(b, &raw); err != nil {
		t.Fatal(err)
	}
	v := map[string]map[string]any{}
	for k, r := range raw {
		if strings.HasPrefix(k, "_") {
			continue
		}
		var m map[string]any
		if err := json.Unmarshal(r, &m); err != nil {
			t.Fatal(k, err)
		}
		v[k] = m
	}
	return v
}

func unhex(t *testing.T, s any) []byte {
	t.Helper()
	b, err := hex.DecodeString(s.(string))
	if err != nil {
		t.Fatal(err)
	}
	return b
}

func get(t *testing.T, srv *Server, path string, hdr map[string]string) *http.Response {
	t.Helper()
	req, _ := http.NewRequest("GET", "http://"+srv.HTTPAddr()+path, nil)
	for k, v := range hdr {
		req.Header.Set(k, v)
	}
	tr := &http.Transport{DisableCompression: true}
	res, err := (&http.Client{Transport: tr}).Do(req)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { res.Body.Close() })
	return res
}

func TestWebStaticAndHeaders(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	srv := startWebRelay(t, f.Addr(), Config{})
	res := get(t, srv, "/", nil)
	body, _ := io.ReadAll(res.Body)
	if res.StatusCode != 200 || !strings.Contains(string(body), "scrcpy-relay") || res.Header.Get("Content-Type") != "text/html; charset=utf-8" {
		t.Fatalf("index %d %q", res.StatusCode, res.Header)
	}
	h := res.Header
	for k, want := range map[string]string{
		"Content-Security-Policy":      webCSP,
		"Cross-Origin-Opener-Policy":   "same-origin",
		"Cross-Origin-Embedder-Policy": "require-corp",
		"Cross-Origin-Resource-Policy": "same-origin",
		"Referrer-Policy":              "no-referrer",
		"X-Content-Type-Options":       "nosniff",
		"X-Frame-Options":              "DENY",
		"Cache-Control":                "no-cache",
	} {
		if h.Get(k) != want {
			t.Errorf("%s = %q want %q", k, h.Get(k), want)
		}
	}
	if !strings.Contains(h.Get("Content-Security-Policy"), "frame-ancestors 'none'") || !strings.Contains(h.Get("Permissions-Policy"), "camera=()") {
		t.Fatal("csp/permissions")
	}
	// 해시 이름은 immutable, gzip.
	res = get(t, srv, "/assets/main-AB12.js", map[string]string{"Accept-Encoding": "gzip"})
	if res.Header.Get("Cache-Control") != "public, max-age=31536000, immutable" || res.Header.Get("Content-Encoding") != "gzip" ||
		res.Header.Get("Content-Type") != "text/javascript; charset=utf-8" {
		t.Fatalf("asset %q", res.Header)
	}
	zr, err := gzip.NewReader(res.Body)
	if err != nil {
		t.Fatal(err)
	}
	if b, _ := io.ReadAll(zr); !bytes.Equal(b, testWebFS["assets/main-AB12.js"].Data) {
		t.Fatal("gzip body")
	}
	// ETag 304
	etag := res.Header.Get("ETag")
	if r := get(t, srv, "/assets/main-AB12.js", map[string]string{"If-None-Match": etag}); r.StatusCode != 304 {
		t.Fatalf("etag %d", r.StatusCode)
	}
	for _, p := range []string{"/.hidden", "/nope", "/../go.mod", "/assets/"} {
		if r := get(t, srv, p, nil); r.StatusCode != 404 || r.Header.Get("Content-Security-Policy") == "" {
			t.Fatalf("%s: %d", p, r.StatusCode)
		}
	}
	res2, err := http.Post("http://"+srv.HTTPAddr()+"/", "text/plain", nil)
	if err != nil || res2.StatusCode != 405 {
		t.Fatalf("post %v %v", res2, err)
	}
	res2.Body.Close()
	// 상태 줄(HEALTH 와 같은 값)
	res = get(t, srv, "/api/health", nil)
	var hj healthJSON
	_ = json.NewDecoder(res.Body).Decode(&hj)
	if hj.Proto != 1 || hj.Adb != "ok" || hj.Shared != hub.StateDown || res.Header.Get("Cache-Control") != "no-store" {
		t.Fatalf("health %+v", hj)
	}
}

func TestWebNotBuiltAndSourceCheck(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	srv := startWebRelay(t, f.Addr(), Config{WebFS: fstest.MapFS{}})
	if r := get(t, srv, "/", nil); r.StatusCode != 503 {
		t.Fatalf("not built: %d", r.StatusCode)
	}
	_, other, _ := net.ParseCIDR("10.99.0.0/16")
	srv.cfg.Allow = []*net.IPNet{other}
	if r := get(t, srv, "/api/health", nil); r.StatusCode != 403 {
		t.Fatalf("source: %d", r.StatusCode)
	}
}

// Origin 이 허용 목록에 없으면(없음 포함) 403. WS 로 올라가지 않는다.
func TestWebOriginCheck(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	srv := startWebRelay(t, f.Addr(), Config{})
	for _, path := range []string{"/ws", "/ws/media"} {
		for _, o := range []string{"", "https://evil.example", "https://relay.example.com.evil.example", "http://relay.example.com", "null"} {
			h := http.Header{}
			if o != "" {
				h.Set("Origin", o)
			}
			ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
			c, res, err := websocket.Dial(ctx, "ws://"+srv.HTTPAddr()+path, &websocket.DialOptions{HTTPHeader: h})
			cancel()
			if err == nil {
				c.CloseNow()
				t.Fatalf("%s origin %q accepted", path, o)
			}
			if res == nil || res.StatusCode != 403 {
				t.Fatalf("%s origin %q: %v", path, o, res)
			}
		}
	}
	if !strings.Contains(logs.String(), `reject ws from=127.0.0.1:`) || !strings.Contains(logs.String(), `reason=origin origin="https://evil.example"`) {
		t.Fatalf("log:\n%s", logs)
	}
	if n, _ := srv.Counts(); n != 0 {
		t.Fatal("session made")
	}
}

// ── 웹 시청자 도우미 ──

type webClient struct {
	t    *testing.T
	ctrl *websocket.Conn
}

func dialWS(t *testing.T, srv *Server, path string) *websocket.Conn {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	h := http.Header{"Origin": {WebOrigin}, "X-Forwarded-For": {"10.0.0.7"}}
	c, _, err := websocket.Dial(ctx, "ws://"+srv.HTTPAddr()+path, &websocket.DialOptions{HTTPHeader: h})
	if err != nil {
		t.Fatal(err)
	}
	c.SetReadLimit(4 << 20)
	t.Cleanup(func() { c.CloseNow() })
	return c
}

func wsSend(t *testing.T, c *websocket.Conn, typ byte, p []byte) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	if err := c.Write(ctx, websocket.MessageBinary, encodeWSFrame(typ, p)); err != nil {
		t.Fatal(err)
	}
}

func wsRead(t *testing.T, c *websocket.Conn, d time.Duration) ([]byte, error) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), d)
	defer cancel()
	_, m, err := c.Read(ctx)
	return m, err
}

// wsFrame 은 조작 길에서 [typ] 틀이 올 때까지 읽는다(STATS·PONG 은 넘긴다).
func wsFrame(t *testing.T, c *websocket.Conn, typ byte) []byte {
	t.Helper()
	deadline := time.Now().Add(10 * time.Second)
	for time.Now().Before(deadline) {
		m, err := wsRead(t, c, time.Until(deadline))
		if err != nil {
			t.Fatalf("waiting type %x: %v", typ, err)
		}
		ft, p, err := decodeWSFrame(m)
		if err != nil {
			t.Fatal(err)
		}
		if ft == typ {
			return p
		}
		if ft == proto.TypeErr && typ != proto.TypeErr {
			t.Fatalf("ERR %q while waiting %x", p, typ)
		}
	}
	t.Fatalf("no type %x", typ)
	return nil
}

func helloJSON(prefix int, audio string) []byte {
	return []byte(`{"ver":1,"prefix":` + itoa(prefix) + `,"maxFps":60,"maxSize":0,"audio":"` + audio + `","apply":false,"want":"ws","maxDatagram":0,"client":"web/0.1 test"}`)
}

func itoa(n int) string { b, _ := json.Marshal(n); return string(b) }

func webJoin(t *testing.T, srv *Server, prefix int, audio string) (*websocket.Conn, wOK) {
	t.Helper()
	c := dialWS(t, srv, "/ws")
	wsSend(t, c, proto.TypeWHello, helloJSON(prefix, audio))
	var ok wOK
	if err := json.Unmarshal(wsFrame(t, c, proto.TypeWOK), &ok); err != nil {
		t.Fatal(err)
	}
	return c, ok
}

func webAttach(t *testing.T, srv *Server, ok wOK) *websocket.Conn {
	t.Helper()
	m := dialWS(t, srv, "/ws/media")
	wsSend(t, m, proto.TypeAttach, proto.Attach{Session: ok.Session, Token: ok.Token, Stream: proto.AttachWebMedia}.Encode())
	return m
}

type mediaMsg struct {
	ch    byte
	head  uint64
	n     uint32
	data  []byte
	codec uint32
}

func readMedia(t *testing.T, m *websocket.Conn) mediaMsg {
	t.Helper()
	b, err := wsRead(t, m, 5*time.Second)
	if err != nil {
		t.Fatalf("media read: %v", err)
	}
	if b[0] == proto.WebChanAudioCodec {
		return mediaMsg{ch: b[0], codec: binary.BigEndian.Uint32(b[1:])}
	}
	return mediaMsg{ch: b[0], head: binary.BigEndian.Uint64(b[1:]), n: binary.BigEndian.Uint32(b[9:]), data: b[13:]}
}

// 웹 규약 예시 바이트(protocol/web_vectors.json)를 중계기 쪽도 같게 만들고 읽는다.
func TestWebVectors(t *testing.T) {
	v := webVectors(t)
	typ, p, err := decodeWSFrame(unhex(t, v["w_hello"]["frame"]))
	if err != nil || typ != proto.TypeWHello || string(p) != v["w_hello"]["json"] {
		t.Fatalf("w_hello frame %x %q %v", typ, p, err)
	}
	wh, err := parseWHello(p)
	if err != nil || wh.hello.Prefix != 9201 || wh.hello.MaxFps != 60 || wh.hello.MaxSize != 0 || !wh.hello.Audio ||
		wh.hello.AudioCodec != proto.AudioCodecRaw || wh.hello.Apply || !wh.hello.Attach || wh.client != "web/0.1 Chrome/143 Android" {
		t.Fatalf("w_hello %+v %v", wh, err)
	}
	var ok wOK
	if err := json.Unmarshal([]byte(v["w_ok"]["json"].(string)), &ok); err != nil {
		t.Fatal(err)
	}
	if got := hex.EncodeToString(encodeWSFrame(proto.TypeWOK, ok.encode())); got != v["w_ok"]["frame"] {
		t.Fatalf("w_ok\n got %s\nwant %s", got, v["w_ok"]["frame"])
	}
	wh, err = parseWHello([]byte(v["w_hello_settings"]["json"].(string)))
	if err != nil || wh.hello.Settings == nil || *wh.hello.Settings != (proto.HelloSettings{Codecs: 1, OwnIfAlone: true}) || !wh.hello.Resync {
		t.Fatalf("w_hello_settings %+v %v", wh, err)
	}
	ok = wOK{}
	if err := json.Unmarshal([]byte(v["w_ok_settings"]["json"].(string)), &ok); err != nil {
		t.Fatal(err)
	}
	if got := hex.EncodeToString(encodeWSFrame(proto.TypeWOK, ok.encode())); got != v["w_ok_settings"]["frame"] {
		t.Fatalf("w_ok_settings\n got %s\nwant %s", got, v["w_ok_settings"]["frame"])
	}
	ev, _ := json.Marshal(map[string]string{"event": "restart", "why": "capture_reset"})
	if got := hex.EncodeToString(encodeWSFrame(proto.TypeEvent, ev)); got != v["event_restart"]["frame"] {
		t.Fatalf("event %s", got)
	}
	if got := hex.EncodeToString(encodeWSFrame(proto.TypeErr, []byte("replaced"))); got != v["err_replaced"]["frame"] {
		t.Fatalf("err %s", got)
	}
	for _, k := range []string{"ctrl_touch_down", "ping", "w_log"} {
		if _, _, err := decodeWSFrame(unhex(t, v[k]["frame"])); err != nil {
			t.Fatalf("%s: %v", k, err)
		}
	}
	at, ap, _ := decodeWSFrame(unhex(t, v["attach_media"]["frame"]))
	if a, err := proto.DecodeAttach(ap); at != proto.TypeAttach || err != nil || a.Session != 305419845 || a.Token != 3735928559 || a.Stream != proto.AttachWebMedia {
		t.Fatalf("attach %+v", a)
	}
	ms := webMsg(proto.WebChanVideo, proto.Packet{Head: proto.ScrcpySession | 1536, N: 720})
	if hex.EncodeToString(ms) != v["media_session"]["msg"] {
		t.Fatalf("media_session %x", ms)
	}
	key := unhex(t, v["media_video_key"]["data"])
	if m := webMsg(proto.WebChanVideo, proto.Packet{Head: proto.ScrcpyKey | 123456, N: uint32(len(key)), Data: key}); hex.EncodeToString(m) != v["media_video_key"]["msg"] {
		t.Fatalf("media_video_key %x", m)
	}
	if m := codecMsg(proto.CodecRaw); hex.EncodeToString(m) != v["media_audio_codec"]["msg"] {
		t.Fatalf("codec %x", m)
	}
	ad := unhex(t, v["media_audio"]["data"])
	if m := webMsg(proto.WebChanAudio, proto.Packet{Head: 21333, N: uint32(len(ad)), Data: ad}); hex.EncodeToString(m) != v["media_audio"]["msg"] {
		t.Fatalf("audio %x", m)
	}
	// 틀 하나 = 메시지 하나: 길이가 안 맞으면 틀이 아니다.
	for _, bad := range [][]byte{{0x10, 0, 0}, {0x10, 0, 0, 0, 2, 1}, {0x10, 0, 0, 0, 1, 1, 2}} {
		if _, _, err := decodeWSFrame(bad); err == nil {
			t.Fatalf("accepted %x", bad)
		}
	}
}

func TestWebHelloValidation(t *testing.T) {
	good := map[string]any{"ver": 1, "prefix": 5, "maxFps": 30, "maxSize": 960, "audio": "off", "apply": true, "want": "ws", "extra": "ignored"}
	b, _ := json.Marshal(good)
	wh, err := parseWHello(b)
	if err != nil || wh.hello.Audio || !wh.hello.Apply || wh.hello.MaxFps != 30 || wh.hello.MaxSize != 960 || wh.client != "" {
		t.Fatalf("%+v %v", wh, err)
	}
	for _, mut := range []map[string]any{
		{"ver": 2}, {"ver": nil}, {"prefix": 0x7fff}, {"prefix": -1}, {"maxFps": 45}, {"maxSize": 1080}, {"audio": "aac"},
		{"audio": 1}, {"apply": "yes"}, {"want": "udp"}, {"want": nil}, {"maxFps": 1e9},
		{"bitrateKbps": -1}, {"bitrateKbps": "8"}, {"bitrateKbps": 0, "codecs": 2}, {"bitrateKbps": 0, "codecs": 256}, {"bitrateKbps": 0, "codecPref": -1}, {"bitrateKbps": 0, "ownIfAlone": 1},
	} {
		m := map[string]any{}
		for k, v := range good {
			m[k] = v
		}
		for k, v := range mut {
			if v == nil {
				delete(m, k)
			} else {
				m[k] = v
			}
		}
		b, _ := json.Marshal(m)
		if _, err := parseWHello(b); err != hub.ErrBadSettings {
			t.Fatalf("%v: %v", mut, err)
		}
	}
	if _, err := parseWHello([]byte("not json")); err != hub.ErrBadSettings {
		t.Fatal("json")
	}
	long, _ := json.Marshal(map[string]any{"ver": 1, "prefix": 5, "maxFps": 30, "maxSize": 0, "audio": "off", "apply": false, "want": "ws", "client": strings.Repeat("가", 100)})
	if wh, err := parseWHello(long); err != nil || len(wh.client) > maxClientLen {
		t.Fatalf("client %d %v", len(wh.client), err)
	}
}

// 웹 시청자 한 바퀴: W_HELLO → W_OK, 미디어 길 ATTACH → 메타·설정·GOP·실시간, 조작·PING, 끊으면 세션 끝.
func TestWebViewerFlow(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	srv := startWebRelay(t, f.Addr(), Config{StatsEvery: 150 * time.Millisecond, SharedIdle: 300 * time.Millisecond})
	c, ok := webJoin(t, srv, 0x0123, "raw")
	if ok.Name != "redroid14_x86_64" || ok.Codec != proto.CodecH264 || ok.MaxFps != 60 || ok.MaxSize != 0 || ok.Audio != "raw" || ok.Viewers != 1 || ok.ShardSize != 0 {
		t.Fatalf("%+v", ok)
	}
	inst := f.Instance(0)
	idr := testutil.IDRFrame(13000)
	inst.SendVideo(proto.ScrcpyConfig, testutil.SPSPPS())
	inst.SendVideo(16667, idr)
	inst.SendVideo(33334, testutil.PFrame(900))
	m := webAttach(t, srv, ok)
	inst.SendAudio(20000, testutil.PatternData(3840))
	var vids []mediaMsg
	var auds []mediaMsg
	for len(vids) < 4 || len(auds) < 2 {
		x := readMedia(t, m)
		if x.ch == proto.WebChanVideo {
			vids = append(vids, x)
		} else {
			auds = append(auds, x)
		}
	}
	if vids[0].head != proto.ScrcpySession|1536 || vids[0].n != 720 || vids[1].head != proto.ScrcpyConfig || vids[2].head != 16667 ||
		!bytes.Equal(vids[2].data, idr) || vids[3].head != 33334 {
		t.Fatalf("video order %x %x %x %x", vids[0].head, vids[1].head, vids[2].head, vids[3].head)
	}
	if auds[0].ch != proto.WebChanAudioCodec || auds[0].codec != proto.CodecRaw || auds[1].ch != proto.WebChanAudio || auds[1].head != 20000 ||
		!bytes.Equal(auds[1].data, testutil.PatternData(3840)) {
		t.Fatalf("audio %+v", auds[0])
	}
	// 조작·PING
	wsSend(t, c, proto.TypeCtrl, []byte("from-web"))
	testutil.WaitFor(t, "ctrl", 3*time.Second, func() bool { return strings.Contains(string(inst.Ctrl()), "from-web") })
	ping := make([]byte, 8)
	binary.BigEndian.PutUint64(ping, 1765432100123)
	wsSend(t, c, proto.TypePing, ping)
	if p := wsFrame(t, c, proto.TypePong); !bytes.Equal(p, ping) {
		t.Fatalf("pong %x", p)
	}
	if p := wsFrame(t, c, proto.TypeStats); !strings.HasPrefix(string(p), "relay_mode=ws ") || !strings.Contains(string(p), " viewers=1 ") {
		t.Fatalf("stats %q", p)
	}
	// 미디어 길에 데이터를 보내면 그 길만 닫는다(세션은 산다).
	c.CloseNow()
	testutil.WaitFor(t, "end", 3*time.Second, func() bool { return strings.Contains(logs.String(), "end reason=app_closed mode=ws") })
	testutil.WaitFor(t, "idle stop", 3*time.Second, inst.IsDead)
	for _, want := range []string{"mode=ws audio=true from=10.0.0.7 via 127.0.0.1:", `attach=1 fps=60 max_size=0 audio_want=raw apply=false web=1 client="web/0.1 test"`} {
		if !strings.Contains(logs.String(), want) {
			t.Fatalf("no %q in log:\n%s", want, logs)
		}
	}
	if strings.Contains(logs.String(), "Ui other line") {
		t.Fatalf("untagged web line logged:\n%s", logs)
	}
}

// 소리를 끄면 W_OK audio=off, 미디어 길에 소리가 없다. 틀린 ATTACH 는 ERR no such session.
func TestWebAudioOffAndBadAttach(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	srv := startWebRelay(t, f.Addr(), Config{})
	_, ok := webJoin(t, srv, 7, "off")
	if ok.Audio != "off" {
		t.Fatalf("%+v", ok)
	}
	for _, a := range []proto.Attach{{Session: ok.Session, Token: ok.Token + 1, Stream: 2}, {Session: ok.Session, Token: ok.Token, Stream: 0}, {Session: ok.Session + 2, Token: ok.Token, Stream: 2}} {
		bad := dialWS(t, srv, "/ws/media")
		wsSend(t, bad, proto.TypeAttach, a.Encode())
		b, err := wsRead(t, bad, 3*time.Second)
		if err != nil {
			t.Fatal(err)
		}
		if typ, p, _ := decodeWSFrame(b); typ != proto.TypeErr || string(p) != "no such session" {
			t.Fatalf("%+v: %x %q", a, typ, p)
		}
		if _, err := wsRead(t, bad, 3*time.Second); err == nil {
			t.Fatal("still open")
		}
	}
	m := webAttach(t, srv, ok)
	inst := f.Instance(0)
	inst.SendAudio(20000, testutil.PatternData(3840))
	inst.SendVideo(16667, testutil.IDRFrame(100))
	for {
		x := readMedia(t, m)
		if x.ch != proto.WebChanVideo {
			t.Fatalf("audio on audio=off: %+v", x)
		}
		if x.head == 16667 {
			break
		}
	}
	// 앱 HELLO 는 /ws 첫 틀이 될 수 없다
	c := dialWS(t, srv, "/ws")
	wsSend(t, c, proto.TypeHello, proto.Hello{Prefix: 1}.Encode())
	if _, err := wsRead(t, c, 3*time.Second); err == nil {
		t.Fatal("app hello accepted on /ws")
	}
	// 틀린 W_HELLO 는 ERR bad_settings
	c2 := dialWS(t, srv, "/ws")
	wsSend(t, c2, proto.TypeWHello, []byte(`{"ver":1}`))
	if p := wsFrame(t, c2, proto.TypeErr); string(p) != "bad_settings" {
		t.Fatalf("%q", p)
	}
}

// 미디어 길이 끊겨도 10초 안에 다시 ATTACH 하면 세션이 산다: 메타·설정을 다시 받고 다음 키프레임부터.
// 다시 붙기에는 다시 맞추기(GOP 다시 넣기)가 끼므로 옛 동작은 RESYNC=off 로 본다(되돌리기 스위치 확인을 겸한다). 켜진 쪽은 TestWebMediaReattachResync.
func TestWebMediaReattach(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	srv := startWebRelay(t, f.Addr(), Config{ResyncOff: true})
	_, ok := webJoin(t, srv, 9, "off")
	inst := f.Instance(0)
	inst.SendVideo(proto.ScrcpyConfig, testutil.SPSPPS())
	inst.SendVideo(16667, testutil.IDRFrame(100))
	m := webAttach(t, srv, ok)
	for x := readMedia(t, m); x.head != 16667; x = readMedia(t, m) {
	}
	m.CloseNow()
	// 끊긴 뒤 P 프레임: 쓰기가 실패하며 길을 버린다(그 패킷은 잃는다).
	for i := 0; i < 5; i++ {
		inst.SendVideo(uint64(33334+i), testutil.PFrame(900))
	}
	testutil.WaitFor(t, "media_lost", 3*time.Second, func() bool { return strings.Contains(logs.String(), "media_lost") })
	m2 := webAttach(t, srv, ok)
	inst.SendVideo(50000, testutil.PFrame(900)) // 건너뛴다
	inst.SendVideo(66667, testutil.IDRFrame(200))
	inst.SendVideo(83334, testutil.PFrame(901))
	want := []uint64{proto.ScrcpySession | 1536, proto.ScrcpyConfig, 66667, 83334}
	for i, h := range want {
		if x := readMedia(t, m2); x.head != h {
			t.Fatalf("after reattach %d: head %x want %x", i, x.head, h)
		}
	}
	srv.mu.Lock()
	alive := srv.sessions[ok.Session] != nil
	srv.mu.Unlock()
	if !strings.Contains(logs.String(), "media_reattach n=1") || !alive {
		t.Fatalf("log:\n%s", logs)
	}
}

// ATTACH 가 오지 않으면(처음·끊긴 뒤) 기다림 뒤 세션을 닫는다.
func TestWebMediaAttachTimeout(t *testing.T) {
	old := mediaReattach
	mediaReattach = 300 * time.Millisecond
	t.Cleanup(func() { mediaReattach = old })
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	srv := startWebRelay(t, f.Addr(), Config{})
	c, _ := webJoin(t, srv, 11, "off")
	f.Instance(0).SendVideo(16667, testutil.IDRFrame(100))
	testutil.WaitFor(t, "close", 3*time.Second, func() bool { return strings.Contains(logs.String(), "media attach timeout") })
	if _, err := wsRead(t, c, 3*time.Second); err != nil {
		// 닫혔다(STATS 가 먼저 올 수 있으나 곧 닫힌다)
		return
	}
	for {
		if _, err := wsRead(t, c, 3*time.Second); err != nil {
			return
		}
	}
}

// 같은 접두의 새 웹 탭은 옛 탭을 ERR replaced 로 닫는다. 웹 접두는 앱 접두와 따로라 같은 수의 앱 세션은 그대로다.
func TestWebPrefixReplace(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	srv := startWebRelay(t, f.Addr(), Config{})
	app, appR, _ := attachHello(t, srv, proto.Hello{Prefix: 0x0042, Attach: true, MaxFps: 60, AudioCodec: proto.AudioCodecRaw})
	c1, _ := webJoin(t, srv, 0x0042, "off")
	_, ok2 := webJoin(t, srv, 0x0042, "off")
	if p := wsFrame(t, c1, proto.TypeErr); string(p) != "replaced" {
		t.Fatalf("%q", p)
	}
	if ok2.Viewers != 2 {
		t.Fatalf("viewers %d (app + new tab)", ok2.Viewers)
	}
	_ = app.SetReadDeadline(time.Now().Add(300 * time.Millisecond))
	for {
		typ, _, err := proto.ReadFrame(appR)
		if err != nil {
			if ne, ok := err.(net.Error); ok && ne.Timeout() {
				break
			}
			t.Fatalf("app session closed: %v", err)
		}
		if typ == proto.TypeErr {
			t.Fatal("app got ERR")
		}
	}
}

// W_LOG(gzip 줄 묶음): 올리기를 끈 중계기는 Session·Stats 줄만 `session id=… web …` 로 남기고 size 0 으로 답한다. 망가진 것·폭탄은 버린다.
func TestWebLogLines(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	srv := startWebRelay(t, f.Addr(), Config{})
	c, _ := webJoin(t, srv, 21, "off")
	var b bytes.Buffer
	zw := gzip.NewWriter(&b)
	_, _ = zw.Write([]byte("15:00:00.000 Stats render_fps=60.0 net_max_ms=40\n\n15:00:05.000 Session first_frame_ms=800 \"q\"\x1b\n15:00:06.000 Ui other line\n"))
	_ = zw.Close()
	wsSend(t, c, proto.TypeWLog, b.Bytes())
	// 올리기를 끈 중계기(기본)는 size 0 으로 받았다고만 답한다.
	if info, err := proto.DecodeLogInfo(wsFrame(t, c, proto.TypeLogInfo)); err != nil || info.Size != 0 {
		t.Fatalf("log info %+v %v", info, err)
	}
	wsSend(t, c, proto.TypeWLog, []byte("not gzip"))
	var bomb bytes.Buffer
	zb := gzip.NewWriter(&bomb)
	_, _ = zb.Write(bytes.Repeat([]byte("a"), 3<<20))
	_ = zb.Close()
	wsSend(t, c, proto.TypeWLog, bomb.Bytes())
	testutil.WaitFor(t, "web lines", 3*time.Second, func() bool { return strings.Count(logs.String(), "web_log_drop") == 2 })
	for _, want := range []string{" web 15:00:00.000 Stats render_fps=60.0 net_max_ms=40\n", ` web 15:00:05.000 Session first_frame_ms=800 \"q\"\x1b` + "\n", "web_log_drop reason=bad_gzip", "web_log_drop reason=bad_body"} {
		if !strings.Contains(logs.String(), want) {
			t.Fatalf("no %q in log:\n%s", want, logs)
		}
	}
}

// W_LOG 올리기: 묶음을 Redroid viewer-logs/web-<접두>/active.log.gz 에 붙이고 LOG_INFO 로 답한다. 중계기 로그에는 Session·Stats 줄만.
func TestLogUpload(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	srv := startWebRelay(t, f.Addr(), Config{LogUpload: true})
	c, _ := webJoin(t, srv, 0x1bc8, "off")
	var b bytes.Buffer
	zw := gzip.NewWriter(&b)
	_, _ = zw.Write([]byte("15:00:00.000 Stats render_fps=60.0\n15:00:01.000 Audio target ms=90\n15:00:02.000 Session user_disconnect\n"))
	_ = zw.Close()
	wsSend(t, c, proto.TypeWLog, b.Bytes())
	info, err := proto.DecodeLogInfo(wsFrame(t, c, proto.TypeLogInfo))
	if err != nil || info.Size != int64(b.Len()) || info.ServerMs == 0 {
		t.Fatalf("%+v %v", info, err)
	}
	got, ok := f.File("/data/local/tmp/viewer-logs/web-1bc8/active.log.gz")
	if !ok || !bytes.Equal(got, b.Bytes()) {
		t.Fatalf("file %v %d", ok, len(got))
	}
	s := logs.String()
	if !strings.Contains(s, " web 15:00:00.000 Stats render_fps=60.0\n") || !strings.Contains(s, " web 15:00:02.000 Session user_disconnect\n") || strings.Contains(s, "Audio target") {
		t.Fatalf("relay log:\n%s", s)
	}
}

// 미디어 길을 다시 붙이면 중계기가 Hub 의 GOP 기억을 다시 넣는다 — 다음 키(66667)를 기다리지 않고 끊기기 전 키(16667)부터 따라잡는다.
// W_OK features bit0, W_HELLO resync:true → Hello.Resync 도 본다.
func TestWebMediaReattachResync(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	srv := startWebRelay(t, f.Addr(), Config{})
	_, ok := joinResync(t, srv, 10, "ws")
	if ok.Features&proto.OKFeatureResync == 0 {
		t.Fatalf("features %d", ok.Features)
	}
	inst := f.Instance(0)
	inst.SendVideo(proto.ScrcpyConfig, testutil.SPSPPS())
	inst.SendVideo(16667, testutil.IDRFrame(100))
	m := webAttach(t, srv, ok)
	for x := readMedia(t, m); x.head != 16667; x = readMedia(t, m) {
	}
	m.CloseNow()
	for i := 0; i < 5; i++ {
		inst.SendVideo(uint64(33334+i), testutil.PFrame(900))
	}
	testutil.WaitFor(t, "media_lost", 3*time.Second, func() bool { return strings.Contains(logs.String(), "media_lost") })
	m2 := webAttach(t, srv, ok)
	inst.SendVideo(50000, testutil.PFrame(900)) // 다시 붙은 길을 깨운다(보내기가 다시 붙기를 기다린다)
	// 메타·설정 뒤에 GOP(키 16667 부터)가 다시 온다. 따라잡기 끝은 그 뒤의 실시간(50000).
	var heads []uint64
	for len(heads) < 12 {
		x := readMedia(t, m2)
		heads = append(heads, x.head)
		if x.head == 50000 {
			break
		}
	}
	key := -1
	for i, h := range heads {
		if h == 16667 {
			key = i
		}
	}
	if heads[0] != proto.ScrcpySession|1536 || key < 0 || heads[len(heads)-1] != 50000 {
		t.Fatalf("after reattach heads %x", heads)
	}
	testutil.WaitFor(t, "resync log", 3*time.Second, func() bool { return strings.Contains(logs.String(), "resync why=request:reattach") })
	// W_HELLO resync:true → attach Hello bit6(Resync), 없으면 옛 웹
	for _, c := range []struct {
		j    string
		want bool
	}{{`,"resync":true`, true}, {``, false}, {`,"resync":false`, false}} {
		wh, err := parseWHello([]byte(`{"ver":1,"prefix":7,"maxFps":60,"maxSize":0,"audio":"off","apply":false,"want":"ws","maxDatagram":0,"client":"t"` + c.j + `}`))
		if err != nil || wh.hello.Resync != c.want {
			t.Fatalf("resync %q: %v %v", c.j, wh.hello.Resync, err)
		}
	}
}

// 그리기 규칙을 모르는 옛 웹(resync 없음)은 다시 붙어도 GOP 를 다시 받지 않는다 — 옛 동작(다음 키부터) 그대로, features 는 받아도 모른다.
func TestWebMediaReattachOldWeb(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	srv := startWebRelay(t, f.Addr(), Config{})
	_, ok := webJoin(t, srv, 11, "off")
	inst := f.Instance(0)
	inst.SendVideo(proto.ScrcpyConfig, testutil.SPSPPS())
	inst.SendVideo(16667, testutil.IDRFrame(100))
	m := webAttach(t, srv, ok)
	for x := readMedia(t, m); x.head != 16667; x = readMedia(t, m) {
	}
	m.CloseNow()
	for i := 0; i < 5; i++ {
		inst.SendVideo(uint64(33334+i), testutil.PFrame(900))
	}
	testutil.WaitFor(t, "media_lost", 3*time.Second, func() bool { return strings.Contains(logs.String(), "media_lost") })
	m2 := webAttach(t, srv, ok)
	inst.SendVideo(50000, testutil.PFrame(900)) // 건너뛴다
	inst.SendVideo(66667, testutil.IDRFrame(200))
	want := []uint64{proto.ScrcpySession | 1536, proto.ScrcpyConfig, 66667}
	for i, h := range want {
		if x := readMedia(t, m2); x.head != h {
			t.Fatalf("old web after reattach %d: head %x want %x", i, x.head, h)
		}
	}
	if strings.Contains(logs.String(), "resync why=request:reattach") {
		t.Fatal("old web got a reattach resync")
	}
}
