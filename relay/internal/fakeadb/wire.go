// Package fakeadb 는 시험용 adbd 흉내다: Redroid(공유 서버·로그 올리기·jar 올리기·입력기).
// adb 메시지·shell v2·sync 바이트는 중계기(internal/adb)와 따로 만든다: 흉내가 같은 코드를 쓰면 틀린 꼴을 못 잡는다.
// _test.go 에서만 가져온다: 중계기 바이너리에는 들지 않는다. 실제 서버나 adb 기기에는 닿지 않는다.
package fakeadb

import (
	"encoding/binary"
	"fmt"
	"io"
)

const (
	aCNXN = 0x4e584e43
	aOPEN = 0x4e45504f
	aOKAY = 0x59414b4f
	aCLSE = 0x45534c43
	aWRTE = 0x45545257

	adbVersion = 0x01000001
	// MaxData 는 WRTE 하나의 데이터 상한(중계기 adb.MaxData 와 같다).
	MaxData = 256 * 1024

	shellStdout = 1
	shellStderr = 2
	shellExit   = 3
)

// 중계기가 보내는 고정 명령(중계기 scrcpy 패키지의 틀과 글자까지 같아야 한다. scrcpy 시험이 맞춘다).
const (
	// KillTemplate 은 scid 하나의 서버 끝내기(`shell:`). %[1]s 는 16진 8자리 scid.
	KillTemplate = "n=$(pgrep -f '[s]cid=%[1]s' | wc -l); pkill -f '[s]cid=%[1]s'; echo n=$n exit=$?"
	// SharedOrphanCommand 는 공유 서버(접두 %[1]s····)를 모두 끝내기(Sprintf 로 접두 4자리를 넣는다).
	SharedOrphanCommand = "n=$(pgrep -f '[s]cid=%[1]s[0-9a-f]{4}' | wc -l); pkill -f '[s]cid=%[1]s[0-9a-f]{4}'; echo n=$n exit=$?"
)

// KillCmd 는 [scid] 서버를 끝내는 명령.
func KillCmd(scid uint32) string { return fmt.Sprintf(KillTemplate, fmt.Sprintf("%08x", scid)) }

type msg struct {
	cmd, arg0, arg1 uint32
	data            []byte
}

func writeMsg(w io.Writer, m msg) error {
	var h [24]byte
	var sum uint32
	for _, b := range m.data {
		sum += uint32(b)
	}
	binary.LittleEndian.PutUint32(h[0:], m.cmd)
	binary.LittleEndian.PutUint32(h[4:], m.arg0)
	binary.LittleEndian.PutUint32(h[8:], m.arg1)
	binary.LittleEndian.PutUint32(h[12:], uint32(len(m.data)))
	binary.LittleEndian.PutUint32(h[16:], sum)
	binary.LittleEndian.PutUint32(h[20:], m.cmd^0xffffffff)
	if _, err := w.Write(h[:]); err != nil {
		return err
	}
	if len(m.data) > 0 {
		_, err := w.Write(m.data)
		return err
	}
	return nil
}

func readMsg(r io.Reader) (msg, error) {
	var h [24]byte
	if _, err := io.ReadFull(r, h[:]); err != nil {
		return msg{}, err
	}
	m := msg{
		cmd:  binary.LittleEndian.Uint32(h[0:]),
		arg0: binary.LittleEndian.Uint32(h[4:]),
		arg1: binary.LittleEndian.Uint32(h[8:]),
	}
	n := binary.LittleEndian.Uint32(h[12:])
	if binary.LittleEndian.Uint32(h[20:]) != m.cmd^0xffffffff {
		return msg{}, fmt.Errorf("fake adb: bad magic for cmd %08x", m.cmd)
	}
	if n > 4*MaxData {
		return msg{}, fmt.Errorf("fake adb: payload too large %d", n)
	}
	if n > 0 {
		m.data = make([]byte, n)
		if _, err := io.ReadFull(r, m.data); err != nil {
			return msg{}, err
		}
	}
	return m, nil
}

// shellPacket 은 shell v2 패킷: id u8 · len u32(LE) · data.
func shellPacket(id byte, d []byte) []byte {
	b := make([]byte, 5+len(d))
	b[0] = id
	binary.LittleEndian.PutUint32(b[1:], uint32(len(d)))
	copy(b[5:], d)
	return b
}

// syncHeader 는 sync 머리: id 4바이트 · len u32(LE).
func syncHeader(id string, n uint32) []byte {
	b := make([]byte, 8)
	copy(b, id)
	binary.LittleEndian.PutUint32(b[4:], n)
	return b
}

// pkt 는 scrcpy 패킷 바이트(머리 12바이트 + 데이터).
func pkt(head uint64, data []byte) []byte {
	b := make([]byte, 12+len(data))
	binary.BigEndian.PutUint64(b, head)
	binary.BigEndian.PutUint32(b[8:], uint32(len(data)))
	copy(b[12:], data)
	return b
}
