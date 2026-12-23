package relay

// 웹 조작 길 `/ws`(protocol/PROTOCOL.md "Web"): WS 바이너리 메시지 하나 = TCP 틀 하나. 첫 틀은 W_HELLO(JSON), 답은 W_OK(JSON) 또는 ERR.
// 웹 시청자는 늘 attach 시청자다(공유 서버에 붙는다). 접두는 앱 접두와 따로 센다(웹 탭이 폰 앱 세션을 닫지 않게).

import (
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"math"
	"net"
	"net/http"
	"strconv"
	"sync"
	"time"
	"unicode/utf8"

	"github.com/coder/websocket"

	"github.com/tunameatball/scrcpy-relay/relay/internal/hub"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
)

// wsReadLimit: 가장 큰 틀(W_LOG 512KiB)보다 넉넉히, 틀 상한(MaxFrame)까지.
const wsReadLimit = proto.MaxFrame + 5

// wsCtrl 은 웹 조작 길 하나.
type wsCtrl struct {
	c    *websocket.Conn
	addr net.Addr
	once sync.Once
	done chan struct{}
}

func newWSCtrl(c *websocket.Conn, addr net.Addr) *wsCtrl {
	c.SetReadLimit(wsReadLimit)
	return &wsCtrl{c: c, addr: addr, done: make(chan struct{})}
}

var errNotOneFrame = errors.New("ws message is not one frame")

// decodeWSFrame 은 WS 메시지 하나를 틀 하나로 읽는다(길이가 메시지와 맞아야 한다).
func decodeWSFrame(m []byte) (byte, []byte, error) {
	if len(m) < 5 {
		return 0, nil, errNotOneFrame
	}
	n := binary.BigEndian.Uint32(m[1:])
	if n > proto.MaxFrame {
		return 0, nil, fmt.Errorf("frame too large: %d", n)
	}
	if int(n) != len(m)-5 {
		return 0, nil, errNotOneFrame
	}
	return m[0], m[5:], nil
}

func encodeWSFrame(typ byte, p []byte) []byte {
	b := make([]byte, 5+len(p))
	b[0] = typ
	binary.BigEndian.PutUint32(b[1:], uint32(len(p)))
	copy(b[5:], p)
	return b
}

func (w *wsCtrl) readFrame() (byte, []byte, error) {
	typ, m, err := w.c.Read(context.Background())
	if err != nil {
		return 0, nil, err
	}
	if typ != websocket.MessageBinary {
		return 0, nil, errors.New("text message")
	}
	return decodeWSFrame(m)
}

// writeFrame 은 10초 안에 다 써야 한다(tcpCtrl 과 같다).
func (w *wsCtrl) writeFrame(typ byte, p []byte) error {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return w.c.Write(ctx, websocket.MessageBinary, encodeWSFrame(typ, p))
}

// close 는 기다리지 않는다(닫기 인사는 라이브러리가 5초까지 뒤에서). 그 전에 쓴 ERR 은 이미 나갔다.
func (w *wsCtrl) close() error {
	w.once.Do(func() {
		close(w.done)
		go w.c.Close(websocket.StatusNormalClosure, "")
	})
	return nil
}

func (w *wsCtrl) remoteAddr() net.Addr { return w.addr }

// wHello 는 W_HELLO JSON. 빠진 칸을 알아보려고 포인터로 받는다. 모르는 칸은 무시한다.
type wHello struct {
	Ver         *int    `json:"ver"`
	Prefix      *int    `json:"prefix"`
	MaxFps      *int    `json:"maxFps"`
	MaxSize     *int    `json:"maxSize"`
	Audio       *string `json:"audio"`
	Apply       *bool   `json:"apply"`
	Want        *string `json:"want"`
	MaxDatagram *int    `json:"maxDatagram"`
	Client      *string `json:"client"`
	// 따라잡기 그리기 규칙을 지킨다(앱 HELLO bit6 과 같다). 없으면 옛 웹.
	Resync *bool `json:"resync"`
	// 설정 꼬리(앱 HELLO bit7 과 같은 뜻). bitrateKbps 가 있을 때만 나머지도 본다. 없으면 0.2.x 웹.
	BitrateKbps *int  `json:"bitrateKbps"`
	Codecs      *int  `json:"codecs"`    // 없으면 H.264 만
	CodecPref   *int  `json:"codecPref"` // 없으면 자동
	OwnIfAlone  *bool `json:"ownIfAlone"`
}

