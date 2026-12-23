package proto

import (
	"encoding/json"
	"testing"

	"github.com/tunameatball/scrcpy-relay/relay/internal/testutil"
)

// protocol/constants.json(규약 상수의 원본)과 중계기 상수가 같은지 본다. 앱(ProtocolConstantsTest)·웹(protocol.test.ts)도 같은 파일을 본다.
// shared 칸의 Hub 상수는 hub, log 칸은 logup 패키지 시험이 본다.
func TestConstantsMatchProtocol(t *testing.T) {
	c := testutil.Constants(t)
	check := func(sec string, want map[string]int64) {
		t.Helper()
		testutil.CheckInts(t, c, sec, want)
	}
	var ver float64
	_ = json.Unmarshal(c["version"], &ver)
	var port float64
	_ = json.Unmarshal(c["port"], &port)
	if ver != Version || port != DefaultPort {
		t.Errorf("version=%v port=%v", ver, port)
	}
	check("tcp", map[string]int64{"HELLO": TypeHello, "OK": TypeOK, "ERR": TypeErr, "ATTACH": TypeAttach, "HEALTH": TypeHealth, "HEALTH_OK": TypeHealthOK,
		"W_HELLO": TypeWHello, "W_OK": TypeWOK, "CTRL": TypeCtrl, "PING": TypePing, "PONG": TypePong, "STATS": TypeStats, "W_LOG": TypeWLog, "EVENT": TypeEvent,
		"LOG_STAT": TypeLogStat, "LOG_INFO": TypeLogInfo, "LOG_PUT": TypeLogPut, "LOG_COMMIT": TypeLogCommit, "LOG_MARK": TypeLogMark,
		"IME_SET": TypeImeSet, "IME_STATE": TypeImeState, "IME_EDIT": TypeImeEdit, "IME_INFO": TypeImeInfo})
	check("udp", map[string]int64{"U_HELLO": UDPHello, "U_VIDEO": UDPVideo, "U_AUDIO": UDPAudio, "U_NACK": UDPNack, "U_PING": UDPPing, "U_PONG": UDPPong,
		"U_HELLO_ACK": UDPHelloAck, "U_AUDIO_PIECE": UDPAudioPiece})
	check("udp_flags", map[string]int64{"KEY": FlagKey, "CONFIG": FlagConfig, "RESENT": FlagResent})
	check("hello_flags", map[string]int64{"AUDIO": helloFlagAudio, "UDP": helloFlagUDP, "ATTACH": helloFlagAttach, "APPLY": helloFlagApply, "IME": helloFlagIme, "REMOTE_IME": helloFlagRemote})
	check("attach_stream", map[string]int64{"VIDEO": 0, "AUDIO": 1, "WEB_MEDIA": AttachWebMedia})
	check("web_channel", map[string]int64{"VIDEO": WebChanVideo, "AUDIO": WebChanAudio, "AUDIO_CODEC": WebChanAudioCodec})
	check("audio_codec_byte", map[string]int64{"RAW": AudioCodecRaw, "FLAC": AudioCodecFlac, "OPUS": AudioCodecOpus})
	check("scrcpy_codec", map[string]int64{"H264": CodecH264, "H265": CodecH265, "AAC": CodecAAC, "RAW": CodecRaw, "FLAC": CodecFlac, "OPUS": CodecOpus})
	check("scrcpy_header_flags", map[string]int64{"SESSION_BIT": 63, "CONFIG_BIT": 62, "KEY_BIT": 61})
	if ScrcpySession != 1<<63 || ScrcpyConfig != 1<<62 || ScrcpyKey != 1<<61 {
		t.Error("scrcpy header bits")
	}
	check("sizes", map[string]int64{"MAX_FRAME": MaxFrame, "VIDEO_HEADER": VideoHeaderLen, "AUDIO_HEADER": AudioHeaderLen,
		"AUDIO_PIECE_HEADER": PieceHeaderLen, "MAX_SHARD": MaxShard, "MAX_DATA_SHARDS": MaxDataShards, "SCRCPY_HEADER": 12, "UDP_AUDIO_MAX": UDPAudioMax,
		"OK_LEGACY": int64(len(OK{}.Encode())), "OK_ATTACH": int64(len(AttachOK{}.Encode())),
		"HELLO_LEGACY": int64(len(Hello{}.Encode())), "HELLO_ATTACH": int64(len(Hello{Attach: true}.Encode()))})
	check("shared", map[string]int64{"SHARED_PREFIX": SharedPrefix})
	// 다시 맞추기: 틀·알림 비트·why. 판단 상수(MAX_BYTES·MARGIN_MS …)는 hub 패키지 시험이 본다.
	check("resync", map[string]int64{"T_RESYNC": TypeResync, "HELLO_FLAG": helloFlagResync, "OK_FEATURE": OKFeatureResync,
		"WHY_OTHER": ResyncWhyOther, "WHY_UDP_LOSS": ResyncWhyUDPLoss, "WHY_DECODER": ResyncWhyDecoder, "WHY_REATTACH": ResyncWhyReattach})

	check("settings", map[string]int64{"HELLO_FLAG": helloFlagSettings, "HELLO_ATTACH_SETTINGS": int64(len(Hello{Attach: true, Settings: &HelloSettings{}}.Encode())),
		"CAP_OWN_IF_ALONE": capOwnIfAlone, "OK_BITRATE": OKFeatureBitRate, "OK_CODEC": OKFeatureCodec, "OK_PICK": OKFeaturePick,
		"DEFAULT_KBPS": DefaultBitRateKbps, "MIN_KBPS": MinBitRateKbps, "MAX_KBPS": MaxBitRateKbps, "CODEC_H264": CodecBitH264, "CODEC_H265": CodecBitH265,
		"PREF_AUTO": CodecPrefAuto, "PREF_H264": CodecPrefH264, "PREF_H265": CodecPrefH265, "WHY_AUTO": CodecWhyAuto, "WHY_USER": CodecWhyUser, "WHY_FALLBACK": CodecWhyFallback,
		"PICK_OWN": PickOwn, "PICK_FOLLOW": PickFollow, "PICK_RECENT_CHANGE": PickRecentChange, "PICK_APPLY": PickApply})

	// 허용 목록: 목록 안은 받고 밖은 거절.
	var sh struct {
		Fps  []int `json:"MAX_FPS"`
		Size []int `json:"MAX_SIZE"`
	}
	_ = json.Unmarshal(c["shared"], &sh)
	for _, f := range sh.Fps {
		for _, s := range sh.Size {
			if (ServerParams{MaxFps: f, MaxSize: s}).Validate() != nil {
				t.Errorf("allow %d/%d", f, s)
			}
		}
	}
	for _, bad := range []ServerParams{{MaxFps: 45}, {MaxFps: 60, MaxSize: 720}, {MaxFps: 60, BitRateKbps: MinBitRateKbps - 1}, {MaxFps: 60, BitRateKbps: MaxBitRateKbps + 1}, {MaxFps: 60, CodecPref: 3}} {
		if bad.Validate() == nil {
			t.Errorf("should reject %v", bad)
		}
	}
}
