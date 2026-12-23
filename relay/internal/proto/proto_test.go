package proto

import (
	"bytes"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"flag"
	"math/rand/v2"
	"os"
	"testing"

	"github.com/klauspost/reedsolomon"

	"github.com/tunameatball/scrcpy-relay/relay/internal/testutil"
)

var update = flag.Bool("update", false, "protocol/vectors.json 을 다시 쓴다")

func TestParityFor(t *testing.T) {
	for data, want := range map[int]int{1: 1, 4: 1, 5: 1, 6: 2, 10: 2, 109: 22, 200: 40} {
		if got := ParityFor(data); got != want {
			t.Errorf("ParityFor(%d)=%d want %d", data, got, want)
		}
	}
}

func TestShardAndRecover(t *testing.T) {
	rng := rand.New(rand.NewPCG(1, 2))
	for _, n := range []int{1, 500, 1200, 1201, 13000, 130_000, 240_000, 240_001, 500_000} {
		data := make([]byte, n)
		for i := range data {
			data[i] = byte(rng.IntN(256))
		}
		shards, err := ShardFrame(7, 3, 0x1234, uint32(n), data, FlagKey)
		if err != nil {
			t.Fatal(err)
		}
		blocks := int(shards[0].Blocks)
		var got []byte
		for b := 0; b < blocks; b++ {
			var blk []VideoShard
			for _, s := range shards {
				if int(s.Block) == b {
					blk = append(blk, s)
				}
			}
			d, p := int(blk[0].Data), int(blk[0].Parity)
			if len(blk) != d+p || d > MaxDataShards || int(blk[0].ShardSize) > MaxShard {
				t.Fatalf("n=%d block=%d shards=%d data=%d parity=%d size=%d", n, b, len(blk), d, p, blk[0].ShardSize)
			}
			// 패리티 수만큼 데이터 샤드를 지우고 되살린다.
			in := make([][]byte, d+p)
			for i, s := range blk {
				in[i] = s.Payload
			}
			for i := 0; i < p && i < d; i++ {
				in[i] = nil
			}
			enc, _ := reedsolomon.New(d, p)
			if err := enc.ReconstructData(in); err != nil {
				t.Fatal(err)
			}
			for i := 0; i < d; i++ {
				got = append(got, in[i]...)
			}
		}
		// 블록마다 마지막 샤드의 채움을 뺀다: 블록 길이로 자른다.
		var trimmed []byte
		off := 0
		for b := 0; b < blocks; b++ {
			bl := MaxShard * MaxDataShards
			if rem := n - b*bl; rem < bl {
				bl = rem
			}
			var size, d int
			for _, s := range shards {
				if int(s.Block) == b {
					size, d = int(s.ShardSize), int(s.Data)
					break
				}
			}
			trimmed = append(trimmed, got[off:off+bl]...)
			off += size * d
		}
		if !bytes.Equal(trimmed, data) {
			t.Fatalf("n=%d: recovered data differs", n)
		}
	}
}

func TestSessionMetaHasNoShards(t *testing.T) {
	s, _ := ShardFrame(1, 1, ScrcpySession|1536, 720, nil, 0)
	if len(s) != 1 || s[0].Data != 0 || len(s[0].Payload) != 0 || s[0].FrameLen != 720 {
		t.Fatalf("%+v", s)
	}
}

