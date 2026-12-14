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

// over: 실시간 패킷만 본다. 미리 넣은 GOP(최대 8MB, 8~11.5Mbps × 키 간격 2.5초)는 바이트·나이 셈에서 뺀다 — 넣었다고 곧바로
// 넘쳐 GOP 를 통째로 버리고 키를 기다리던 것과, 느린 망에서 GOP 를 비우는 동안 나이로 넘치던 것을 막는다.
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
	for _, it := range items {
		it.qat = now
		it.pre = true
		q.items = append(q.items, it)
		q.preBytes += it.size()
	}
	if q.video && waitKey {
		q.skipping = true
	}
	q.mu.Unlock()
	q.signal()
}

// push 는 막히지 않는다. 넘치면 영상은 키프레임까지 건너뛰기, 소리는 오래된 것부터 버린다.
func (q *pktQueue) push(it Item) {
	now := time.Now()
	it.qat = now
	q.mu.Lock()
	if q.video && q.skipping && !it.keep() {
		if !it.key {
			q.dropN++
			q.mu.Unlock()
			return
		}
		q.skipping = false
	}
	q.items = append(q.items, it)
	q.bytes += it.size()
	q.peak = max(q.peak, q.bytes)
	overflow := false
	var ovKB, ovAge int64
	if q.over(now) {
		overflow, ovKB, ovAge = true, int64(q.bytes>>10), q.oldestMs(now)
		if q.video {
			// 세션 메타·설정만 남기고 모두 버린다. 들어온 것이 키프레임이면 그것부터 다시.
			kept := q.items[:0:0]
			q.bytes, q.preBytes = 0, 0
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
			if it.key {
				kept = append(kept, it)
				q.bytes += it.size()
				q.dropN-- // 위에서 함께 셌다
			} else {
				q.skipping = true
				q.skipN++
			}
			q.items = kept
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
	}
	skipN, dropN := q.skipN, q.dropN
	q.mu.Unlock()
	q.signal()
	if overflow {
		// 넘친 때를 남긴다(끝 줄·STATS 합계만으로는 끊김 시각을 맞출 수 없다). hub.mu 안이지만 10초에 한 줄뿐이다.
		if n, ok := q.ov.Hit(now, overflowLogGap); ok {
			kind := "audio"
			if q.video {
				kind = "video"
			}
			log.Printf("session id=%s viewer_overflow kind=%s q_kb=%d q_age_ms=%d n=%d drop_n=%d skip_to_key_n=%d", q.owner, kind, ovKB, ovAge, n, dropN, skipN)
		}
	}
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

func (q *pktQueue) counts() (skipN, dropN int64) {
	q.mu.Lock()
	defer q.mu.Unlock()
	return q.skipN, q.dropN
}
