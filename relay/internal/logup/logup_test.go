package logup

import (
	"bufio"
	"bytes"
	"net"
	"strings"
	"testing"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/fakeadb"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
	"github.com/tunameatball/scrcpy-relay/relay/internal/testutil"
)

// startLogServer 는 로그 틀만 받는 리스너(중계기 handleConn 의 LOG_* 갈래와 같다: 첫 틀을 10초 안에 읽고 Serve 에 넘긴다).
// 주소를 돌려준다.
func startLogServer(t *testing.T, adbAddr string) string {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { ln.Close() })
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func() {
				_ = c.SetReadDeadline(time.Now().Add(10 * time.Second))
				typ, p, err := proto.ReadFrame(c)
				if err != nil {
					c.Close()
					return
				}
				_ = c.SetReadDeadline(time.Time{})
				Serve(c, typ, p, adbAddr)
			}()
		}
	}()
	return ln.Addr().String()
}

type logClient struct {
	t *testing.T
	c net.Conn
	r *bufio.Reader
}

func newLogClient(t *testing.T, srv string) *logClient {
	c, err := net.Dial("tcp", srv)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { c.Close() })
	return &logClient{t: t, c: c, r: bufio.NewReader(c)}
}

// req 는 틀 하나를 보내고 답을 읽는다: LOG_INFO 면 (info, ""), ERR 면 (_, 까닭).
func (lc *logClient) req(typ byte, r proto.LogReq) (proto.LogInfo, string) {
	lc.t.Helper()
	if err := proto.WriteFrame(lc.c, typ, proto.EncodeLog(typ, r)); err != nil {
		lc.t.Fatal(err)
	}
	_ = lc.c.SetReadDeadline(time.Now().Add(5 * time.Second))
	rt, p, err := proto.ReadFrame(lc.r)
	if err != nil {
		lc.t.Fatalf("no answer: %v", err)
	}
	switch rt {
	case proto.TypeLogInfo:
		info, err := proto.DecodeLogInfo(p)
		if err != nil {
			lc.t.Fatal(err)
		}
		return info, ""
	case proto.TypeErr:
		return proto.LogInfo{}, string(p)
	}
	lc.t.Fatalf("answer type %x", rt)
	return proto.LogInfo{}, ""
}

func (lc *logClient) ok(typ byte, r proto.LogReq) proto.LogInfo {
	lc.t.Helper()
	info, e := lc.req(typ, r)
	if e != "" {
		lc.t.Fatalf("ERR %q", e)
	}
	return info
}

const logD = "/data/local/tmp/viewer-logs/254f"

// PUT(새로·이어서) → COMMIT 바꾸기 → STAT. 한 연결에 여러 번. serverMs 는 중계기 벽시계.
func TestLogPutCommitStat(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	srv := startLogServer(t, f.Addr())
	lc := newLogClient(t, srv)
	a, b := testutil.PatternData(300_000), testutil.PatternData(200_001)
	if info := lc.ok(proto.TypeLogStat, proto.LogReq{Prefix: 0x254f, Name: "active.log.gz"}); info.Size != -1 || info.DirTotal != 0 {
		t.Fatalf("%+v", info)
	}
	before := uint64(time.Now().UnixMilli())
	info := lc.ok(proto.TypeLogPut, proto.LogReq{Prefix: 0x254f, Name: "active.log.gz", Offset: 0, Data: a})
	if info.Size != 300_000 || info.DirTotal != 300_000 || info.ServerMs < before || info.ServerMs > uint64(time.Now().UnixMilli()) {
		t.Fatalf("%+v", info)
	}
	if info := lc.ok(proto.TypeLogPut, proto.LogReq{Prefix: 0x254f, Name: "active.log.gz", Offset: 300_000, Data: b}); info.Size != 500_001 {
		t.Fatalf("%+v", info)
	}
	// 답을 못 받은 앱이 같은 offset 으로 다시 보내도 같은 결과(.part 를 offset 으로 자르고 붙인다).
	if info := lc.ok(proto.TypeLogPut, proto.LogReq{Prefix: 0x254f, Name: "active.log.gz", Offset: 300_000, Data: b}); info.Size != 500_001 {
		t.Fatalf("%+v", info)
	}
	if got, _ := f.File(logD + "/active.log.gz.part"); !bytes.Equal(got, append(append([]byte(nil), a...), b...)) {
		t.Fatalf("part %d bytes", len(got))
	}
	if info := lc.ok(proto.TypeLogCommit, proto.LogReq{Prefix: 0x254f, Name: "active.log.gz", Mode: 0}); info.Size != 500_001 {
		t.Fatalf("%+v", info)
	}
	if _, ok := f.File(logD + "/active.log.gz.part"); ok {
		t.Fatal(".part left after commit")
	}
	if info := lc.ok(proto.TypeLogStat, proto.LogReq{Prefix: 0x254f, Name: "active.log.gz"}); info.Size != 500_001 || info.DirTotal != 500_001 {
		t.Fatalf("%+v", info)
	}
	// offset 이 .part 보다 크면 mismatch(.part 크기).
	lc.ok(proto.TypeLogPut, proto.LogReq{Prefix: 0x254f, Name: "0001.gz", Data: []byte("x")})
	if _, e := lc.req(proto.TypeLogPut, proto.LogReq{Prefix: 0x254f, Name: "0001.gz", Offset: 5, Data: []byte("y")}); e != "mismatch 1" {
		t.Fatalf("ERR %q", e)
	}
	lc.c.Close()
	testutil.WaitFor(t, "logup end", 2*time.Second, func() bool { return strings.Contains(logs.String(), "logup end from=") })
	// 다시 보낸 PUT 도 센다. ERR 로 끝났으면 err= 에 까닭.
	if !strings.Contains(logs.String(), "ops=7 put_bytes=700003 ms=") || !strings.Contains(logs.String(), `err="mismatch 1"`) {
		t.Fatalf("end line:\n%s", logs)
	}
	// 고정 틀만 썼다(fake 가 모르는 명령이면 시험이 실패한다). 올린 파일은 지우지 않았다.
	for _, c := range f.ShellCmds() {
		if strings.HasPrefix(c, "rm -f") || (strings.Contains(c, "rm -f") && !strings.Contains(c, ".in' && stat")) {
			t.Fatalf("deleting command %q", c)
		}
	}
}

