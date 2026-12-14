package relay

// 조작 길의 이음매. 조작 길 = 틀(type u8 · len u32 · payload)을 주고받는 연결 하나: 앱은 TCP 연결(tcpCtrl).
// 웹 조작 길(`/ws`, WS 바이너리 메시지 하나 = 틀 하나)은 ctrlPath 를 하나 더 만들어 startSession 에 넘긴다.

import (
	"bufio"
	"net"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
)

// ctrlPath 는 조작 길 하나. readFrame 은 한 고루틴(ctrlIn)에서만, writeFrame 은 session.cw 를 잡고(sendCtrl) 부른다.
type ctrlPath interface {
	readFrame() (typ byte, payload []byte, err error)
	writeFrame(typ byte, payload []byte) error
	close() error
	remoteAddr() net.Addr
}

// tcpCtrl 은 앱의 조작 TCP 연결(HELLO 를 받은 그 연결).
type tcpCtrl struct {
	c net.Conn
	r *bufio.Reader
}

func newTCPCtrl(c net.Conn) *tcpCtrl { return &tcpCtrl{c: c, r: bufio.NewReader(c)} }

func (t *tcpCtrl) readFrame() (byte, []byte, error) { return proto.ReadFrame(t.r) }

// writeFrame 은 10초 안에 다 써야 한다(앱이 받지 않으면 세션이 오류로 끝난다).
func (t *tcpCtrl) writeFrame(typ byte, p []byte) error {
	_ = t.c.SetWriteDeadline(time.Now().Add(10 * time.Second))
	return proto.WriteFrame(t.c, typ, p)
}

func (t *tcpCtrl) close() error         { return t.c.Close() }
func (t *tcpCtrl) remoteAddr() net.Addr { return t.c.RemoteAddr() }

// sendCtrl 은 조작 길로 틀 하나를 쓴다(여러 고루틴이 부른다: 차례로).
func (ss *session) sendCtrl(typ byte, p []byte) error {
	ss.cw.Lock()
	defer ss.cw.Unlock()
	return ss.ctrl.writeFrame(typ, p)
}

// ctrlIn: 앱 → 기기 조작, PING.
func (ss *session) ctrlIn() error {
	for {
		typ, p, err := ss.ctrl.readFrame()
		if err != nil {
			if ss.isClosed() {
				return nil
			}
			// reason 은 그대로 app_closed(로그를 보는 도구가 이 값에 기댄다), 실제 까닭(EOF·reset·WS close code)은 끝 줄 ctrl_err.
			e := err.Error()
			ss.ctrlErr.Store(&e)
			ss.Close("app_closed")
			return nil
		}
		ss.touch()
		ss.lastCtrl.Store(time.Now().UnixMilli())
		switch typ {
		case proto.TypeCtrl:
			ss.ctrlN.Add(1)
			// 공유 서버: 다른 시청자의 틀과 섞이지 않게 Hub 가 하나씩 넣는다. 서버를 다시 띄우는 중이면 버린다.
			if err := ss.srv.hub.Ctrl(p); err != nil && !ss.ctrlErrLogged {
				ss.ctrlErrLogged = true
				ss.logf("ctrl_drop err=%q", err.Error())
			}
		case proto.TypePing:
			_ = ss.sendCtrl(proto.TypePong, p)
		case proto.TypeImeSet:
			ss.onImeSet(p)
		case proto.TypeImeEdit:
			ss.onImeEdit(p)
		case proto.TypeResync:
			// 다시 맞추기: 시청자가 붙었을 때만(RESYNC=off 면 버린다). 답 틀은 없다.
			if ss.viewer != nil && !ss.srv.cfg.ResyncOff {
				ss.srv.hub.Resync(ss.viewer, "request:"+proto.ResyncWhyName(p))
			}
		case proto.TypeWLog:
			if ss.web != nil {
				ss.webLog(p)
			}
		}
	}
}