// raw PCM 프레임 조각: 크기·개수, 그리고 아무 조각 하나(패리티 수만큼)를 잃어도 되살린다.
func TestPieceAudio(t *testing.T) {
	for _, c := range []struct{ n, data, parity, size int }{
		{3840, 4, 1, 960}, {1200, 1, 1, 1200}, {1201, 2, 1, 601}, {1, 1, 1, 1}, {7680, 7, 2, 1098}, {64 << 10, 55, 11, 1192},
	} {
		data := testutil.PatternData(c.n)
		ps, err := PieceAudio(5, 9, CodecRaw, 777, data, 0)
		if err != nil {
			t.Fatal(err)
		}
		if len(ps) != c.data+c.parity || int(ps[0].Data) != c.data || int(ps[0].Parity) != c.parity || len(ps[0].Payload) != c.size {
			t.Fatalf("n=%d: pieces=%d data=%d parity=%d size=%d", c.n, len(ps), ps[0].Data, ps[0].Parity, len(ps[0].Payload))
		}
		for _, p := range ps {
			if b := p.Encode(); len(b) > PieceHeaderLen+MaxShard || b[1] != UDPAudioPiece || binary.BigEndian.Uint32(b[12:]) != CodecRaw {
				t.Fatalf("n=%d: packet %d bytes type %x", c.n, len(b), b[1])
			}
		}
		for lost := 0; lost < len(ps); lost++ {
			in := make([][]byte, len(ps))
			for i, p := range ps {
				if i < lost || i >= lost+c.parity {
					in[i] = p.Payload
				}
			}
			enc, _ := reedsolomon.New(c.data, c.parity)
			if err := enc.ReconstructData(in); err != nil {
				t.Fatal(err)
			}
			var got []byte
			for i := 0; i < c.data; i++ {
				got = append(got, in[i]...)
			}
			if !bytes.Equal(got[:c.n], data) {
				t.Fatalf("n=%d lost=%d: differs", c.n, lost)
			}
		}
	}
	if _, err := PieceAudio(5, 9, CodecRaw, 0, nil, 0); err == nil {
		t.Fatal("empty frame must fail")
	}
}

func TestHelloRoundTrip(t *testing.T) {
	h := Hello{Scid: 0x254fb956, Prefix: 0x254f, Audio: true, UDP: true}
	got, err := DecodeHello(h.Encode())
	if err != nil || got != h {
		t.Fatalf("%v %+v", err, got)
	}
	b := h.Encode()
	b[4] = 9
	if _, err := DecodeHello(b); err == nil {
		t.Fatal("want version error")
	}
}

// attach HELLO: bit2·bit3 과 끝 4바이트. bit2 없는 HELLO 는 12바이트(중계기는 거절한다).
func TestHelloAttachRoundTrip(t *testing.T) {
	h := Hello{Prefix: 0x254f, Audio: true, UDP: true, Attach: true, Apply: true, MaxFps: 30, AudioCodec: AudioCodecRaw, MaxSize: 960}
	b := h.Encode()
	if len(b) != 16 || b[11] != 0x0f || b[12] != 30 || b[13] != 1 || b[14] != 0x03 || b[15] != 0xc0 {
		t.Fatalf("% x", b)
	}
	got, err := DecodeHello(b)
	if err != nil || got != h {
		t.Fatalf("%v %+v", err, got)
	}
	if p := got.Params(DefaultBitRateKbps); p != (ServerParams{MaxFps: 30, MaxSize: 960}) {
		t.Fatalf("%+v", p)
	}
	// 소리 꼴은 시청자마다: 0 은 raw 로 본다, 4 이상은 받지 않는다.
	for c, want := range map[uint8]uint8{0: AudioCodecRaw, 1: AudioCodecRaw, 2: AudioCodecFlac, 3: AudioCodecOpus} {
		if got, ok := (Hello{Attach: true, AudioCodec: c}).WantAudio(); !ok || got != want {
			t.Errorf("audioCodec %d → %d %v", c, got, ok)
		}
	}
	if _, err := DecodeHello(b[:14]); err == nil {
		t.Fatal("short attach hello accepted")
	}
	// attach 가 아닌 HELLO 에 bit3 만 서 있으면 무시한다.
	old := Hello{Scid: 1, Prefix: 2}.Encode()
	old[11] |= helloFlagApply
	if got, err := DecodeHello(old); err != nil || got.Attach || got.Apply {
		t.Fatalf("%v %+v", err, got)
	}
	if len(Hello{Scid: 1, Attach: false, Apply: true, MaxFps: 60}.Encode()) != 12 {
		t.Fatal("non-attach hello must stay 12 bytes")
	}
	if _, ok := (Hello{Attach: true, MaxFps: 60, AudioCodec: 7}).WantAudio(); ok {
		t.Fatal("unknown audio codec accepted")
	}
	ok := AttachOK{OK: OK{Session: 1}, MaxFps: 60, AudioCodec: 1, MaxSize: 1280, Viewers: 3}.Encode()
	if len(ok) != 78+5 || ok[78] != 60 || ok[79] != 1 || ok[80] != 0x05 || ok[81] != 0x00 || ok[82] != 3 {
		t.Fatalf("% x", ok[78:])
	}
	// features 는 viewers 뒤 한 바이트(0 이면 붙이지 않는다). HELLO bit6 은 attach 에서만.
	ok = AttachOK{OK: OK{Session: 1}, MaxFps: 60, AudioCodec: 1, MaxSize: 1280, Viewers: 3, Features: OKFeatureResync}.Encode()
	if len(ok) != 78+6 || ok[82] != 3 || ok[83] != OKFeatureResync {
		t.Fatalf("features % x", ok[78:])
	}
	hb := Hello{Prefix: 2, Attach: true, Resync: true, MaxFps: 60}.Encode()
	if hb[11]&helloFlagResync == 0 {
		t.Fatalf("flags %08b", hb[11])
	}
	if got, err := DecodeHello(hb); err != nil || !got.Resync {
		t.Fatalf("%v %+v", err, got)
	}
	old6 := Hello{Prefix: 2}.Encode()
	old6[11] |= helloFlagResync
	if got, _ := DecodeHello(old6); got.Resync {
		t.Fatal("bit6 without attach")
	}
	for p, want := range map[string]string{"": "other", "\x00": "other", "\x01": "udp_loss", "\x02": "decoder", "\x03": "reattach", "\x09": "other"} {
		if got := ResyncWhyName([]byte(p)); got != want {
			t.Errorf("why %q = %s", p, got)
		}
	}
}

