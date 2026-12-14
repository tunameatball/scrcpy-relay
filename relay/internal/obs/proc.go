package obs

// 1분 프로세스 줄: 메모리·GC·고루틴·fd·CPU 와 호스트 UDP 버퍼 오류.
// runtime/metrics 는 세계를 멈추지 않는다(ReadMemStats 는 멈춘다). /proc 이 없는 곳(macOS 등)은 그 칸을 -1 로 둔다.

import (
	"bytes"
	"fmt"
	"math"
	"os"
	"runtime"
	"runtime/metrics"
	"strconv"
	"time"
)

// clkTck 는 /proc/self/stat 의 utime·stime 단위(USER_HZ). 리눅스 x86·arm64 는 늘 100 이다(cgo 없이 sysconf 를 못 부른다).
const clkTck = 100

const (
	mHeapObj      = "/memory/classes/heap/objects:bytes"
	mHeapUnused   = "/memory/classes/heap/unused:bytes"
	mHeapFree     = "/memory/classes/heap/free:bytes"
	mHeapReleased = "/memory/classes/heap/released:bytes"
	mTotal        = "/memory/classes/total:bytes"
	mGCCycles     = "/gc/cycles/total:gc-cycles"
	mGCPauses     = "/sched/pauses/total/gc:seconds"
)

// Proc 는 1분 프로세스 줄을 만든다. 한 고루틴에서만 부른다.
type Proc struct {
	samples   []metrics.Sample
	lastGC    uint64
	lastPause []uint64
	lastCPU   int64 // 틱
	lastFlt   int64 // 큰 페이지 부재(majflt)
	lastAt    time.Time
	lastUDP   map[string]int64
	procRoot  string // 시험용(빈 값이면 /proc)
}

// NewProc 은 지금 값을 기준으로 잡는다(첫 줄의 gc_n·cpu_pct 는 그 뒤 1분 몫).
func NewProc() *Proc { return newProcAt("/proc") }

func newProcAt(root string) *Proc {
	p := &Proc{procRoot: root}
	for _, n := range []string{mHeapObj, mHeapUnused, mHeapFree, mHeapReleased, mTotal, mGCCycles, mGCPauses} {
		p.samples = append(p.samples, metrics.Sample{Name: n})
	}
	p.Line()
	return p
}

func (p *Proc) u64(name string) (uint64, bool) {
	for i := range p.samples {
		if p.samples[i].Name == name && p.samples[i].Value.Kind() == metrics.KindUint64 {
			return p.samples[i].Value.Uint64(), true
		}
	}
	return 0, false
}

func (p *Proc) hist(name string) *metrics.Float64Histogram {
	for i := range p.samples {
		if p.samples[i].Name == name && p.samples[i].Value.Kind() == metrics.KindFloat64Histogram {
			return p.samples[i].Value.Float64Histogram()
		}
	}
	return nil
}

func mb(b uint64) float64 { return float64(b) / (1 << 20) }

