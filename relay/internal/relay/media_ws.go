package relay

// 웹 미디어 길 `/ws/media`(protocol/PROTOCOL.md "Web"): 첫 메시지 ATTACH(stream 2), 그 뒤 중계기→브라우저 메시지 하나 =
// 채널 u8(0 영상, 1 소리, 2 소리 꼴) + 내용. 영상·소리가 한 길이라 쓰기는 하나씩(wsMedia.mu).
//
// 다시 붙기: 미디어 길이 끊겨도 세션(조작 길)은 산다. 끊긴 때부터 mediaReattach(10초) 안에 같은 session·token 으로 다시 ATTACH 하면
// 이어 보낸다: 마지막 세션 메타·영상 설정을 먼저 다시 보내고, 영상은 다음 키프레임까지 건너뛴다(그 사이 P 프레임은 풀 수 없다),
// 소리는 꼴을 다시 보낸다. 10초 안에 못 붙으면(처음 붙기도 같다) 세션을 닫는다.

import (
	"context"
	"encoding/binary"
	"errors"
	"net/http"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/coder/websocket"

	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
)

// mediaReattach 는 미디어 길이 없을 때(처음·끊긴 뒤) 붙기를 기다리는 시간(시험이 줄인다).
var mediaReattach = 10 * time.Second

// wsMedia 는 세션 하나의 웹 미디어 길(다시 붙으면 연결이 바뀐다). 보낼 곳은 WS 연결 또는 WebTransport(wtSink).
// WT 는 처음 붙기로만 받는다(attachWT). WT 가 쓰이는 중에 WS 가 붙으면 WS 로 바꾸고(WT 닫음) 다시 붙기처럼 다음 키프레임부터 보낸다.
type wsMedia struct {
	ss       *session
	attachCh chan *websocket.Conn // 새로 붙은 연결(하나만 기다린다)
	wtCh     chan *wtSink         // 새로 붙은 WT(처음 붙기만)
	cur      atomic.Pointer[websocket.Conn]
	curWT    atomic.Pointer[wtSink]
	anyAtt   atomic.Bool // 한 번이라도 붙었다(그 뒤 WT 는 받지 않는다)
	wait     time.Duration

	mu         sync.Mutex // 아래 모두와 쓰기 차례
	conn       *websocket.Conn
	wt         *wtSink   // conn 대신 WT 로 보낼 때
	since      time.Time // conn·wt 가 없어진 때(처음엔 세션 시작)
	attachedN  int       // 붙은 횟수(2 이상이면 다시 붙음)
	needKey    bool
	meta, conf *proto.Packet
	acodec     uint32
	acodecOK   bool // 소리 꼴을 안다
	acodecSent bool // 지금 연결에 소리 꼴을 보냈다

	skipN atomic.Int64 // 다시 붙은 뒤 키프레임까지 건너뛴 영상 수

	// 끝 줄 media_end: close 가 mu 없이 읽는다
	path     atomic.Value // string: 붙은 길 차례(예 "wt>ws")
	wsN, wtN atomic.Int32
	reGapMs  atomic.Int64 // 다시 붙기까지 빈 시간 합
	started  time.Time
}

// noteAttach 는 붙기 하나를 센다(m.mu 안에서). 처음이면 `media_attach path= n=1 wait_ms=`(세션 시작부터).
func (m *wsMedia) noteAttach(kind string) {
	p, _ := m.path.Load().(string)
	if p == "" {
		m.ss.logf("media_attach path=%s n=1 wait_ms=%d", kind, time.Since(m.started).Milliseconds())
		p = kind
	} else if !strings.HasSuffix(p, kind) {
		p += ">" + kind
	}
	m.path.Store(p)
	if kind == "wt" {
		m.wtN.Add(1)
	} else {
		m.wsN.Add(1)
	}
}

func newWSMedia(ss *session) *wsMedia {
	now := time.Now()
	return &wsMedia{ss: ss, attachCh: make(chan *websocket.Conn, 1), wtCh: make(chan *wtSink, 1), since: now, started: now, wait: mediaReattach}
}

