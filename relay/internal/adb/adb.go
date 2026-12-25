// Package adb 는 Redroid(또는 TCP 로 닿는 안드로이드)의 adbd 에 붙는 최소 adb 클라이언트. CNXN·OPEN·WRTE·OKAY·CLSE 와, 기기가 요구할 때만 AUTH(auth.go)를 쓴다.
// 연결 하나에 스트림 여럿을 싣고, 읽기 고루틴 하나가 local id 로 나눠 준다. adbd 는 스트림마다 OKAY 를 받아야 다음 WRTE 를
// 보내므로(흐름 제어), 받는 쪽이 꺼내 갈 때 OKAY 를 보낸다 — 그래서 스트림마다 1개짜리 채널이면 읽기 고루틴이 막히지 않는다.
// shell v2·sync 는 shell.go.
package adb

import (
	"bufio"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

const (
	aCNXN = 0x4e584e43
	aAUTH = 0x48545541
	aOPEN = 0x4e45504f
	aOKAY = 0x59414b4f
	aCLSE = 0x45534c43
	aWRTE = 0x45545257

	adbVersion = 0x01000001
	// MaxData 는 WRTE 하나의 데이터 상한(CNXN 에 알린다). 큰 쓰기는 이만큼씩 나눈다.
	MaxData = 256 * 1024
)

// 지금 열린 adb 스트림 수(누수 보기용, 1분마다 로그).
var openStreams atomic.Int64

// OpenStreams 는 지금 열린 adb 스트림 수.
func OpenStreams() int64 { return openStreams.Load() }

type adbMsg struct {
	cmd, arg0, arg1 uint32
	data            []byte
}

func writeMsg(w io.Writer, m adbMsg) error {
	var h [24]byte
	var sum uint32
	for _, b := range m.data {
		sum += uint32(b)
	}
	binary.LittleEndian.PutUint32(h[0:], m.cmd)
	binary.LittleEndian.PutUint32(h[4:], m.arg0)
	binary.LittleEndian.PutUint32(h[8:], m.arg1)
	binary.LittleEndian.PutUint32(h[12:], uint32(len(m.data)))
	binary.LittleEndian.PutUint32(h[16:], sum)
	binary.LittleEndian.PutUint32(h[20:], m.cmd^0xffffffff)
	if _, err := w.Write(h[:]); err != nil {
		return err
	}
	if len(m.data) > 0 {
		_, err := w.Write(m.data)
		return err
	}
	return nil
}

func readMsg(r io.Reader) (adbMsg, error) {
	var h [24]byte
	if _, err := io.ReadFull(r, h[:]); err != nil {
		return adbMsg{}, err
	}
	m := adbMsg{
		cmd:  binary.LittleEndian.Uint32(h[0:]),
		arg0: binary.LittleEndian.Uint32(h[4:]),
		arg1: binary.LittleEndian.Uint32(h[8:]),
	}
	n := binary.LittleEndian.Uint32(h[12:])
	if binary.LittleEndian.Uint32(h[20:]) != m.cmd^0xffffffff {
		return adbMsg{}, fmt.Errorf("adb: bad magic for cmd %08x", m.cmd)
	}
	if n > 4*MaxData {
		return adbMsg{}, fmt.Errorf("adb: payload too large %d", n)
	}
	if n > 0 {
		m.data = make([]byte, n)
		if _, err := io.ReadFull(r, m.data); err != nil {
			return adbMsg{}, err
		}
	}
	return m, nil
}

// Conn 은 adbd 와의 TCP 연결 하나.
type Conn struct {
	conn    net.Conn
	banner  string // 기기가 CNXN 에 실은 글
	wmu     sync.Mutex
	mu      sync.Mutex
	streams map[uint32]*Stream
	pending map[uint32]chan *Stream // OPEN 에 대한 답을 기다리는 것(nil = 거절)
	nextID  uint32
	closed  chan struct{}
	once    sync.Once
	err     error
}

// Dial 은 adbd 에 붙어 CNXN 을 주고받는다. 기기가 인증을 요구하면 서명으로 답하고, 허용되지 않은 키면 ErrUnauthorized(auth.go).
func Dial(addr string, timeout time.Duration) (*Conn, error) { return dial(addr, timeout, false) }

// DialViewer 는 시청자가 기다리는 연결의 Dial: 허용되지 않은 키면 기기에 허용 창을 (다시) 띄운다. 창의 답을 기다리지는 않는다.
func DialViewer(addr string, timeout time.Duration) (*Conn, error) { return dial(addr, timeout, true) }

func dial(addr string, timeout time.Duration, viewer bool) (*Conn, error) {
	c, br, banner, err := handshake(addr, timeout, nil)
	if err != nil {
		if errors.Is(err, ErrUnauthorized) {
			ask(addr, timeout, viewer)
		}
		return nil, err
	}
	a := &Conn{conn: c, banner: banner, streams: map[uint32]*Stream{}, pending: map[uint32]chan *Stream{}, nextID: 1, closed: make(chan struct{})}
	go a.readLoop(br)
	return a, nil
}

// Prop 은 기기가 연결할 때 밝힌 값(adbd 는 ro.product.name·model·device 를 싣는다). 없으면 빈 글. 명령을 보내지 않는다.
func (a *Conn) Prop(name string) string { return bannerProp(a.banner, name) }

// bannerProp: "device::ro.product.name=…;ro.product.model=…;ro.product.device=…;features=…"
func bannerProp(banner, name string) string {
	_, props, _ := strings.Cut(strings.TrimRight(banner, "\x00"), "::")
	for _, kv := range strings.Split(props, ";") {
		if k, v, ok := strings.Cut(kv, "="); ok && k == name {
			return v
		}
	}
	return ""
}

type deadliner interface {
	io.Writer
	SetDeadline(time.Time) error
}

// handshake 는 붙어서 기기의 CNXN 을 받을 때까지. 서명이 받아들여지지 않으면 [offer](공개 키 보내기)를 한 번 부르고 기다린다. nil 이면 ErrUnauthorized.
func handshake(addr string, timeout time.Duration, offer func(deadliner) error) (_ net.Conn, _ *bufio.Reader, banner string, err error) {
	c, err := net.DialTimeout("tcp", addr, timeout)
	if err != nil {
		return nil, nil, "", err
	}
	defer func() {
		if err != nil {
			c.Close()
		}
	}()
	if tc, ok := c.(*net.TCPConn); ok {
		_ = tc.SetNoDelay(true)
	}
	_ = c.SetDeadline(time.Now().Add(timeout))
	if err := writeMsg(c, adbMsg{cmd: aCNXN, arg0: adbVersion, arg1: MaxData, data: []byte("host::features=shell_v2\x00")}); err != nil {
		return nil, nil, "", err
	}
	br := bufio.NewReaderSize(c, 64*1024)
	signed := false
	for {
		m, err := readMsg(br)
		if err != nil {
			return nil, nil, "", fmt.Errorf("adb handshake: %w", err)
		}
		switch m.cmd {
		case aCNXN:
			_ = c.SetDeadline(time.Time{})
			return c, br, string(m.data), nil
		case aSTLS:
			return nil, nil, "", errTLS
		case aAUTH:
			switch {
			case !signed:
				sig, err := signToken(m)
				if err != nil {
					return nil, nil, "", err
				}
				signed = true
				_ = c.SetDeadline(time.Now().Add(timeout)) // 키를 처음 만드는 데 걸린 시간은 빼고 센다
				if err := writeMsg(c, adbMsg{cmd: aAUTH, arg0: authSignature, data: sig}); err != nil {
					return nil, nil, "", err
				}
			case offer != nil:
				if err := offer(c); err != nil {
					return nil, nil, "", err
				}
				offer = nil
			default:
				return nil, nil, "", ErrUnauthorized
			}
		}
	}
}

func (a *Conn) send(m adbMsg) error {
	a.wmu.Lock()
	defer a.wmu.Unlock()
	return writeMsg(a.conn, m)
}

func (a *Conn) readLoop(r io.Reader) {
	defer a.Close(errors.New("adb: connection closed"))
	for {
		m, err := readMsg(r)
		if err != nil {
			a.Close(err)
			return
		}
		local := m.arg1
		switch m.cmd {
		case aOKAY:
			a.mu.Lock()
			if ch, ok := a.pending[local]; ok {
				// 스트림을 여기서(읽기 고루틴 안에서) 등록한다. adbd 는 OKAY 바로 뒤에 WRTE 를 보낼 수 있다 —
				// scrcpy 는 소켓을 받자마자 더미 바이트를 쓴다. Open() 이 등록하면 그 사이 WRTE 를 모르는 스트림으로 버렸다.
				delete(a.pending, local)
				s := &Stream{a: a, local: local, remote: m.arg0, in: make(chan []byte, 1), acks: make(chan struct{}, 1), done: make(chan struct{})}
				a.streams[local] = s
				openStreams.Add(1)
				a.mu.Unlock()
				ch <- s
				continue
			}
			s := a.streams[local]
			a.mu.Unlock()
			if s != nil {
				select {
				case s.acks <- struct{}{}:
				default:
				}
			}
		case aCLSE:
			a.mu.Lock()
			if ch, ok := a.pending[local]; ok {
				delete(a.pending, local)
				a.mu.Unlock()
				ch <- nil
				continue
			}
			s := a.streams[local]
			a.mu.Unlock()
			if s != nil {
				s.remoteClosed()
			}
		case aWRTE:
			a.mu.Lock()
			s := a.streams[local]
			a.mu.Unlock()
			if s == nil {
				_ = a.send(adbMsg{cmd: aCLSE, arg0: local, arg1: m.arg0})
				continue
			}
			// 받는 쪽이 꺼내 가면 OKAY 를 보낸다. adbd 는 그 전에 이 스트림으로 더 보내지 않는다.
			select {
			case s.in <- m.data:
			case <-s.done:
			case <-a.closed:
				return
			}
		}
	}
}

// Closed 는 연결이 닫히면 닫히는 채널.
func (a *Conn) Closed() <-chan struct{} { return a.closed }

// Close 는 연결과 모든 스트림을 닫는다. 여러 번 불러도 된다.
func (a *Conn) Close(err error) {
	a.once.Do(func() {
		a.err = err
		close(a.closed)
		a.conn.Close()
		a.mu.Lock()
		live := make([]*Stream, 0, len(a.streams))
		for _, s := range a.streams {
			live = append(live, s)
		}
		for id, ch := range a.pending {
			delete(a.pending, id)
			close(ch)
		}
		a.mu.Unlock()
		// remoteClosed 는 a.mu 를 잡아 맵에서 지운다: 잡은 채 부르면 스스로 막힌다(스트림이 살아 있을 때 연결이 깨지면 읽기 고루틴이 멈췄다).
		for _, s := range live {
			s.remoteClosed()
		}
	})
}

// Open 은 dest(예: localabstract:scrcpy_xxxxxxxx)로 스트림을 연다. 서버가 아직 listen 전이면 CLSE 가 온다.
func (a *Conn) Open(dest string, timeout time.Duration) (*Stream, error) {
	a.mu.Lock()
	id := a.nextID
	a.nextID++
	ch := make(chan *Stream, 1)
	a.pending[id] = ch
	a.mu.Unlock()
	if err := a.send(adbMsg{cmd: aOPEN, arg0: id, data: append([]byte(dest), 0)}); err != nil {
		return nil, err
	}
	select {
	case s, ok := <-ch:
		if !ok {
			return nil, errors.New("adb: closed while opening")
		}
		if s == nil {
			return nil, errClosedByDevice
		}
		return s, nil
	case <-time.After(timeout):
		a.mu.Lock()
		delete(a.pending, id)
		a.mu.Unlock()
		// 그 사이 OKAY 가 왔으면 등록된 스트림을 닫는다(새는 것 막기).
		select {
		case s := <-ch:
			if s != nil {
				s.Close()
			}
		default:
		}
		return nil, errors.New("adb: open timeout")
	case <-a.closed:
		return nil, errors.New("adb: connection closed")
	}
}

var errClosedByDevice = errors.New("adb: stream refused (server not listening yet?)")

// Shell 은 `shell:<cmd>`(옛 raw 방식, 표준출력·오류가 섞인 바이트)를 열어 adbd 가 닫을 때까지 읽는다. 출력은 64KiB 까지.
// [timeout] 안에 안 끝나면 연결을 통째로 닫고(읽기를 깨운다) 오류를 돌려준다 — 짧게 쓰고 버릴 연결에서만 부른다.
func (a *Conn) Shell(cmd string, timeout time.Duration) (string, error) {
	deadline := time.Now().Add(timeout)
	s, err := a.Open("shell:"+cmd, timeout)
	if err != nil {
		return "", err
	}
	type result struct {
		b   []byte
		err error
	}
	ch := make(chan result, 1)
	go func() {
		b, err := io.ReadAll(io.LimitReader(s, 64<<10))
		ch <- result{b, err}
	}()
	t := time.NewTimer(time.Until(deadline))
	defer t.Stop()
	select {
	case r := <-ch:
		s.Close()
		return string(r.b), r.err
	case <-t.C:
		a.Close(errors.New("shell timeout"))
		<-ch
		return "", errors.New("adb: shell timeout")
	}
}

// OpenRetry 는 서버가 listen 할 때까지 [wait] 동안 100ms 마다 다시 연다.
func (a *Conn) OpenRetry(dest string, wait time.Duration, stop <-chan struct{}) (*Stream, error) {
	deadline := time.Now().Add(wait)
	for {
		s, err := a.Open(dest, 3*time.Second)
		if err == nil || !errors.Is(err, errClosedByDevice) || time.Now().After(deadline) {
			return s, err
		}
		select {
		case <-stop:
			return nil, err
		case <-time.After(100 * time.Millisecond):
		}
	}
}

// Stream 은 adb 스트림 하나. Read 는 한 고루틴, Write 는 한 고루틴에서 부른다.
type Stream struct {
	a             *Conn
	local, remote uint32
	in            chan []byte
	acks          chan struct{}
	done          chan struct{}
	once          sync.Once
	buf           []byte
	wmu           sync.Mutex
}

func (s *Stream) remoteClosed() {
	s.once.Do(func() {
		close(s.done)
		openStreams.Add(-1)
		s.a.mu.Lock()
		delete(s.a.streams, s.local)
		s.a.mu.Unlock()
	})
}

// Read 는 io.Reader. 받은 WRTE 하나를 다 꺼내면 OKAY 를 보내 다음 것을 받는다.
func (s *Stream) Read(p []byte) (int, error) {
	if len(s.buf) == 0 {
		select {
		case d := <-s.in:
			s.buf = d
			// 꺼내 간 순간 OKAY: adbd 가 다음 WRTE 를 준비한다(같은 호스트라 왕복은 거의 0).
			if err := s.a.send(adbMsg{cmd: aOKAY, arg0: s.local, arg1: s.remote}); err != nil {
				return 0, err
			}
		case <-s.done:
			select {
			case d := <-s.in:
				s.buf = d
			default:
				return 0, io.EOF
			}
		}
	}
	n := copy(p, s.buf)
	s.buf = s.buf[n:]
	return n, nil
}

// Write 는 WRTE 를 보내고 OKAY 를 기다린다(adb 흐름 제어).
func (s *Stream) Write(p []byte) (int, error) {
	s.wmu.Lock()
	defer s.wmu.Unlock()
	total := 0
	for len(p) > 0 {
		n := len(p)
		if n > MaxData {
			n = MaxData
		}
		select {
		case <-s.done:
			return total, io.ErrClosedPipe
		default:
		}
		if err := s.a.send(adbMsg{cmd: aWRTE, arg0: s.local, arg1: s.remote, data: p[:n]}); err != nil {
			return total, err
		}
		select {
		case <-s.acks:
		case <-s.done:
			return total, io.ErrClosedPipe
		case <-time.After(10 * time.Second):
			return total, errors.New("adb: write ack timeout")
		}
		total += n
		p = p[n:]
	}
	return total, nil
}

// Close 는 이 스트림만 닫는다.
func (s *Stream) Close() error {
	select {
	case <-s.done:
		return nil
	default:
	}
	_ = s.a.send(adbMsg{cmd: aCLSE, arg0: s.local, arg1: s.remote})
	s.remoteClosed()
	return nil
}