func TestLogFramesRoundTrip(t *testing.T) {
	for _, c := range []struct {
		typ byte
		r   LogReq
	}{
		{TypeLogStat, LogReq{Prefix: 0x254f, Name: "active.log.gz"}},
		{TypeLogPut, LogReq{Prefix: 1, Name: "0001.gz", Offset: 99, Data: []byte("abc")}},
		{TypeLogCommit, LogReq{Prefix: 2, Name: "meta.txt", Mode: 1, Expect: -1}},
		{TypeLogMark, LogReq{Prefix: 3, Line: "한 줄"}},
	} {
		got, err := DecodeLog(c.typ, EncodeLog(c.typ, c.r))
		if err != nil || got.Prefix != c.r.Prefix || got.Name != c.r.Name || got.Offset != c.r.Offset || !bytes.Equal(got.Data, c.r.Data) ||
			got.Mode != c.r.Mode || got.Expect != c.r.Expect || got.Line != c.r.Line {
			t.Fatalf("%x: %+v %v", c.typ, got, err)
		}
	}
	for _, bad := range [][]byte{nil, {0}, {0, 1, 5, 'a'}} {
		if _, err := DecodeLog(TypeLogStat, bad); err == nil {
			t.Errorf("accepted % x", bad)
		}
	}
	if _, err := DecodeLog(TypeLogPut, EncodeLog(TypeLogStat, LogReq{Name: "a.gz"})); err == nil {
		t.Error("put without offset accepted")
	}
	i := LogInfo{Size: -1, DirTotal: 5, ServerMs: 7}
	if got, err := DecodeLogInfo(i.Encode()); err != nil || got != i {
		t.Fatalf("%+v %v", got, err)
	}
}

func TestNackRoundTrip(t *testing.T) {
	n := Nack{Session: 5, Frame: 9, Block: 1, Shards: []uint16{0, 3, 7}}
	got, err := DecodeNack(n.Encode())
	if err != nil || got.Frame != 9 || got.Block != 1 || len(got.Shards) != 3 || got.Shards[2] != 7 {
		t.Fatalf("%v %+v", err, got)
	}
}

