// Package proto 는 protocol/PROTOCOL.md 의 바이트 꼴과 상수다. 시험 벡터(protocol/vectors.json)가 이 함수들의 출력을 앱 시험과 맞추고,
// 상수는 protocol/constants.json 과 같다(constants_test.go). 다른 패키지에 기대지 않는다.
package proto

import (
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"sync"

	"github.com/klauspost/reedsolomon"
)

// 규약 상수: TCP 틀 종류, UDP 패킷 종류·플래그, 크기, 코덱 id, HELLO 플래그, 웹, scrcpy 머리 비트.
const (
	TypeHello    = 0x01
	TypeOK       = 0x02
	TypeErr      = 0x03
	TypeAttach   = 0x04
	TypeHealth   = 0x05
	TypeHealthOK = 0x06
	TypeCtrl     = 0x10
	TypePing     = 0x11
	TypePong     = 0x12
	TypeStats    = 0x13
	// Redroid 화면 키보드(AOSP LatinIME) 켜기·끄기: 시청자 → IME_SET(1바이트), 중계기 → IME_STATE(한 줄).
	TypeImeSet   = 0x16
	TypeImeState = 0x17
	// Redroid 전용 입력기(RemoteIme): 시청자 → IME_EDIT(편집 op), 중계기 → IME_INFO(한 줄 k=v: ime=up|down …).
	TypeImeEdit = 0x1D
	TypeImeInfo = 0x1E
	// 다시 맞추기: 시청자 → RESYNC(payload why u8). 답 틀은 없다(따라잡기는 영상으로 온다).
	TypeResync = 0x1F

	// 로그 올리기: 한 연결에 요청·답 여러 번.
	TypeLogStat   = 0x18
	TypeLogInfo   = 0x19
	TypeLogPut    = 0x1A
	TypeLogCommit = 0x1B
	TypeLogMark   = 0x1C

	UDPHello    = 0x20
	UDPVideo    = 0x21
	UDPAudio    = 0x22
	UDPNack     = 0x23
	UDPPing     = 0x24
	UDPPong     = 0x25
	UDPHelloAck = 0x26
	// 큰 소리 프레임(raw PCM, 그리고 1100B 넘는 flac·opus 프레임)의 조각.
	UDPAudioPiece = 0x27

	FlagKey    = 1 << 0
	FlagConfig = 1 << 1
	FlagResent = 1 << 2

	Version  = 1
	MaxFrame = 1 << 20

	VideoHeaderLen = 32
	AudioHeaderLen = 36
	PieceHeaderLen = 32

	// scrcpy 코덱 id(스트림 첫 u32). raw 면 AUDIO_PIECE 로 보낸다. flac·opus 는 중계기가 raw 를 바꿔 낼 때.
	CodecH264     = 0x68323634
	CodecH265     = 0x68323635
	CodecAAC      = 0x00616163
	CodecRaw      = 0x00726177
	CodecFlac     = 0x666c6163
	CodecOpus     = 0x6f707573
	DefaultPort   = 27200
	SharedPrefix  = 0x7fff // 공유 서버 scid 의 위 16비트(앱 접두는 이 값을 쓰지 않는다)
	MaxShard      = 1200
	MaxDataShards = 200
	// UDPAudioMax: flac·opus 프레임이 이 크기 이하면 UDP AUDIO 하나로, 넘으면 AUDIO_PIECE 로 보낸다(raw 는 늘 AUDIO_PIECE).
	UDPAudioMax = 1100

	helloFlagAudio  = 1 << 0
	helloFlagUDP    = 1 << 1
	helloFlagAttach = 1 << 2 // 공유 서버에 붙는다(payload 끝 4바이트 설정)
	helloFlagApply  = 1 << 3 // attach 설정을 공유 서버에 적용(다르면 다시 띄운다)
	helloFlagIme    = 1 << 4 // IME_STATE 를 받는다. 이 비트가 없으면 보내지 않는다
	helloFlagRemote = 1 << 5 // 원격 입력기 길(IME_INFO 받기, IME_EDIT 보내기)
	helloFlagResync = 1 << 6 // 따라잡기 그리기 규칙을 지킨다(중계기가 대기열 넘침 때 스스로 다시 맞춘다)

	// attach OK features(viewers 뒤 u8): bit0 = RESYNC 를 받는다.
	OKFeatureResync = 1 << 0

	// RESYNC why. 0·그 밖은 other.
	ResyncWhyOther    = 0
	ResyncWhyUDPLoss  = 1
	ResyncWhyDecoder  = 2
	ResyncWhyReattach = 3

	// HELLO attach audioCodec(시청자마다 받을 소리 꼴). 공유 서버는 늘 raw 로 잡는다.
	// 0 도 raw 로 본다. flac·opus 는 Hub 부호기가 만든다. 부호기를 못 만들면 raw(OK 의 audioCodec 이 실제로 받는 꼴).
	AudioCodecRaw  = 1
	AudioCodecFlac = 2
	AudioCodecOpus = 3

	// 웹(protocol/PROTOCOL.md "Web"): 조작 WS 의 JSON 틀·로그·알림, 미디어 WS 의 ATTACH stream 과 채널.
	TypeWHello        = 0x07
	TypeWOK           = 0x08
	TypeWLog          = 0x14
	TypeEvent         = 0x15
	AttachWebMedia    = 2
	WebChanVideo      = 0
	WebChanAudio      = 1
	WebChanAudioCodec = 2

	// scrcpy 영상 패킷 머리(첫 8바이트)의 비트
	ScrcpySession = uint64(1) << 63
	ScrcpyConfig  = uint64(1) << 62
	ScrcpyKey     = uint64(1) << 61
)

