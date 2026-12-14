//go:build cgo && !noaudioenc

package audioenc

import (
	"bytes"
	"encoding/binary"
	"encoding/hex"
	"io"
	"strings"
	"testing"

	mflac "github.com/mewkiz/flac"

	"github.com/tunameatball/scrcpy-relay/relay/internal/testutil"
)

// encodeAll 은 [pcm] 을 [sizes] 샘플씩(돌려 가며) 넣고 나온 프레임을 모은다. raw pts 는 샘플 수대로(scrcpy 처럼) 매긴다.
func encodeAll(t *testing.T, e Encoder, pcm []byte, base uint64, sizes ...int) []Frame {
	t.Helper()
	var out []Frame
	idx := 0
	for i := 0; idx*frameBytes < len(pcm); i++ {
		n := sizes[i%len(sizes)]
		end := min(len(pcm), (idx+n)*frameBytes)
		fs, err := e.Encode(base+uint64(idx)*1_000_000/SampleRate, pcm[idx*frameBytes:end])
		if err != nil {
			t.Fatal(err)
		}
		out = append(out, fs...)
		idx += n
	}
	return out
}

// decodeFlac 는 설정 패킷 + 프레임들을 FLAC 파일로 이어 mewkiz/flac(따로 만든 순수 Go 디코더, CRC 도 본다)으로 푼다.
// 프레임마다 블록 크기도 돌려준다.
func decodeFlac(t *testing.T, conf []byte, frames []Frame) (pcm []byte, blocks []int) {
	t.Helper()
	var file bytes.Buffer
	file.Write(conf)
	for _, f := range frames {
		file.Write(f.Data)
	}
	s, err := mflac.New(&file)
	if err != nil {
		t.Fatalf("parse stream: %v", err)
	}
	if s.Info.SampleRate != 48000 || s.Info.NChannels != 2 || s.Info.BitsPerSample != 16 || s.Info.BlockSizeMin != FlacBlock || s.Info.BlockSizeMax != FlacBlock {
		t.Fatalf("streaminfo %+v", s.Info)
	}
	for {
		f, err := s.ParseNext()
		if err == io.EOF {
			break
		}
		if err != nil {
			t.Fatalf("frame %d: %v", len(blocks), err)
		}
		blocks = append(blocks, int(f.BlockSize))
		for i := 0; i < f.Subframes[0].NSamples; i++ {
			pcm = binary.LittleEndian.AppendUint16(pcm, uint16(int16(f.Subframes[0].Samples[i])))
			pcm = binary.LittleEndian.AppendUint16(pcm, uint16(int16(f.Subframes[1].Samples[i])))
		}
	}
	return pcm, blocks
}

func newFlac(t *testing.T) Encoder {
	t.Helper()
	e, err := NewFlac()
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(e.Close)
	return e
}

// 시험 PCM(앱 소리 흉내 3초)을 raw 패킷(1024 샘플)대로 넣으면 패킷마다 프레임 하나가 곧바로 나오고, 풀면 비트까지 같다
// (앞에 먼저 넣은 0 샘플 하나, 끝 샘플 하나는 아직 부호기 안).
func TestFlacRoundTripBitExact(t *testing.T) {
	e := newFlac(t)
	const packets = 141 // 3.0초
	pcm := testutil.GameLikePCM(packets * FlacBlock)
	var frames []Frame
	for i := 0; i < packets; i++ {
		fs, err := e.Encode(uint64(i)*21333, pcm[i*FlacBlock*frameBytes:(i+1)*FlacBlock*frameBytes])
		if err != nil {
			t.Fatal(err)
		}
		if len(fs) != 1 {
			t.Fatalf("packet %d gave %d frames (want 1, no extra block of delay)", i, len(fs))
		}
		frames = append(frames, fs...)
	}
	got, blocks := decodeFlac(t, e.Config(), frames)
	want := append(make([]byte, frameBytes), pcm[:len(pcm)-frameBytes]...)
	if !bytes.Equal(got, want) {
		t.Fatalf("decoded %d bytes, want %d; first diff at %d", len(got), len(want), firstDiff(got, want))
	}
	for i, b := range blocks {
		if b != FlacBlock {
			t.Fatalf("frame %d block %d", i, b)
		}
	}
	var size int
	for _, f := range frames {
		size += len(f.Data)
	}
	t.Logf("game-like: %d frames, %.0f kbps (raw 1536), ratio %.3f", len(frames), float64(size)*8/3.0/1000, float64(size)/float64(len(pcm)))
}

func firstDiff(a, b []byte) int {
	for i := range min(len(a), len(b)) {
		if a[i] != b[i] {
			return i
		}
	}
	return min(len(a), len(b))
}