func TestHasIDR(t *testing.T) {
	if !HasIDR([]byte{0, 0, 0, 1, 0x67, 1, 0, 0, 1, 0x65, 2}) || HasIDR([]byte{0, 0, 1, 0x41, 5}) {
		t.Fatal("HasIDR")
	}
}

// ── 시험 벡터: 앱(코틀린) 시험이 같은 파일을 읽어 바이트와 RS 패리티가 같은지 본다 ──

type vectorShard struct {
	Hex string `json:"hex"`
}

type vectorFrame struct {
	Name    string   `json:"name"`
	Session uint32   `json:"session"`
	Frame   uint32   `json:"frame"`
	Head    string   `json:"head"`
	Flags   uint16   `json:"flags"`
	Len     int      `json:"len"`               // 데이터는 testutil.PatternData(len)
	Packets []string `json:"packets,omitempty"` // 패킷 바이트(hex)
	Sha256  []string `json:"sha256,omitempty"`  // 큰 프레임은 패킷마다 sha256 만
}

type vectors struct {
	Note   string            `json:"note"`
	Hello  map[string]string `json:"hello"`
	OK     string            `json:"ok"`
	Attach string            `json:"attach"`
	Nack   string            `json:"nack"`
	// UPing: 앱 UDP U_PING. plain 은 0.2.x 의 16바이트, 나머지는 왕복 꼬리까지 26바이트.
	UPing map[string]string `json:"uping"`
	Audio string            `json:"audio"`
	// raw PCM 20ms(3840B = patternData(3840)) 프레임 하나의 AUDIO_PIECE 패킷들: session 0x11223345, seq 7, codec raw, head 123456.
	AudioRaw []string      `json:"audio_raw"`
	Frames   []vectorFrame `json:"frames"`
	// attach: HELLO(bit2, bit3 설정 적용)와 attach OK. 위 칸은 바뀌지 않는다.
	HelloAttach map[string]string `json:"hello_attach"`
	OKAttach    string            `json:"ok_attach"`
	// 설정 꼬리(settings.go): HELLO 24바이트와 그 답.
	Settings map[string]string `json:"settings"`
	// 로그 올리기 틀 payload.
	Log map[string]string `json:"log"`
}