// WriteFrame 은 TCP 틀 하나를 쓴다.
func WriteFrame(w io.Writer, typ byte, payload []byte) error {
	b := make([]byte, 5+len(payload))
	b[0] = typ
	binary.BigEndian.PutUint32(b[1:], uint32(len(payload)))
	copy(b[5:], payload)
	_, err := w.Write(b)
	return err
}

// ReadFrame 은 TCP 틀 하나를 읽는다.
func ReadFrame(r io.Reader) (byte, []byte, error) {
	var h [5]byte
	if _, err := io.ReadFull(r, h[:]); err != nil {
		return 0, nil, err
	}
	n := binary.BigEndian.Uint32(h[1:])
	if n > MaxFrame {
		return 0, nil, fmt.Errorf("frame too large: %d", n)
	}
	p := make([]byte, n)
	if _, err := io.ReadFull(r, p); err != nil {
		return 0, nil, err
	}
	return h[0], p, nil
}

// Hello: Attach 가 거짓이면 12바이트(중계기는 거절한다, attach_required). 참이면 flags bit2(Apply 면 bit3도)와 끝에 maxFps u8 · audioCodec u8 · maxSize u16.
type Hello struct {
	Scid   uint32
	Prefix uint16
	Audio  bool
	UDP    bool

	Attach     bool
	Apply      bool
	Ime        bool // bit4: IME_STATE 를 받는다(웹은 W_HELLO 에서 늘 참)
	RemoteIme  bool // bit5: IME_INFO 를 받고 IME_EDIT 를 보낸다. 웹은 늘 참
	Resync     bool // bit6: 따라잡기 그리기 규칙을 지킨다. 중계기는 이 시청자에게만 넘침 때 스스로 다시 맞춘다
	MaxFps     uint8
	AudioCodec uint8 // 시청자가 바라는 소리 꼴: 1 raw, 2 flac, 3 opus(0 은 raw 로 본다)
	MaxSize    uint16
	Settings   *HelloSettings // bit7(settings.go). nil 은 0.2.x 시청자
}

func (h Hello) Encode() []byte {
	n := 12
	if h.Attach {
		n = 16
	}
	b := make([]byte, n)
	copy(b, "SRLY")
	b[4] = Version
	binary.BigEndian.PutUint32(b[5:], h.Scid)
	binary.BigEndian.PutUint16(b[9:], h.Prefix)
	var f byte
	if h.Audio {
		f |= helloFlagAudio
	}
	if h.UDP {
		f |= helloFlagUDP
	}
	if h.Attach {
		f |= helloFlagAttach
		if h.Apply {
			f |= helloFlagApply
		}
		if h.Ime {
			f |= helloFlagIme
		}
		if h.RemoteIme {
			f |= helloFlagRemote
		}
		if h.Resync {
			f |= helloFlagResync
		}
		b[12] = h.MaxFps
		b[13] = h.AudioCodec
		binary.BigEndian.PutUint16(b[14:], h.MaxSize)
		if h.Settings != nil {
			f |= helloFlagSettings
			b = h.Settings.append(b)
		}
	}
	b[11] = f
	return b
}

