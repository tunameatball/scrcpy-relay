package relay

// 웹 WebTransport 미디어 보낼 곳. 꼴과 규칙은 앱 UDP 와 같다(media_udp.go 의 udpVideoOut·udpAudioOut 를 그대로 옮김):
// VIDEO 샤드(RS 패리티, NACK 다시 보내기, 속도 맞추기), AUDIO(직전 프레임 함께)·AUDIO_PIECE. 다른 것은 셋:
//   1. 샤드·조각 크기 상한 shardMax: 1200 에서 시작해 SendDatagram 이 너무 크다고 하면(DatagramTooLargeError) 그 상한 − 32 로 줄이고 그 프레임을 다시 자른다.
//   2. 혼잡 문턱: quic-go 는 데이터그램 줄(32개)이 차면 SendDatagram 이 기다린다. 키프레임·설정이 아닌 영상 프레임이 속도 몫보다 wtLateMs 넘게
//      걸리면 남은 샤드를 버린다(브라우저가 NACK·키프레임 기다리기로 처리, wt_late_drop_n).
//   3. 받는 데이터그램(U_HELLO·U_PING·NACK)에 속도 상한(wtInRate). 넘으면 버린다(wt_in_drop_n).
// 앱 UDP 코드는 바꾸지 않는다(포트도 따로) — 같은 규칙을 이 파일에 따로 둔다.

import (
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	mrand "math/rand/v2"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/quic-go/quic-go"
	"github.com/quic-go/quic-go/http3"
	"github.com/quic-go/webtransport-go"

	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
)

const (
	wtLateMs     = 50                     // 영상 프레임 보내기가 속도 몫보다 이만큼 넘게 걸리면 남은 샤드를 버린다
	wtShardFloor = 600                    // 이보다 작게 줄여야 하면 길이 이상하다(오류)
	wtInRate     = 400                    // 받는 데이터그램/초(NACK 는 앱이 프레임마다 두 번까지라 60fps 에서 120/s 안팎)
	wtInMaxLen   = 600                    // 받는 데이터그램 크기 상한(NACK 머리 14 + 샤드 255 × 2 = 524)
	wtCloseWait  = 200 * time.Millisecond // 끝 줄 까닭: 세션이 닫은 오류를 기억하기를 기다리는 상한(먼저 닫았으면 기다리지 않는다)
)

// wtSink 는 세션 하나의 WT 연결(미디어 보낼 곳). 영상은 video 고루틴, 소리는 audio 고루틴이 부른다(필드는 각자 것만 쓴다).
type wtSink struct {
	ss   *session
	sess *webtransport.Session
	qc   *quic.Conn // 이 WT 의 QUIC 연결(브라우저는 WT 하나에 연결 하나)
	t0   time.Time

	shardMax atomic.Int32
	pacer    *pacer
	paceBps  float64
	resend   *resendBuffer

	// 영상(video 고루틴)
	frame          uint32
	lastConfig     []byte
	lastConfigHead uint64
	// 소리(audio 고루틴)
	codecID uint32
	seq     uint32
	prev    []byte
	prevH   uint64

	pkts, lateDrop, inDrop, nack, resent atomic.Int64
	helloOnce                            sync.Once
	closeOnce                            sync.Once
	closeWhy                             atomic.Value // 처음 닫은 까닭(string): wt end why=, 일부러 바꾼 것(replaced_by_ws)은 media_lost 로 남기지 않는다
	recvErr                              error        // recvLoop 가 끝난 오류(그 고루틴만 쓰고, 같은 고루틴의 end 가 읽는다)
}

func newWTSink(ss *session, sess *webtransport.Session, paceMbps float64) *wtSink {
	if paceMbps <= 0 {
		paceMbps = 40
	}
	w := &wtSink{ss: ss, sess: sess, t0: time.Now(), pacer: newPacer(paceMbps, 16*1024), paceBps: paceMbps * 1e6 / 8,
		resend: newResendBuffer(256, time.Second)}
	w.shardMax.Store(proto.MaxShard)
	return w
}