// Line 은 `proc rss_mb= heap_mb= heap_sys_mb= go_sys_mb= gc_n= gc_pause_ms_max= goroutines= threads= fds= cpu_pct= maj_flt=
// host_udp_in_err= host_udp_rcvbuf_err= host_udp_sndbuf_err=` (gc_n·gc_pause_ms_max·cpu_pct·maj_flt·host_udp_* 는 지난 줄 뒤로).
func (p *Proc) Line() string {
	metrics.Read(p.samples)
	now := time.Now()
	heapObj, _ := p.u64(mHeapObj)
	unused, _ := p.u64(mHeapUnused)
	free, _ := p.u64(mHeapFree)
	rel, _ := p.u64(mHeapReleased)
	total, _ := p.u64(mTotal)
	gr := runtime.NumGoroutine() // stats 줄 goroutines 와 같은 셈(runtime/metrics 의 것은 시스템 고루틴까지 센다)
	gc, _ := p.u64(mGCCycles)
	gcN := gc - p.lastGC
	p.lastGC = gc
	pauseMax := -1.0
	if h := p.hist(mGCPauses); h != nil {
		pauseMax = 0
		if len(p.lastPause) == len(h.Counts) {
			// 지난 줄 뒤로 수가 는 가장 높은 칸의 위 경계(히스토그램이라 칸 경계만큼 어림)
			for i := len(h.Counts) - 1; i >= 0; i-- {
				if h.Counts[i] > p.lastPause[i] {
					ub := h.Buckets[i+1]
					if math.IsInf(ub, 1) {
						ub = h.Buckets[i]
					}
					pauseMax = ub * 1000
					break
				}
			}
		}
		p.lastPause = append(p.lastPause[:0], h.Counts...)
	}
	rss, threads, cpuPct, majFlt := -1.0, int64(-1), -1.0, int64(-1)
	if b, err := os.ReadFile(p.procRoot + "/self/statm"); err == nil {
		if f := bytes.Fields(b); len(f) > 1 {
			if pages, err := strconv.ParseInt(string(f[1]), 10, 64); err == nil {
				rss = mb(uint64(pages) * uint64(os.Getpagesize()))
			}
		}
	}
	if b, err := os.ReadFile(p.procRoot + "/self/stat"); err == nil {
		if st, ok := parseStat(b); ok {
			threads = st.threads
			if !p.lastAt.IsZero() {
				if el := now.Sub(p.lastAt).Seconds(); el > 0 {
					cpuPct = float64(st.ticks-p.lastCPU) / clkTck / el * 100
				}
				majFlt = st.majFlt - p.lastFlt
			}
			p.lastCPU, p.lastFlt = st.ticks, st.majFlt
		}
	}
	p.lastAt = now
	fds := int64(-1)
	if f, err := os.Open(p.procRoot + "/self/fd"); err == nil {
		if names, err := f.Readdirnames(-1); err == nil {
			fds = int64(len(names)) - 1 // 읽느라 연 이 fd 하나는 뺀다
		}
		f.Close()
	}
	udp := map[string]int64{}
	if b, err := os.ReadFile(p.procRoot + "/net/snmp"); err == nil {
		udp = parseSnmpUDP(b)
	}
	d := func(k string) int64 {
		v, ok := udp[k]
		if !ok {
			return -1
		}
		old, had := p.lastUDP[k]
		if !had {
			return 0
		}
		return v - old
	}
	line := fmt.Sprintf("proc rss_mb=%.1f heap_mb=%.1f heap_sys_mb=%.1f go_sys_mb=%.1f gc_n=%d gc_pause_ms_max=%.2f goroutines=%d threads=%d fds=%d cpu_pct=%.1f maj_flt=%d host_udp_in_err=%d host_udp_rcvbuf_err=%d host_udp_sndbuf_err=%d",
		rss, mb(heapObj), mb(heapObj+unused+free+rel), mb(total), gcN, pauseMax, gr, threads, fds, cpuPct, majFlt,
		d("InErrors"), d("RcvbufErrors"), d("SndbufErrors"))
	if len(udp) > 0 {
		p.lastUDP = udp
	}
	return line
}

type procStat struct{ ticks, majFlt, threads int64 }

// parseStat 은 /proc/self/stat 에서 utime+stime(틱)·majflt·스레드 수. 이름 칸(괄호)에 빈칸이 있을 수 있어 마지막 ')' 뒤부터 센다.
func parseStat(b []byte) (procStat, bool) {
	i := bytes.LastIndexByte(b, ')')
	if i < 0 {
		return procStat{}, false
	}
	f := bytes.Fields(b[i+1:])
	// ')' 뒤 0번이 state(3번 칸): k 번 칸은 f[k-3]. majflt 12, utime 14, stime 15, num_threads 20.
	if len(f) < 18 {
		return procStat{}, false
	}
	var v [4]int64
	for j, k := range []int{12, 14, 15, 20} {
		n, err := strconv.ParseInt(string(f[k-3]), 10, 64)
		if err != nil {
			return procStat{}, false
		}
		v[j] = n
	}
	return procStat{ticks: v[1] + v[2], majFlt: v[0], threads: v[3]}, true
}

// parseSnmpUDP 는 /proc/net/snmp 의 "Udp:" 머리 줄과 값 줄을 짝지은 것.
func parseSnmpUDP(b []byte) map[string]int64 {
	out := map[string]int64{}
	var head [][]byte
	for _, ln := range bytes.Split(b, []byte{'\n'}) {
		if !bytes.HasPrefix(ln, []byte("Udp: ")) {
			continue
		}
		f := bytes.Fields(ln[5:])
		if head == nil {
			head = f
			continue
		}
		for i := 0; i < len(f) && i < len(head); i++ {
			if v, err := strconv.ParseInt(string(f[i]), 10, 64); err == nil {
				out[string(head[i])] = v
			}
		}
		break
	}
	return out
}