func buildVectors(t *testing.T) vectors {
	v := vectors{Note: "relay/internal/proto 가 만든다(go test ./internal/proto -run Vectors -update). 앱 RelayProtocolTest 가 읽는다.", Hello: map[string]string{}}
	v.UPing = map[string]string{
		"plain":     hex.EncodeToString(uping(0x11223345, 1766473200000, false, 0, 0)),
		"tail_none": hex.EncodeToString(uping(0x11223345, 1766473200000, true, 0, 0)),
		"tail":      hex.EncodeToString(uping(0x11223345, 1766473200000, true, 1766473199000, 48)),
		"tail_cap":  hex.EncodeToString(uping(0x11223345, 1766473200000, true, 1766473199000, 65535)),
	}
	v.Hello["tcp_audio"] = hex.EncodeToString(Hello{Scid: 0x254fb956, Prefix: 0x254f, Audio: true}.Encode())
	v.Hello["udp_noaudio"] = hex.EncodeToString(Hello{Scid: 0x12340001, Prefix: 0x1234, UDP: true}.Encode())
	v.OK = hex.EncodeToString(OK{Session: 0x11223345, Token: 0xdeadbeef, UDPPort: 27200, Name: "redroid14_x86_64", VideoCodec: 0x68323634}.Encode())
	v.Attach = hex.EncodeToString(Attach{Session: 0x11223345, Token: 0xdeadbeef, Stream: 1}.Encode())
	v.Nack = hex.EncodeToString(Nack{Session: 0x11223345, Frame: 42, Block: 0, Shards: []uint16{1, 4}}.Encode())
	v.Audio = hex.EncodeToString(AudioPacket{Session: 0x11223345, Seq: 7, Codec: 0x00616163, Head: 123456, Data: []byte{1, 2, 3}, PrevHead: 100000, Prev: []byte{9, 8}}.Encode())
	pieces, err := PieceAudio(0x11223345, 7, CodecRaw, 123456, testutil.PatternData(3840), 0)
	if err != nil {
		t.Fatal(err)
	}
	for _, p := range pieces {
		v.AudioRaw = append(v.AudioRaw, hex.EncodeToString(p.Encode()))
	}
	for _, c := range []struct {
		name  string
		n     int
		head  uint64
		flags uint16
	}{
		{"small_p_frame", 37, 16667, 0},
		{"two_shards", 1500, 33334, 0},
		{"key_13k", 13000, ScrcpyKey | 50000, FlagKey},
		{"two_blocks", 240_000 + 2500, 66667, FlagKey},
		{"session_meta", 0, ScrcpySession | 1536, 0},
	} {
		data := testutil.PatternData(c.n)
		frameLen := uint32(c.n)
		if c.name == "session_meta" {
			frameLen = 720
		}
		shards, err := ShardFrame(0x11223345, 9, c.head, frameLen, data, c.flags)
		if err != nil {
			t.Fatal(err)
		}
		f := vectorFrame{Name: c.name, Session: 0x11223345, Frame: 9, Head: hex.EncodeToString(u64(c.head)), Flags: c.flags, Len: c.n}
		for _, s := range shards {
			if c.n > 20_000 {
				h := sha256.Sum256(s.Encode())
				f.Sha256 = append(f.Sha256, hex.EncodeToString(h[:]))
			} else {
				f.Packets = append(f.Packets, hex.EncodeToString(s.Encode()))
			}
		}
		v.Frames = append(v.Frames, f)
	}
	v.HelloAttach = map[string]string{
		// 앱: udp·소리 raw, 60fps·원래 크기, 설정 적용 없음.
		"udp_audio_60_raw": hex.EncodeToString(Hello{Prefix: 0x254f, Audio: true, UDP: true, Attach: true, MaxFps: 60, AudioCodec: AudioCodecRaw}.Encode()),
		// 앱 화질 바꾸기: tcp-relay·소리 flac, 30fps, bit3.
		"tcp_audio_30_flac_apply": hex.EncodeToString(Hello{Prefix: 0x1234, Audio: true, Attach: true, Apply: true, MaxFps: 30, AudioCodec: AudioCodecFlac}.Encode()),
		// 웹(WebSocket): 소리 없음(opus 자리), 1280.
		"udp_noaudio_60_opus_1280": hex.EncodeToString(Hello{Prefix: 0x0102, UDP: true, Attach: true, MaxFps: 60, AudioCodec: AudioCodecOpus, MaxSize: 1280}.Encode()),
		// 앱: bit4 IME_STATE 받기.
		"udp_audio_60_opus_ime": hex.EncodeToString(Hello{Prefix: 0x1234, Audio: true, UDP: true, Attach: true, Ime: true, MaxFps: 60, AudioCodec: AudioCodecOpus}.Encode()),
		// 앱: bit5 원격 입력기 길.
		"udp_audio_60_opus_ime_remote": hex.EncodeToString(Hello{Prefix: 0x1234, Audio: true, UDP: true, Attach: true, Ime: true, RemoteIme: true, MaxFps: 60, AudioCodec: AudioCodecOpus}.Encode()),
	}
	// audioCodec 은 이 시청자가 실제로 받는 꼴(벡터는 raw = 1).
	v.OKAttach = hex.EncodeToString(AttachOK{OK: OK{Session: 0x11223345, Token: 0xdeadbeef, UDPPort: 27200, Name: "redroid14_x86_64", VideoCodec: 0x68323634},
		MaxFps: 60, AudioCodec: AudioCodecRaw, MaxSize: 960, Viewers: 2}.Encode())
	okBase := AttachOK{OK: OK{Session: 0x11223345, Token: 0xdeadbeef, UDPPort: 27200, Name: "redroid14_x86_64", VideoCodec: CodecH264},
		MaxFps: 60, AudioCodec: AudioCodecRaw, Viewers: 1, Features: OKFeatureResync}
	okWith := func(viewers uint8, features uint8, s OKSettings) string {
		o := okBase
		o.Viewers, o.Features, o.Settings = viewers, features, &s
		return hex.EncodeToString(o.Encode())
	}
	hello := Hello{Prefix: 0x1234, Audio: true, UDP: true, Attach: true, Ime: true, RemoteIme: true, Resync: true, MaxFps: 60, AudioCodec: AudioCodecRaw}
	own, app := hello, hello
	own.Settings = &HelloSettings{Codecs: CodecBitH264, OwnIfAlone: true}
	app.Apply, app.Settings = true, &HelloSettings{BitRateKbps: 12000, Codecs: CodecBitH264 | CodecBitH265, CodecPref: CodecPrefH265}
	v.Settings = map[string]string{
		"hello_own_default":      hex.EncodeToString(own.Encode()),
		"hello_apply_12000_h265": hex.EncodeToString(app.Encode()),
		"ok_redroid_own":         okWith(1, OKFeatureResync, OKSettings{BitRateKbps: 8000, Encoder: "OMX.redroid.h264.encoder", CodecAvail: CodecBitH264, HasPick: true, Pick: PickOwn}),
		"ok_default_follow":      okWith(2, OKFeatureResync, OKSettings{BitRateKbps: 12000, CapSupported: true, CodecAvail: CodecBitH264, HasPick: true, Pick: PickFollow}),
		"ok_no_resync_no_pick":   okWith(1, 0, OKSettings{BitRateKbps: 12000, CapSupported: true, Encoder: "c2.x", CodecPref: CodecPrefH265, CodecAvail: CodecBitH264, CodecWhy: CodecWhyFallback}),
	}
	v.Log = map[string]string{
		"stat":          hex.EncodeToString(EncodeLog(TypeLogStat, LogReq{Prefix: 0x254f, Name: "active.log.gz"})),
		"put":           hex.EncodeToString(EncodeLog(TypeLogPut, LogReq{Prefix: 0x254f, Name: "0001.gz", Offset: 524288, Data: []byte{1, 2, 3}})),
		"commit_append": hex.EncodeToString(EncodeLog(TypeLogCommit, LogReq{Prefix: 0x254f, Name: "meta.txt", Mode: 1, Expect: 1234})),
		"mark":          hex.EncodeToString(EncodeLog(TypeLogMark, LogReq{Prefix: 0x254f, Line: "12:00 멈춤"})),
		"info":          hex.EncodeToString(LogInfo{Size: -1, DirTotal: 1048576, ServerMs: 1765432100123}.Encode()),
	}
	return v
}