func DecodeHello(b []byte) (Hello, error) {
	if len(b) < 12 || string(b[:4]) != "SRLY" {
		return Hello{}, errors.New("bad hello magic")
	}
	if b[4] != Version {
		return Hello{}, fmt.Errorf("protocol version %d not supported (want %d)", b[4], Version)
	}
	h := Hello{Scid: binary.BigEndian.Uint32(b[5:]), Prefix: binary.BigEndian.Uint16(b[9:]),
		Audio: b[11]&helloFlagAudio != 0, UDP: b[11]&helloFlagUDP != 0}
	if b[11]&helloFlagAttach != 0 {
		if len(b) < 16 {
			return Hello{}, errors.New("short attach hello")
		}
		h.Attach = true
		h.Apply = b[11]&helloFlagApply != 0
		h.Ime = b[11]&helloFlagIme != 0
		h.RemoteIme = b[11]&helloFlagRemote != 0
		h.Resync = b[11]&helloFlagResync != 0
		h.MaxFps = b[12]
		h.AudioCodec = b[13]
		h.MaxSize = binary.BigEndian.Uint16(b[14:])
		if b[11]&helloFlagSettings != 0 {
			if h.Settings = decodeHelloSettings(b[16:]); h.Settings == nil {
				return Hello{}, errors.New("short attach hello")
			}
		}
	}
	return h, nil
}

// Params 는 attach 설정 중 서버 설정(영상). 비트레이트 0 은 [defKbps] 로, 범위 밖은 범위 끝으로(거절하면 범위가 넓어진 나중 판의 앱이 아예 붙지
// 못한다. 쓴 값은 OK 로 알린다), 모르는 코덱 바람은 자동으로 바꾼다. fps·크기의 허용 목록 검사는 ServerParams.Validate.
func (h Hello) Params(defKbps int) ServerParams {
	p := ServerParams{MaxFps: int(h.MaxFps), MaxSize: int(h.MaxSize)}
	if s := h.Settings; s != nil {
		p.BitRateKbps = defKbps
		if s.BitRateKbps != 0 {
			p.BitRateKbps = int(min(max(s.BitRateKbps, MinBitRateKbps), MaxBitRateKbps))
		}
		if s.CodecPref <= CodecPrefH265 {
			p.CodecPref = s.CodecPref
		}
	}
	return p
}

// SettingsOK 는 설정 꼬리가 없거나, 있으면 H.264 를 받는지. 거짓이면 bad_settings.
func (h Hello) SettingsOK() bool { return h.Settings == nil || h.Settings.Codecs&CodecBitH264 != 0 }

func AudioCodecName(c uint8) string {
	switch c {
	case AudioCodecRaw:
		return "raw"
	case AudioCodecFlac:
		return "flac"
	case AudioCodecOpus:
		return "opus"
	}
	return "?"
}

// WantAudio 는 시청자가 바라는 소리 꼴(0 은 raw). 4 이상은 false(bad_settings).
func (h Hello) WantAudio() (uint8, bool) {
	switch h.AudioCodec {
	case 0, AudioCodecRaw:
		return AudioCodecRaw, true
	case AudioCodecFlac, AudioCodecOpus:
		return h.AudioCodec, true
	}
	return 0, false
}

type OK struct {
	Session, Token uint32
	UDPPort        uint16
	Name           string
	VideoCodec     uint32
}

func (o OK) Encode() []byte {
	b := make([]byte, 4+4+2+64+4)
	binary.BigEndian.PutUint32(b[0:], o.Session)
	binary.BigEndian.PutUint32(b[4:], o.Token)
	binary.BigEndian.PutUint16(b[8:], o.UDPPort)
	copy(b[10:74], o.Name)
	binary.BigEndian.PutUint32(b[74:], o.VideoCodec)
	return b
}

