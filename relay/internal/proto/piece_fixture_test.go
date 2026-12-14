package proto

import (
	"bytes"
	"encoding/binary"
	"os"
	"testing"

	"github.com/tunameatball/scrcpy-relay/relay/internal/testutil"
)

// audioPiecesPath 는 앱 시험(AudioPieceInteropTest)이 읽는 조각 파일: 중계기의 진짜 PieceAudio(klauspost RS)로 raw PCM 1024샘플
// (4096B) 프레임 8개를 자른 패킷들. 형식: [u16 길이][패킷] 반복. 코드와 다르면 실패한다(-update 로 다시 쓴다, vectors.json 과 같다).
const audioPiecesPath = testutil.ProtocolDir + "/audio_pieces.bin"

func audioPiecesFixture(t *testing.T) []byte {
	var buf []byte
	for seq := uint32(1); seq <= 8; seq++ {
		pcm := make([]byte, 4096)
		for i := range pcm {
			pcm[i] = byte(i*7 + int(seq))
		}
		ps, err := PieceAudio(0x1234, seq, CodecRaw, uint64(seq)*21333, pcm, 0)
		if err != nil {
			t.Fatal(err)
		}
		for _, p := range ps {
			b := p.Encode()
			buf = binary.BigEndian.AppendUint16(buf, uint16(len(b)))
			buf = append(buf, b...)
		}
	}
	return buf
}

func TestAudioPiecesFixture(t *testing.T) {
	got := audioPiecesFixture(t)
	if *update {
		if err := os.WriteFile(audioPiecesPath, got, 0o644); err != nil {
			t.Fatal(err)
		}
	}
	want, err := os.ReadFile(audioPiecesPath)
	if err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(got, want) {
		t.Fatal(audioPiecesPath + " 이 코드와 다르다 — 조각 꼴을 바꿨으면 -update 하고 앱 시험(AudioPieceInteropTest)도 돌린다")
	}
}