// 이어 붙이기는 name 크기가 expect 일 때만. 아니면 ERR mismatch <크기>, .part 는 지우고 name 은 그대로.
func TestLogCommitAppendMismatch(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	srv := startLogServer(t, f.Addr())
	f.SetFile(logD+"/meta.txt", []byte("0123456789"))
	lc := newLogClient(t, srv)
	lc.ok(proto.TypeLogPut, proto.LogReq{Prefix: 0x254f, Name: "meta.txt", Data: []byte("abcde")})
	if info := lc.ok(proto.TypeLogCommit, proto.LogReq{Prefix: 0x254f, Name: "meta.txt", Mode: 1, Expect: 10}); info.Size != 15 {
		t.Fatalf("%+v", info)
	}
	if got, _ := f.File(logD + "/meta.txt"); string(got) != "0123456789abcde" {
		t.Fatalf("%q", got)
	}
	lc.ok(proto.TypeLogPut, proto.LogReq{Prefix: 0x254f, Name: "meta.txt", Data: []byte("zz")})
	if _, e := lc.req(proto.TypeLogCommit, proto.LogReq{Prefix: 0x254f, Name: "meta.txt", Mode: 1, Expect: 10}); e != "mismatch 15" {
		t.Fatalf("ERR %q", e)
	}
	if _, ok := f.File(logD + "/meta.txt.part"); ok {
		t.Fatal(".part not removed after mismatch")
	}
	if got, _ := f.File(logD + "/meta.txt"); string(got) != "0123456789abcde" {
		t.Fatalf("name changed: %q", got)
	}
	// ERR 뒤에는 연결을 닫는다.
	if _, _, err := proto.ReadFrame(lc.r); err == nil {
		t.Fatal("connection open after ERR")
	}
	// 없는 name 에 이어 붙이기(expect 0) 는 새로 만든다. .part 가 없으면 no_part.
	lc2 := newLogClient(t, srv)
	lc2.ok(proto.TypeLogPut, proto.LogReq{Prefix: 0x254f, Name: "0002.gz", Data: []byte("gz")})
	if info := lc2.ok(proto.TypeLogCommit, proto.LogReq{Prefix: 0x254f, Name: "0002.gz", Mode: 1, Expect: 0}); info.Size != 2 {
		t.Fatalf("%+v", info)
	}
	if _, e := lc2.req(proto.TypeLogCommit, proto.LogReq{Prefix: 0x254f, Name: "0002.gz", Mode: 0}); e != "no_part" {
		t.Fatalf("ERR %q", e)
	}
}