// attachWT 는 WT 로 붙기. 이미 붙은 적이 있으면(WS 로 시작했거나 WT 가 하나 있었다) false.
func (m *wsMedia) attachWT(w *wtSink) bool {
	if m.anyAtt.Load() {
		return false
	}
	select {
	case m.wtCh <- w:
		return true
	default:
		return false
	}
}

// lostWT 는 WT 가 닫혔거나 보내기가 실패했을 때. 다음 보내기가 WS 붙기를 기다린다(브라우저는 /ws/media 로 내려간다).
func (m *wsMedia) lostWT(w *wtSink, err error) {
	w.close("lost")
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.wt != w {
		return
	}
	m.wt = nil
	m.curWT.Store(nil)
	m.since = time.Now()
	// WS 로 일부러 바꾼 것(ATTACH 가 WT 를 닫음)은 잃음이 아니다: media_lost 대신 바꿈 줄. 이 줄 뒤 보내기는 WS 붙기를 기다린다.
	// 세션이 닫혀 WT 를 닫은 것(session_closed)도 잃음이 아니다: 줄 없음(끝 줄·media_end 가 있다).
	switch w.why() {
	case "replaced_by_ws":
		m.ss.logf("media_switch from=wt to=ws why=ws_attach")
	case "session_closed":
	case "client_close":
		// 브라우저가 WT 를 정상으로 닫음(내려가기·끊기): 잃음이 아니다. 내려가기면 곧 WS 가 붙는다(media_attach·media_end 에 보인다)
		m.ss.logf("media_wt_closed by=client")
	default:
		m.ss.logf("media_lost path=wt err=%q", err.Error())
	}
}

// useWT 는 WT 로 보내기 시작. 처음 붙기면 Hub 가 메타·설정·GOP 를 먼저 넣어 두었다.
func (m *wsMedia) useWT(w *wtSink) {
	m.wt = w
	m.curWT.Store(w)
	m.anyAtt.Store(true)
	m.attachedN++
	m.acodecSent = false
	m.noteAttach("wt")
	if m.attachedN == 1 {
		return
	}
	m.needKey = true
}

// attach 는 ATTACH 로 온 연결을 건넨다. 앞 연결이 살아 있으면 닫아 쓰기가 새 연결로 넘어가게 한다.
func (m *wsMedia) attach(c *websocket.Conn) {
	// WT 로 보내는 중이면 곧바로 닫는다: 브라우저가 WS 로 왔으면 WT 는 버린 것이고, 보내기 고루틴이 데이터그램 줄에서 기다리고 있을 수 있다.
	if w := m.curWT.Load(); w != nil {
		m.ss.logf("wt close why=ws_attach")
		w.close("replaced_by_ws")
	}
	for {
		select {
		case m.attachCh <- c:
			if old := m.cur.Load(); old != nil && old != c {
				old.CloseNow()
			}
			return
		default:
		}
		select {
		case old := <-m.attachCh: // 아직 안 쓴 앞 연결은 버린다
			old.CloseNow()
		default:
		}
	}
}

// close 는 세션이 닫힐 때. 세션 끝 줄 바로 앞에 길 요약 한 줄(media_end).
func (m *wsMedia) close() {
	p, _ := m.path.Load().(string)
	if p == "" {
		p = "none"
	}
	m.ss.logf("media_end path=%s ws_attach_n=%d wt_attach_n=%d reattach_gap_ms_sum=%d ws_skip_n=%d",
		p, m.wsN.Load(), m.wtN.Load(), m.reGapMs.Load(), m.skipN.Load())
	if c := m.cur.Load(); c != nil {
		c.CloseNow()
	}
	if w := m.curWT.Load(); w != nil {
		w.close("session_closed")
	}
	select {
	case c := <-m.attachCh:
		c.CloseNow()
	default:
	}
	select {
	case w := <-m.wtCh:
		w.close("session_closed")
	default:
	}
}

