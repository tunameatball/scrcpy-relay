package relay

// UDP 미디어 길: 영상은 VIDEO 샤드(RS 패리티·NACK 다시 보내기), 소리는 AUDIO·AUDIO_PIECE(raw 는 조각, flac·opus 는 크기로 고른다).
// 받는 쪽 주소는 U_HELLO 로 안다.

import (
	"encoding/binary"
	"errors"
	"log"
	mrand "math/rand/v2"
	"net"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/obs"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
)

// udpLogGap: UDP 사건 줄(send_err·stray·hello_reject·addr_change·read_err)은 첫 번과 그 뒤 10초에 한 줄, 사이는 n= 에 센다.
const udpLogGap = 10 * time.Second

// udpPath 는 UDP 미디어 길.
type udpPath struct{ ss *session }

func (m udpPath) name() string { return "udp" }

func (m udpPath) openVideo() (videoSender, error) {
	if err := m.ss.waitUDP(); err != nil {
		return nil, err
	}
	return &udpVideoOut{ss: m.ss}, nil
}

func (m udpPath) openAudio() (audioSender, error) {
	if err := m.ss.waitUDP(); err != nil {
		return nil, err
	}
	return &udpAudioOut{ss: m.ss}, nil
}

// startUDP 는 UDP 보내기 준비(속도 맞추기·다시 보내기 기억). 보내기 고루틴을 띄우기 전에 부른다.
func (ss *session) startUDP() {
	ss.pacer = newPacer(ss.srv.cfg.PaceMbps, 16*1024)
	ss.resend = newResendBuffer(256, time.Second)
}

// udpVideoOut: 패킷마다 frame 번호를 매겨 VIDEO 샤드로(받는 쪽마다 번호·다시 보내기가 따로다).
type udpVideoOut struct {
	ss             *session
	frame          uint32
	lastConfig     []byte
	lastConfigHead uint64
}

func (o *udpVideoOut) send(p proto.Packet) error {
	ss := o.ss
	ss.spike()
	var flags uint16
	if p.IsConfig() {
		flags |= proto.FlagConfig
		o.lastConfig, o.lastConfigHead = p.Data, p.Head
	}
	if p.IsKey() {
		flags |= proto.FlagKey
		ss.keyN.Add(1)
		// 설정 패킷을 키프레임 앞에 다시(Redroid 는 키프레임 안에 SPS 를 넣어 보내 보통은 덤).
		if o.lastConfig != nil && !p.HasSPS() {
			o.frame++
			if err := ss.sendFrame(o.frame, o.lastConfigHead, uint32(len(o.lastConfig)), o.lastConfig, proto.FlagConfig); err != nil {
				return err
			}
		}
	}
	o.frame++
	if p.IsMeta() {
		// 세션 메타: 머리만 3번(앱은 frame 번호로 하나만 쓴다).
		for i := 0; i < 3; i++ {
			if err := ss.sendFrame(o.frame, p.Head, p.N, nil, flags); err != nil {
				return err
			}
		}
		return nil
	}
	if err := ss.sendFrame(o.frame, p.Head, p.N, p.Data, flags); err != nil {
		return err
	}
	// 중계기 안의 나이: adb 에서 읽은 때부터 샤드를 다 보낸 때까지(속도 맞추기 대기 포함). tcp 길과 같은 칸.
	if !p.At.IsZero() {
		obs.Max(&ss.ageMaxMs, time.Since(p.At).Milliseconds())
	}
	return nil
}

// udpAudioOut: raw 는 AUDIO_PIECE(조각 + RS 패리티), flac·opus(Hub 부호기)는 프레임이 udpAudioMax 이하면
// AUDIO(직전 프레임을 함께), 넘으면 AUDIO_PIECE 이고 두 꼴이 seq 하나를 나눠 쓴다.
type udpAudioOut struct {
	ss       *session
	codecID  uint32
	seq      uint32 // AUDIO 순번(flac·opus 는 AUDIO_PIECE 도 이것)
	pieceSeq uint32 // raw AUDIO_PIECE 순번
	prev     []byte
	prevHead uint64
}

