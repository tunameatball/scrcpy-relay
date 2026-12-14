package relay

import (
	"context"
	"encoding/json"
	"io"
	"strings"
	"testing"
	"time"

	"github.com/coder/websocket"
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

// wt end why= 의 까닭 나누기.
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

// 브라우저가 코드 0 으로 닫으면(웹 끊기·탭 닫기 전 close({closeCode:0})) 조작 길이 살아 있어도 wt end why=client_close.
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

// WT→WS 로 내려가면 중계기가 GOP 기억을 다시 넣는다 — WS 에서 다음 키를 기다리지 않고 WT 때의 키(5000 크기 IDR, 16667)부터 이어 받는다.
func TestWTFallbackResync(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	srv := startWTRelay(t, f.Addr(), Config{IdleAfter: 30 * time.Second})
	_, ok := joinResync(t, srv, 0x022b, "wt")
	inst := f.Instance(0)
	inst.SendVideo(proto.ScrcpyConfig, testutil.SPSPPS())
	inst.SendVideo(16667, testutil.IDRFrame(5000))
	sess := dialOK(t, ok)
	r := newWTRecv()
	go r.run(sess)
	testutil.WaitFor(t, "wt frames", 5*time.Second, r.has(func(r *wtRecv) bool { return len(r.frames) >= 2 }))
	inst.SendVideo(33334, testutil.PFrame(700)) // WT 로 간 P
	testutil.WaitFor(t, "wt p", 5*time.Second, r.has(func(r *wtRecv) bool { return len(r.frames) >= 3 }))
	m := webAttach(t, srv, ok)
	testutil.WaitFor(t, "wt switch", 5*time.Second, func() bool { return strings.Contains(logs.String(), "media_switch from=wt to=ws why=ws_attach") })
	inst.SendVideo(50001, testutil.PFrame(701)) // WS 로 가는 첫 실시간 — 이것이 WS 로 바꾸기를 일으킨다
	var heads []uint64
	for len(heads) < 10 {
		x := readMedia(t, m)
		heads = append(heads, x.head)
		if x.head == 50001 {
			break
		}
	}
	has := func(h uint64) bool {
		for _, x := range heads {
			if x == h {
				return true
			}
		}
		return false
	}
	if heads[0] != proto.ScrcpySession|1536 || !has(16667) || !has(33334) || heads[len(heads)-1] != 50001 {
		t.Fatalf("ws heads %x", heads)
	}
	testutil.WaitFor(t, "resync log", 3*time.Second, func() bool { return strings.Contains(logs.String(), "resync why=request:reattach") })
}

// joinResync 는 webJoin·wtJoin 과 같고 W_HELLO 에 "resync":true 를 단다(그리기 규칙을 지키는 웹).
func joinResync(t *testing.T, srv *Server, prefix int, want string) (*websocket.Conn, wOK) {
	t.Helper()
	c := dialWS(t, srv, "/ws")
	h := strings.Replace(string(helloJSON(prefix, "off")), `"want":"ws"`, `"want":"`+want+`","resync":true`, 1)
	wsSend(t, c, proto.TypeWHello, []byte(h))
	var ok wOK
	if err := json.Unmarshal(wsFrame(t, c, proto.TypeWOK), &ok); err != nil {
		t.Fatal(err)
	}
	return c, ok
}
