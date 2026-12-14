package adb

// adb shell v2(`shell,v2,raw:`)와 sync(`sync:` SEND) — 중계기가 scrcpy 서버를 띄우고(공유 서버) 로그를 올릴 때 쓴다.
// 명령 글은 모두 scrcpy·logup 패키지의 고정 틀에서 만든다(바뀌는 값은 검사한 값뿐).
//
// shell v2 패킷: id u8 · len u32(LE) · data. id 0 stdin, 1 stdout, 2 stderr, 3 exit(1바이트), 4 stdin 닫기.
// sync: "SEND" len(LE) "경로,모드" → "DATA" len data(64KiB 이하) … → "DONE" mtime → 답 "OKAY" 0 또는 "FAIL" len 까닭.

import (
	"bufio"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"time"
)

const (
	ShellStdin      = 0
	ShellStdout     = 1
	ShellStderr     = 2
	ShellExit       = 3
	ShellCloseStdin = 4

	syncDataMax = 64 * 1024
)

// ShellV2 는 `shell,v2,raw:<cmd>` 스트림 하나. ReadPacket 은 한 고루틴에서만 부른다.
type ShellV2 struct {
	s *Stream
	r *bufio.Reader
}

// OpenShellV2 는 shell v2 스트림을 연다(raw: 가상 터미널 없이, stdout·stderr·종료 코드가 따로 온다).
func (a *Conn) OpenShellV2(cmd string, timeout time.Duration) (*ShellV2, error) {
	s, err := a.Open("shell,v2,raw:"+cmd, timeout)
	if err != nil {
		return nil, err
	}
	return &ShellV2{s: s, r: bufio.NewReaderSize(s, 64*1024)}, nil
}

// ReadPacket 은 패킷 하나를 읽는다. 스트림이 끝나면 io.EOF.
func (sh *ShellV2) ReadPacket() (byte, []byte, error) {
	var h [5]byte
	if _, err := io.ReadFull(sh.r, h[:]); err != nil {
		if errors.Is(err, io.ErrUnexpectedEOF) {
			err = io.EOF
		}
		return 0, nil, err
	}
	n := binary.LittleEndian.Uint32(h[1:])
	if n > 4*MaxData {
		return 0, nil, fmt.Errorf("shell v2: packet too large %d", n)
	}
	d := make([]byte, n)
	if _, err := io.ReadFull(sh.r, d); err != nil {
		return 0, nil, err
	}
	return h[0], d, nil
}

func shellPacket(id byte, d []byte) []byte {
	b := make([]byte, 5+len(d))
	b[0] = id
	binary.LittleEndian.PutUint32(b[1:], uint32(len(d)))
	copy(b[5:], d)
	return b
}

// WriteStdin 은 stdin 으로 보낸다(64KiB 씩).
func (sh *ShellV2) WriteStdin(d []byte) error {
	for len(d) > 0 {
		n := min(len(d), syncDataMax)
		if _, err := sh.s.Write(shellPacket(ShellStdin, d[:n])); err != nil {
			return err
		}
		d = d[n:]
	}
	return nil
}

// CloseStdin 은 stdin 을 닫는다(명령이 stdin 끝을 기다릴 때).
func (sh *ShellV2) CloseStdin() error {
	_, err := sh.s.Write(shellPacket(ShellCloseStdin, nil))
	return err
}

func (sh *ShellV2) Close() { sh.s.Close() }

// ShellResult 는 짧은 명령 하나의 결과. Exit 는 종료 코드(종료 패킷 없이 끝나면 -1).
type ShellResult struct {
	Stdout, Stderr string
	Exit           int
}

// ShellV2Run 은 짧은 명령 하나를 돌려 끝까지 읽는다. 출력은 스트림마다 64KiB 까지. [timeout] 안에 안 끝나면 스트림을 닫고 오류.
func (a *Conn) ShellV2Run(cmd string, timeout time.Duration) (ShellResult, error) {
	return a.ShellV2RunMax(cmd, timeout, 64<<10)
}