// 설정 패킷은 "fLaC" + STREAMINFO(마지막 블록, 34B): 블록 1024/1024, 프레임 크기 모름(0), 48000Hz·2채널·16비트, 길이 모름, MD5 0.
// scrcpy 서버(Streamer.fixFlacConfigPacket)는 34B 본문만 보내지만, 앱(MediaCodec csd-0)·웹(WebCodecs description)은 fLaC 로 시작하는
// 이 꼴을 그대로 쓴다(PROTOCOL.md "Shared server · attach" 소리).
func TestFlacConfigBytes(t *testing.T) {
	e := newFlac(t)
	want := "664c6143" + "80000022" + "04000400" + "000000" + "000000" + "0bb802f0" + "00000000" + strings.Repeat("00", 16)
	if got := hex.EncodeToString(e.Config()); got != want {
		t.Fatalf("config\n got %s\nwant %s", got, want)
	}
	if !strings.HasPrefix(e.Lib(), "libFLAC 1.") {
		t.Fatalf("lib %q", e.Lib())
	}
}

// raw 패킷 크기가 1024 가 아니어도(700·1500 샘플, 샘플 중간에서 끊긴 바이트) 프레임은 늘 1024 샘플이고, pts 는 첫 샘플의 것
// (raw pts 에서 샘플 수로 센다)이며, 풀면 비트까지 같다.
func TestFlacBlockBoundariesAndPts(t *testing.T) {
	e := newFlac(t)
	pcm := testutil.GameLikePCM(30 * FlacBlock)
	const base = 5_000_000
	// 바이트로 끊어 넣는다: 샘플 경계가 아닌 곳에서도.
	var frames []Frame
	for off, i := 0, 0; off < len(pcm); i++ {
		n := []int{700*4 + 3, 1500*4 + 1, 1024 * 4}[i%3]
		end := min(len(pcm), off+n)
		fs, err := e.Encode(base+uint64(off/frameBytes)*1_000_000/SampleRate, pcm[off:end])
		if err != nil {
			t.Fatal(err)
		}
		frames = append(frames, fs...)
		off = end
	}
	if len(frames) != 29 && len(frames) != 30 {
		t.Fatalf("%d frames", len(frames))
	}
	for k, f := range frames {
		// k 번 프레임의 첫 샘플 = 입력 k·1024 − 1 번(앞 0 샘플 때문).
		want := int64(base) + (int64(k)*FlacBlock-1)*1_000_000/SampleRate
		if int64(f.Pts) != want {
			t.Fatalf("frame %d pts %d want %d", k, f.Pts, want)
		}
	}
	got, blocks := decodeFlac(t, e.Config(), frames)
	for i, b := range blocks {
		if b != FlacBlock {
			t.Fatalf("frame %d block %d", i, b)
		}
	}
	want := append(make([]byte, frameBytes), pcm...)[:len(got)]
	if !bytes.Equal(got, want) {
		t.Fatalf("first diff at %d", firstDiff(got, want))
	}
}

// 무음: 프레임은 작고(상수 부프레임) 0 으로 풀린다.
func TestFlacSilence(t *testing.T) {
	e := newFlac(t)
	pcm := make([]byte, 50*FlacBlock*frameBytes)
	frames := encodeAll(t, e, pcm, 0, FlacBlock)
	if len(frames) != 50 {
		t.Fatalf("%d frames", len(frames))
	}
	for i, f := range frames {
		if len(f.Data) > 32 {
			t.Fatalf("silence frame %d is %d bytes", i, len(f.Data))
		}
	}
	got, _ := decodeFlac(t, e.Config(), frames)
	if !bytes.Equal(got, make([]byte, len(got))) || len(got) != 50*FlacBlock*frameBytes {
		t.Fatalf("silence decoded %d bytes, nonzero=%v", len(got), !bytes.Equal(got, make([]byte, len(got))))
	}
}

// BenchmarkFlacBlock: raw 패킷(1024 샘플, 앱 소리 흉내) 하나를 부호화하는 시간. go test -run x -bench . ./internal/audioenc
func BenchmarkFlacBlock(b *testing.B) {
	e, err := NewFlac()
	if err != nil {
		b.Fatal(err)
	}
	defer e.Close()
	benchBlocks(b, e)
}

func benchBlocks(b *testing.B, e Encoder) {
	const n = 469 // 10초
	pcm := testutil.GameLikePCM(n * 1024)
	var out int
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		k := i % n
		fs, err := e.Encode(uint64(i)*21333, pcm[k*4096:(k+1)*4096])
		if err != nil {
			b.Fatal(err)
		}
		for _, f := range fs {
			out += len(f.Data)
		}
	}
	b.ReportMetric(float64(out)*8/(float64(b.N)*1024/SampleRate)/1000, "kbps")
}
