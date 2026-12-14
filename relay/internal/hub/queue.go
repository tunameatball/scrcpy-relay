package hub

// 시청자 대기열: 넣기는 막히지 않고, 넘치면 영상은 다음 키프레임까지 건너뛰고 소리는 오래된 것부터 버린다.

import (
	"log"
	"sync"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/obs"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
)

// overflowLogGap: 넘침 줄(viewer_overflow)은 시청자·대기열마다 첫 번과 그 뒤 10초에 한 줄(사이의 넘침은 n= 에 센다).
const overflowLogGap = 10 * time.Second

const (
	qVideo byte = iota
	qAudio
	qAudioCodec // 소리 스트림의 첫 u32(코덱 id). 버리지 않는다
)

// Item 은 대기열 한 칸: 영상·소리 패킷 또는 소리 코덱(소리 스트림의 첫 u32).
type Item struct {
	kind  byte
	p     proto.Packet
	codec uint32
	key   bool
	pre   bool      // 붙을 때 먼저 넣은 기억(메타·설정·GOP): 넘침 셈에 넣지 않는다
	qat   time.Time // 대기열에 들어간 때(나이 상한)
}

// Packet 은 영상·소리 패킷(코덱 칸이면 빈 패킷).
func (it Item) Packet() proto.Packet { return it.p }

// Prefilled 는 붙을 때 먼저 넣은 기억(메타·설정·GOP)인가. 그 패킷의 At 은 서버에서 온 때라 보낸 나이(relay_age_max_ms)에 넣지 않는다.
func (it Item) Prefilled() bool { return it.pre }

// Codec 은 소리 코덱 칸이면 (코덱 id, true).
func (it Item) Codec() (uint32, bool) { return it.codec, it.kind == qAudioCodec }

func (it Item) keep() bool {
	// 넘쳐도 버리지 않는 것: 세션 메타·설정 패킷·코덱(작고, 뒤의 키프레임을 풀려면 있어야 한다).
	return it.kind == qAudioCodec || it.p.IsMeta() || it.p.IsConfig()
}

func (it Item) size() int {
	if it.kind == qAudioCodec {
		return 4
	}
	return it.p.WireLen()
}

// pktQueue 는 시청자 하나의 영상 또는 소리 대기열.
type pktQueue struct {
	mu       sync.Mutex
	items    []Item
	bytes    int // 실시간 패킷만(미리 넣은 GOP 는 preBytes)
	preBytes int
	wake     chan struct{}
	video    bool
	skipping bool // 영상: 다음 키프레임까지 건너뛴다
	maxBytes int
	maxAge   time.Duration

	skipN int64 // 건너뛰기를 시작한 횟수(skip_to_key_n)
	dropN int64 // 버린 패킷 수
	replN int64 // 다시 맞추기로 비운 패킷 수(버림 셈 밖)

	// 먼저 넣은 것(pre) 비우기 재기(cap_bps): 남은 수, 넣은 때·바이트, 마지막으로 잰 속도(bps, 0 은 없음)
	preN     int
	preStart time.Time
	preTotal int
	cap      int64

	owner string      // 로그용(시청자 이름 = session id)
	peak  int         // 지난 takePeak 뒤로 실시간 바이트 최대
	ov    obs.Counter // 넘침 줄 묶기
}

func (q *pktQueue) takePeak() int {
	q.mu.Lock()
	defer q.mu.Unlock()
	p := q.peak
	q.peak = q.bytes
	return p
}

// oldestMs 는 가장 오래된 실시간 패킷이 대기열에 든 지(ms, q.mu).
func (q *pktQueue) oldestMs(now time.Time) int64 {
	for i := range q.items {
		if !q.items[i].pre {
			return now.Sub(q.items[i].qat).Milliseconds()
		}
	}
	return 0
}

func newPktQueue(video bool, maxBytes int, maxAge time.Duration) *pktQueue {
	return &pktQueue{wake: make(chan struct{}, 1), video: video, maxBytes: maxBytes, maxAge: maxAge}
}

func (q *pktQueue) signal() {
	select {
	case q.wake <- struct{}{}:
	default:
	}
}

