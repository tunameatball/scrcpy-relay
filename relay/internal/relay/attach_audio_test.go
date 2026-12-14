//go:build cgo && !noaudioenc

package relay

import (
	"bufio"
	"bytes"
	"encoding/binary"
	"io"
	"net"
	"sort"
	"strings"
	"testing"
	"time"

	mflac "github.com/mewkiz/flac"

	"github.com/tunameatball/scrcpy-relay/relay/internal/audioenc"
	"github.com/tunameatball/scrcpy-relay/relay/internal/fakeadb"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
	"github.com/tunameatball/scrcpy-relay/relay/internal/testutil"
)

// udpAudioFrame 은 UDP 로 받은 소리 프레임 하나(AUDIO 하나, 또는 AUDIO_PIECE 들을 이은 것).
type udpAudioFrame struct {
	seq, codec  uint32
	head        uint64
	data        []byte
	piece       bool   // AUDIO_PIECE 로 왔다
	config      bool   // FlagConfig
	prevHead    uint64 // AUDIO 의 직전 프레임(없으면 prevLen 0)
	prev        []byte
	copies      int // 같은 seq 를 받은 수(설정 패킷은 3번)
	pieceData   uint8
	pieceParity uint8
}

// readUDPAudio 는 [until] 이 참이 될 때까지 소리를 seq 마다 모은다(손실 없는 localhost: 데이터 조각을 이어 붙인다).
func readUDPAudio(t *testing.T, uc *net.UDPConn, got map[uint32]*udpAudioFrame, until func() bool) {
	t.Helper()
	parts := map[uint32]map[uint8][]byte{}
	buf := make([]byte, 4096)
	deadline := time.Now().Add(5 * time.Second)
	for !until() {
		if time.Now().After(deadline) {
			t.Fatalf("udp audio: timeout with %d frames", len(got))
		}
		_ = uc.SetReadDeadline(time.Now().Add(200 * time.Millisecond))
		n, _, err := uc.ReadFromUDP(buf)
		if err != nil {
			continue
		}
		b := buf[:n]
		if n < proto.PieceHeaderLen || (b[1] != proto.UDPAudio && b[1] != proto.UDPAudioPiece) {
			continue // U_HELLO_ACK·VIDEO
		}
		seq := binary.BigEndian.Uint32(b[8:])
		switch b[1] {
		case proto.UDPAudio:
			if f := got[seq]; f != nil {
				f.copies++
				continue
			}
			l, pl := int(binary.BigEndian.Uint16(b[24:])), int(binary.BigEndian.Uint16(b[26:]))
			got[seq] = &udpAudioFrame{seq: seq, codec: binary.BigEndian.Uint32(b[12:]), head: binary.BigEndian.Uint64(b[16:]),
				data:   append([]byte(nil), b[proto.AudioHeaderLen:proto.AudioHeaderLen+l]...),
				config: binary.BigEndian.Uint16(b[2:])&proto.FlagConfig != 0, prevHead: binary.BigEndian.Uint64(b[28:]),
				prev: append([]byte(nil), b[proto.AudioHeaderLen+l:proto.AudioHeaderLen+l+pl]...), copies: 1}
		case proto.UDPAudioPiece:
			data, piece := b[29], b[28]
			if piece >= data || got[seq] != nil {
				continue // 패리티(손실이 없어 쓰지 않는다)
			}
			if parts[seq] == nil {
				parts[seq] = map[uint8][]byte{}
			}
			parts[seq][piece] = append([]byte(nil), b[proto.PieceHeaderLen:]...)
			if len(parts[seq]) == int(data) {
				var all []byte
				for i := uint8(0); i < data; i++ {
					all = append(all, parts[seq][i]...)
				}
				got[seq] = &udpAudioFrame{seq: seq, codec: binary.BigEndian.Uint32(b[12:]), head: binary.BigEndian.Uint64(b[16:]),
					data: all[:binary.BigEndian.Uint32(b[24:])], piece: true, copies: 1, pieceData: data, pieceParity: b[30]}
			}
		}
	}
}

