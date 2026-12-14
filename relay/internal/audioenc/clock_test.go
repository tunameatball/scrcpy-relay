package audioenc

import (
	"bytes"
	"log"
	"strings"
	"testing"
)

// 처음 기준은 세지 않고, 50ms 넘는 어긋남만 resync 로 센다(웹에서 본 +2160ms 뜀의 원천을 가르려고).
func TestClockResyncLog(t *testing.T) {
	var buf bytes.Buffer
	old := log.Writer()
	log.SetOutput(&buf)
	defer log.SetOutput(old)
	var c clock
	const n = 1024
	step := int64(n) * 1_000_000 / SampleRate
	pts := int64(5_000_000)
	for i := 0; i < 10; i++ {
		c.in(pts, n)
		pts += step
	}
	if c.resyncs != 0 || buf.Len() != 0 {
		t.Fatalf("steady: resyncs=%d log=%q", c.resyncs, buf.String())
	}
	c.in(pts+20_000, n) // 20ms 흔들림: 그대로
	if c.resyncs != 0 {
		t.Fatal("jitter counted")
	}
	pts += step
	c.in(pts+2_160_000, n) // 시작 뒤 2.16초 뜀
	if c.resyncs != 1 || !strings.Contains(buf.String(), "audio_enc resync gap_ms=21") || !strings.Contains(buf.String(), " n=1") {
		t.Fatalf("jump: resyncs=%d log=%q", c.resyncs, buf.String())
	}
	if !resyncLog(5) || resyncLog(6) || !resyncLog(100) {
		t.Fatal("throttle")
	}
}
