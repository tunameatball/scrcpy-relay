//go:build !linux

package relay

import "net"

// 맥 시험용: 리눅스가 아니면 걸지 않는다.
func setNotSentLowat(c *net.TCPConn, n int) {}

func unsentBytes(c net.Conn) int64 { return -1 }