func u64(v uint64) []byte {
	b := make([]byte, 8)
	for i := 7; i >= 0; i-- {
		b[i] = byte(v)
		v >>= 8
	}
	return b
}

// uping 은 U_PING 의 바이트. [tail] 이면 꼬리까지.
func uping(session uint32, t uint64, tail bool, rttT uint64, ms uint16) []byte {
	b := binary.BigEndian.AppendUint64(binary.BigEndian.AppendUint32([]byte{Version, UDPPing, 0, 0}, session), t)
	if tail {
		b = binary.BigEndian.AppendUint16(binary.BigEndian.AppendUint64(b, rttT), ms)
	}
	return b
}

func TestUPingRTT(t *testing.T) {
	for _, c := range []struct {
		b  []byte
		t  uint64
		ms uint16
		ok bool
	}{
		{uping(1, 5000, false, 0, 0), 0, 0, false},
		{uping(1, 5000, true, 0, 0), 0, 0, false},
		{uping(1, 5000, true, 4000, 48), 4000, 48, true},
		{uping(1, 5000, true, 4000, 0), 4000, 0, true},
		{append(uping(1, 5000, true, 4000, 65535), 1, 2, 3), 4000, 65535, true},
		{uping(1, 5000, true, 4000, 48)[:25], 0, 0, false},
	} {
		if rt, ms, ok := UPingRTT(c.b); rt != c.t || ms != c.ms || ok != c.ok {
			t.Errorf("%x: %d %d %v", c.b, rt, ms, ok)
		}
	}
}

