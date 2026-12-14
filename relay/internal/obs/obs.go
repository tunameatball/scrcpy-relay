// Package obs 는 로그 도우미다: 줄 머리 시각(StampWriter), 원자 최대(Max),
// 자주 나는 일을 묶는 문(Gate), 1분 프로세스 줄(Proc). 셈은 원자 몇 개뿐이고 줄을 쓸 때만 할당한다.
package obs

import (
	"io"
	"sync"
	"sync/atomic"
	"time"
)

// StampLayout 은 줄 머리 시각: 날짜·밀리초·시간대가 있는 ISO 8601(규칙 1, 예 2026-12-12T15:36:13.431+09:00).
const StampLayout = "2006-01-02T15:04:05.000-07:00"

// StampWriter 는 log 출력 앞에 시각을 붙인다(log.SetFlags(0) 와 함께). log.Logger 가 줄마다 Write 를 한 번 부른다.
// 시간대는 time.Local(컨테이너는 TZ=Asia/Seoul + time/tzdata). 버퍼를 다시 써서 줄마다 할당하지 않는다.
type StampWriter struct {
	mu  sync.Mutex
	w   io.Writer
	buf []byte
	now func() time.Time // 시험용(nil 이면 time.Now)
}

// NewStampWriter 는 [w] 에 시각 머리를 붙여 쓰는 것을 만든다.
func NewStampWriter(w io.Writer) *StampWriter { return &StampWriter{w: w} }

func (s *StampWriter) Write(p []byte) (int, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := time.Now
	if s.now != nil {
		now = s.now
	}
	s.buf = now().AppendFormat(s.buf[:0], StampLayout)
	s.buf = append(s.buf, ' ')
	s.buf = append(s.buf, p...)
	if _, err := s.w.Write(s.buf); err != nil {
		return 0, err
	}
	if cap(s.buf) > 64<<10 {
		s.buf = nil // 아주 긴 줄(패닉 스택) 뒤에는 큰 버퍼를 놓는다
	}
	return len(p), nil
}

// Max 는 [a] 를 [v] 와 비교해 큰 값으로 둔다(CAS, 고루틴 둘이 겹쳐도 작은 값이 이기지 않는다).
func Max(a *atomic.Int64, v int64) {
	for {
		m := a.Load()
		if v <= m || a.CompareAndSwap(m, v) {
			return
		}
	}
}

// Gate 는 자주 나는 일의 로그를 묶는다: 첫 번과, 그 뒤 [gap] 이 지날 때마다 한 번 Allow 가 참이다. 사이의 일은 부르는 쪽이 센다(n=).
type Gate struct{ last atomic.Int64 }

// Allow 는 지금 한 줄을 써도 되는지. 참이면 시각을 기록한다.
func (g *Gate) Allow(now time.Time, gap time.Duration) bool {
	l := g.last.Load()
	n := now.UnixNano()
	if l != 0 && n-l < int64(gap) {
		return false
	}
	return g.last.CompareAndSwap(l, n)
}

// Counter 는 Gate 와 셈을 함께: 일마다 Hit 를 부르고, 참이면 돌려준 n(지난 줄 뒤로 난 수, 이번 것 포함)으로 한 줄 쓴다.
type Counter struct {
	gate    Gate
	pending atomic.Int64
	Total   atomic.Int64
}

// Hit 는 일 하나를 센다. 줄을 쓸 차례면 (지난 줄 뒤의 수, 참).
func (c *Counter) Hit(now time.Time, gap time.Duration) (int64, bool) {
	c.Total.Add(1)
	c.pending.Add(1)
	if !c.gate.Allow(now, gap) {
		return 0, false
	}
	return c.pending.Swap(0), true
}

// Rewind 는 마지막 줄 시각을 [d] 만큼 앞으로 돌린다(시험용: 10초를 기다리지 않고 다음 줄을 본다).
func (c *Counter) Rewind(d time.Duration) { c.gate.last.Add(-int64(d)) }