func sortedFrames(got map[uint32]*udpAudioFrame) []*udpAudioFrame {
	var out []*udpAudioFrame
	for _, f := range got {
		out = append(out, f)
	}
	sort.Slice(out, func(i, j int) bool { return out[i].seq < out[j].seq })
	return out
}

// attach 시청자 셋이 소리 꼴을 저마다 고른다: udp flac · tcp-relay opus · udp opus. attach OK 는 그 꼴을 알리고,
// tcp-relay 는 코덱 u32 → 설정 패킷 → 프레임(scrcpy 꼴 그대로), udp 는 1100B 이하 프레임을 AUDIO(직전 프레임과 함께),
// 큰 flac 프레임을 AUDIO_PIECE 로 보낸다(seq 는 둘이 함께 센다). flac 은 받은 것을 이어 풀면 비트까지 같다.
func TestAttachEncodedAudio(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	srv := startRelay(t, f.Addr(), Config{PaceMbps: 200, StatsEvery: 150 * time.Millisecond, SharedIdle: 300 * time.Millisecond})
	_, ra, oka := attachHello(t, srv, proto.Hello{Prefix: 0x0c01, Audio: true, UDP: true, Attach: true, MaxFps: 60, AudioCodec: proto.AudioCodecFlac})
	_, _, okb := attachHello(t, srv, proto.Hello{Prefix: 0x0c02, Audio: true, Attach: true, MaxFps: 60, AudioCodec: proto.AudioCodecOpus})
	_, _, okc := attachHello(t, srv, proto.Hello{Prefix: 0x0c03, Audio: true, UDP: true, Attach: true, MaxFps: 60, AudioCodec: proto.AudioCodecOpus})
	if oka.AudioCodec != proto.AudioCodecFlac || okb.AudioCodec != proto.AudioCodecOpus || okc.AudioCodec != proto.AudioCodecOpus {
		t.Fatalf("attach OK audio codecs %d %d %d", oka.AudioCodec, okb.AudioCodec, okc.AudioCodec)
	}
	uca, _ := udpHello(t, oka)
	ucc, _ := udpHello(t, okc)
	vb := attachConn(t, srv, okb, 0)
	go func() { _, _ = io.Copy(io.Discard, vb) }()
	ab := attachConn(t, srv, okb, 1)

	inst := f.Instance(0)
	const loud, quiet = 10, 10
	pcm := append(testutil.GameLikePCM(loud*1024), make([]byte, quiet*4096)...)
	for i := 0; i < loud+quiet; i++ {
		inst.SendAudio(uint64(i)*1024*1_000_000/48000, pcm[i*4096:(i+1)*4096])
	}

	// udp flac: 설정(AUDIO, config 비트, 3번) + 큰 프레임 10개(AUDIO_PIECE) + 무음 프레임 10개(AUDIO).
	ga := map[uint32]*udpAudioFrame{}
	readUDPAudio(t, uca, ga, func() bool { return len(ga) == 1+loud+quiet && ga[1] != nil && ga[1].copies >= 3 })
	fa := sortedFrames(ga)
	if c := fa[0]; !c.config || c.piece || c.seq != 1 || !bytes.HasPrefix(c.data, []byte("fLaC\x80\x00\x00\x22")) || len(c.data) != 42 {
		t.Fatalf("flac config over udp %+v", c)
	}
	var file bytes.Buffer
	file.Write(fa[0].data)
	for i, fr := range fa[1:] {
		if fr.seq != uint32(i+2) || fr.codec != proto.CodecFlac || fr.config {
			t.Fatalf("frame %d seq %d codec %x", i, fr.seq, fr.codec)
		}
		big := len(fr.data) > udpAudioMax
		if fr.piece != big || (i < loud) != big {
			t.Fatalf("frame %d (%d B) piece=%v", i, len(fr.data), fr.piece)
		}
		if fr.piece && (int(fr.pieceData) != (len(fr.data)+1199)/1200 || fr.pieceParity < 1) {
			t.Fatalf("frame %d pieces data=%d parity=%d", i, fr.pieceData, fr.pieceParity)
		}
		// AUDIO 의 직전 프레임: 직전이 AUDIO_PIECE 였으면 싣지 않는다.
		if !fr.piece {
			if prevPiece := fa[i].piece; prevPiece != (len(fr.prev) == 0) || (!prevPiece && (!bytes.Equal(fr.prev, fa[i].data) || fr.prevHead != fa[i].head)) {
				t.Fatalf("frame %d prev cover len=%d (previous was piece=%v)", i, len(fr.prev), prevPiece)
			}
		}
		file.Write(fr.data)
	}
	s, err := mflac.New(&file)
	if err != nil {
		t.Fatal(err)
	}
	var dec []byte
	for {
		fr, err := s.ParseNext()
		if err == io.EOF {
			break
		}
		if err != nil {
			t.Fatal(err)
		}
		for i := 0; i < fr.Subframes[0].NSamples; i++ {
			dec = binary.LittleEndian.AppendUint16(dec, uint16(int16(fr.Subframes[0].Samples[i])))
			dec = binary.LittleEndian.AppendUint16(dec, uint16(int16(fr.Subframes[1].Samples[i])))
		}
	}
	if want := append(make([]byte, 4), pcm[:len(pcm)-4]...); !bytes.Equal(dec, want) {
		t.Fatalf("flac over udp decoded %d bytes, want %d bit-exact", len(dec), len(want))
	}

	// tcp-relay opus: 코덱 u32 → OpusHead → 10ms 프레임(scrcpy 꼴).
	_ = ab.SetReadDeadline(time.Now().Add(5 * time.Second))
	br := bufio.NewReader(ab)
	var codec [4]byte
	if _, err := io.ReadFull(br, codec[:]); err != nil || string(codec[:]) != "opus" {
		t.Fatalf("tcp audio codec %q %v", codec, err)
	}
	if p, err := proto.ReadAudioPacket(br); err != nil || p.Head != proto.ScrcpyConfig || !bytes.Equal(p.Data, audioenc.OpusHead()) {
		t.Fatalf("tcp opus config %x %x %v", p.Head, p.Data, err)
	}
	nOpus := (loud + quiet) * 1024 / 480
	for k := 0; k < nOpus; k++ {
		p, err := proto.ReadAudioPacket(br)
		if err != nil || p.Head != uint64(k)*10_000 || len(p.Data) == 0 || len(p.Data) > 1000 {
			t.Fatalf("tcp opus frame %d head %d len %d %v", k, p.Head, len(p.Data), err)
		}
	}

	// udp opus: 모두 AUDIO(160B 안팎), 둘째부터 직전 프레임을 함께.
	gc := map[uint32]*udpAudioFrame{}
	readUDPAudio(t, ucc, gc, func() bool { return len(gc) == 1+nOpus })
	fc := sortedFrames(gc)
	if !fc[0].config || !bytes.Equal(fc[0].data, audioenc.OpusHead()) {
		t.Fatalf("udp opus config %+v", fc[0])
	}
	for k, fr := range fc[1:] {
		if fr.piece || fr.codec != proto.CodecOpus || fr.head != uint64(k)*10_000 {
			t.Fatalf("udp opus frame %d piece=%v head=%d", k, fr.piece, fr.head)
		}
		if k > 0 && (fr.prevHead != fc[k].head || !bytes.Equal(fr.prev, fc[k].data)) {
			t.Fatalf("udp opus frame %d prev cover", k)
		}
	}

	// STATS(시청자별 소리 칸)와 로그.
	for deadline := time.Now().Add(5 * time.Second); ; {
		if time.Now().After(deadline) {
			t.Fatal("no STATS with aud_codec=flac")
		}
		typ, p, err := proto.ReadFrame(ra)
		if err != nil {
			t.Fatal(err)
		}
		if typ == proto.TypeStats && strings.Contains(string(p), " aud_codec=flac aud_enc_us_avg=") && strings.Contains(string(p), " aud_enc_kbps=") {
			break
		}
	}
	for _, want := range []string{"audio_want=flac", "audio_want=opus", "audio=flac viewers=1", "audio=opus viewers=2", "flac_enc block=1024 level=0", "opus_enc kbps=128 frame_ms=10"} {
		if !strings.Contains(logs.String(), want) {
			t.Fatalf("no %q in log:\n%s", want, logs)
		}
	}
}
