//go:build cgo && !noaudioenc

package audioenc

import (
	"encoding/binary"
	"fmt"

	"github.com/hraban/opus"
)

// opusEnc: libopus(hraban/opus). raw 21.33ms(1024 샘플)를 10ms(480 샘플) 프레임으로 다시 자른다: 남은 샘플(< 480)은
// 다음 raw 패킷과 이어 쓴다. 프레임 pts 는 그 첫 샘플의 pts(raw pts 에서 샘플 수로 이어 센다).
type opusEnc struct {
	enc  *opus.Encoder
	clk  clock
	pj   pcmJoin
	buf  []int16 // 아직 프레임이 못 된 샘플(채널 섞음)
	idx  int64   // buf[0] 의 입력 샘플 번호
	out  []byte
	conf []byte
}

// NewOpus 는 Opus 부호기를 만든다(48kHz 스테레오, RESTRICTED_LOWDELAY, 128kbps, complexity [OpusComplexity]).
func NewOpus() (Encoder, error) {
	enc, err := opus.NewEncoder(SampleRate, Channels, opus.AppRestrictedLowdelay)
	if err != nil {
		return nil, fmt.Errorf("opus init: %w", err)
	}
	if err := enc.SetBitrate(OpusKbps * 1000); err != nil {
		return nil, fmt.Errorf("opus bitrate: %w", err)
	}
	if err := enc.SetComplexity(OpusComplexity); err != nil {
		return nil, fmt.Errorf("opus complexity: %w", err)
	}
	return &opusEnc{enc: enc, out: make([]byte, 4000), buf: make([]int16, 0, 4*OpusFrame*Channels), conf: OpusHead()}, nil
}

// OpusHead 는 Opus 설정 패킷(RFC 7845 §5.1, 19B): "OpusHead" · 판 1 · 채널 2 · pre-skip u16 LE · 원래 표본율 u32 LE ·
// 이득 0 · 채널 배치 0. scrcpy 가 Android 부호기 출력에서 떼어 보내는 것과 같은 꼴이다.
func OpusHead() []byte {
	b := make([]byte, 19)
	copy(b, "OpusHead")
	b[8], b[9] = 1, Channels
	binary.LittleEndian.PutUint16(b[10:], OpusPreSkip)
	binary.LittleEndian.PutUint32(b[12:], SampleRate)
	return b
}

func (e *opusEnc) Config() []byte { return e.conf }
func (e *opusEnc) Lib() string    { return opus.Version() }
func (e *opusEnc) Close()         {}

func (e *opusEnc) Resync() {
	e.clk.ok = false
}

func (e *opusEnc) Encode(pts uint64, pcm []byte) ([]Frame, error) {
	pcm = e.pj.join(pcm)
	n := len(pcm) / frameBytes
	if n == 0 {
		return nil, nil
	}
	if e.clk.in(int64(pts), n) {
		// 새 기준(처음·끊김·서버 다시 띄움): 옛 조각(< 10ms)은 버린다. 다른 때의 소리와 한 프레임에 섞지 않게.
		e.buf = e.buf[:0]
		e.idx = e.clk.next - int64(n)
	}
	for i := 0; i < n*Channels; i++ {
		e.buf = append(e.buf, int16(binary.LittleEndian.Uint16(pcm[2*i:])))
	}
	var out []Frame
	const step = OpusFrame * Channels
	consumed := 0
	for len(e.buf)-consumed >= step {
		k, err := e.enc.Encode(e.buf[consumed:consumed+step], e.out)
		if err != nil {
			return out, fmt.Errorf("opus encode: %w", err)
		}
		out = append(out, Frame{Pts: uint64(e.clk.at(e.idx)), Data: append([]byte(nil), e.out[:k]...)})
		consumed += step
		e.idx += OpusFrame
	}
	e.buf = append(e.buf[:0], e.buf[consumed:]...)
	return out, nil
}
