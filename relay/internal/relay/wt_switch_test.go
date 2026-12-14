package relay

import (
	"context"
	"io"
	"strings"
	"testing"
	"time"

	"github.com/quic-go/quic-go"
	"github.com/quic-go/quic-go/http3"
	"github.com/quic-go/webtransport-go"

	"github.com/tunameatball/scrcpy-relay/relay/internal/fakeadb"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
	"github.com/tunameatball/scrcpy-relay/relay/internal/testutil"
)

// 브라우저가 WS 로 일부러 바꾸면(WT 는 버림) 중계기는 그것을 잃음(media_lost)으로 남기지 않는다.
// 남는 줄: wt close why=ws_attach, wt end why=replaced_by_ws, media_switch from=wt to=ws why=ws_attach 하나.
func TestWTSwitchNotLost(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	srv := startWTRelay(t, f.Addr(), Config{})
	_, ok := wtJoin(t, srv, 0x0228, "off", "wt")
	inst := f.Instance(0)
	inst.SendVideo(proto.ScrcpyConfig, testutil.SPSPPS())
	inst.SendVideo(16667, testutil.IDRFrame(5000))
	sess := dialOK(t, ok)
	r := newWTRecv()
	go r.run(sess)
	testutil.WaitFor(t, "wt frames", 5*time.Second, r.has(func(r *wtRecv) bool { return len(r.frames) >= 2 }))
	webAttach(t, srv, ok)
	testutil.WaitFor(t, "wt end", 5*time.Second, func() bool { return strings.Contains(logs.String(), "wt end why=replaced_by_ws") })
	inst.SendVideo(33334, testutil.PFrame(700)) // 보내기가 WS 로 가는지(그 길에서도 잃음 줄이 없어야)
	time.Sleep(200 * time.Millisecond)
	l := logs.String()
	if !strings.Contains(l, "wt close why=ws_attach") || !strings.Contains(l, "media_switch from=wt to=ws why=ws_attach") ||
		strings.Count(l, "media_switch") != 1 || strings.Contains(l, "media_lost") {
		t.Fatalf("log:\n%s", l)
	}
}

// 세션이 끝나 WT 를 닫으면: media_end path=wt, wt end why=session_closed 에 QUIC 칸, media_lost 없음.
func TestWTSessionEndLines(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	srv := startWTRelay(t, f.Addr(), Config{IdleAfter: 30 * time.Second})
	c, ok := wtJoin(t, srv, 0x0229, "off", "wt")
	inst := f.Instance(0)
	inst.SendVideo(proto.ScrcpyConfig, testutil.SPSPPS())
	inst.SendVideo(16667, testutil.IDRFrame(5000))
	sess := dialOK(t, ok)
	r := newWTRecv()
	go r.run(sess)
	testutil.WaitFor(t, "wt frames", 5*time.Second, r.has(func(r *wtRecv) bool { return len(r.frames) >= 2 }))
	c.CloseNow()
	testutil.WaitFor(t, "wt end", 5*time.Second, func() bool { return strings.Contains(logs.String(), "wt end why=session_closed") })
	time.Sleep(100 * time.Millisecond)
	l := logs.String()
	for _, want := range []string{"wt offer=1", "media_attach path=wt n=1", "media_end path=wt ws_attach_n=0 wt_attach_n=1", "rtt_srtt_ms=", "cwnd_kb="} {
		if !strings.Contains(l, want) {
			t.Fatalf("no %q in log:\n%s", want, l)
		}
	}
	if strings.Contains(l, "media_lost") {
		t.Fatalf("media_lost on session end:\n%s", l)
	}
}

// wt end why= 의 까닭 나누기(웹의 [연결 끊기] 가 why=err 로 찍히던 것).
func TestWTErrWhy(t *testing.T) {
	cases := []struct {
		err  error
		want string
	}{
		{nil, "end"},
		{&webtransport.SessionError{Remote: true, ErrorCode: 0, Message: "detach"}, "client_close"},
		{&webtransport.SessionError{Remote: true, ErrorCode: 7}, "peer_close code=7"},
		{&webtransport.SessionError{Remote: false, ErrorCode: 0}, "local_close code=0"},
		{&quic.IdleTimeoutError{}, "idle_timeout"},
		{context.Canceled, "canceled"},
		{quic.ErrStreamClosed, "stream_closed"},
		{&http3.Error{Remote: true, ErrorCode: http3.ErrCodeNoError}, "client_close"},
		{&http3.Error{Remote: true, ErrorCode: 0x33}, "peer_h3_close code=0x33"},
		{&http3.Error{Remote: false, ErrorCode: 0x33}, "local_h3_close code=0x33"},
		{&quic.ApplicationError{Remote: true, ErrorCode: 0}, "client_close"},
		{io.EOF, "err type=*errors.errorString"},
	}
	for _, c := range cases {
		if got := wtErrWhy(c.err); got != c.want {
			t.Errorf("%v: %q, want %q", c.err, got, c.want)
		}
	}
}

// 브라우저가 코드 0 으로 닫으면(웹 끊기·탭 닫기 전 close({closeCode:0})) 조작 길이 살아 있어도 wt end why=client_close(전에는 why=err 로 찍혔다).
func TestWTClientClose(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	srv := startWTRelay(t, f.Addr(), Config{IdleAfter: 30 * time.Second})
	_, ok := wtJoin(t, srv, 0x022a, "off", "wt")
	inst := f.Instance(0)
	inst.SendVideo(proto.ScrcpyConfig, testutil.SPSPPS())
	inst.SendVideo(16667, testutil.IDRFrame(5000))
	sess := dialOK(t, ok)
	r := newWTRecv()
	go r.run(sess)
	testutil.WaitFor(t, "wt frames", 5*time.Second, r.has(func(r *wtRecv) bool { return len(r.frames) >= 2 }))
	if err := sess.CloseWithError(0, "detach"); err != nil {
		t.Fatal(err)
	}
	testutil.WaitFor(t, "wt end", 5*time.Second, func() bool { return strings.Contains(logs.String(), "wt end why=") })
	if l := logs.String(); !strings.Contains(l, "wt end why=client_close") {
		t.Fatalf("log:\n%s", l)
	}
}
