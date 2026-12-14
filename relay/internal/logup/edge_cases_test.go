package logup

import (
	"testing"

	"github.com/tunameatball/scrcpy-relay/relay/internal/fakeadb"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
)

// 닫힌 조각·marks.log 는 COMMIT mode 0 으로 바꾸지 않는다(올린 로그는 지우지 않는다). 같은 크기면 다시 보낸 것으로 본다.
func TestLogCommitDoesNotReplaceUploaded(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	srv := startLogServer(t, f.Addr())
	lc := newLogClient(t, srv)
	name := "seg-000002-20261211-130000.log.gz"
	lc.ok(proto.TypeLogPut, proto.LogReq{Prefix: 0x254f, Name: name, Offset: 0, Data: []byte("first")})
	lc.ok(proto.TypeLogCommit, proto.LogReq{Prefix: 0x254f, Name: name, Mode: 0})
	// 다시 보냄(같은 크기): 받되 바꾸지 않는다.
	lc.ok(proto.TypeLogPut, proto.LogReq{Prefix: 0x254f, Name: name, Offset: 0, Data: []byte("FIRST")})
	if info := lc.ok(proto.TypeLogCommit, proto.LogReq{Prefix: 0x254f, Name: name, Mode: 0}); info.Size != 5 {
		t.Fatalf("%+v", info)
	}
	if b, _ := f.File(logD + "/" + name); string(b) != "first" {
		t.Fatalf("replaced: %q", b)
	}
	if _, ok := f.File(logD + "/" + name + ".part"); ok {
		t.Fatal(".part left")
	}
	// 다른 크기: 거절, 원래 것은 그대로.
	lc.ok(proto.TypeLogPut, proto.LogReq{Prefix: 0x254f, Name: name, Offset: 0, Data: []byte{}})
	if _, e := lc.req(proto.TypeLogCommit, proto.LogReq{Prefix: 0x254f, Name: name, Mode: 0}); e != "exists" {
		t.Fatalf("err=%q", e)
	}
	if b, _ := f.File(logD + "/" + name); string(b) != "first" {
		t.Fatalf("replaced: %q", b)
	}
	// active.log.gz 는 통째로 다시 올리는 것이라 바꿀 수 있다.
	lc2 := newLogClient(t, srv)
	lc2.ok(proto.TypeLogPut, proto.LogReq{Prefix: 0x254f, Name: "active.log.gz", Offset: 0, Data: []byte("a")})
	lc2.ok(proto.TypeLogCommit, proto.LogReq{Prefix: 0x254f, Name: "active.log.gz", Mode: 0})
	lc2.ok(proto.TypeLogPut, proto.LogReq{Prefix: 0x254f, Name: "active.log.gz", Offset: 0, Data: []byte("bb")})
	if info := lc2.ok(proto.TypeLogCommit, proto.LogReq{Prefix: 0x254f, Name: "active.log.gz", Mode: 0}); info.Size != 2 {
		t.Fatalf("%+v", info)
	}
}