// over: 실시간 패킷만 본다. 미리 넣은 GOP(최대 8MB, 8~11.5Mbps × 키 간격 2.5초)는 바이트·나이 셈에서 뺀다 — 넣자마자
// 넘쳐 GOP 를 통째로 버리거나, 느린 망에서 GOP 를 비우는 동안 나이로 넘치지 않게.
// GOP 를 못 비워 실시간 패킷이 2초 넘게 밀리면 그때 넘친다(그 시청자만 다음 키프레임으로).
func (q *pktQueue) over(now time.Time) bool {
	if q.bytes > q.maxBytes {
		return true
	}
	for i := range q.items {
		if !q.items[i].pre {
			return now.Sub(q.items[i].qat) > q.maxAge
		}
	}
	return false
}

func (q *pktQueue) sub(it Item) {
	if it.pre {
		q.preBytes -= it.size()
	} else {
		q.bytes -= it.size()
	}
}

// prefill 은 붙을 때 기억한 것을 넘침 셈 밖으로 넣는다. 영상 GOP 가 없으면 키프레임까지 건너뛴다(건너뛰기 횟수에는 넣지 않는다).
func (q *pktQueue) prefill(items []Item, waitKey bool) {
	q.mu.Lock()
	now := time.Now()
	if q.preN == 0 {
		q.preStart, q.preTotal = now, 0
	}
	for _, it := range items {
		it.qat = now
		it.pre = true
		q.items = append(q.items, it)
		q.preBytes += it.size()
		q.preTotal += it.size()
		q.preN++
	}
	if len(items) == 0 && q.preN == 0 {
		q.preStart = time.Time{}
	}
	if q.video && waitKey {
		q.skipping = true
	}
	q.mu.Unlock()
	q.signal()
}

// push 는 막히지 않는다. 넘치면 영상은 키프레임까지 건너뛰기, 소리는 오래된 것부터 버린다.
func (q *pktQueue) push(it Item) { q.pushAsk(it, false) }

// pushAsk 는 push 와 같되, [ask] 이고 영상 대기열이 넘쳐 건너뛰기를 시작할 차례면(들어온 것이 키프레임이 아니면) 아무것도
// 버리지 않고 true 를 돌려준다. 부르는 쪽(hub.mu 안)이 다시 맞추기(replace) 또는 지금처럼 건너뛰기(overflowSkip)로 마무리한다.
func (q *pktQueue) pushAsk(it Item, ask bool) bool {
	now := time.Now()
	it.qat = now
	q.mu.Lock()
	if q.video && q.skipping && !it.keep() {
		if !it.key {
			q.dropN++
			q.mu.Unlock()
			return false
		}
		q.skipping = false
	}
	q.items = append(q.items, it)
	q.bytes += it.size()
	q.peak = max(q.peak, q.bytes)
	if !q.over(now) {
		q.mu.Unlock()
		q.signal()
		return false
	}
	if q.video && ask && !it.key {
		q.mu.Unlock()
		q.signal()
		return true
	}
	ovKB, ovAge := int64(q.bytes>>10), q.oldestMs(now)
	if q.video {
		q.overflowVideoLocked(it.key, now)
	} else {
		for q.over(now) {
			i := 0
			for i < len(q.items) && (q.items[i].keep() || q.items[i].pre) {
				i++
			}
			if i == len(q.items) {
				for j := range q.items {
					q.items[j].qat = now
				}
				break
			}
			q.sub(q.items[i])
			q.items = append(q.items[:i], q.items[i+1:]...)
			q.dropN++
		}
	}
	q.mu.Unlock()
	q.signal()
	q.logOverflow(now, ovKB, ovAge)
	return false
}

// overflowVideoLocked 는 영상 넘침: 세션 메타·설정만 남기고 모두 버린다. 마지막에 들어온 것이 키프레임([lastKey])이면 그것부터 다시,
// 아니면 다음 키프레임까지 건너뛴다(q.mu).
func (q *pktQueue) overflowVideoLocked(lastKey bool, now time.Time) {
	var last Item
	if lastKey {
		last = q.items[len(q.items)-1]
	}
	kept := q.items[:0:0]
	q.bytes, q.preBytes, q.preN, q.preStart = 0, 0, 0, time.Time{}
	for _, x := range q.items {
		if x.keep() {
			x.qat = now
			x.pre = false
			kept = append(kept, x)
			q.bytes += x.size()
		} else {
			q.dropN++
		}
	}
	if lastKey {
		kept = append(kept, last)
		q.bytes += last.size()
		q.dropN-- // 위에서 함께 셌다
	} else {
		q.skipping = true
		q.skipN++
	}
	q.items = kept
}

