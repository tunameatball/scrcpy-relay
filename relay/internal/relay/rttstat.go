package relay

import (
	"fmt"
	"sync"
)

// rttWin 은 앱이 U_PING 꼬리로 알려 준 왕복(ms)의 한 창.
type rttWin struct{ n, sum, min, max int64 }

func (w *rttWin) add(ms int64) {
	if w.n == 0 || ms < w.min {
		w.min = ms
	}
	w.n, w.sum, w.max = w.n+1, w.sum+ms, max(w.max, ms)
}

// format 은 `rtt_n= rtt_min_ms= rtt_avg_ms= rtt_max_ms=`(표본이 없으면 -: TCP, 웹, 0.2.x 앱).
func (w rttWin) format() string {
	if w.n == 0 {
		return "rtt_n=0 rtt_min_ms=- rtt_avg_ms=- rtt_max_ms=-"
	}
	return fmt.Sprintf("rtt_n=%d rtt_min_ms=%d rtt_avg_ms=%d rtt_max_ms=%d", w.n, w.min, w.sum/w.n, w.max)
}

// rttStat 은 세션의 왕복: 1분 줄의 창과 세션 전체. 받는 고루틴과 기록하는 고루틴이 함께 부른다.
type rttStat struct {
	mu       sync.Mutex
	lastT    uint64
	win, all rttWin
}

// add 는 핑 하나의 꼬리. 퐁이 오지 않으면 앱은 같은 값을 다시 싣는다: 같은 [t] 는 한 번만 센다.
func (r *rttStat) add(t uint64, ms uint16) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if t == r.lastT {
		return
	}
	r.lastT = t
	r.win.add(int64(ms))
	r.all.add(int64(ms))
}

// takeWin 은 창을 내고 비운다.
func (r *rttStat) takeWin() string {
	r.mu.Lock()
	defer r.mu.Unlock()
	s := r.win.format()
	r.win = rttWin{}
	return s
}

func (r *rttStat) total() string {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.all.format()
}