// webHello 는 검사를 마친 W_HELLO: attach Hello 와 웹에만 있는 것.
type webHello struct {
	hello  proto.Hello
	audio  string // raw|flac|opus|off
	client string
	wantWT bool // want "wt"(WebTransport): WT 가 켜져 있으면 W_OK 에 wt 칸
}

// maxClientLen: 로그에 싣는 client 글 상한.
const maxClientLen = 120

// parseWHello 는 W_HELLO 를 읽어 attach Hello 로 바꾼다. 칸이 빠졌거나 꼴·값이 틀리면 hub.ErrBadSettings.
func parseWHello(p []byte) (webHello, error) {
	var h wHello
	if err := json.Unmarshal(p, &h); err != nil {
		return webHello{}, hub.ErrBadSettings
	}
	if h.Ver == nil || *h.Ver != 1 || h.Prefix == nil || h.MaxFps == nil || h.MaxSize == nil || h.Audio == nil || h.Apply == nil || h.Want == nil {
		return webHello{}, hub.ErrBadSettings
	}
	if *h.Prefix < 0 || *h.Prefix > 0x7ffe || (*h.Want != "ws" && *h.Want != "wt") {
		return webHello{}, hub.ErrBadSettings
	}
	out := webHello{audio: *h.Audio, wantWT: *h.Want == "wt"}
	// 웹은 WS 메시지가 틀 하나라 OK 뒤 바로 온 틀을 잃지 않는다: IME_STATE 를 늘 받는다.
	ah := proto.Hello{Prefix: uint16(*h.Prefix), Attach: true, Apply: *h.Apply, Ime: true, RemoteIme: true, Resync: h.Resync != nil && *h.Resync}
	switch *h.Audio {
	case "raw":
		ah.Audio, ah.AudioCodec = true, proto.AudioCodecRaw
	case "flac":
		ah.Audio, ah.AudioCodec = true, proto.AudioCodecFlac
	case "opus":
		ah.Audio, ah.AudioCodec = true, proto.AudioCodecOpus
	case "off":
		ah.AudioCodec = proto.AudioCodecRaw
	default:
		return webHello{}, hub.ErrBadSettings
	}
	if *h.MaxFps < 0 || *h.MaxFps > 255 || *h.MaxSize < 0 || *h.MaxSize > 0xffff {
		return webHello{}, hub.ErrBadSettings
	}
	ah.MaxFps, ah.MaxSize = uint8(*h.MaxFps), uint16(*h.MaxSize)
	if h.BitrateKbps != nil {
		s := proto.HelloSettings{Codecs: proto.CodecBitH264, OwnIfAlone: h.OwnIfAlone != nil && *h.OwnIfAlone}
		if *h.BitrateKbps < 0 || *h.BitrateKbps > math.MaxInt32 {
			return webHello{}, hub.ErrBadSettings
		}
		s.BitRateKbps = uint32(*h.BitrateKbps)
		for _, x := range []struct {
			in  *int
			out *uint8
		}{{h.Codecs, &s.Codecs}, {h.CodecPref, &s.CodecPref}} {
			if x.in != nil {
				if *x.in < 0 || *x.in > 255 {
					return webHello{}, hub.ErrBadSettings
				}
				*x.out = uint8(*x.in)
			}
		}
		ah.Settings = &s
	}
	if ah.Params(proto.DefaultBitRateKbps).Validate() != nil || !ah.SettingsOK() {
		return webHello{}, hub.ErrBadSettings
	}
	if h.Client != nil {
		c := *h.Client
		if len(c) > maxClientLen {
			c = c[:maxClientLen]
			for !utf8.ValidString(c) {
				c = c[:len(c)-1]
			}
		}
		out.client = c
	}
	out.hello = ah
	return out, nil
}