// mode 는 지금 보낼 곳(STATS relay_mode).
func (m *wsMedia) mode() string {
	if m.curWT.Load() != nil {
		return "wt"
	}
	return "ws"
}

var errMediaAttachTimeout = errors.New("media attach timeout")

// ensure 는 연결을 돌려준다. 없으면 붙기를 [wait] 까지 기다린다(m.mu 를 잡은 채: 다른 보내기도 같이 기다린다).
func (m *wsMedia) ensure() (*websocket.Conn, error) {
	if m.wt != nil {
		// WT 로 보내는 중에 WS 가 붙으면 WS 로 바꾼다(브라우저가 WT 를 버렸다).
		select {
		case c := <-m.attachCh:
			m.use(c)
		default:
		}
		return m.conn, nil
	}
	if m.conn != nil {
		// 새로 붙은 연결이 와 있으면 그것으로 바꾼다(브라우저가 미디어 길을 새로 열었다).
		select {
		case c := <-m.attachCh:
			m.conn.CloseNow()
			m.use(c)
		default:
		}
		return m.conn, nil
	}
	left := time.Until(m.since.Add(m.wait))
	if left <= 0 {
		return nil, errMediaAttachTimeout
	}
	t := time.NewTimer(left)
	defer t.Stop()
	select {
	case c := <-m.attachCh:
		m.use(c)
		return m.conn, nil
	case w := <-m.wtCh:
		m.useWT(w)
		return nil, nil
	case <-m.ss.closed:
		return nil, errors.New("closed")
	case <-t.C:
		return nil, errMediaAttachTimeout
	}
}

// use 는 새 연결로 바꾼다. 다시 붙은 것이면 메타·설정을 먼저 보내고 다음 키프레임까지 영상을 건너뛴다.
func (m *wsMedia) use(c *websocket.Conn) {
	if w := m.wt; w != nil {
		m.ss.logf("media_switch from=wt to=ws")
		w.close("replaced_by_ws")
		m.wt = nil
		m.curWT.Store(nil)
	}
	select { // 아직 안 쓴 WT 는 버린다
	case w := <-m.wtCh:
		w.close("replaced_by_ws")
	default:
	}
	m.anyAtt.Store(true)
	m.conn = c
	m.cur.Store(c)
	m.attachedN++
	m.acodecSent = false
	m.noteAttach("ws")
	if m.attachedN == 1 {
		return // 처음: Hub 가 메타·설정·GOP(키프레임부터)를 먼저 넣어 두었다
	}
	m.needKey = true
	gap := time.Since(m.since).Milliseconds()
	m.reGapMs.Add(gap)
	m.ss.logf("media_reattach n=%d gap_ms=%d", m.attachedN-1, gap)
	for _, p := range []*proto.Packet{m.meta, m.conf} {
		if p != nil {
			if m.write(webMsg(proto.WebChanVideo, *p)) != nil {
				return
			}
		}
	}
	// 다시 맞추기: 다시 붙은 길(끊김 뒤·WT→WS)에 Hub 의 GOP 기억을 다시 넣어 다음 키(최대 2.5초)를 기다리지 않게 한다.
	// 웹은 features bit0 이면 여기서 목표를 세우고 따라잡는 동안 그리지 않는다. 판단(보낼까 기다릴까)은 Hub 가 한다. 잠금: m.mu → hub.mu → 대기열.
	// 그리기 규칙을 지키는 웹(W_HELLO resync:true = Hello.Resync)에게만: 옛 웹은 다시 넣은 GOP 를 그대로 그려 화면이 뒤로 감았다 다시 간다.
	if v := m.ss.viewer; v != nil && m.ss.hello.Resync && !m.ss.srv.cfg.ResyncOff {
		m.ss.srv.hub.Resync(v, "request:reattach")
	}
}

