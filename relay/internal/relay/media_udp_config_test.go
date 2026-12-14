package relay

import (
	"encoding/binary"
	"net"
	"testing"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/hub"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
)

// 스트림 중간 설정(공유 서버 다시 띄움 등): 설정은 seq 하나를 쓰고, 설정 다음 AUDIO 는 설정 앞 프레임을 prev 로 싣지 않는다
// (받는 쪽이 이미 낸 프레임을 "빠진 직전 프레임" 으로 다시 내지 않게).
func TestUDPAudioNoPrevAcrossConfig(t *testing.T) {
	rx, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer rx.Close()
	tx, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Close()
	ss := &session{srv: &Server{udp: tx}, id: 7, viewer: &hub.Viewer{}, started: time.Now()}
	ss.udpAddr.Store(rx.LocalAddr().(*net.UDPAddr))
	o := &udpAudioOut{ss: ss}
	_ = o.codec(proto.CodecOpus)
	cfg := proto.Packet{Head: proto.ScrcpyConfig, Data: []byte("OpusHead-ish")}
	send := func(p proto.Packet) {
		if err := o.send(p); err != nil {
			t.Fatal(err)
		}
	}
	send(cfg)                                         // seq 1
	send(proto.Packet{Head: 10_000, Data: []byte{2}}) // seq 2
	send(proto.Packet{Head: 20_000, Data: []byte{3}}) // seq 3, prev 2
	send(cfg)                                         // seq 4(중간 설정)
	send(proto.Packet{Head: 30_000, Data: []byte{5}}) // seq 5: prev 없음
	send(proto.Packet{Head: 40_000, Data: []byte{6}}) // seq 6, prev 5

	got := map[uint32][]byte{} // seq → prev
	buf := make([]byte, 2048)
	deadline := time.Now().Add(3 * time.Second)
	for len(got) < 6 && time.Now().Before(deadline) {
		_ = rx.SetReadDeadline(time.Now().Add(300 * time.Millisecond))
		n, _, err := rx.ReadFromUDP(buf)
		if err != nil || n < proto.AudioHeaderLen || buf[1] != proto.UDPAudio {
			continue
		}
		l, pl := int(binary.BigEndian.Uint16(buf[24:])), int(binary.BigEndian.Uint16(buf[26:]))
		got[binary.BigEndian.Uint32(buf[8:])] = append([]byte(nil), buf[proto.AudioHeaderLen+l:proto.AudioHeaderLen+l+pl]...)
	}
	if len(got) != 6 {
		t.Fatalf("got %d seqs, want 6", len(got))
	}
	if string(got[3]) != "\x02" || len(got[5]) != 0 || string(got[6]) != "\x05" {
		t.Fatalf("prev: seq3=%x seq5=%x seq6=%x (seq5 must carry none)", got[3], got[5], got[6])
	}
}
