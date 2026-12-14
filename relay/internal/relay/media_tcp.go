package relay

// tcp-relay 미디어 길: 앱이 ATTACH 로 여는 영상·소리 TCP 연결(stream 0·1). 패킷을 scrcpy 꼴 그대로 쓴다.

import (
	"encoding/binary"
	"errors"
	"fmt"
	"net"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/obs"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
)

// tcpRelayPath 는 tcp-relay 미디어 길.
type tcpRelayPath struct{ ss *session }

func (m tcpRelayPath) name() string { return "tcp" }

func (m tcpRelayPath) openVideo() (videoSender, error) {
	c, err := m.ss.waitAttach(0)
	if err != nil {
		return nil, fmt.Errorf("video attach: %w", err)
	}
	return &tcpVideoOut{ss: m.ss, c: c}, nil
}

func (m tcpRelayPath) openAudio() (audioSender, error) {
	c, err := m.ss.waitAttach(1)
	if err != nil {
		return nil, fmt.Errorf("audio attach: %w", err)
	}
	return &tcpAudioOut{ss: m.ss, c: c}, nil
}

// tcpVideoOut: tcp-relay 영상 연결에 패킷을 그대로 쓴다. 패킷을 읽은 때부터 다 쓸 때까지(중계기 안의 나이)와 보내지 못한 바이트를 잰다.
type tcpVideoOut struct {
	ss *session
	c  net.Conn
}

func (o *tcpVideoOut) send(p proto.Packet) error {
	ss := o.ss
	ss.spike()
	if proto.HasIDR(p.Data) {
		ss.keyN.Add(1)
	}
	if _, err := o.c.Write(p.Wire()); err != nil {
		return fmt.Errorf("video write: %w", err)
	}
	if !p.At.IsZero() { // 미리 넣은 기억은 나이 셈 밖(pumpVideo)
		obs.Max(&ss.ageMaxMs, time.Since(p.At).Milliseconds()) // CAS: 영상·소리 고루틴이 겹쳐도 작은 값이 이기지 않게
	}
	obs.Max(&ss.unsentMax, unsentBytes(o.c))
	ss.pkts.Add(1)
	ss.bytes.Add(int64(p.WireLen()))
	return nil
}

// tcpAudioOut: tcp-relay 소리 연결(공유 서버 시청자). 첫 4바이트는 코덱, 그 뒤 패킷 그대로(scrcpy 소리 소켓과 같은 꼴).
// 다시 띄운 공유 서버가 같은 코덱을 다시 보내면 넘기고, 다른 코덱이면 이 연결을 끝낸다(바이트 흐름 중간에 코덱을 바꿀 수 없다).
type tcpAudioOut struct {
	ss        *session
	c         net.Conn
	codecSent bool
	codecID   uint32
}

func (o *tcpAudioOut) codec(c uint32) error {
	if o.codecSent {
		if c != o.codecID {
			return errAudioCodecChanged
		}
		return nil
	}
	var b [4]byte
	binary.BigEndian.PutUint32(b[:], c)
	if _, err := o.c.Write(b[:]); err != nil {
		return fmt.Errorf("audio: %w", err)
	}
	o.codecSent, o.codecID = true, c
	o.ss.bytes.Add(4)
	return nil
}

func (o *tcpAudioOut) send(p proto.Packet) error {
	if !o.codecSent {
		return nil // 코덱보다 먼저 온 패킷은 바이트 흐름에 넣을 수 없다(늘 코덱이 먼저 온다)
	}
	if _, err := o.c.Write(p.Wire()); err != nil {
		return fmt.Errorf("audio: %w", err)
	}
	o.ss.bytes.Add(int64(p.WireLen()))
	return nil
}

// attach 는 ATTACH 로 온 연결(stream 0 영상, 1 소리)을 이 세션에 건넨다. 같은 stream 이 둘이면 뒤 것을 닫는다.
func (ss *session) attach(stream byte, c net.Conn) {
	ch := ss.attachCh[stream]
	if ch == nil {
		ss.logf("attach_drop stream=%d why=bad_stream from=%s", stream, c.RemoteAddr())
		c.Close()
		return
	}
	ss.tcpMu.Lock()
	ss.tcpConns = append(ss.tcpConns, c)
	ss.tcpMu.Unlock()
	if tc, ok := c.(*net.TCPConn); ok {
		_ = tc.SetNoDelay(true)
		if stream == 0 {
			setNotSentLowat(tc, 32*1024)
		}
	}
	select {
	case ch <- c:
	default:
		ss.logf("attach_drop stream=%d why=dup from=%s", stream, c.RemoteAddr())
		c.Close()
	}
}

// waitAttach 는 [stream] 의 ATTACH 연결을 5초까지 기다린다.
func (ss *session) waitAttach(stream byte) (net.Conn, error) {
	select {
	case c := <-ss.attachCh[stream]:
		return c, nil
	case <-ss.closed:
		return nil, errors.New("closed")
	case <-time.After(5 * time.Second):
		return nil, errors.New("attach timeout")
	}
}