const (
	// udpAudioMax: flac·opus 프레임이 이 크기 이하면 AUDIO 하나로, 넘으면 AUDIO_PIECE 로.
	udpAudioMax = proto.UDPAudioMax
	// udpAudioDatagramMax: AUDIO 에 직전 프레임을 함께 실어도 이 크기(VIDEO 패킷 상한 32+1200 과 같다)를 넘지 않을 때만 싣는다.
	// 넘으면 IP 조각으로 나뉘어(VPN 터널처럼 MTU 가 작은 길, 예 WireGuard 1420) 조각 하나만 잃어도 둘 다 잃는다.
	udpAudioDatagramMax = proto.VideoHeaderLen + proto.MaxShard
)

// codec 은 소리 스트림의 첫 u32. 0(꺼짐)·1(오류)이면 코덱만 세 번 알린다.
func (o *udpAudioOut) codec(c uint32) error {
	ss := o.ss
	o.codecID = c
	if c == 0 || c == 1 {
		for i := 0; i < 3; i++ {
			o.seq++
			ss.sendUDP(proto.AudioPacket{Session: ss.id, Seq: o.seq, Codec: c}.Encode(), false)
		}
	}
	return nil
}

func (o *udpAudioOut) send(p proto.Packet) error {
	ss := o.ss
	// Hub 부호기의 flac·opus 만(공유 서버는 늘 raw 를 보낸다).
	hubEnc := o.codecID == proto.CodecFlac || o.codecID == proto.CodecOpus
	if hubEnc && !p.IsConfig() && len(p.Data) > udpAudioMax {
		// 큰 flac 프레임(1024 샘플, 보통 2~4KB): raw 처럼 조각 + RS 패리티. seq 는 AUDIO 와 함께 센다. 다음 AUDIO 에 직전 프레임으로 싣지 않는다.
		o.seq++
		pieces, err := proto.PieceAudio(ss.id, o.seq, o.codecID, p.Head, p.Data, 0)
		if err != nil {
			return err
		}
		ss.spike()
		for _, x := range pieces {
			ss.sendUDP(x.Encode(), false)
		}
		o.prev, o.prevHead = nil, 0
		return nil
	}
	if o.codecID == proto.CodecRaw {
		// raw PCM(20ms 3840B)은 한 패킷에 실으면 IP 조각이 나서(VPN 터널처럼 MTU 가 작은 길, 예 WireGuard 1420) 조각 하나만 잃어도 프레임을 잃는다.
		// 프레임마다 1200B 이하 조각 + RS 패리티로 보낸다(AUDIO_PIECE). 다시 보내기는 없다 — 기다리는 동안 뒤 소리가 막히지 않게.
		if len(p.Data) == 0 {
			return nil
		}
		o.pieceSeq++
		var flags uint16
		if p.IsConfig() {
			flags |= proto.FlagConfig
		}
		pieces, err := proto.PieceAudio(ss.id, o.pieceSeq, o.codecID, p.Head, p.Data, flags)
		if err != nil {
			return err
		}
		ss.spike()
		for _, x := range pieces {
			ss.sendUDP(x.Encode(), false)
		}
		return nil
	}
	o.seq++
	if p.IsConfig() {
		// flac STREAMINFO·OpusHead: 0·50·200ms 에 세 번(같은 seq). 직전 프레임으로 싣지 않는다.
		// 설정도 seq 하나를 쓰므로 설정 다음 AUDIO 에 설정 앞 프레임을 prev 로 싣지 않는다(받는 쪽이 seq−1 을 빈 것으로 보고
		// 이미 낸 프레임을 다시 내지 않게 — 스트림 중간 설정, 공유 서버 다시 띄움 등).
		o.prev, o.prevHead = nil, 0
		b := proto.AudioPacket{Flags: proto.FlagConfig, Session: ss.id, Seq: o.seq, Codec: o.codecID, Head: p.Head, Data: p.Data}.Encode()
		ss.sendUDP(b, false)
		go func() {
			time.Sleep(50 * time.Millisecond)
			ss.sendUDP(b, false)
			time.Sleep(150 * time.Millisecond)
			ss.sendUDP(b, false)
		}()
		return nil
	}
	ss.spike()
	prev, prevHead := o.prev, o.prevHead
	if hubEnc && proto.AudioHeaderLen+len(p.Data)+len(prev) > udpAudioDatagramMax {
		prev, prevHead = nil, 0 // flac·opus: 둘을 실으면 IP 조각이 난다
	}
	ss.sendUDP(proto.AudioPacket{Session: ss.id, Seq: o.seq, Codec: o.codecID, Head: p.Head, Data: p.Data, PrevHead: prevHead, Prev: prev}.Encode(), false)
	o.prev, o.prevHead = p.Data, p.Head
	return nil
}

