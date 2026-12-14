package relay

// 미디어 길의 이음매. attach 시청자의 미디어 = Hub 대기열(Viewer) → 보내기 고루틴(pumpVideo·pumpAudio) → 미디어 길 하나.
// 미디어 길은 mediaPath: tcp-relay(media_tcp.go)·UDP(media_udp.go). 웹 미디어 길(`/ws/media`, 채널 u8 + scrcpy 머리 + 데이터)은
// 같은 꼴로 옆에 더한다(session.mediaPath 에서 고른다).

import (
	"errors"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
)

// videoSender 는 받는 쪽 하나로 영상 패킷을 보낸다(세션 메타·설정·키프레임 순서 그대로).
type videoSender interface {
	send(proto.Packet) error
}

// audioSender 는 받는 쪽 하나로 소리를 보낸다: 먼저 코덱(소리 스트림의 첫 u32), 그 뒤 패킷.
// 받는 쪽이 코덱을 바꿀 수 없으면 codec 이 errAudioCodecChanged 를 돌려준다(세션을 ERR audio_codec_changed 로 닫는다).
type audioSender interface {
	codec(uint32) error
	send(proto.Packet) error
}

// mediaPath 는 세션의 미디어 길 하나. open* 은 받는 쪽이 붙기를 기다린 뒤(ATTACH·U_HELLO) 보내는 쪽을 준다.
// name 은 보내기 고루틴 이름의 끝(video_<name>·audio_<name>, 끝 줄 reason 에 나온다).
type mediaPath interface {
	name() string
	openVideo() (videoSender, error)
	openAudio() (audioSender, error)
}

// mediaPath 는 HELLO 가 고른 미디어 길. UDP 면 보내기 준비도 한다.
func (ss *session) mediaPath() mediaPath {
	if ss.wm != nil {
		return wsMediaPath{ss}
	}
	if ss.mode == "udp" {
		ss.startUDP()
		return udpPath{ss}
	}
	return tcpRelayPath{ss}
}

// errAudioCodecChanged: 다시 띄운 공유 서버가 다른 소리 코덱을 보냈는데 받는 쪽이 바꿀 수 없다(tcp-relay 바이트 흐름).
var errAudioCodecChanged = errors.New("audio_codec_changed")

// pumpVideo 는 시청자 영상 대기열을 꺼내 보낸다. 세션이 닫히면 nil.
func (ss *session) pumpVideo(out videoSender) error {
	for {
		it, ok := ss.viewer.NextVideo(ss.closed)
		if !ok {
			return nil
		}
		p := it.Packet()
		if it.Prefilled() {
			// 기억한 패킷의 At 은 서버에서 온 때(세션 메타면 서버 시작 때)다. 늦게 붙은 시청자의 첫 STATS 가
			// relay_age_max_ms=104240 을 내던 것: 나이 셈에서 뺀다.
			p.At = time.Time{}
		}
		if err := out.send(p); err != nil {
			return err
		}
	}
}

// pumpAudio 는 시청자 소리 대기열을 꺼내 보낸다(코덱 칸은 codec, 그 밖은 send).
func (ss *session) pumpAudio(out audioSender) error {
	for {
		it, ok := ss.viewer.NextAudio(ss.closed)
		if !ok {
			return nil
		}
		var err error
		if c, isCodec := it.Codec(); isCodec {
			err = out.codec(c)
		} else {
			err = out.send(it.Packet())
		}
		if err != nil {
			if errors.Is(err, errAudioCodecChanged) {
				ss.fail("audio_codec_changed")
				return nil
			}
			return err
		}
	}
}
