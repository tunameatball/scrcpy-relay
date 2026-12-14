package audioenc

import (
	"testing"

	"github.com/tunameatball/scrcpy-relay/relay/internal/testutil"
)

// protocol/constants.json 의 audio_enc 칸(소리 부호기 상수, PROTOCOL.md "Shared server · attach" 소리).
func TestConstantsMatchProtocol(t *testing.T) {
	c := testutil.Constants(t)
	testutil.CheckInts(t, c, "audio_enc", map[string]int64{"SAMPLE_RATE": SampleRate, "CHANNELS": Channels, "FLAC_BLOCK": FlacBlock,
		"FLAC_LEVEL": FlacLevel, "OPUS_FRAME": OpusFrame, "OPUS_KBPS": OpusKbps, "OPUS_PRE_SKIP": OpusPreSkip})
}