// overflowSkip 은 pushAsk 가 넘침을 돌려준 뒤 다시 맞추지 않기로 했을 때: 지금까지와 같은 건너뛰기(다시 맞추기 판단이 기다리기).
func (q *pktQueue) overflowSkip() {
	now := time.Now()
	q.mu.Lock()
	ovKB, ovAge := int64(q.bytes>>10), q.oldestMs(now)
	q.overflowVideoLocked(false, now)
	q.mu.Unlock()
	q.signal()
	q.logOverflow(now, ovKB, ovAge)
}

// logOverflow 는 넘친 때를 남긴다(끝 줄·STATS 합계만으로는 끊김 시각을 맞출 수 없다). hub.mu 안이지만 10초에 한 줄뿐이다.
func (q *pktQueue) logOverflow(now time.Time, ovKB, ovAge int64) {
	if n, ok := q.ov.Hit(now, overflowLogGap); ok {
		skipN, dropN := q.counts()
		kind := "audio"
		if q.video {
			kind = "video"
		}
		log.Printf("session id=%s viewer_overflow kind=%s q_kb=%d q_age_ms=%d n=%d drop_n=%d skip_to_key_n=%d", q.owner, kind, ovKB, ovAge, n, dropN, skipN)
	}
}

// replace 는 다시 맞추기: 세션 메타·설정은 두고 나머지 영상을 비운 뒤 [items](영상 설정 · GOP)를 먼저 넣은 것(pre, 넘침 셈 밖)으로
// 넣고 건너뛰기를 그친다. 비운 것은 버림(drop_n)이 아니라 replN 에 센다. 넣은 바이트를 돌려준다.
func (q *pktQueue) replace(items []Item) int {
	now := time.Now()
	q.mu.Lock()
	kept := q.items[:0:0]
	q.bytes, q.preBytes, q.preN = 0, 0, 0
	for _, x := range q.items {
		if !x.keep() {
			q.replN++
			continue
		}
		kept = append(kept, x)
		if x.pre {
			q.preBytes += x.size()
			q.preN++
		} else {
			q.bytes += x.size()
		}
	}
	q.items = kept
	n := 0
	for _, it := range items {
		it.qat = now
		it.pre = true
		q.items = append(q.items, it)
		q.preBytes += it.size()
		q.preN++
		n += it.size()
	}
	q.preStart, q.preTotal = now, q.preBytes
	q.skipping = false
	q.mu.Unlock()
	q.signal()
	return n
}

// preLeft 는 먼저 넣은 것(붙을 때·다시 맞춘 GOP)이 아직 남았는지(busy).
func (q *pktQueue) preLeft() bool {
	q.mu.Lock()
	defer q.mu.Unlock()
	return q.preN > 0
}

// capBps 는 이 시청자가 먼저 넣은 것을 비운 속도(bps, 0 은 잰 적 없음). 다시 맞추기 판단의 cap_bps.
func (q *pktQueue) capBps() int64 {
	q.mu.Lock()
	defer q.mu.Unlock()
	return q.cap
}

// pop 은 하나를 꺼낸다. done 이 닫히면 false.
func (q *pktQueue) pop(done <-chan struct{}) (Item, bool) {
	for {
		q.mu.Lock()
		if len(q.items) > 0 {
			it := q.items[0]
			q.items[0] = Item{}
			q.items = q.items[1:]
			q.sub(it)
			if it.pre {
				q.prePopped()
			}
			q.mu.Unlock()
			return it, true
		}
		q.mu.Unlock()
		select {
		case <-q.wake:
		case <-done:
			return Item{}, false
		}
	}
}

// prePopped 는 먼저 넣은 것 하나를 꺼냈을 때(q.mu). 마지막 것이면 먼저 넣은 바이트 ÷ 넣고서 지금까지 = 비운 속도(cap)를 잰다.
// 50ms 안에 비웠으면(작은 GOP·소켓 버퍼) 속도를 알 수 없어 앞 값을 둔다.
func (q *pktQueue) prePopped() {
	q.preN--
	if q.preN > 0 || !q.video || q.preStart.IsZero() {
		return
	}
	if d := time.Since(q.preStart); d >= capMinDrain {
		q.cap = int64(q.preTotal) * 8 * int64(time.Second) / int64(d)
	}
	q.preStart = time.Time{}
}

func (q *pktQueue) counts() (skipN, dropN int64) {
	q.mu.Lock()
	defer q.mu.Unlock()
	return q.skipN, q.dropN
}