// lost 는 지금 연결을 버린다(쓰기 실패). 다음 보내기가 다시 붙기를 기다린다.
func (m *wsMedia) lost(err error) {
	if m.conn == nil {
		return
	}
	m.ss.logf("media_lost err=%q", err.Error())
	m.conn.CloseNow()
	m.conn = nil
	m.since = time.Now()
}

var errMediaLost = errors.New("media lost")

func (m *wsMedia) write(b []byte) error {
	if m.conn == nil {
		return errMediaLost // 다시 붙자마자 또 끊겼다
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	err := m.conn.Write(ctx, websocket.MessageBinary, b)
	if err != nil {
		m.lost(err)
	}
	return err
}

// webMsg 는 채널 u8 + scrcpy 12B 머리 + 데이터.
func webMsg(ch byte, p proto.Packet) []byte {
	b := make([]byte, 1+12+len(p.Data))
	b[0] = ch
	binary.BigEndian.PutUint64(b[1:], p.Head)
	binary.BigEndian.PutUint32(b[9:], p.N)
	copy(b[13:], p.Data)
	return b
}

func codecMsg(c uint32) []byte {
	b := make([]byte, 5)
	b[0] = proto.WebChanAudioCodec
	binary.BigEndian.PutUint32(b[1:], c)
	return b
}

// sendVideo 는 영상 패킷 하나. 쓰기 실패는 세션 오류가 아니다(다시 붙기를 기다린다).
func (m *wsMedia) sendVideo(p proto.Packet) error {
	m.mu.Lock()
	switch {
	case p.IsMeta():
		q := p
		m.meta, m.conf = &q, nil
	case p.IsConfig():
		q := p
		m.conf = &q
	}
	if _, err := m.ensure(); err != nil {
		m.mu.Unlock()
		return err
	}
	key := !p.IsMeta() && !p.IsConfig() && p.IsKey()
	if m.needKey && !p.IsMeta() && !p.IsConfig() {
		if !key {
			m.skipN.Add(1)
			m.mu.Unlock()
			return nil
		}
		m.needKey = false
	}
	if w := m.wt; w != nil {
		// WT: 잠금 밖에서 보낸다(속도 맞추기·데이터그램 줄 기다림이 소리를 막지 않게).
		m.mu.Unlock()
		if err := w.video(p); err != nil {
			m.lostWT(w, err)
		}
		return nil
	}
	defer m.mu.Unlock()
	ss := m.ss
	ss.spike()
	if key {
		ss.keyN.Add(1)
	}
	if m.write(webMsg(proto.WebChanVideo, p)) != nil {
		return nil
	}
	// 나이는 영상 프레임만(붙을 때 먼저 넣은 메타·설정은 서버를 띄운 때 읽은 것이라 수십 초가 나온다)
	// At 이 0 이면 붙을 때 먼저 넣은 GOP(pumpVideo 가 지움): tcp·wt 길처럼 건너뛴다
	if !p.IsMeta() && !p.IsConfig() && !p.At.IsZero() {
		if age := time.Since(p.At).Milliseconds(); age > ss.ageMaxMs.Load() {
			ss.ageMaxMs.Store(age)
		}
	}
	ss.pkts.Add(1)
	ss.bytes.Add(int64(1 + p.WireLen()))
	return nil
}

func (m *wsMedia) sendCodec(c uint32) error {
	m.mu.Lock()
	m.acodec, m.acodecOK = c, true
	if _, err := m.ensure(); err != nil {
		m.mu.Unlock()
		return err
	}
	if w := m.wt; w != nil {
		m.acodecSent = true
		m.mu.Unlock()
		if err := w.codec(c); err != nil {
			m.lostWT(w, err)
		}
		return nil
	}
	defer m.mu.Unlock()
	if m.write(codecMsg(c)) == nil {
		m.acodecSent = true
		m.ss.bytes.Add(5)
	}
	return nil
}

func (m *wsMedia) sendAudio(p proto.Packet) error {
	m.mu.Lock()
	if _, err := m.ensure(); err != nil {
		m.mu.Unlock()
		return err
	}
	if w := m.wt; w != nil {
		if !m.acodecOK {
			m.mu.Unlock()
			return nil // 꼴보다 먼저 온 소리(늘 꼴이 먼저 온다)
		}
		needCodec, c := !m.acodecSent, m.acodec
		m.acodecSent = true
		m.mu.Unlock()
		var err error
		if needCodec {
			err = w.codec(c)
		}
		if err == nil {
			err = w.audio(p)
		}
		if err != nil {
			m.lostWT(w, err)
		}
		return nil
	}
	defer m.mu.Unlock()
	if !m.acodecSent {
		if !m.acodecOK {
			return nil // 꼴보다 먼저 온 소리(늘 꼴이 먼저 온다)
		}
		if m.write(codecMsg(m.acodec)) != nil {
			return nil
		}
		m.acodecSent = true
	}
	if m.write(webMsg(proto.WebChanAudio, p)) == nil {
		m.ss.bytes.Add(int64(1 + p.WireLen()))
	}
	return nil
}

// wsMediaPath 는 세션의 웹 미디어 길(mediaPath).
type wsMediaPath struct{ ss *session }

func (w wsMediaPath) name() string                    { return "ws" }
func (w wsMediaPath) openVideo() (videoSender, error) { return wsVideoOut{w.ss.wm}, nil }
func (w wsMediaPath) openAudio() (audioSender, error) { return wsAudioOut{w.ss.wm}, nil }

type wsVideoOut struct{ m *wsMedia }

func (o wsVideoOut) send(p proto.Packet) error { return o.m.sendVideo(p) }

type wsAudioOut struct{ m *wsMedia }

func (o wsAudioOut) codec(c uint32) error      { return o.m.sendCodec(c) }
func (o wsAudioOut) send(p proto.Packet) error { return o.m.sendAudio(p) }

// serveWSMedia: Origin 검사 → WS 열기 → 10초 안에 ATTACH(stream 2) → 세션에 건넨다. 그 뒤 브라우저가 보내는 것은 없다(오면 닫는다).
func (s *Server) serveWSMedia(w http.ResponseWriter, r *http.Request) {
	if !s.checkWS(w, r, "ws_media") {
		return
	}
	c, err := websocket.Accept(w, r, &websocket.AcceptOptions{InsecureSkipVerify: true})
	if err != nil {
		return
	}
	c.SetReadLimit(64)
	ctx, cancel := context.WithTimeout(r.Context(), 10*time.Second)
	typ, msg, err := c.Read(ctx)
	cancel()
	if err != nil || typ != websocket.MessageBinary {
		c.CloseNow()
		return
	}
	var ss *session
	if ft, p, err := decodeWSFrame(msg); err == nil && ft == proto.TypeAttach {
		if a, err := proto.DecodeAttach(p); err == nil && len(p) == 9 && a.Stream == proto.AttachWebMedia {
			s.mu.Lock()
			if x := s.sessions[a.Session]; x != nil && x.web != nil && x.token == a.Token && !x.isClosed() {
				ss = x
			}
			s.mu.Unlock()
		}
	}
	if ss == nil {
		wctx, wcancel := context.WithTimeout(context.Background(), 3*time.Second)
		_ = c.Write(wctx, websocket.MessageBinary, encodeWSFrame(proto.TypeErr, []byte("no such session")))
		wcancel()
		c.Close(websocket.StatusPolicyViolation, "no such session")
		return
	}
	ss.wm.attach(c)
	// 읽기를 돌려야 닫기·핑 같은 WS 조작 틀이 처리된다. 데이터가 오면 규약 밖이라 닫는다.
	for {
		if _, _, err := c.Read(context.Background()); err != nil {
			return
		}
		ss.logf("media_unexpected_data")
		c.Close(websocket.StatusPolicyViolation, "no data expected")
		return
	}
}
