package relay

import (
	"strings"
	"testing"
	"time"

	"github.com/coder/websocket"

	"github.com/tunameatball/scrcpy-relay/relay/internal/fakeadb"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
)

// 아주 느린 기기: 서버가 뜨는 동안 붙은 시청자는 "준비 중" 답을 받고, 그 띄우기는 계속되어 다시 붙으면 된다.
// 답의 앞부분은 옛 웹(0.3.1 이하)이 스스로 다시 붙는 shared_start_failed 여야 한다.
func TestSlowDeviceFirstAttach(t *testing.T) {
	old := joinWait
	joinWait.app, joinWait.web = 100*time.Millisecond, 100*time.Millisecond
	t.Cleanup(func() { joinWait = old })
	f := fakeadb.NewRedroid(t)
	srv := startWebRelay(t, f.Addr(), Config{SharedIdle: 5 * time.Second})
	release := f.HoldServer()
	const app, web = "53524c59 01 00000000 1234 76 3c 01 0000", `{"ver":1,"prefix":7,"maxFps":60,"maxSize":0,"audio":"off","apply":false,"want":"ws"}`
	if typ, p := rawHello(t, srv, app); typ != proto.TypeErr || string(p) != "shared_start_failed: starting" {
		t.Errorf("app: %d %q", typ, p)
	}
	hello := func() *websocket.Conn {
		ws := dialWS(t, srv, "/ws")
		wsSend(t, ws, proto.TypeWHello, []byte(web))
		return ws
	}
	if got := string(wsFrame(t, hello(), proto.TypeErr)); got != "shared_start_failed: starting" {
		t.Errorf("web: %q", got)
	}
	release()
	time.Sleep(300 * time.Millisecond)
	if got := string(wsFrame(t, hello(), proto.TypeWOK)); !strings.Contains(got, `"viewers":1`) {
		t.Errorf("web again: %s", got)
	}
	if typ, _ := rawHello(t, srv, app); typ != proto.TypeOK {
		t.Errorf("app again: %d", typ)
	}
	if f.Instances() != 1 {
		t.Errorf("starts %d, want 1", f.Instances())
	}
}