// dg 는 데이터그램 하나. 시험용 손실(TEST_LOSS_PCT)도 앱 UDP 와 같이.
func (w *wtSink) dg(b []byte) error {
	w.pkts.Add(1)
	w.ss.pkts.Add(1)
	w.ss.bytes.Add(int64(len(b)))
	if l := w.ss.srv.cfg.TestLoss; l > 0 && mrand.Float64() < l {
		return nil
	}
	return w.sess.SendDatagram(b)
}

// shrink 는 DatagramTooLargeError 면 shardMax 를 줄이고 true.
func (w *wtSink) shrink(err error) (bool, error) {
	var tl *quic.DatagramTooLargeError
	if !errors.As(err, &tl) {
		return false, err
	}
	m := int(tl.MaxDatagramPayloadSize) - proto.VideoHeaderLen
	if m >= int(w.shardMax.Load()) {
		m = int(w.shardMax.Load()) - 8
	}
	if m < wtShardFloor {
		return false, err
	}
	w.shardMax.Store(int32(m))
	w.ss.logf("wt shard_max=%d max_datagram=%d", m, tl.MaxDatagramPayloadSize)
	return true, nil
}

// video 는 영상 패킷 하나(udpVideoOut.send 와 같은 순서: 키프레임 앞 설정, 세션 메타는 머리만 3번).
func (w *wtSink) video(p proto.Packet) error {
	ss := w.ss
	ss.spike()
	var flags uint16
	if p.IsConfig() {
		flags |= proto.FlagConfig
		w.lastConfig, w.lastConfigHead = p.Data, p.Head
	}
	if p.IsKey() {
		flags |= proto.FlagKey
		ss.keyN.Add(1)
		if w.lastConfig != nil && !proto.HasSPS(p.Data) {
			w.frame++
			if err := w.sendFrame(w.frame, w.lastConfigHead, uint32(len(w.lastConfig)), w.lastConfig, proto.FlagConfig, false); err != nil {
				return err
			}
		}
	}
	w.frame++
	if p.IsMeta() {
		for i := 0; i < 3; i++ {
			if err := w.sendFrame(w.frame, p.Head, p.N, nil, flags, false); err != nil {
				return err
			}
		}
		return nil
	}
	droppable := !p.IsKey() && !p.IsConfig()
	if err := w.sendFrame(w.frame, p.Head, p.N, p.Data, flags, droppable); err != nil {
		return err
	}
	if !p.At.IsZero() {
		if age := time.Since(p.At).Milliseconds(); age > ss.ageMaxMs.Load() {
			ss.ageMaxMs.Store(age)
		}
	}
	return nil
}

// sendFrame 은 프레임을 샤드로 잘라 보낸다. 첫 샤드가 너무 크면 줄여 다시 자른다.
func (w *wtSink) sendFrame(frame uint32, head uint64, frameLen uint32, data []byte, flags uint16, droppable bool) error {
	for {
		shards, err := proto.ShardFrameMax(w.ss.id, frame, head, frameLen, data, flags, int(w.shardMax.Load()))
		if err != nil {
			return err
		}
		enc := make([][]byte, len(shards))
		total := 0
		for i, s := range shards {
			enc[i] = s.Encode()
			total += len(enc[i])
		}
		w.pacer.Wait(len(enc[0]))
		if err := w.dg(enc[0]); err != nil {
			if again, err := w.shrink(err); again {
				continue
			} else {
				return err
			}
		}
		w.resend.Put(frame, shards, enc)
		start := time.Now()
		budget := time.Duration(float64(total)/w.paceBps*float64(time.Second)) + wtLateMs*time.Millisecond
		for i, b := range enc[1:] {
			if droppable && time.Since(start) > budget {
				w.lateDrop.Add(int64(len(enc) - 1 - i))
				return nil
			}
			w.pacer.Wait(len(b))
			if err := w.dg(b); err != nil {
				return err
			}
		}
		return nil
	}
}

