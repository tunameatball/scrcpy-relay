package relay

// UDP 보내기 도우미: 속도 맞추기(토큰 버킷)와 다시 보내기 기억(NACK 에 답한다).

import (
	"encoding/binary"
	"math"
	"sync"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
)

// pacer 는 토큰 버킷: rate 로 채우고 burst 까지 쌓는다.
type pacer struct {
	mu     sync.Mutex
	rate   float64 // bytes/s
	burst  float64
	tokens float64
	last   time.Time
}

func newPacer(mbps float64, burst int) *pacer {
	if mbps <= 0 {
		mbps = 40
	}
	return &pacer{rate: mbps * 1e6 / 8, burst: float64(burst), tokens: float64(burst), last: time.Now()}
}

// Wait 는 n 바이트를 보낼 만큼 토큰이 찰 때까지 잔다. 잔 시간을 돌려준다(로그 pace_wait_ms).
func (p *pacer) Wait(n int) time.Duration {
	p.mu.Lock()
	now := time.Now()
	p.tokens = math.Min(p.burst, p.tokens+now.Sub(p.last).Seconds()*p.rate)
	p.last = now
	p.tokens -= float64(n)
	var sleep time.Duration
	if p.tokens < 0 {
		sleep = time.Duration(-p.tokens / p.rate * float64(time.Second))
	}
	p.mu.Unlock()
	if sleep > 0 {
		time.Sleep(sleep)
	}
	return sleep
}

// resendBuffer 는 최근 프레임의 샤드(인코딩된 바이트)를 기억한다. 프레임 수와 나이로 상한.
type resendBuffer struct {
	mu     sync.Mutex
	max    int
	maxAge time.Duration
	frames map[uint32]*resendFrame
	order  []uint32
}

type resendFrame struct {
	at     time.Time
	shards []proto.VideoShard
	enc    [][]byte
	sent   map[[2]int]int // (block, shard) 다시 보낸 횟수(2번까지 — 다시 보낸 것도 잃을 수 있다)
}

// maxResend 는 샤드 하나를 다시 보내는 최대 횟수(앱은 NACK 를 두 번까지 보낸다).
const maxResend = 2

func newResendBuffer(max int, maxAge time.Duration) *resendBuffer {
	return &resendBuffer{max: max, maxAge: maxAge, frames: map[uint32]*resendFrame{}}
}

func (r *resendBuffer) Put(frame uint32, shards []proto.VideoShard, enc [][]byte) {
	r.mu.Lock()
	defer r.mu.Unlock()
	now := time.Now()
	r.frames[frame] = &resendFrame{at: now, shards: shards, enc: enc, sent: map[[2]int]int{}}
	r.order = append(r.order, frame)
	for len(r.order) > 0 {
		f := r.order[0]
		rf := r.frames[f]
		if len(r.order) > r.max || rf == nil || now.Sub(rf.at) > r.maxAge {
			delete(r.frames, f)
			r.order = r.order[1:]
			continue
		}
		break
	}
}

// Take 는 NACK 한 샤드들의 바이트(다시 보낸 표시를 세운 것). shards 가 비면 그 블록의 데이터 샤드 모두. 같은 샤드는 두 번까지.
func (r *resendBuffer) Take(frame uint32, block uint8, shards []uint16) [][]byte {
	out, _ := r.TakeFound(frame, block, shards)
	return out
}

// TakeFound 는 Take 와 같고, 그 프레임이 아직 기억에 있었는지도 준다(없으면 NACK 놓침 nack_miss_n).
func (r *resendBuffer) TakeFound(frame uint32, block uint8, shards []uint16) ([][]byte, bool) {
	r.mu.Lock()
	defer r.mu.Unlock()
	rf := r.frames[frame]
	if rf == nil {
		return nil, false
	}
	want := map[int]bool{}
	for _, s := range shards {
		want[int(s)] = true
	}
	var out [][]byte
	for i, s := range rf.shards {
		if s.Block != block {
			continue
		}
		if len(shards) == 0 && int(s.Shard) >= int(s.Data) && s.Data > 0 {
			continue
		}
		if len(shards) > 0 && !want[int(s.Shard)] {
			continue
		}
		k := [2]int{int(block), int(s.Shard)}
		if rf.sent[k] >= maxResend {
			continue
		}
		rf.sent[k]++
		b := append([]byte(nil), rf.enc[i]...)
		binary.BigEndian.PutUint16(b[2:], binary.BigEndian.Uint16(b[2:])|proto.FlagResent)
		out = append(out, b)
	}
	return out, true
}