// ShellV2RunMax 는 ShellV2Run 과 같고 출력 상한만 [max] 바이트다.
func (a *Conn) ShellV2RunMax(cmd string, timeout time.Duration, max int) (ShellResult, error) {
	sh, err := a.OpenShellV2(cmd, timeout)
	if err != nil {
		return ShellResult{Exit: -1}, err
	}
	type result struct {
		r   ShellResult
		err error
	}
	ch := make(chan result, 1)
	go func() {
		var out, errb []byte
		r := ShellResult{Exit: -1}
		for {
			id, d, err := sh.ReadPacket()
			if err != nil {
				r.Stdout, r.Stderr = string(out), string(errb)
				if errors.Is(err, io.EOF) && r.Exit >= 0 {
					err = nil
				} else if errors.Is(err, io.EOF) {
					err = errors.New("shell v2: closed without exit code")
				}
				ch <- result{r, err}
				return
			}
			switch id {
			case ShellStdout:
				if len(out) < max {
					out = append(out, d...)
				}
			case ShellStderr:
				if len(errb) < max {
					errb = append(errb, d...)
				}
			case ShellExit:
				if len(d) > 0 {
					r.Exit = int(d[0])
				}
				// adbd 는 종료 패킷 뒤 스트림을 닫는다. 기다리지 않고 끝낸다.
				r.Stdout, r.Stderr = string(out), string(errb)
				ch <- result{r, nil}
				return
			}
		}
	}()
	t := time.NewTimer(timeout)
	defer t.Stop()
	select {
	case r := <-ch:
		sh.Close()
		return r.r, r.err
	case <-t.C:
		sh.Close()
		<-ch
		return ShellResult{Exit: -1}, errors.New("adb: shell v2 timeout")
	}
}

func syncHeader(id string, n uint32) []byte {
	b := make([]byte, 8)
	copy(b, id)
	binary.LittleEndian.PutUint32(b[4:], n)
	return b
}

// Push 는 `sync:` 로 [data] 를 [path] 에 쓴다(있으면 덮는다). mode 는 0644 같은 권한 비트.
func (a *Conn) Push(path string, data []byte, mode uint32, timeout time.Duration) error {
	if len(path) > 1024 {
		return errors.New("sync: path too long")
	}
	s, err := a.Open("sync:", timeout)
	if err != nil {
		return err
	}
	defer s.Close()
	done := make(chan error, 1)
	go func() { done <- push(s, path, data, mode) }()
	t := time.NewTimer(timeout)
	defer t.Stop()
	select {
	case err := <-done:
		return err
	case <-t.C:
		s.Close()
		<-done
		return errors.New("adb: push timeout")
	}
}

func push(s *Stream, path string, data []byte, mode uint32) error {
	spec := fmt.Sprintf("%s,%d", path, mode)
	first := append(syncHeader("SEND", uint32(len(spec))), spec...)
	// 첫 DATA 는 SEND 와 한 WRTE 에 싣는다(작은 파일은 왕복 하나).
	for {
		n := min(len(data), syncDataMax)
		chunk := append(first, syncHeader("DATA", uint32(n))...)
		chunk = append(chunk, data[:n]...)
		first = nil
		data = data[n:]
		if len(data) == 0 {
			chunk = append(chunk, syncHeader("DONE", uint32(time.Now().Unix()))...)
			if _, err := s.Write(chunk); err != nil {
				return fmt.Errorf("sync write: %w", err)
			}
			break
		}
		if _, err := s.Write(chunk); err != nil {
			return fmt.Errorf("sync write: %w", err)
		}
	}
	var h [8]byte
	if _, err := io.ReadFull(s, h[:]); err != nil {
		return fmt.Errorf("sync reply: %w", err)
	}
	n := binary.LittleEndian.Uint32(h[4:])
	switch string(h[:4]) {
	case "OKAY":
		return nil // 스트림을 닫으면 sync 가 끝난다(QUIT 대신)
	case "FAIL":
		if n > 4096 {
			n = 4096
		}
		msg := make([]byte, n)
		_, _ = io.ReadFull(s, msg)
		return fmt.Errorf("sync: %s", msg)
	}
	return fmt.Errorf("sync: unexpected reply %q", h[:4])
}