// codec 은 소리 스트림의 첫 u32(udpAudioOut.codec 와 같다).
func (w *wtSink) codec(c uint32) error {
	w.codecID = c
	if c == 0 || c == 1 {
		for i := 0; i < 3; i++ {
			w.seq++
			if err := w.dg(proto.AudioPacket{Session: w.ss.id, Seq: w.seq, Codec: c}.Encode()); err != nil {
				return err
			}
		}
	}
	return nil
}

// audio 는 소리 패킷 하나(udpAudioOut.send 와 같은 규칙. 웹은 늘 attach 시청자라 Hub 부호기 길만 있다).
// raw 도 seq 하나(AUDIO_PIECE)로 센다 — 웹 세션은 꼴이 하나라 raw·AUDIO 가 섞이지 않는다.
func (w *wtSink) audio(p proto.Packet) error {
	ss := w.ss
	pieceMax := int(w.shardMax.Load())
	switch {
	case w.codecID == proto.CodecRaw:
		if len(p.Data) == 0 {
			return nil
		}
		w.seq++
		var flags uint16
		if p.IsConfig() {
			flags |= proto.FlagConfig
		}
		return w.pieces(p, flags, pieceMax)
	case (w.codecID == proto.CodecFlac || w.codecID == proto.CodecOpus) && !p.IsConfig() && len(p.Data) > udpAudioMax:
		w.seq++
		w.prev, w.prevH = nil, 0
		return w.pieces(p, 0, pieceMax)
	}
	w.seq++
	if p.IsConfig() {
		w.prev, w.prevH = nil, 0
		b := proto.AudioPacket{Flags: proto.FlagConfig, Session: ss.id, Seq: w.seq, Codec: w.codecID, Head: p.Head, Data: p.Data}.Encode()
		if err := w.dg(b); err != nil {
			return err
		}
		go func() {
			time.Sleep(50 * time.Millisecond)
			_ = w.dg(b)
			time.Sleep(150 * time.Millisecond)
			_ = w.dg(b)
		}()
		return nil
	}
	ss.spike()
	prev, prevH := w.prev, w.prevH
	if proto.AudioHeaderLen+len(p.Data)+len(prev) > proto.VideoHeaderLen+pieceMax {
		prev, prevH = nil, 0
	}
	err := w.dg(proto.AudioPacket{Session: ss.id, Seq: w.seq, Codec: w.codecID, Head: p.Head, Data: p.Data, PrevHead: prevH, Prev: prev}.Encode())
	w.prev, w.prevH = p.Data, p.Head
	if err != nil {
		if again, _ := w.shrink(err); again {
			return nil // 이 프레임은 다음 패킷의 prev 가 메운다
		}
	}
	return err
}

func (w *wtSink) pieces(p proto.Packet, flags uint16, pieceMax int) error {
	for {
		ps, err := proto.PieceAudioMax(w.ss.id, w.seq, w.codecID, p.Head, p.Data, flags, pieceMax)
		if err != nil {
			return err
		}
		w.ss.spike()
		for i, x := range ps {
			if err := w.dg(x.Encode()); err != nil {
				if again, err2 := w.shrink(err); again && i == 0 {
					pieceMax = int(w.shardMax.Load())
					break
				} else if err2 != nil {
					return err2
				}
				return err
			}
			if i == len(ps)-1 {
				return nil
			}
		}
	}
}

