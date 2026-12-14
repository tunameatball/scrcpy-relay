package logup

import (
	"encoding/json"
	"testing"

	"github.com/tunameatball/scrcpy-relay/relay/internal/testutil"
)

// protocol/constants.json 의 log 칸(로그 올리기 상수). 프로토콜 칸은 proto, shared 칸은 hub 패키지 시험이 본다.
func TestConstantsMatchProtocol(t *testing.T) {
	c := testutil.Constants(t)
	testutil.CheckInts(t, c, "log", map[string]int64{"MAX_PREFIX": logMaxPrefix, "MAX_PUT": logMaxPut, "MAX_FILE": logMaxFile, "MAX_DIR": logMaxDir, "MAX_MARK": logMaxLine})

	var lg struct {
		Root        string   `json:"ROOT"`
		Replaceable []string `json:"REPLACEABLE"`
	}
	_ = json.Unmarshal(c["log"], &lg)
	if lg.Root != logRoot {
		t.Errorf("log.ROOT %q", lg.Root)
	}
	for _, n := range lg.Replaceable {
		if !logReplaceable(n) {
			t.Errorf("log.REPLACEABLE %q", n)
		}
	}
	if logReplaceable("marks.log") || len(lg.Replaceable) != 2 {
		t.Error("log.REPLACEABLE 가 다르다")
	}
}
