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
	// 다시 맞추기 판단 상수(틀·비트·why 는 proto 패키지 시험이 본다. CATCHUP_TIMEOUT_MS 는 시청자 몫).
	testutil.CheckInts(t, c, "resync", map[string]int64{"MAX_BYTES": resyncMaxBytes, "MARGIN_MS": resyncMarginMs,
		"DEFAULT_KEY_INTERVAL_MS": resyncDefaultKeyIntMs, "MIN_AGE_MS": resyncMinAgeMs, "BUSY_MS": resyncBusy.Milliseconds()})
	testutil.CheckInts(t, c, "settings", map[string]int64{"CHANGE_GUARD_MS": changeGuard.Milliseconds()})
}
