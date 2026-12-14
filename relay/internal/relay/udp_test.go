package relay

import (
	"testing"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
)

func TestResendOnceAndLimits(t *testing.T) {
	r := newResendBuffer(2, time.Hour)
	shards, _ := proto.ShardFrame(1, 1, 0, 3000, make([]byte, 3000), 0)
	enc := make([][]byte, len(shards))
	for i, s := range shards {
		enc[i] = s.Encode()
	}
	r.Put(1, shards, enc)
	all := r.Take(1, 0, nil)
	if len(all) != int(shards[0].Data) {
		t.Fatalf("take all data shards: %d", len(all))
	}
	if all[0][3]&proto.FlagResent == 0 {
		t.Fatal("resent flag not set")
	}
	if len(r.Take(1, 0, []uint16{0})) != 1 {
		t.Fatal("second resend of a shard should be allowed")
	}
	if len(r.Take(1, 0, []uint16{0})) != 0 {
		t.Fatal("same shard resent three times")
	}
	r.Put(2, shards, enc)
	r.Put(3, shards, enc)
	if r.Take(1, 0, []uint16{1}) != nil {
		t.Fatal("frame 1 should be evicted (max 2)")
	}
}

func TestPacerRate(t *testing.T) {
	p := newPacer(8, 1000) // 1 MB/s
	start := time.Now()
	for i := 0; i < 50; i++ {
		p.Wait(1000)
	}
	if el := time.Since(start); el < 40*time.Millisecond || el > 200*time.Millisecond {
		t.Fatalf("50KB at 1MB/s took %s", el)
	}
}
