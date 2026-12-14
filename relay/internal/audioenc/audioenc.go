// Package audioenc 는 공유 서버의 raw PCM(48kHz 스테레오 s16le, 패킷마다 1024 샘플 = 21.33ms)을 시청자가 고른 꼴로 바꾼다
// (protocol/PROTOCOL.md "공유 서버·attach" 소리). FLAC 은 xiph libFLAC, Opus 는 xiph libopus(hraban/opus)를 cgo 로 쓴다.
//
// 부호기 하나는 스트림 하나다(한 고루틴에서만 부른다). 나오는 패킷의 꼴은 scrcpy 서버가 내는 것과 같다:
// 첫 설정 패킷(Config, scrcpy 머리 config 비트) 다음에 프레임마다 패킷 하나. pts 는 들어온 raw 패킷의 pts 에서
// 샘플 수로 이어 센다(clock).
//
// cgo 가 꺼졌거나 `noaudioenc` 태그로 빌드하면 NewFlac·NewOpus 가 ErrUnavailable 을 돌려준다(Hub 는 raw 로 보낸다).
package audioenc

import (
	"errors"
	"log"
)

const (
	SampleRate = 48000
	Channels   = 2
	frameBytes = 4 // 샘플 하나(두 채널 × s16)

	// FLAC: 블록 = 공유 서버의 raw 패킷 하나(1024 샘플). 압축 단계는 가장 빠른 0(비율보다 CPU·지연).
	FlacBlock = 1024
	FlacLevel = 0

	// Opus: 10ms 프레임, RESTRICTED_LOWDELAY(CELT 만), 128kbps.
	OpusFrame   = 480
	OpusKbps    = 128
	OpusPreSkip = 120 // RESTRICTED_LOWDELAY 의 lookahead(Fs/400 = 2.5ms). OpusHead 10~11번 바이트
	// OPUS_SET_COMPLEXITY(기본 10 → 5): 운영 enc_opus_cpu_pct 6.37%(블록당 1.28ms)를 줄인다. 맥 arm64 측정(TestOpusComplexitySweep)
	// 블록당 200 → 150µs(−25%), 파형 SNR 같음. 5 는 CELT 피치 프리필터를 두는 가장 낮은 단계다(4 는 −47% 지만 그것을 끈다).
	// 규약이 아니라 부호기 안의 값이라 constants.json 에 두지 않는다.
	OpusComplexity = 5

	// raw pts 가 샘플 수로 센 pts 와 이만큼 넘게 어긋나면(소리가 끊겼다 이어짐·서버를 다시 띄움) 새 기준으로 다시 센다.
	resyncUs = 50_000
)

// ErrUnavailable 은 이 빌드에 부호기가 없을 때(cgo 꺼짐·noaudioenc).
var ErrUnavailable = errors.New("audio encoder not in this build (cgo off or noaudioenc)")

// Frame 은 부호화한 프레임 하나: pts(µs)와 데이터.
type Frame struct {
	Pts  uint64
	Data []byte
}

// Encoder 는 raw PCM 스트림 하나를 부호화한다. 한 고루틴에서만 부른다.
type Encoder interface {
	// Config 는 첫 설정 패킷의 데이터(FLAC: fLaC+STREAMINFO 42B, Opus: OpusHead 19B). 스트림 내내 같다.
	Config() []byte
	// Encode 는 raw 패킷 하나(pts µs, s16le 스테레오)를 넣고 다 찬 프레임들을 돌려준다.
	Encode(pts uint64, pcm []byte) ([]Frame, error)
	// Resync 는 다음 Encode 의 pts 를 새 기준으로 삼게 한다(공유 서버를 다시 띄움). 남은 조각은 버린다(Opus).
	Resync()
	// Close 는 부호기를 놓는다.
	Close()
	// Lib 은 로그용 라이브러리 이름·판.
	Lib() string
}

// clock 은 부호기 입력 샘플 번호 → pts(µs). raw 패킷이 올 때마다 in 을 부른다.
type clock struct {
	ok      bool
	basePts int64 // baseIdx 번 샘플의 pts
	baseIdx int64
	next    int64 // 다음 입력 샘플 번호
	resyncs int   // 처음이 아닌 기준 다시 잡기 수(웹에서 본 소리 pts 뜀의 원천을 가르려고 남긴다)
}

// resyncLog 는 처음 5번, 그 뒤 100번마다 남긴다(원천이 망가져 패킷마다 어긋나도 로그가 넘치지 않게).
func resyncLog(n int) bool { return n <= 5 || n%100 == 0 }

// in 은 [pts] 에 시작하는 [n] 샘플을 센다. 기준을 새로 잡았으면 true.
func (c *clock) in(pts int64, n int) bool {
	re := false
	if d := pts - c.at(c.next); !c.ok || d > resyncUs || d < -resyncUs {
		if c.ok {
			c.resyncs++
			if resyncLog(c.resyncs) {
				log.Printf("audio_enc resync gap_ms=%d at_ms=%d n=%d", d/1000, c.next*1000/SampleRate, c.resyncs)
			}
		}
		c.ok, c.basePts, c.baseIdx, re = true, pts, c.next, true
	}
	c.next += int64(n)
	return re
}

// at 은 [idx] 번 샘플의 pts(µs). 0 보다 작으면 0.
func (c *clock) at(idx int64) int64 {
	p := c.basePts + (idx-c.baseIdx)*1_000_000/SampleRate
	if p < 0 {
		return 0
	}
	return p
}

// pcmJoin 은 지난번 남은 바이트(샘플 경계 앞)와 이번 바이트를 이어 샘플 단위로 자른다.
type pcmJoin struct{ rest []byte }

func (j *pcmJoin) join(b []byte) []byte {
	if len(j.rest) > 0 {
		b = append(append([]byte(nil), j.rest...), b...)
		j.rest = j.rest[:0]
	}
	if r := len(b) % frameBytes; r != 0 {
		j.rest = append(j.rest, b[len(b)-r:]...)
		b = b[:len(b)-r]
	}
	return b
}
