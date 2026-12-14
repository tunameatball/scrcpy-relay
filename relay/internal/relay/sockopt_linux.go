package relay

import (
	"net"

	"golang.org/x/sys/unix"
)

// setNotSentLowat 은 이 소켓에만 TCP_NOTSENT_LOWAT 을 건다(sysctl 은 건드리지 않는다). 커널 송신 큐에 쌓이는 "아직 안 보낸" 양을 줄인다.
func setNotSentLowat(c *net.TCPConn, n int) {
	if rc, err := c.SyscallConn(); err == nil {
		_ = rc.Control(func(fd uintptr) { _ = unix.SetsockoptInt(int(fd), unix.IPPROTO_TCP, unix.TCP_NOTSENT_LOWAT, n) })
	}
}

// unsentBytes 는 송신 큐에서 아직 보내지 않은 바이트(SIOCOUTQNSD). 모르면 -1.
func unsentBytes(c net.Conn) int64 {
	tc, ok := c.(*net.TCPConn)
	if !ok {
		return -1
	}
	var v int64 = -1
	if rc, err := tc.SyscallConn(); err == nil {
		_ = rc.Control(func(fd uintptr) {
			if n, err := unix.IoctlGetInt(int(fd), unix.SIOCOUTQNSD); err == nil {
				v = int64(n)
			}
		})
	}
	return v
}