// AttachOK 는 attach HELLO 의 답: OK 꼴 뒤에 maxFps u8 · audioCodec u8 · maxSize u16 · viewers u8 (· features u8).
type AttachOK struct {
	OK
	MaxFps     uint8
	AudioCodec uint8
	MaxSize    uint16
	Viewers    uint8
	// Features: bit0 OKFeatureResync. 0 이면 붙이지 않는다(옛 꼴 83바이트 그대로, constants sizes.OK_ATTACH).
	// 옛 앱은 viewers 까지만 읽어 끝 바이트를 모른다.
	Features uint8
	Settings *OKSettings // HELLO bit7 시청자에게만(settings.go). 그 features 비트는 Encode 가 켠다
}

func (o AttachOK) Encode() []byte {
	b := o.OK.Encode()
	b = append(b, o.MaxFps, o.AudioCodec, byte(o.MaxSize>>8), byte(o.MaxSize), o.Viewers)
	if f := o.Features | o.Settings.Features(); f != 0 {
		b = append(b, f)
	}
	if o.Settings != nil {
		b = o.Settings.append(b)
	}
	return b
}

// ResyncWhyName 은 RESYNC why 바이트의 로그 이름(payload 가 비었으면 other).
func ResyncWhyName(p []byte) string {
	if len(p) > 0 {
		switch p[0] {
		case ResyncWhyUDPLoss:
			return "udp_loss"
		case ResyncWhyDecoder:
			return "decoder"
		case ResyncWhyReattach:
			return "reattach"
		}
	}
	return "other"
}

type Attach struct {
	Session, Token uint32
	Stream         byte
}

func (a Attach) Encode() []byte {
	b := make([]byte, 9)
	binary.BigEndian.PutUint32(b[0:], a.Session)
	binary.BigEndian.PutUint32(b[4:], a.Token)
	b[8] = a.Stream
	return b
}

func DecodeAttach(b []byte) (Attach, error) {
	if len(b) < 9 {
		return Attach{}, errors.New("short attach")
	}
	return Attach{Session: binary.BigEndian.Uint32(b), Token: binary.BigEndian.Uint32(b[4:]), Stream: b[8]}, nil
}

// VideoShard 는 UDP VIDEO 패킷 하나.
type VideoShard struct {
	Flags               uint16
	Session, Frame      uint32
	Block, Blocks       uint8
	Shard, Data, Parity uint8
	ShardSize           uint16
	FrameLen            uint32
	Head                uint64
	Payload             []byte
}

func (v VideoShard) Encode() []byte {
	b := make([]byte, VideoHeaderLen+len(v.Payload))
	b[0] = Version
	b[1] = UDPVideo
	binary.BigEndian.PutUint16(b[2:], v.Flags)
	binary.BigEndian.PutUint32(b[4:], v.Session)
	binary.BigEndian.PutUint32(b[8:], v.Frame)
	b[12] = v.Block
	b[13] = v.Blocks
	b[14] = v.Shard
	b[15] = v.Data
	b[16] = v.Parity
	binary.BigEndian.PutUint16(b[18:], v.ShardSize)
	binary.BigEndian.PutUint32(b[20:], v.FrameLen)
	binary.BigEndian.PutUint64(b[24:], v.Head)
	copy(b[VideoHeaderLen:], v.Payload)
	return b
}

// ParityFor 는 데이터 샤드 수에 대한 패리티 수(약 20%, 최소 1).
func ParityFor(data int) int {
	p := (data*2 + 9) / 10
	if p < 1 {
		p = 1
	}
	return p
}

// encoders 는 (data, parity) 마다 하나씩 만들어 둔다(만들 때 행렬 셈이 든다).
var (
	encoders   = map[[2]int]reedsolomon.Encoder{}
	encodersMu sync.Mutex
)

func encoderFor(data, parity int) (reedsolomon.Encoder, error) {
	encodersMu.Lock()
	defer encodersMu.Unlock()
	k := [2]int{data, parity}
	if e, ok := encoders[k]; ok {
		return e, nil
	}
	e, err := reedsolomon.New(data, parity)
	if err != nil {
		return nil, err
	}
	encoders[k] = e
	return e, nil
}

// ShardFrame 은 scrcpy 패킷(머리 head, 데이터 data) 하나를 VIDEO 샤드들로 자른다. 블록마다 데이터 샤드 뒤에 패리티.
// 세션 메타·길이 0 패킷은 샤드 없는 머리 하나(보내는 쪽이 3번 보낸다). frameLen 은 데이터 길이(세션 메타면 height).
func ShardFrame(session, frame uint32, head uint64, frameLen uint32, data []byte, flags uint16) ([]VideoShard, error) {
	return ShardFrameMax(session, frame, head, frameLen, data, flags, MaxShard)
}

