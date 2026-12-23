package proto

import "encoding/binary"

// 앱 UDP U_PING 의 길이: 옛 앱은 t 까지, 새 앱은 왕복 꼬리(rtt_t u64 · rtt_ms u16)까지.
const (
	UPingLen     = 16
	UPingTailLen = 26
)

// UPingRTT 는 꼬리에 실린 왕복: 앱이 [rttT] 에 보낸 핑이 [ms] 만에 돌아왔다. 꼬리가 없거나 아직 잰 것이 없으면(rtt_t 0) ok=false.
func UPingRTT(b []byte) (rttT uint64, ms uint16, ok bool) {
	if len(b) < UPingTailLen {
		return 0, 0, false
	}
	rttT = binary.BigEndian.Uint64(b[UPingLen:])
	return rttT, binary.BigEndian.Uint16(b[UPingLen+8:]), rttT != 0
}