// recvLoop 는 브라우저가 보내는 데이터그램(U_HELLO·U_PING·NACK)을 받는다. WT 가 닫히면 돌아온다.
func (w *wtSink) recvLoop() {
	defer w.end()
	ss := w.ss
	ctx := w.sess.Context()
	tokens, last := float64(wtInRate), time.Now()
	for {
		b, err := w.sess.ReceiveDatagram(ctx)
		if err != nil {
			w.recvErr = err
			return
		}
		now := time.Now()
		tokens = min(float64(wtInRate), tokens+now.Sub(last).Seconds()*wtInRate)
		last = now
		if tokens < 1 || len(b) < 8 || len(b) > wtInMaxLen || b[0] != proto.Version || binary.BigEndian.Uint32(b[4:]) != ss.id {
			w.inDrop.Add(1)
			continue
		}
		tokens--
		switch b[1] {
		case proto.UDPHello:
			w.helloOnce.Do(func() { ss.logf("wt hello ms=%d", time.Since(w.t0).Milliseconds()) })
			ack := make([]byte, 8)
			ack[0], ack[1] = proto.Version, proto.UDPHelloAck
			binary.BigEndian.PutUint32(ack[4:], ss.id)
			_ = w.sess.SendDatagram(ack)
		case proto.UDPPing:
			b[1] = proto.UDPPong
			_ = w.sess.SendDatagram(b)
		case proto.UDPNack:
			n, err := proto.DecodeNack(b)
			if err != nil {
				w.inDrop.Add(1)
				continue
			}
			w.nack.Add(1)
			ss.nackN.Add(1)
			for _, p := range w.resend.Take(n.Frame, n.Block, n.Shards) {
				w.resent.Add(1)
				ss.resentN.Add(1)
				w.pacer.Wait(len(p))
				_ = w.dg(p)
			}
		default:
			w.inDrop.Add(1)
		}
	}
}

// close 는 WT 를 닫는다(세션 끝·WS 로 바꿈). QUIC 연결째 닫는다: UDP 길이 죽어 줄(32)이 찬 채 SendDatagram 에서 기다리는 보내기는
// 연결이 닫혀야 풀린다(예: 브라우저가 3초 조용함으로 WS 로 왔는데 영상 고루틴이 QUIC 쉼 15초 동안 묶여 WS 에 0fps).
func (w *wtSink) close(why string) {
	w.closeOnce.Do(func() {
		w.closeWhy.Store(why)
		_ = w.sess.CloseWithError(0, why)
		if w.qc != nil {
			_ = w.qc.CloseWithError(0, why)
		}
	})
}

// why 는 처음 닫은 까닭("end" 면 브라우저 쪽이 닫았거나 세션이 끝남).
func (w *wtSink) why() string {
	s, _ := w.closeWhy.Load().(string)
	return s
}

// wtErrWhy 는 받기가 끝난 오류를 끝 줄 까닭으로(우리가 먼저 닫지 않았을 때). 글(Message)은 남기지 않는다.
func wtErrWhy(err error) string {
	var se *webtransport.SessionError
	var ae *quic.ApplicationError
	var ie *quic.IdleTimeoutError
	var he *http3.Error
	switch {
	case err == nil:
		return "end"
	case errors.As(err, &he):
		// 브라우저가 QUIC 연결째 정상으로 닫음(H3_NO_ERROR) — 탭 닫기·WT 하나뿐인 연결을 닫을 때
		if he.Remote && he.ErrorCode == http3.ErrCodeNoError {
			return "client_close"
		}
		if he.Remote {
			return fmt.Sprintf("peer_h3_close code=0x%x", uint64(he.ErrorCode))
		}
		return fmt.Sprintf("local_h3_close code=0x%x", uint64(he.ErrorCode))
	case errors.As(err, &se):
		if se.Remote && se.ErrorCode == 0 {
			return "client_close" // 브라우저가 까닭을 실어 정상으로 닫음(웹 끊기·바꾸기)
		}
		if se.Remote {
			return fmt.Sprintf("peer_close code=%d", se.ErrorCode)
		}
		return fmt.Sprintf("local_close code=%d", se.ErrorCode)
	case errors.As(err, &ae):
		if ae.Remote && ae.ErrorCode == 0 {
			return "client_close"
		}
		if ae.Remote {
			return fmt.Sprintf("peer_quic_close code=%d", ae.ErrorCode)
		}
		return fmt.Sprintf("local_quic_close code=%d", ae.ErrorCode)
	case errors.As(err, &ie):
		return "idle_timeout"
	case errors.Is(err, context.Canceled):
		return "canceled"
	case errors.Is(err, quic.ErrStreamClosed):
		return "stream_closed" // CONNECT 길이 닫힘(닫은 까닭을 모를 때)
	}
	return fmt.Sprintf("err type=%T", err) // 모르는 꼴: 형만(글에 주소가 들어갈 수 있어 남기지 않는다)
}

