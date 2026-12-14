package proto

import "fmt"

// ServerParams 는 공유 서버 설정(영상만). 허용 목록 밖의 값은 명령을 만들지 않는다(Validate).
// 소리는 설정이 아니다: 공유 서버는 늘 raw 로 잡고, 시청자마다 받을 꼴은 Hub 가 정한다.
// 허용 목록은 protocol/constants.json 의 shared.MAX_FPS·MAX_SIZE 와 같다.
type ServerParams struct {
	MaxFps  int // 30 · 60
	MaxSize int // 0(원래 크기) · 1280 · 960
}

func (p ServerParams) Validate() error {
	if p.MaxFps != 30 && p.MaxFps != 60 {
		return fmt.Errorf("bad max_fps %d", p.MaxFps)
	}
	if p.MaxSize != 0 && p.MaxSize != 1280 && p.MaxSize != 960 {
		return fmt.Errorf("bad max_size %d", p.MaxSize)
	}
	return nil
}

func (p ServerParams) String() string {
	return fmt.Sprintf("fps=%d max_size=%d", p.MaxFps, p.MaxSize)
}