// ShardFrameMax 는 ShardFrame 과 같되 샤드 크기 상한이 shardMax(웹 WebTransport: 데이터그램 상한 − 32).
// 블록 하나는 데이터 샤드 MaxDataShards 개까지라 블록 바이트도 shardMax × 200 이다. shardMax 는 1..MaxShard.
func ShardFrameMax(session, frame uint32, head uint64, frameLen uint32, data []byte, flags uint16, shardMax int) ([]VideoShard, error) {
	if shardMax <= 0 || shardMax > MaxShard {
		return nil, fmt.Errorf("bad shard max: %d", shardMax)
	}
	if len(data) == 0 {
		return []VideoShard{{Flags: flags, Session: session, Frame: frame, Blocks: 1, FrameLen: frameLen, Head: head}}, nil
	}
	blockBytes := shardMax * MaxDataShards
	blocks := (len(data) + blockBytes - 1) / blockBytes
	if blocks > 255 {
		return nil, fmt.Errorf("frame too large: %d", len(data))
	}
	var out []VideoShard
	for bi := 0; bi < blocks; bi++ {
		part := data[bi*blockBytes:]
		if len(part) > blockBytes {
			part = part[:blockBytes]
		}
		nData := (len(part) + shardMax - 1) / shardMax
		size := (len(part) + nData - 1) / nData
		nParity := ParityFor(nData)
		shards := make([][]byte, nData+nParity)
		for i := 0; i < nData; i++ {
			s := make([]byte, size)
			lo := i * size
			if lo < len(part) {
				copy(s, part[lo:])
			}
			shards[i] = s
		}
		for i := nData; i < nData+nParity; i++ {
			shards[i] = make([]byte, size)
		}
		enc, err := encoderFor(nData, nParity)
		if err != nil {
			return nil, err
		}
		if err := enc.Encode(shards); err != nil {
			return nil, err
		}
		for i, s := range shards {
			out = append(out, VideoShard{Flags: flags, Session: session, Frame: frame, Block: uint8(bi), Blocks: uint8(blocks),
				Shard: uint8(i), Data: uint8(nData), Parity: uint8(nParity), ShardSize: uint16(size), FrameLen: frameLen, Head: head, Payload: s})
		}
	}
	return out, nil
}

// AudioPacket 은 UDP AUDIO 패킷 하나.
type AudioPacket struct {
	Flags          uint16
	Session, Seq   uint32
	Codec          uint32
	Head, PrevHead uint64
	Data, Prev     []byte
}

func (a AudioPacket) Encode() []byte {
	b := make([]byte, AudioHeaderLen+len(a.Data)+len(a.Prev))
	b[0] = Version
	b[1] = UDPAudio
	binary.BigEndian.PutUint16(b[2:], a.Flags)
	binary.BigEndian.PutUint32(b[4:], a.Session)
	binary.BigEndian.PutUint32(b[8:], a.Seq)
	binary.BigEndian.PutUint32(b[12:], a.Codec)
	binary.BigEndian.PutUint64(b[16:], a.Head)
	binary.BigEndian.PutUint16(b[24:], uint16(len(a.Data)))
	binary.BigEndian.PutUint16(b[26:], uint16(len(a.Prev)))
	binary.BigEndian.PutUint64(b[28:], a.PrevHead)
	copy(b[AudioHeaderLen:], a.Data)
	copy(b[AudioHeaderLen+len(a.Data):], a.Prev)
	return b
}

// AudioPiece 는 UDP AUDIO_PIECE 패킷 하나: 큰 소리 프레임(raw PCM 20ms = 3840B)을 1200B 이하로 자른 데이터 조각 또는 RS 패리티 조각.
// 조각 크기는 패킷 길이 − 32. 데이터 조각은 같은 크기로 자르고 마지막만 0 으로 채운다.
type AudioPiece struct {
	Flags               uint16
	Session, Seq, Codec uint32
	Head                uint64
	FrameLen            uint32
	Piece, Data, Parity uint8
	Payload             []byte
}