// udpLoop 는 앱에서 오는 UDP(U_HELLO·NACK·U_PING)를 받는다.
func (s *Server) udpLoop() {
	buf := make([]byte, 2048)
	for {
		n, addr, err := s.udp.ReadFromUDP(buf)
		if err != nil {
			if errors.Is(err, net.ErrClosed) {
				return
			}
			if k, ok := s.udpReadErr.Hit(time.Now(), udpLogGap); ok {
				log.Printf("udp read_err err=%q n=%d", err.Error(), k)
			}
			continue
		}
		if n < 8 || buf[0] != proto.Version || !s.allowed(addr) {
			s.udpInBadN.Add(1) // 1분 stats 줄 udp_in_bad_n
			continue
		}
		id := binary.BigEndian.Uint32(buf[4:])
		s.mu.Lock()
		ss := s.sessions[id]
		s.mu.Unlock()
		if ss == nil {
			s.udpInUnknownN.Add(1) // 끝난 세션의 늦은 NACK·PING 등(1분 stats 줄 udp_in_unknown_n)
			continue
		}
		ss.onUDP(buf[1], append([]byte(nil), buf[:n]...), addr)
	}
}

// onUDP 는 이 세션의 UDP 패킷 하나: U_HELLO(토큰이 맞으면 주소를 기억하고 답한다), U_PING, NACK(다시 보내기).
func (ss *session) onUDP(typ byte, b []byte, addr *net.UDPAddr) {
	now := time.Now()
	switch typ {
	case proto.UDPHello:
		if len(b) < 12 || binary.BigEndian.Uint32(b[8:]) != ss.token {
			why := "token"
			if len(b) < 12 {
				why = "short"
			}
			if k, ok := ss.udpHelloBad.Hit(now, udpLogGap); ok {
				ss.logf("udp hello_reject from=%s reason=%s n=%d", addr, why, k)
			}
			return
		}
		// 망이 바뀌면(Wi-Fi↔LTE·NAT 다시 묶기) 앱이 새 주소에서 U_HELLO 를 다시 보낸다: 바뀐 때와 그 앞 조용했던 길이를 남긴다.
		if old := ss.udpAddr.Swap(addr); old != nil && !sameAddr(old, addr) {
			gap := sinceMs(ss.lastUDP.Load())
			if k, ok := ss.udpAddrChange.Hit(now, udpLogGap); ok {
				ss.logf("udp addr_change from=%s to=%s gap_ms=%d n=%d", old, addr, gap, k)
			}
		}
		ss.lastUDP.Store(now.UnixMilli())
		ss.touch()
		ack := make([]byte, 8)
		ack[0], ack[1] = proto.Version, proto.UDPHelloAck
		binary.BigEndian.PutUint32(ack[4:], ss.id)
		ss.writeUDP(ack, addr)
		ss.udpOnce.Do(func() {
			ss.logf("udp hello from=%s", addr)
			close(ss.udpReady)
		})
	case proto.UDPPing:
		if !ss.fromApp(addr, typ, now) {
			return
		}
		ss.touch()
		if t, ms, ok := proto.UPingRTT(b); ok {
			ss.rtt.add(t, ms)
		}
		b[1] = proto.UDPPong
		ss.writeUDP(b, addr)
	case proto.UDPNack:
		if ss.resend == nil || !ss.fromApp(addr, typ, now) {
			return
		}
		ss.touch()
		n, err := proto.DecodeNack(b)
		if err != nil {
			ss.nackBadN.Add(1)
			return
		}
		ss.nackN.Add(1)
		out, found := ss.resend.TakeFound(n.Frame, n.Block, n.Shards)
		if !found {
			ss.nackMissN.Add(1) // 1초·256 프레임 기억에서 이미 빠졌다(앱이 늦게 물었다)
		}
		for _, p := range out {
			ss.resentN.Add(1)
			ss.sendUDP(p, true)
		}
	}
}

