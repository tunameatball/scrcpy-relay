//go:build cgo && !noaudioenc

package audioenc

import (
	"encoding/binary"
	"encoding/hex"
	"math"
	"strings"
	"testing"

	"github.com/hraban/opus"

	"github.com/tunameatball/scrcpy-relay/relay/internal/testutil"
)

func newOpus(t *testing.T) Encoder {
	t.Helper()
	e, err := NewOpus()
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(e.Close)
	return e
}

func toInt16(pcm []byte) []int16 {
	s := make([]int16, len(pcm)/2)
	for i := range s {
		s[i] = int16(binary.LittleEndian.Uint16(pcm[2*i:]))
	}
	return s
}

// OpusHead: "OpusHead" · 1 · 2채널 · pre-skip 120 · 48000 · 이득 0 · 배치 0 (19B, RFC 7845). 앱은 10~11번 바이트로 csd-1 을 만든다.
func TestOpusHeadBytes(t *testing.T) {
	e := newOpus(t)
	if got := hex.EncodeToString(e.Config()); got != "4f707573486561640102"+"7800"+"80bb0000"+"0000"+"00" {
		t.Fatalf("OpusHead %s", got)
	}
	if !strings.HasPrefix(e.Lib(), "libopus 1.") {
		t.Fatalf("lib %q", e.Lib())
	}
}

// 21.33ms(1024 샘플) raw 를 10ms(480) 프레임으로 다시 자른다: 프레임 수 = ⌊들어온 샘플 / 480⌋, pts 는 raw pts 에서 샘플 수로
// 이어 센다(프레임마다 정확히 10000µs). 1초 끊김 뒤에는 새 기준으로 다시 세고 옛 조각은 버린다.
func TestOpusRechunkAndPts(t *testing.T) {
	e := newOpus(t)
	pcm := testutil.GameLikePCM(100 * 1024)
	const base = 7_000_000
	var frames []Frame
	for i := 0; i < 100; i++ {
		fs, err := e.Encode(base+uint64(i)*1024*1_000_000/SampleRate, pcm[i*4096:(i+1)*4096])
		if err != nil {
			t.Fatal(err)
		}
		// 패킷마다 2 또는 3 프레임(1024 = 2×480 + 64, 남은 것이 쌓이면 3).
		if len(fs) < 2 || len(fs) > 3 {
			t.Fatalf("packet %d gave %d frames", i, len(fs))
		}
		frames = append(frames, fs...)
	}
	if len(frames) != 100*1024/OpusFrame {
		t.Fatalf("%d frames want %d", len(frames), 100*1024/OpusFrame)
	}
	for k, f := range frames {
		if f.Pts != base+uint64(k)*10_000 {
			t.Fatalf("frame %d pts %d", k, f.Pts)
		}
	}
	// 끊김: 남은 조각(100·1024 − 213·480 = 160 샘플)은 버리고, 새 raw pts 부터.
	fs, err := e.Encode(base+5_000_000, pcm[:4096])
	if err != nil {
		t.Fatal(err)
	}
	if len(fs) != 2 || fs[0].Pts != base+5_000_000 || fs[1].Pts != base+5_010_000 {
		t.Fatalf("after gap %d frames pts %v", len(fs), fs)
	}
}

// 부호화 → libopus 디코더: 샘플 수가 맞고, pre-skip(120) 만큼 늦게 나오며(그만큼 버리면 입력과 줄이 맞는다), 음악 성분의 SNR 이 넉넉하다.
func TestOpusRoundTrip(t *testing.T) {
	e := newOpus(t)
	// 줄 맞춤·SNR 은 잡음 없는 음(앱 소리 흉내의 배경 음악 성분)으로 본다. 잡음은 지각 부호화라 파형이 같지 않다.
	const n = 96000 // 2초
	pcm := make([]byte, n*frameBytes)
	for i := 0; i < n; i++ {
		ts := float64(i) / SampleRate
		v := 0.25*math.Sin(2*math.Pi*220*ts) + 0.12*math.Sin(2*math.Pi*660*ts+0.5) + 0.05*math.Sin(2*math.Pi*3100*ts)
		binary.LittleEndian.PutUint16(pcm[i*4:], uint16(int16(v*32767)))
		binary.LittleEndian.PutUint16(pcm[i*4+2:], uint16(int16(0.8*v*32767)))
	}
	frames := encodeAll(t, e, pcm, 0, 1024)
	dec, err := opus.NewDecoder(SampleRate, Channels)
	if err != nil {
		t.Fatal(err)
	}
	var out []int16
	buf := make([]int16, 5760*Channels)
	var bytesOut int
	for _, f := range frames {
		k, err := dec.Decode(f.Data, buf)
		if err != nil {
			t.Fatal(err)
		}
		if k != OpusFrame {
			t.Fatalf("decoded %d samples per frame", k)
		}
		out = append(out, buf[:k*Channels]...)
		bytesOut += len(f.Data)
	}
	if len(out)/Channels != len(frames)*OpusFrame || len(frames) != n/OpusFrame {
		t.Fatalf("decoded %d samples from %d frames", len(out)/Channels, len(frames))
	}
	in := toInt16(pcm)
	// 가장 잘 맞는 늦음을 찾는다: OpusHead 의 pre-skip 과 같아야 한다.
	snrAt := func(lag int) float64 {
		var sig, noise float64
		for i := 9600; i+lag < len(out)/Channels && i < len(in)/Channels; i++ { // 앞 0.2초는 뺀다
			for c := 0; c < Channels; c++ {
				x := float64(in[i*Channels+c])
				y := float64(out[(i+lag)*Channels+c])
				sig += x * x
				noise += (x - y) * (x - y)
			}
		}
		return 10 * math.Log10(sig/noise)
	}
	best, bestSNR := 0, math.Inf(-1)
	for lag := 0; lag <= 400; lag++ {
		if s := snrAt(lag); s > bestSNR {
			best, bestSNR = lag, s
		}
	}
	if best != OpusPreSkip {
		t.Fatalf("decoded audio lags %d samples, OpusHead pre-skip says %d", best, OpusPreSkip)
	}
	if bestSNR < 20 {
		t.Fatalf("SNR %.1f dB", bestSNR)
	}
	kbps := float64(bytesOut) * 8 / 2.0 / 1000
	if kbps < 100 || kbps > 160 {
		t.Fatalf("%.0f kbps, want about %d", kbps, OpusKbps)
	}
	t.Logf("tones: lag=%d SNR=%.1fdB %.0fkbps", best, bestSNR, kbps)
}

// BenchmarkOpusBlock: raw 패킷(1024 샘플) 하나 = 10ms 프레임 2~3개를 부호화하는 시간.
func BenchmarkOpusBlock(b *testing.B) {
	e, err := NewOpus()
	if err != nil {
		b.Fatal(err)
	}
	defer e.Close()
	benchBlocks(b, e)
}

// 부호기가 정한 complexity 로 만들어진다(CPU 줄이기).
func TestOpusComplexitySet(t *testing.T) {
	e, err := NewOpus()
	if err != nil {
		t.Fatal(err)
	}
	defer e.Close()
	if c, err := e.(*opusEnc).enc.Complexity(); err != nil || c != OpusComplexity {
		t.Fatalf("complexity %d %v, want %d", c, err, OpusComplexity)
	}
}