func (a AudioPiece) Encode() []byte {
	b := make([]byte, PieceHeaderLen+len(a.Payload))
	b[0] = Version
	b[1] = UDPAudioPiece
	binary.BigEndian.PutUint16(b[2:], a.Flags)
	binary.BigEndian.PutUint32(b[4:], a.Session)
	binary.BigEndian.PutUint32(b[8:], a.Seq)
	binary.BigEndian.PutUint32(b[12:], a.Codec)
	binary.BigEndian.PutUint64(b[16:], a.Head)
	binary.BigEndian.PutUint32(b[24:], a.FrameLen)
	b[28] = a.Piece
	b[29] = a.Data
	b[30] = a.Parity
	copy(b[PieceHeaderLen:], a.Payload)
	return b
}

// PieceAudio 는 소리 프레임 하나(scrcpy 머리 head, 데이터 data)를 조각으로 자른다: 데이터 ⌈len/1200⌉ 개 + 패리티 ParityFor(데이터 수).
// 블록은 하나뿐(데이터 조각 255 개까지).
func PieceAudio(session, seq, codec uint32, head uint64, data []byte, flags uint16) ([]AudioPiece, error) {
	return PieceAudioMax(session, seq, codec, head, data, flags, MaxShard)
}

// PieceAudioMax 는 PieceAudio 와 같되 조각 크기 상한이 pieceMax(웹 WebTransport, ShardFrameMax 와 같은 까닭).
func PieceAudioMax(session, seq, codec uint32, head uint64, data []byte, flags uint16, pieceMax int) ([]AudioPiece, error) {
	if pieceMax <= 0 || pieceMax > MaxShard {
		return nil, fmt.Errorf("bad piece max: %d", pieceMax)
	}
	if len(data) == 0 {
		return nil, errors.New("empty audio frame")
	}
	nData := (len(data) + pieceMax - 1) / pieceMax
	if nData > 255 {
		return nil, fmt.Errorf("audio frame too large: %d", len(data))
	}
	size := (len(data) + nData - 1) / nData
	nParity := ParityFor(nData)
	shards := make([][]byte, nData+nParity)
	for i := range shards {
		shards[i] = make([]byte, size)
		if lo := i * size; i < nData && lo < len(data) {
			copy(shards[i], data[lo:])
		}
	}
	enc, err := encoderFor(nData, nParity)
	if err != nil {
		return nil, err
	}
	if err := enc.Encode(shards); err != nil {
		return nil, err
	}
	out := make([]AudioPiece, len(shards))
	for i, s := range shards {
		out[i] = AudioPiece{Flags: flags, Session: session, Seq: seq, Codec: codec, Head: head, FrameLen: uint32(len(data)),
			Piece: uint8(i), Data: uint8(nData), Parity: uint8(nParity), Payload: s}
	}
	return out, nil
}

// Nack 는 앱이 보낸 NACK.
type Nack struct {
	Session, Frame uint32
	Block          uint8
	Shards         []uint16
}

func (n Nack) Encode() []byte {
	b := make([]byte, 14+2*len(n.Shards))
	b[0] = Version
	b[1] = UDPNack
	binary.BigEndian.PutUint32(b[4:], n.Session)
	binary.BigEndian.PutUint32(b[8:], n.Frame)
	b[12] = n.Block
	b[13] = uint8(len(n.Shards))
	for i, s := range n.Shards {
		binary.BigEndian.PutUint16(b[14+2*i:], s)
	}
	return b
}

func DecodeNack(b []byte) (Nack, error) {
	if len(b) < 14 {
		return Nack{}, errors.New("short nack")
	}
	n := Nack{Session: binary.BigEndian.Uint32(b[4:]), Frame: binary.BigEndian.Uint32(b[8:]), Block: b[12]}
	cnt := int(b[13])
	if len(b) < 14+2*cnt {
		return Nack{}, errors.New("short nack list")
	}
	for i := 0; i < cnt; i++ {
		n.Shards = append(n.Shards, binary.BigEndian.Uint16(b[14+2*i:]))
	}
	return n, nil
}

// HasIDR 는 Annex-B 데이터에 IDR NAL(5)이 있는지(Redroid 인코더는 키 플래그를 세우지 않는다).
func HasIDR(d []byte) bool { return anyNAL(d, func(b byte) bool { return b&0x1f == 5 }) }

