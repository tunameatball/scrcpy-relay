package proto

import "fmt"

// ServerParams 는 공유 서버 설정(영상만). 허용 목록 밖의 값은 명령을 만들지 않는다(Validate).
// 소리는 설정이 아니다: 공유 서버는 늘 raw 로 잡고, 시청자마다 받을 꼴은 Hub 가 정한다.
// 허용 목록은 protocol/constants.json 의 shared.MAX_FPS·MAX_SIZE, 비트레이트 범위는 settings 와 같다.
type ServerParams struct {
	MaxFps  int // 30 · 60
	MaxSize int // 0(원래 크기) · 1280 · 960
	// BitRateKbps: 0 은 "말하지 않았다"(0.2.x 시청자). 그때는 CodecPref 도 말하지 않은 것이라 Hub 가 둘을 지금 값이나 기본값으로 채운다.
	BitRateKbps int
	CodecPref   uint8 // CodecPref*
}

func (p ServerParams) Validate() error {
	if p.MaxFps != 30 && p.MaxFps != 60 {
		return fmt.Errorf("bad max_fps %d", p.MaxFps)
	}
	if p.MaxSize != 0 && p.MaxSize != 1280 && p.MaxSize != 960 {
		return fmt.Errorf("bad max_size %d", p.MaxSize)
	}
	if p.BitRateKbps != 0 && (p.BitRateKbps < MinBitRateKbps || p.BitRateKbps > MaxBitRateKbps) {
		return fmt.Errorf("bad bitrate_kbps %d", p.BitRateKbps)
	}
	if p.CodecPref > CodecPrefH265 {
		return fmt.Errorf("bad codec_pref %d", p.CodecPref)
	}
	return nil
}

func (p ServerParams) String() string {
	s := fmt.Sprintf("fps=%d max_size=%d", p.MaxFps, p.MaxSize)
	if p.BitRateKbps != 0 {
		s += fmt.Sprintf(" bitrate_kbps=%d codec_pref=%s", p.BitRateKbps, CodecPrefName(p.CodecPref))
	}
	return s
}
