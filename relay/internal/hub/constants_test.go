package hub

import (
	"testing"

	"github.com/tunameatball/scrcpy-relay/relay/internal/testutil"
)

// protocol/constants.json 의 shared 칸(Hub 상수). 접두·허용 목록은 proto 패키지 시험이 본다.
func TestConstantsMatchProtocol(t *testing.T) {
	c := testutil.Constants(t)
	testutil.CheckInts(t, c, "shared", map[string]int64{"MAX_VIEWERS": MaxViewers, "SHARED_IDLE_S": int64(SharedIdle.Seconds()),
		"VIEWER_QUEUE_MS": viewerQueueAge.Milliseconds(), "VIEWER_QUEUE_BYTES": viewerQueueBytes, "GOP_MAX_BYTES": gopMaxBytes})
}
