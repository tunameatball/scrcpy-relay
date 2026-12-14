package logup

import (
	"bytes"
	"compress/gzip"
	"io"
	"strings"
	"testing"

	"github.com/tunameatball/scrcpy-relay/relay/internal/fakeadb"
	"github.com/tunameatball/scrcpy-relay/relay/internal/testutil"
)

func gz(t *testing.T, s string) []byte {
	var b bytes.Buffer
	w := gzip.NewWriter(&b)
	_, _ = w.Write([]byte(s))
	_ = w.Close()
	return b.Bytes()
}

// 웹 로그: gzip 멤버를 active.log.gz 에 이어 붙인다(이어 붙인 것도 gzip 하나로 풀린다). 앱 폴더와 섞이지 않는다.
func TestWebLogAppendAndRotate(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	w := NewWebLog(f.Addr(), 0x1bc8)
	defer w.Close("test")
	a, b := gz(t, "line 1\n"), gz(t, "line 2\n")
	info, err := w.Append(a)
	if err != nil || info.Size != int64(len(a)) || info.DirTotal != uint64(len(a)) || info.ServerMs == 0 {
		t.Fatalf("%+v %v", info, err)
	}
	if info, err = w.Append(b); err != nil || info.Size != int64(len(a)+len(b)) {
		t.Fatalf("%+v %v", info, err)
	}
	got, ok := f.File("/data/local/tmp/viewer-logs/web-1bc8/active.log.gz")
	if !ok {
		t.Fatal("no active")
	}
	r, err := gzip.NewReader(bytes.NewReader(got))
	if err != nil {
		t.Fatal(err)
	}
	all, _ := io.ReadAll(r)
	if string(all) != "line 1\nline 2\n" {
		t.Fatalf("%q", all)
	}
	if _, ok := f.File("/data/local/tmp/viewer-logs/1bc8/active.log.gz"); ok {
		t.Fatal("wrote into the app folder")
	}
	// 넘으면 조각으로 옮기고 active 는 새로
	old := WebRotateBytes
	WebRotateBytes = 10
	defer func() { WebRotateBytes = old }()
	if info, err = w.Append(gz(t, "line 3\n")); err != nil || info.Size != 0 {
		t.Fatalf("%+v %v", info, err)
	}
	segs := 0
	for _, c := range f.ShellCmds() {
		if strings.HasPrefix(c, "mv ") && strings.Contains(c, "/web-1bc8/seg-000001-") {
			segs++
		}
		if strings.HasPrefix(c, "rm -f") {
			t.Fatalf("deleting command %q", c)
		}
	}
	if segs != 1 {
		t.Fatalf("rotate mv n=%d cmds=%q", segs, f.ShellCmds())
	}
	if _, ok := f.File("/data/local/tmp/viewer-logs/web-1bc8/active.log.gz"); ok {
		t.Fatal("active left after rotate")
	}
}

func TestWebLogLimits(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	w := NewWebLog(f.Addr(), 0x7fff)
	if _, err := w.Append(gz(t, "x")); err == nil || ErrReason(err) != "bad_prefix" {
		t.Fatalf("%v", err)
	}
	w2 := NewWebLog(f.Addr(), 1)
	if _, err := w2.Append(nil); ErrReason(err) != "bad_frame" {
		t.Fatalf("%v", err)
	}
	if _, err := w2.Append(make([]byte, logMaxPut+1)); ErrReason(err) != "bad_frame" {
		t.Fatalf("%v", err)
	}
}

// 조각 번호는 있는 번호 가운데 가장 큰 것 + 1: 가운데 조각이 빠져도(손으로 지움) 있는 조각을 덮어쓰지 않는다.
func TestWebLogSegNumberSkipsGapAndNeverOverwrites(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	dir := "/data/local/tmp/viewer-logs/web-0042"
	f.SetFile(dir+"/seg-000002-20261211-000000.log.gz", []byte("old2"))
	old := WebRotateBytes
	WebRotateBytes = 1
	defer func() { WebRotateBytes = old }()
	w := NewWebLog(f.Addr(), 0x42)
	defer w.Close("t")
	if info, err := w.Append(gz(t, "x\n")); err != nil || info.Size != 0 {
		t.Fatalf("%+v %v", info, err)
	}
	if b, _ := f.File(dir + "/seg-000002-20261211-000000.log.gz"); string(b) != "old2" {
		t.Fatalf("existing seg changed: %q", b)
	}
	n3 := 0
	for _, c := range f.ShellCmds() {
		if strings.HasPrefix(c, "mv ") && strings.Contains(c, "/seg-000003-") {
			n3++
		}
		if strings.HasPrefix(c, "mv ") && strings.Contains(c, "/seg-000002-") {
			t.Fatalf("would overwrite: %q", c)
		}
	}
	if n3 != 1 {
		t.Fatalf("seg-000003 mv n=%d cmds=%q", n3, f.ShellCmds())
	}
}

// 이어 붙이기는 됐는데 옮기기가 실패하면: 성공(size=active 크기)으로 답하고(다시 보내 두 번 붙지 않게) 로그만 남긴다.
func TestWebLogRotateFailureIsNotAppendFailure(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	f.FailShell("mv '", "mv: busy")
	old := WebRotateBytes
	WebRotateBytes = 1
	defer func() { WebRotateBytes = old }()
	w := NewWebLog(f.Addr(), 0x43)
	defer w.Close("t")
	a := gz(t, "once\n")
	info, err := w.Append(a)
	if err != nil || info.Size != int64(len(a)) {
		t.Fatalf("%+v %v", info, err)
	}
	if b, _ := f.File("/data/local/tmp/viewer-logs/web-0043/active.log.gz"); !bytes.Equal(b, a) {
		t.Fatalf("active %d bytes", len(b))
	}
	if !strings.Contains(logs.String(), "logup web_rotate_fail prefix=0043") {
		t.Fatalf("log:\n%s", logs)
	}
}

// web-* 폴더 모두의 합 상한(다른 접두 폴더까지 센다).
func TestWebLogAllFoldersCap(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	f.SetFile("/data/local/tmp/viewer-logs/web-0001/active.log.gz", make([]byte, 3000))
	f.SetFile("/data/local/tmp/viewer-logs/web-0002/seg-000001-x.log.gz", make([]byte, 2000))
	f.SetFile("/data/local/tmp/viewer-logs/1bc8/active.log.gz", make([]byte, 50_000)) // 앱 폴더는 세지 않는다
	old := WebAllMaxBytes
	WebAllMaxBytes = 6 << 10 // 6KiB: 3KiB + 2KiB 가 이미 있다
	defer func() { WebAllMaxBytes = old }()
	w := NewWebLog(f.Addr(), 0x3)
	defer w.Close("t")
	if _, err := w.Append(make([]byte, 1500)); ErrReason(err) != "too_big" {
		t.Fatalf("want too_big, got %v", err)
	}
	if _, err := w.Append(make([]byte, 500)); err != nil {
		t.Fatalf("small one should fit: %v", err)
	}
}
