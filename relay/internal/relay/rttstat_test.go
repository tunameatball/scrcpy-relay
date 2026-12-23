package relay

import "testing"

func TestRTTStat(t *testing.T) {
	var r rttStat
	const none = "rtt_n=0 rtt_min_ms=- rtt_avg_ms=- rtt_max_ms=-"
	if got := r.takeWin(); got != none {
		t.Fatal(got)
	}
	r.add(1000, 40)
	r.add(1000, 40) // 퐁이 오지 않아 다시 실은 것
	r.add(2000, 20)
	r.add(3000, 300)
	if got := r.takeWin(); got != "rtt_n=3 rtt_min_ms=20 rtt_avg_ms=120 rtt_max_ms=300" {
		t.Fatal(got)
	}
	r.add(3000, 300)
	if got := r.takeWin(); got != none {
		t.Fatal(got)
	}
	r.add(4000, 0)
	if got := r.total(); got != "rtt_n=4 rtt_min_ms=0 rtt_avg_ms=90 rtt_max_ms=300" {
		t.Fatal(got)
	}
}