// quicStats 는 끝 줄의 QUIC 칸. 연결을 모르면 빈 글.
func (w *wtSink) quicStats() string {
	if w.qc == nil {
		return ""
	}
	s := w.qc.ConnectionStats()
	return fmt.Sprintf(" rtt_min_ms=%.1f rtt_srtt_ms=%.1f rtt_dev_ms=%.1f cwnd_kb=%d sent_pkts=%d lost_pkts=%d lost_kb=%d",
		float64(s.MinRTT.Microseconds())/1000, float64(s.SmoothedRTT.Microseconds())/1000, float64(s.MeanDeviation.Microseconds())/1000,
		s.CongestionWindow/1024, s.PacketsSent, s.PacketsLost, s.BytesLost/1024)
}

// closeErr 는 세션이 닫혔으면 webtransport 가 기억한 닫은 오류(아니면 nil). 받기 오류(recvErr)는 CONNECT 길의 context 원인이라
// 브라우저가 닫아도 "stream closed" 뿐일 수 있다(그러면 why=err 로 찍혔다). 닫혔으면 webtransport 는 그 오류를 스트림 받기에서 돌려준다:
// 이미 취소한 ctx 로 AcceptUniStream 을 불러 그것만 읽는다(브라우저는 스트림을 열지 않는다, 닫히지 않았으면 ctx 오류).
func (w *wtSink) closeErr() error {
	if w.sess == nil {
		return nil
	}
	// 받기 오류가 세션보다 먼저 올 수 있다: 세션은 CONNECT 길에서 닫음을 읽어 닫은 오류를 기억한 '뒤에' 자기 context 를 닫는다.
	// 그 context 가 닫힐 때까지 조금(최대 wtCloseWait) 기다려야 브라우저의 닫음 꼴을 놓치지 않는다(TestWTClientClose 가 -race 에서 40번에 2번 놓쳤다).
	select {
	case <-w.sess.Context().Done():
	case <-time.After(wtCloseWait):
	}
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if _, err := w.sess.AcceptUniStream(ctx); err != nil && !errors.Is(err, context.Canceled) {
		return err
	}
	return nil
}

// endWhy 는 끝 줄 까닭: 닫은 오류와 받기 오류 가운데 상대가 닫았다는 것(client_close·peer_*)을 먼저, 다음은 알아본 것,
// 둘 다 모르면 둘의 형을 함께(err type=A/B) — 다음 로그에서 꼴을 알 수 있게.
func (w *wtSink) endWhy() string {
	var whys []string
	if e := w.closeErr(); e != nil {
		whys = append(whys, wtErrWhy(e))
	}
	whys = append(whys, wtErrWhy(w.recvErr))
	for _, y := range whys {
		if y == "client_close" || strings.HasPrefix(y, "peer_") {
			return y
		}
	}
	for _, y := range whys {
		if !strings.HasPrefix(y, "err") && !strings.HasPrefix(y, "local_") {
			return y
		}
	}
	return strings.Join(whys, "/")
}

func (w *wtSink) end() {
	if w.why() == "" { // 먼저 닫았으면(lost·replaced_by_ws·session_closed) 그 까닭이 남는다(기다리지 않는다)
		w.close(w.endWhy())
	}
	w.ss.logf("wt end why=%s secs=%.1f pkts=%d shard_max=%d nack_n=%d resent_n=%d late_drop_n=%d in_drop_n=%d%s",
		w.why(), time.Since(w.t0).Seconds(), w.pkts.Load(), w.shardMax.Load(), w.nack.Load(), w.resent.Load(), w.lateDrop.Load(), w.inDrop.Load(), w.quicStats())
	w.ss.wm.lostWT(w, errors.New("wt closed"))
}
