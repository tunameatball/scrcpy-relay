package proto

// scrcpy 영상·소리 패킷 = 머리 12바이트(pts·플래그 u64, 길이 u32) + 데이터. 공유 서버가 adb 에서 읽고,
// tcp-relay(그리고 웹 미디어 길)는 이 꼴 그대로 보낸다.

import (
	"encoding/binary"
	"fmt"
	"io"
	"time"
)

// Packet 은 scrcpy 패킷 하나. 세션 메타(ScrcpySession 비트)는 데이터가 없고 N 이 높이다.
type Packet struct {
	Head uint64
	N    uint32
	Data []byte
	At   time.Time // 중계기가 adb 에서 읽은 때
}

func (p Packet) IsMeta() bool   { return p.Head&ScrcpySession != 0 }
func (p Packet) IsConfig() bool { return p.Head&ScrcpyConfig != 0 }

// IsKey: Redroid 인코더는 키 플래그를 세우지 않아 IDR NAL 로도 본다.
func (p Packet) IsKey() bool { return p.Head&ScrcpyKey != 0 || HasIDR(p.Data) }

// WireLen 은 tcp 로 쓸 때의 바이트 수(머리 + 데이터).
func (p Packet) WireLen() int { return 12 + len(p.Data) }

// Wire 는 tcp 로 쓸 바이트(adb 에서 읽은 그대로).
func (p Packet) Wire() []byte {
	b := make([]byte, 12+len(p.Data))
	binary.BigEndian.PutUint64(b, p.Head)
	binary.BigEndian.PutUint32(b[8:], p.N)
	copy(b[12:], p.Data)
	return b
}

// ReadVideoPacket 은 영상 패킷 하나(64MiB 까지). 오류 글은 0.5.1 세션과 같다(끝 줄 reason).
func ReadVideoPacket(r io.Reader) (Packet, error) {
	var head [12]byte
	if _, err := io.ReadFull(r, head[:]); err != nil {
		return Packet{}, fmt.Errorf("video read: %w", err)
	}
	p := Packet{Head: binary.BigEndian.Uint64(head[:8]), N: binary.BigEndian.Uint32(head[8:])}
	if !p.IsMeta() {
		if p.N > 64<<20 {
			return Packet{}, fmt.Errorf("bad packet size %d", p.N)
		}
		p.Data = make([]byte, p.N)
		if _, err := io.ReadFull(r, p.Data); err != nil {
			return Packet{}, fmt.Errorf("video read: %w", err)
		}
	}
	p.At = time.Now()
	return p, nil
}

// ReadAudioPacket 은 소리 패킷 하나(64KiB 까지). 소리에는 세션 메타가 없다.
func ReadAudioPacket(r io.Reader) (Packet, error) {
	var head [12]byte
	if _, err := io.ReadFull(r, head[:]); err != nil {
		return Packet{}, fmt.Errorf("audio read: %w", err)
	}
	p := Packet{Head: binary.BigEndian.Uint64(head[:8]), N: binary.BigEndian.Uint32(head[8:])}
	if p.N > 64*1024 {
		return Packet{}, fmt.Errorf("bad audio size %d", p.N)
	}
	p.Data = make([]byte, p.N)
	if _, err := io.ReadFull(r, p.Data); err != nil {
		return Packet{}, fmt.Errorf("audio read: %w", err)
	}
	p.At = time.Now()
	return p, nil
}