// wOK 는 W_OK JSON(칸 순서는 protocol/web_vectors.json 과 같다).
type wOK struct {
	Session   uint32 `json:"session"`
	Token     uint32 `json:"token"`
	Name      string `json:"name"`
	Codec     uint32 `json:"codec"`
	MaxFps    int    `json:"maxFps"`
	MaxSize   int    `json:"maxSize"`
	Audio     string `json:"audio"`
	Viewers   int    `json:"viewers"`
	ShardSize int    `json:"shardSize"`
	WT        *wtOK  `json:"wt,omitempty"` // want "wt" 이고 WT 입구가 켜져 있을 때만
	// bit0 = RESYNC 를 받는다(RESYNC=off 면 0). 옛 웹은 모르는 칸을 버린다.
	Features uint8 `json:"features"`
	*WebSettings
}

// WebSettings 는 attach OK 의 설정 꼬리와 같은 것. W_HELLO 에 bitrateKbps 가 있던 웹에게만(그 밖의 W_OK 는 0.2.1 과 글자까지 같다).
type WebSettings struct {
	BitrateKbps  uint32 `json:"bitrateKbps"`
	CapSupported bool   `json:"capSupported"`
	Encoder      string `json:"encoder"`
	CodecPref    uint8  `json:"codecPref"`
	CodecAvail   uint8  `json:"codecAvail"`
	CodecWhy     uint8  `json:"codecWhy"`
	Pick         string `json:"pick,omitempty"` // ownIfAlone 을 보낸 웹에게만
}

func (o wOK) encode() []byte {
	b, _ := json.Marshal(o)
	return b
}

// webOK 는 Join 결과로 W_OK 를 만든다. audio 는 실제로 받을 소리(소리를 끄면 "off").
func (ss *session) webOK(info hub.JoinInfo) wOK {
	audio := "off"
	if ss.hello.Audio {
		audio = proto.AudioCodecName(info.AudioCodec)
	}
	ok := wOK{Session: ss.id, Token: ss.token, Name: info.Name, Codec: info.VideoCodec, MaxFps: info.Params.MaxFps,
		MaxSize: info.Params.MaxSize, Audio: audio, Viewers: info.Viewers, WT: ss.webWT(), Features: ss.okFeatures()}
	if ss.hello.Settings != nil {
		s := info.Settings
		ok.Features |= s.Features()
		ok.WebSettings = &WebSettings{BitrateKbps: s.BitRateKbps, CapSupported: s.CapSupported, Encoder: s.Encoder, CodecPref: s.CodecPref, CodecAvail: s.CodecAvail, CodecWhy: s.CodecWhy}
		if s.HasPick {
			ok.Pick = proto.PickName(s.Pick)
		}
	}
	return ok
}

// serveWSCtrl: Origin 검사 → WS 열기 → 10초 안에 W_HELLO → 세션. 세션이 끝날 때까지 돌아오지 않는다.
func (s *Server) serveWSCtrl(w http.ResponseWriter, r *http.Request) {
	if !s.checkWS(w, r, "ws") {
		return
	}
	// Origin 은 위에서 정확히 맞춰 보았다(라이브러리의 Host 비교는 리버스 프록시 뒤·개발 주소에서 맞지 않아 끈다).
	c, err := websocket.Accept(w, r, &websocket.AcceptOptions{InsecureSkipVerify: true})
	if err != nil {
		return
	}
	addr := clientAddr(r)
	wc := newWSCtrl(c, addr)
	ctx, cancel := context.WithTimeout(r.Context(), 10*time.Second)
	typ, m, err := c.Read(ctx)
	cancel()
	if err != nil {
		c.CloseNow()
		return
	}
	var ft byte
	var p []byte
	if typ == websocket.MessageBinary {
		ft, p, err = decodeWSFrame(m)
	}
	if typ != websocket.MessageBinary || err != nil || ft != proto.TypeWHello {
		log.Printf("reject ws from=%s reason=bad_first_frame type=%d", addr, ft)
		c.CloseNow()
		return
	}
	wh, err := parseWHello(p)
	if err != nil {
		log.Printf("reject ws hello from=%s reason=bad_settings hello=%s", addr, strconv.Quote(clip(string(p), 300)))
		_ = wc.writeFrame(proto.TypeErr, []byte(hub.ErrBadSettings.Error()))
		_ = wc.close()
		<-wc.done
		return
	}
	s.startSession(wc, wh.hello, &webInfo{client: wh.client, audio: wh.audio, wantWT: wh.wantWT, origin: r.Header.Get("Origin")})
	<-wc.done
}

func clip(s string, n int) string {
	if len(s) <= n {
		return s
	}
	return s[:n]
}
