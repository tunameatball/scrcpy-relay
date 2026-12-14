package obs

import (
	"bytes"
	"log"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func TestStampWriter(t *testing.T) {
	var b bytes.Buffer
	w := NewStampWriter(&b)
	w.now = func() time.Time { return time.Date(2026, 12, 12, 15, 36, 13, 431_900_000, time.FixedZone("", 2*3600)) }
	l := log.New(w, "", 0)
	l.Printf("session id=%08x end reason=%s", 0xabc, "idle")
	l.Print("two")
	want := "2026-12-12T15:36:13.431+02:00 session id=00000abc end reason=idle\n2026-12-12T15:36:13.431+02:00 two\n"
	if b.String() != want {
		t.Fatalf("got %q want %q", b.String(), want)
	}
	// 밀리초는 늘 세 자리(UTC 는 +00:00, 시간대 없는 scratch 이미지도 UTC)
	b.Reset()
	w.now = func() time.Time { return time.Date(2026, 12, 12, 6, 36, 13, 5_000_000, time.UTC) }
	l.Print("x")
	if b.String() != "2026-12-12T06:36:13.005+00:00 x\n" {
		t.Fatalf("utc: %q", b.String())
	}
	// 줄마다 할당하지 않는다(버퍼를 다시 쓴다)
	b.Reset()
	w.now = nil
	msg := []byte("abc\n")
	_, _ = w.Write(msg)
	b.Reset()
	if n := testing.AllocsPerRun(100, func() { b.Reset(); _, _ = w.Write(msg) }); n > 0 {
		t.Fatalf("allocs per line %.1f", n)
	}
}

func TestMaxAndCounter(t *testing.T) {
	var a atomic.Int64
	for _, v := range []int64{3, 1, 7, 5} {
		Max(&a, v)
	}
	if a.Load() != 7 {
		t.Fatal(a.Load())
	}
	var c Counter
	t0 := time.Unix(1000, 0)
	if n, ok := c.Hit(t0, 10*time.Second); !ok || n != 1 {
		t.Fatalf("first: %d %v", n, ok)
	}
	for i := 1; i <= 4; i++ {
		if _, ok := c.Hit(t0.Add(time.Duration(i)*time.Second), 10*time.Second); ok {
			t.Fatal("gated")
		}
	}
	// 10초 뒤: 사이의 4 + 이번 1
	if n, ok := c.Hit(t0.Add(11*time.Second), 10*time.Second); !ok || n != 5 {
		t.Fatalf("after gap: %d %v", n, ok)
	}
	if c.Total.Load() != 6 {
		t.Fatal(c.Total.Load())
	}
}

func TestProcLineFake(t *testing.T) {
	root := t.TempDir()
	must := func(err error) {
		if err != nil {
			t.Fatal(err)
		}
	}
	must(os.MkdirAll(filepath.Join(root, "self", "fd"), 0o755))
	must(os.MkdirAll(filepath.Join(root, "net"), 0o755))
	for _, n := range []string{"0", "1", "2"} {
		must(os.WriteFile(filepath.Join(root, "self", "fd", n), nil, 0o644))
	}
	stat := func(utime, stime, maj int) {
		// pid (comm with space) state ppid pgrp session tty tpgid flags minflt cminflt majflt cmajflt utime stime cutime cstime prio nice threads ...
		s := "1 (redroid relay) S 0 1 1 0 -1 4194560 100 0 " + itoa(maj) + " 0 " + itoa(utime) + " " + itoa(stime) + " 0 0 20 0 9 0 5 0\n"
		must(os.WriteFile(filepath.Join(root, "self", "stat"), []byte(s), 0o644))
	}
	snmp := func(in, rcv, snd int) {
		s := "Ip: Forwarding DefaultTTL\nIp: 1 64\nUdp: InDatagrams NoPorts InErrors OutDatagrams RcvbufErrors SndbufErrors\nUdp: 10 0 " +
			itoa(in) + " 20 " + itoa(rcv) + " " + itoa(snd) + "\nUdpLite: InDatagrams\nUdpLite: 0\n"
		must(os.WriteFile(filepath.Join(root, "net", "snmp"), []byte(s), 0o644))
	}
	must(os.WriteFile(filepath.Join(root, "self", "statm"), []byte("1000 2560 300 1 0 500 0\n"), 0o644))
	stat(100, 50, 3)
	snmp(1, 2, 3)
	p := newProcAt(root)
	p.lastAt = time.Now().Add(-10 * time.Second) // 10초 동안
	stat(130, 70, 5)                             // +50 틱 = 0.5초 CPU / 10초 = 5%
	snmp(1, 6, 3)
	line := p.Line()
	for _, want := range []string{"proc rss_mb=", " threads=9 ", " fds=2 ", " maj_flt=2 ", " host_udp_in_err=0 host_udp_rcvbuf_err=4 host_udp_sndbuf_err=0"} {
		if !strings.Contains(line, want) {
			t.Errorf("missing %q in %q", want, line)
		}
	}
	if !regexp.MustCompile(` cpu_pct=(4\.\d|5\.0) `).MatchString(line) {
		t.Errorf("cpu_pct: %q", line)
	}
	if rss := regexp.MustCompile(`rss_mb=(\S+)`).FindStringSubmatch(line); rss == nil || rss[1] == "-1.0" {
		t.Errorf("rss: %q", line)
	}
	// /proc 이 없으면 -1
	q := newProcAt(filepath.Join(root, "none"))
	if l := q.Line(); !strings.Contains(l, "rss_mb=-1.0") || !strings.Contains(l, "fds=-1") || !strings.Contains(l, "host_udp_in_err=-1") {
		t.Errorf("no proc: %q", l)
	}
	if !strings.Contains(q.Line(), " goroutines=") {
		t.Error("goroutines")
	}
}

func itoa(n int) string { return strconv.Itoa(n) }