func TestVectors(t *testing.T) {
	v := buildVectors(t)
	got, _ := json.MarshalIndent(v, "", " ")
	if *update {
		if err := os.WriteFile(testutil.ProtocolDir+"/vectors.json", append(got, '\n'), 0o644); err != nil {
			t.Fatal(err)
		}
		return
	}
	want, err := os.ReadFile(testutil.ProtocolDir + "/vectors.json")
	if err != nil {
		t.Fatal(err, "(go test -run Vectors -update 로 만든다)")
	}
	if !bytes.Equal(bytes.TrimSpace(want), bytes.TrimSpace(got)) {
		t.Fatal("protocol/vectors.json 이 코드와 다르다 — 규약을 바꿨으면 -update 하고 앱 시험도 돌린다")
	}
}

// 웹 WebTransport: 샤드·조각 크기 상한을 데이터그램에 맞춰 줄인다. 같은 표를 웹 TS 시험도 쓴다(web/test).
func TestShardFrameMaxAndPieceAudioMax(t *testing.T) {
	for _, c := range []struct{ n, max, blocks, data0, parity0, size0 int }{
		{1100, 1100, 1, 1, 1, 1100}, {1101, 1100, 1, 2, 1, 551}, {130_000, 1100, 1, 119, 24, 1093},
		{220_000, 1100, 1, 200, 40, 1100}, {220_001, 1100, 2, 200, 40, 1100}, {130_000, 1150, 1, 114, 23, 1141}, {130_000, 1200, 1, 109, 22, 1193},
	} {
		s, err := ShardFrameMax(1, 2, 3, uint32(c.n), testutil.PatternData(c.n), 0, c.max)
		if err != nil {
			t.Fatal(err)
		}
		if int(s[0].Blocks) != c.blocks || int(s[0].Data) != c.data0 || int(s[0].Parity) != c.parity0 || int(s[0].ShardSize) != c.size0 {
			t.Fatalf("n=%d max=%d: blocks=%d data=%d parity=%d size=%d", c.n, c.max, s[0].Blocks, s[0].Data, s[0].Parity, s[0].ShardSize)
		}
		for _, x := range s {
			if int(x.ShardSize) > c.max || len(x.Encode()) > VideoHeaderLen+c.max {
				t.Fatalf("n=%d max=%d: shard %d", c.n, c.max, x.ShardSize)
			}
		}
	}
	// 1200 은 ShardFrame 과 바이트까지 같다(앱 길 그대로).
	d := testutil.PatternData(130_000)
	a, _ := ShardFrame(1, 2, 3, 130_000, d, FlagKey)
	b, _ := ShardFrameMax(1, 2, 3, 130_000, d, FlagKey, MaxShard)
	if len(a) != len(b) {
		t.Fatal(len(a), len(b))
	}
	for i := range a {
		if !bytes.Equal(a[i].Encode(), b[i].Encode()) {
			t.Fatalf("shard %d differs", i)
		}
	}
	for _, c := range []struct{ n, max, data, parity, size int }{{3840, 1100, 4, 1, 960}, {7680, 1100, 7, 2, 1098}, {7680, 1000, 8, 2, 960}} {
		ps, err := PieceAudioMax(5, 9, CodecRaw, 777, testutil.PatternData(c.n), 0, c.max)
		if err != nil {
			t.Fatal(err)
		}
		if int(ps[0].Data) != c.data || int(ps[0].Parity) != c.parity || len(ps[0].Payload) != c.size {
			t.Fatalf("n=%d max=%d: data=%d parity=%d size=%d", c.n, c.max, ps[0].Data, ps[0].Parity, len(ps[0].Payload))
		}
	}
	if _, err := ShardFrameMax(1, 2, 3, 1, []byte{1}, 0, 1201); err == nil {
		t.Fatal("max 1201 accepted")
	}
}
