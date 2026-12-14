//go:build cgo && !noaudioenc

package audioenc

import (
	"math"
	"os"
	"testing"
	"time"

	"github.com/hraban/opus"
	"github.com/tunameatball/scrcpy-relay/relay/internal/testutil"
)

// TestOpusComplexitySweep 는 OPUS_SET_COMPLEXITY 를 고르려는 측정이다(OPUS_SWEEP=1 일 때만, 운영 enc_opus_cpu_pct 6.37% 에서 시작).
// complexity 마다 raw 블록(1024 샘플)당 부호화 시간과, 디코드해 pre-skip 만큼 맞춘 SNR 을 찍는다.
// 소리는 GameLikePCM(48kHz 전대역)과, 많은 앱처럼 24kHz 로 나와 48kHz 로 리샘플한 것(12kHz 위가 없다)을 흉내 낸 것 두 가지.
func TestOpusComplexitySweep(t *testing.T) {
	if os.Getenv("OPUS_SWEEP") == "" {
		t.Skip("OPUS_SWEEP=1 일 때만")
	}
	const blocks = 469 // 10초
	full := toInt16(testutil.GameLikePCM(blocks * 1024))
	// 24kHz 흉내: 두 샘플 평균으로 낮춘 뒤 선형 보간으로 되돌린다(12kHz 위를 거의 없앤다).
	half := make([]int16, len(full))
	for i := 0; i+3 < len(full)/Channels; i += 2 {
		for c := 0; c < Channels; c++ {
			a := (int32(full[i*Channels+c]) + int32(full[(i+1)*Channels+c])) / 2
			b := (int32(full[(i+2)*Channels+c]) + int32(full[(i+3)*Channels+c])) / 2
			half[i*Channels+c] = int16(a)
			half[(i+1)*Channels+c] = int16((a + b) / 2)
		}
	}
	for _, src := range []struct {
		name string
		pcm  []int16
	}{{"full48k", full}, {"up24k", half}} {
		for _, cx := range []int{10, 8, 6, 5, 4, 3, 2, 0} {
			enc, err := opus.NewEncoder(SampleRate, Channels, opus.AppRestrictedLowdelay)
			if err != nil {
				t.Fatal(err)
			}
			_ = enc.SetBitrate(OpusKbps * 1000)
			if err := enc.SetComplexity(cx); err != nil {
				t.Fatal(err)
			}
			dec, _ := opus.NewDecoder(SampleRate, Channels)
			pkt := make([]byte, 4000)
			buf := make([]int16, 5760*Channels)
			var out []int16
			var bytesOut int
			const reps = 3
			var spent time.Duration
			for r := 0; r < reps; r++ {
				for off := 0; off+OpusFrame*Channels <= len(src.pcm); off += OpusFrame * Channels {
					t0 := time.Now()
					k, err := enc.Encode(src.pcm[off:off+OpusFrame*Channels], pkt)
					spent += time.Since(t0)
					if err != nil {
						t.Fatal(err)
					}
					if r == 0 {
						bytesOut += k
						n, _ := dec.Decode(pkt[:k], buf)
						out = append(out, buf[:n*Channels]...)
					}
				}
			}
			var sig, noise float64
			for i := 9600; i+OpusPreSkip < len(out)/Channels && i < len(src.pcm)/Channels; i++ {
				for c := 0; c < Channels; c++ {
					x, y := float64(src.pcm[i*Channels+c]), float64(out[(i+OpusPreSkip)*Channels+c])
					sig += x * x
					noise += (x - y) * (x - y)
				}
			}
			perBlock := spent.Seconds() / reps / blocks
			t.Logf("%s complexity=%2d block_us=%6.1f cpu_pct=%5.2f SNR=%5.1fdB kbps=%.0f",
				src.name, cx, perBlock*1e6, perBlock/(1024.0/SampleRate)*100, 10*math.Log10(sig/noise), float64(bytesOut)*8/10/1000)
		}
	}
}