// fromApp 은 U_HELLO 로 기억한 주소에서 왔는지. 아니면(주소가 바뀌었는데 U_HELLO 가 아직 없음 등) 세고 10초에 한 줄.
func (ss *session) fromApp(addr *net.UDPAddr, typ byte, now time.Time) bool {
	cur := ss.udpAddr.Load()
	if sameAddr(cur, addr) {
		ss.lastUDP.Store(now.UnixMilli())
		return true
	}
	if k, ok := ss.udpStray.Hit(now, udpLogGap); ok {
		ss.logf("udp stray from=%s cur=%v type=%d n=%d", addr, cur, typ, k)
	}
	return false
}

// writeUDP 는 데이터그램 하나를 보낸다. 오류(EPERM·ENETUNREACH·ENOBUFS 등)는 세고 첫 번과 10초마다 한 줄.
func (ss *session) writeUDP(b []byte, addr *net.UDPAddr) {
	if _, err := ss.srv.udp.WriteToUDP(b, addr); err != nil {
		if k, ok := ss.udpSendErr.Hit(time.Now(), udpLogGap); ok {
			ss.logf("udp send_err to=%s err=%q n=%d total=%d", addr, err.Error(), k, ss.udpSendErr.Total.Load())
		}
	}
}

func sameAddr(a, b *net.UDPAddr) bool {
	return a != nil && b != nil && a.Port == b.Port && a.IP.Equal(b.IP)
}

// sendUDP 는 속도를 맞춰 보낸다. 시험용 손실(TEST_LOSS_PCT)이 켜져 있으면 그 확률로 버린다.
func (ss *session) sendUDP(b []byte, paced bool) {
	addr := ss.udpAddr.Load()
	if addr == nil {
		return
	}
	if paced && ss.pacer != nil {
		if w := ss.pacer.Wait(len(b)); w > 0 {
			ss.paceWaitNs.Add(int64(w))
		}
	}
	ss.pkts.Add(1)
	ss.bytes.Add(int64(len(b)))
	if c := ss.srv.cfg; c.TestDrop > 0 && c.TestEvery > 0 && time.Since(ss.started)%c.TestEvery < c.TestDrop {
		return
	}
	if ss.srv.cfg.TestLoss > 0 && mrand.Float64() < ss.srv.cfg.TestLoss {
		return
	}
	ss.writeUDP(b, addr)
}

// waitUDP 는 U_HELLO 를 5초까지 기다린다.
func (ss *session) waitUDP() error {
	select {
	case <-ss.udpReady:
		return nil
	case <-ss.closed:
		return errors.New("closed")
	case <-time.After(5 * time.Second):
		return errors.New("no udp hello")
	}
}

func (ss *session) sendFrame(frame uint32, head uint64, frameLen uint32, data []byte, flags uint16) error {
	shards, err := proto.ShardFrame(ss.id, frame, head, frameLen, data, flags)
	if err != nil {
		return err
	}
	enc := make([][]byte, len(shards))
	for i, s := range shards {
		enc[i] = s.Encode()
	}
	ss.resend.Put(frame, shards, enc)
	for _, b := range enc {
		ss.sendUDP(b, true)
	}
	return nil
}