// 이름·접두·줄 검사: 셸 명령을 하나도 돌리지 않고 ERR.
func TestLogRejectsBadNameAndPrefix(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	srv := startLogServer(t, f.Addr())
	for _, c := range []struct {
		typ  byte
		r    proto.LogReq
		want string
	}{
		{proto.TypeLogStat, proto.LogReq{Prefix: 1, Name: "../x.gz"}, "bad_name"},
		{proto.TypeLogPut, proto.LogReq{Prefix: 1, Name: "a/b.gz"}, "bad_name"},
		{proto.TypeLogStat, proto.LogReq{Prefix: 1, Name: ".hidden.gz"}, "bad_name"},
		{proto.TypeLogStat, proto.LogReq{Prefix: 1, Name: "-x.gz"}, "bad_name"},
		{proto.TypeLogStat, proto.LogReq{Prefix: 1, Name: "a..gz"}, "bad_name"},
		{proto.TypeLogStat, proto.LogReq{Prefix: 1, Name: "x.txt"}, "bad_name"},
		{proto.TypeLogStat, proto.LogReq{Prefix: 1, Name: "x'; reboot; '.gz"}, "bad_name"},
		{proto.TypeLogStat, proto.LogReq{Prefix: 1, Name: ""}, "bad_name"},
		{proto.TypeLogStat, proto.LogReq{Prefix: 1, Name: strings.Repeat("a", 65) + ".gz"}, "bad_name"},
		{proto.TypeLogCommit, proto.LogReq{Prefix: 1, Name: "active.log.gz.part"}, "bad_name"},
		{proto.TypeLogStat, proto.LogReq{Prefix: 0x7fff, Name: "meta.txt"}, "bad_prefix"},
		{proto.TypeLogMark, proto.LogReq{Prefix: 0xffff, Line: "x"}, "bad_prefix"},
		{proto.TypeLogMark, proto.LogReq{Prefix: 1, Line: "a\nb"}, "bad_line"},
		{proto.TypeLogMark, proto.LogReq{Prefix: 1, Line: ""}, "bad_line"},
		{proto.TypeLogMark, proto.LogReq{Prefix: 1, Line: strings.Repeat("x", 513)}, "bad_line"},
		{proto.TypeLogMark, proto.LogReq{Prefix: 1, Line: "\xff\xfe"}, "bad_line"},
		{proto.TypeLogPut, proto.LogReq{Prefix: 1, Name: "meta.txt", Data: make([]byte, 512<<10+1)}, "bad_frame"},
	} {
		lc := newLogClient(t, srv)
		if _, e := lc.req(c.typ, c.r); e != c.want {
			t.Errorf("%x %q: ERR %q want %q", c.typ, c.r.Name, e, c.want)
		}
	}
	if got := f.ShellCmds(); len(got) != 0 {
		t.Fatalf("shell ran for rejected requests: %q", got)
	}
	for _, ok := range []string{"active.log.gz", "meta.txt", "marks.log", "0001.gz", "x-1_2.gz", strings.Repeat("a", 64) + ".gz"} {
		if !validLogName(ok) {
			t.Errorf("rejected %q", ok)
		}
	}
}

// 파일 하나 32MB, 접두 폴더 256MB 를 넘으면 too_big(중계기 로그에 남긴다).
func TestLogSizeLimits(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	srv := startLogServer(t, f.Addr())
	big := make([]byte, 32<<20-10)
	f.ShareFile(logD+"/active.log.gz.part", big)
	lc := newLogClient(t, srv)
	if info := lc.ok(proto.TypeLogPut, proto.LogReq{Prefix: 0x254f, Name: "active.log.gz", Offset: uint64(len(big)), Data: make([]byte, 10)}); info.Size != 32<<20 {
		t.Fatalf("%+v", info)
	}
	if _, e := lc.req(proto.TypeLogPut, proto.LogReq{Prefix: 0x254f, Name: "active.log.gz", Offset: 32 << 20, Data: []byte{1}}); e != "too_big" {
		t.Fatalf("file limit: %q", e)
	}
	// 폴더 합계: 32MB 조각 여덟 개 = 256MB(바이트는 하나를 함께 쓴다).
	chunk := make([]byte, 32<<20)
	f.RemoveFile(logD + "/active.log.gz.part")
	for i := 0; i < 8; i++ {
		f.ShareFile(logD+"/"+string(rune('a'+i))+".gz", chunk)
	}
	lc2 := newLogClient(t, srv)
	if info := lc2.ok(proto.TypeLogStat, proto.LogReq{Prefix: 0x254f, Name: "a.gz"}); info.Size != 32<<20 || info.DirTotal != 256<<20 {
		t.Fatalf("%+v", info)
	}
	if _, e := lc2.req(proto.TypeLogPut, proto.LogReq{Prefix: 0x254f, Name: "0009.gz", Data: []byte{1}}); e != "too_big" {
		t.Fatalf("dir limit: %q", e)
	}
	lc3 := newLogClient(t, srv)
	if _, e := lc3.req(proto.TypeLogMark, proto.LogReq{Prefix: 0x254f, Line: "m"}); e != "too_big" {
		t.Fatalf("mark dir limit: %q", e)
	}
	if !strings.Contains(logs.String(), "logup too_big from=") || !strings.Contains(logs.String(), "prefix=254f name=0009.gz.part size=1 total=268435457") {
		t.Fatalf("no too_big line:\n%s", logs)
	}
}

// LOG_MARK 는 marks.log 에 한 줄씩 덧붙인다.
func TestLogMarkAppends(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	srv := startLogServer(t, f.Addr())
	lc := newLogClient(t, srv)
	if info := lc.ok(proto.TypeLogMark, proto.LogReq{Prefix: 0x254f, Line: "12:00:01 화면 멈춤"}); info.Size != int64(len("12:00:01 화면 멈춤\n")) || info.ServerMs == 0 {
		t.Fatalf("%+v", info)
	}
	lc.ok(proto.TypeLogMark, proto.LogReq{Prefix: 0x254f, Line: "second"})
	if got, _ := f.File(logD + "/marks.log"); string(got) != "12:00:01 화면 멈춤\nsecond\n" {
		t.Fatalf("%q", got)
	}
	if _, ok := f.File(logD + "/marks.log.in"); ok {
		t.Fatal("temp file left")
	}
}