// anyNAL 은 NAL 머리의 첫 바이트가 [is] 인 것이 있는지.
func anyNAL(d []byte, is func(byte) bool) bool {
	for i := 0; i+3 < len(d); i++ {
		if d[i] == 0 && d[i+1] == 0 {
			if d[i+2] == 1 {
				if is(d[i+3]) {
					return true
				}
				i += 2
				continue
			}
			if i+4 < len(d) && d[i+2] == 0 && d[i+3] == 1 {
				if is(d[i+4]) {
					return true
				}
				i += 3
				continue
			}
		}
	}
	return false
}

// ── 로그 올리기 틀 ──

// LogInfo 는 로그 요청의 답: size i64(없으면 -1) · dirTotal u64 · serverMs u64(중계기 벽시계 ms).
type LogInfo struct {
	Size     int64
	DirTotal uint64
	ServerMs uint64
}

func (l LogInfo) Encode() []byte {
	b := make([]byte, 24)
	binary.BigEndian.PutUint64(b, uint64(l.Size))
	binary.BigEndian.PutUint64(b[8:], l.DirTotal)
	binary.BigEndian.PutUint64(b[16:], l.ServerMs)
	return b
}

func DecodeLogInfo(b []byte) (LogInfo, error) {
	if len(b) < 24 {
		return LogInfo{}, errors.New("short log info")
	}
	return LogInfo{Size: int64(binary.BigEndian.Uint64(b)), DirTotal: binary.BigEndian.Uint64(b[8:]), ServerMs: binary.BigEndian.Uint64(b[16:])}, nil
}

// LogReq 는 LOG_STAT·LOG_PUT·LOG_COMMIT·LOG_MARK 의 내용(틀 종류마다 쓰는 칸이 다르다).
type LogReq struct {
	Prefix uint16
	Name   string // STAT·PUT·COMMIT
	Offset uint64 // PUT
	Data   []byte // PUT
	Mode   uint8  // COMMIT: 0 바꾸기, 1 이어 붙이기
	Expect int64  // COMMIT
	Line   string // MARK
}

func logNameHead(prefix uint16, name string) []byte {
	b := make([]byte, 3, 3+len(name))
	binary.BigEndian.PutUint16(b, prefix)
	b[2] = byte(len(name))
	return append(b, name...)
}

// EncodeLog 는 typ 틀의 payload.
func EncodeLog(typ byte, r LogReq) []byte {
	switch typ {
	case TypeLogStat:
		return logNameHead(r.Prefix, r.Name)
	case TypeLogPut:
		b := logNameHead(r.Prefix, r.Name)
		b = binary.BigEndian.AppendUint64(b, r.Offset)
		return append(b, r.Data...)
	case TypeLogCommit:
		b := logNameHead(r.Prefix, r.Name)
		b = append(b, r.Mode)
		return binary.BigEndian.AppendUint64(b, uint64(r.Expect))
	case TypeLogMark:
		b := binary.BigEndian.AppendUint16(nil, r.Prefix)
		return append(b, r.Line...)
	}
	return nil
}

// DecodeLog 는 payload 를 읽는다(이름·줄 검사는 logup 패키지).
func DecodeLog(typ byte, b []byte) (LogReq, error) {
	if len(b) < 2 {
		return LogReq{}, errors.New("short log frame")
	}
	r := LogReq{Prefix: binary.BigEndian.Uint16(b)}
	if typ == TypeLogMark {
		r.Line = string(b[2:])
		return r, nil
	}
	if len(b) < 3 || len(b) < 3+int(b[2]) {
		return LogReq{}, errors.New("short log name")
	}
	n := int(b[2])
	r.Name = string(b[3 : 3+n])
	rest := b[3+n:]
	switch typ {
	case TypeLogPut:
		if len(rest) < 8 {
			return LogReq{}, errors.New("short log put")
		}
		r.Offset = binary.BigEndian.Uint64(rest)
		r.Data = rest[8:]
	case TypeLogCommit:
		if len(rest) < 9 {
			return LogReq{}, errors.New("short log commit")
		}
		r.Mode = rest[0]
		r.Expect = int64(binary.BigEndian.Uint64(rest[1:]))
	}
	return r, nil
}
