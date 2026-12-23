package proto

import "encoding/binary"

// 0.3.0 의 설정 꼬리(PROTOCOL.md "Settings tail", protocol/constants.json settings). 앱은 HELLO bit7, 웹은 bitrateKbps 칸이 "이 꼬리를 안다" 는
// 표시고, 그런 시청자에게만 OK 에 답 꼬리를 붙인다. 없으면 답은 0.2.1 과 바이트까지 같다. 예약 칸은 0 으로 보내고 받는 쪽은 무시한다.
const (
	helloFlagSettings = 1 << 7 // 16바이트 뒤에 8바이트: bitrate_kbps u32 · 예약 u8 · codecs u8 · codec_pref u8 · caps u8
	helloSettingsLen  = 24
	capOwnIfAlone     = 1 << 4 // caps bit4: 실은 설정을 혼자일 때만 적용한다. 나머지는 예약

	// attach OK features. 꼬리는 비트 번호 차례다. bit2·bit4·bit6·bit7 은 예약(보내지 않는다).
	OKFeatureBitRate = 1 << 1 // bitrate_kbps u32 · cap_supported u8 · 이름 길이 u8 · 인코더 이름
	OKFeatureCodec   = 1 << 3 // codec_pref u8 · avail u8 · why u8
	OKFeaturePick    = 1 << 5 // pick u8

	DefaultBitRateKbps = 8000 // scrcpy 의 기본
	MinBitRateKbps     = 2000
	// MaxBitRateKbps: UDP 는 패리티와 머리로 영상의 약 1.27배를 보낸다. 25Mbps 면 약 32Mbps 로, 보내기 속도의 기본값(PACE_MBPS 40) 안이다.
	MaxBitRateKbps = 25000

	// 영상 코덱 비트(HELLO codecs, OK avail). 시청자는 H.264 를 늘 받아야 한다: 그래야 누가 붙어도 함께 볼 수 있다.
	CodecBitH264 = 1 << 0
	CodecBitH265 = 1 << 1

	// 코덱 바람. 모르는 값은 자동.
	CodecPrefAuto = 0
	CodecPrefH264 = 1
	CodecPrefH265 = 2

	// 지금 코덱을 고른 까닭(OK why).
	CodecWhyAuto     = 0
	CodecWhyUser     = 1
	CodecWhyFallback = 2 // 바란 것(자동이면 더 나은 것)을 쓸 수 없다

	// 누구의 설정을 썼나(OK pick). 받는 쪽은 모르는 값을 follow 로 본다.
	PickOwn          = 0 // 실은 값을 썼다(서버를 띄웠거나 혼자)
	PickFollow       = 1 // 다른 기기가 보고 있어 그 값을 따랐다
	PickRecentChange = 2 // 혼자지만 막 바뀐 값을 따랐다(hub 의 changeGuard)
	PickApply        = 3 // 사용자가 바꿨다
)

// HelloSettings 는 HELLO 의 설정 꼬리(웹은 같은 뜻의 JSON 칸).
type HelloSettings struct {
	BitRateKbps uint32 // 0 은 중계기 기본값
	Codecs      uint8
	CodecPref   uint8
	OwnIfAlone  bool
}

func (s HelloSettings) append(b []byte) []byte {
	var caps byte
	if s.OwnIfAlone {
		caps |= capOwnIfAlone
	}
	return append(binary.BigEndian.AppendUint32(b, s.BitRateKbps), 0, s.Codecs, s.CodecPref, caps)
}

// decodeHelloSettings 는 HELLO 16바이트 뒤 8바이트([b] 는 그 자리부터). 모자라면 nil.
func decodeHelloSettings(b []byte) *HelloSettings {
	if len(b) < helloSettingsLen-16 {
		return nil
	}
	return &HelloSettings{BitRateKbps: binary.BigEndian.Uint32(b), Codecs: b[5], CodecPref: b[6], OwnIfAlone: b[7]&capOwnIfAlone != 0}
}

// OKSettings 는 attach OK·W_OK 의 답 꼬리: 떠 있는 서버의 값.
type OKSettings struct {
	BitRateKbps  uint32
	CapSupported bool   // 비트레이트를 지키는 인코더로 본다
	Encoder      string // 명령에 넣은 이름, 비면 기기의 기본(보이기·로그용)
	CodecPref    uint8
	CodecAvail   uint8
	CodecWhy     uint8
	HasPick      bool // 혼자면 적용을 말한 시청자에게만
	Pick         uint8
}

// Features 는 이 꼬리가 켜는 features 비트.
func (s *OKSettings) Features() uint8 {
	if s == nil {
		return 0
	}
	f := uint8(OKFeatureBitRate | OKFeatureCodec)
	if s.HasPick {
		f |= OKFeaturePick
	}
	return f
}

func (s *OKSettings) append(b []byte) []byte {
	b = binary.BigEndian.AppendUint32(b, s.BitRateKbps)
	var c byte
	if s.CapSupported {
		c = 1
	}
	name := s.Encoder[:min(len(s.Encoder), 255)]
	b = append(append(b, c, byte(len(name))), name...)
	b = append(b, s.CodecPref, s.CodecAvail, s.CodecWhy)
	if s.HasPick {
		b = append(b, s.Pick)
	}
	return b
}

// PickName 은 pick 의 이름(로그, W_OK pick).
func PickName(p uint8) string {
	switch p {
	case PickOwn:
		return "own"
	case PickRecentChange:
		return "recent_change"
	case PickApply:
		return "apply"
	}
	return "follow"
}

// CodecPrefName 은 코덱 바람의 로그 이름.
func CodecPrefName(p uint8) string {
	switch p {
	case CodecPrefH264:
		return "h264"
	case CodecPrefH265:
		return "h265"
	}
	return "auto"
}
