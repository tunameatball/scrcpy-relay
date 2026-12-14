// Package testutil 은 시험끼리 함께 쓰는 도우미다(시험 데이터, 기다리기, 로그 모으기, 규약 파일 읽기).
// _test.go 에서만 가져온다: 중계기 바이너리에는 들지 않는다.
package testutil

import (
	"bytes"
	"encoding/binary"
	"encoding/json"
	"log"
	"math"
	"os"
	"sync"
	"testing"
	"time"
)

// ProtocolDir 는 relay/internal/<패키지> 에서 본 저장소 맨 위 protocol/ 폴더(go test 는 패키지 폴더에서 돈다).
const ProtocolDir = "../../../protocol"

// PatternData 는 양쪽 시험이 같게 만드는 데이터: i 번째 바이트 = (i·131 + n) mod 251.
func PatternData(n int) []byte {
	d := make([]byte, n)
	for i := range d {
		d[i] = byte((i*131 + n) % 251)
	}
	return d
}

// IDRFrame·PFrame·SPSPPS 는 Annex-B 영상 데이터 흉내(키프레임, 그 밖, 설정).
func IDRFrame(n int) []byte { return append([]byte{0, 0, 0, 1, 0x65}, PatternData(n)...) }
func PFrame(n int) []byte   { return append([]byte{0, 0, 0, 1, 0x41}, PatternData(n)...) }

func SPSPPS() []byte { return []byte{0, 0, 0, 1, 0x67, 0x42, 0, 0x1f, 0, 0, 0, 1, 0x68, 0xce} }

// TestFrames 는 시험용 영상 프레임 30개(10개마다 SPS+IDR 키프레임).
func TestFrames() [][]byte {
	var out [][]byte
	for i := 0; i < 30; i++ {
		n := 900 + i*97
		d := PatternData(n)
		if i%10 == 0 {
			d = append([]byte{0, 0, 0, 1, 0x67, 1, 0, 0, 0, 1, 0x65}, PatternData(13000)...)
		} else {
			d = append([]byte{0, 0, 0, 1, 0x41}, d...)
		}
		out = append(out, d)
	}
	return out
}

// RawFrames 는 raw PCM 시험의 프레임 수.
const RawFrames = 12

// RawFrame 은 raw PCM 프레임 하나. 프레임마다 길이를 조금씩 달리해 자르기 경계도 본다.
func RawFrame(i int) []byte { return PatternData(3840 + i) }

// WaitFor 는 [ok] 가 참이 될 때까지 [timeout] 동안 20ms 마다 본다.
func WaitFor(t *testing.T, what string, timeout time.Duration, ok func() bool) {
	t.Helper()
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		if ok() {
			return
		}
		time.Sleep(20 * time.Millisecond)
	}
	t.Fatalf("timeout waiting for %s", what)
}

// SyncBuf 는 여러 고루틴이 쓰는 로그 버퍼.
type SyncBuf struct {
	mu sync.Mutex
	b  bytes.Buffer
}

func (s *SyncBuf) Write(p []byte) (int, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.b.Write(p)
}

func (s *SyncBuf) String() string {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.b.String()
}

// CaptureLog 는 이 시험 동안 log 출력을 모은다.
func CaptureLog(t *testing.T) *SyncBuf {
	b := &SyncBuf{}
	log.SetOutput(b)
	t.Cleanup(func() { log.SetOutput(os.Stderr) })
	return b
}

// Constants 는 protocol/constants.json(규약 상수의 원본)을 칸마다 읽는다.
func Constants(t *testing.T) map[string]json.RawMessage {
	t.Helper()
	return constantsAt(t, ProtocolDir)
}

func constantsAt(t *testing.T, dir string) map[string]json.RawMessage {
	t.Helper()
	raw, err := os.ReadFile(dir + "/constants.json")
	if err != nil {
		t.Fatal(err)
	}
	var c map[string]json.RawMessage
	if err := json.Unmarshal(raw, &c); err != nil {
		t.Fatal(err)
	}
	return c
}

// CheckInts 는 constants.json 의 [sec] 칸 정수들이 [want] 와 같은지 본다.
func CheckInts(t *testing.T, c map[string]json.RawMessage, sec string, want map[string]int64) {
	t.Helper()
	var m map[string]any
	if err := json.Unmarshal(c[sec], &m); err != nil {
		t.Fatalf("%s: %v", sec, err)
	}
	for k, v := range want {
		got, ok := m[k].(float64)
		if !ok || int64(got) != v {
			t.Errorf("%s.%s: constants.json=%v relay=%d", sec, k, m[k], v)
		}
	}
}

// GameLikePCM 은 소리 부호기 시험·측정의 raw PCM(48kHz 스테레오 s16le, [samples] 샘플). 실제 앱 소리 녹음 대신 흉내 낸다:
// 배경 음악(220·330·660·3100Hz, 4초 주기로 세기가 바뀜, 약 −18dBFS) + 잡음(흰·분홍, 환경음) + 700ms 마다 80ms 효과음(줄어드는 잡음·처프).
// 큰 소리는 −6dBFS 위에서 눌러 깎는다. 같은 [samples] 면 늘 같은 바이트다.
func GameLikePCM(samples int) []byte {
	const sr = 48000
	out := make([]byte, samples*4)
	var seed uint32 = 12345
	rnd := func() float64 {
		seed = seed*1664525 + 1013904223
		return float64(int32(seed)) / float64(1<<31)
	}
	clip := func(x float64) int16 {
		if x > 0.5 {
			x = 0.5 + (x-0.5)*0.3
		} else if x < -0.5 {
			x = -0.5 + (x+0.5)*0.3
		}
		return int16(math.Max(-1, math.Min(1, x)) * 32767)
	}
	var pinkL, pinkR float64
	for i := 0; i < samples; i++ {
		t := float64(i) / sr
		env := 0.6 + 0.4*math.Sin(2*math.Pi*0.25*t)
		bed := 0.10*math.Sin(2*math.Pi*220*t) + 0.06*math.Sin(2*math.Pi*330*t+0.3) +
			0.04*math.Sin(2*math.Pi*660*t) + 0.02*math.Sin(2*math.Pi*3100*t)
		pinkL = 0.97*pinkL + 0.03*rnd()
		pinkR = 0.97*pinkR + 0.03*rnd()
		var fx float64
		if ph := math.Mod(t, 0.7); ph < 0.08 {
			fx = math.Exp(-ph*40) * (0.25*rnd() + 0.2*math.Sin(2*math.Pi*(400+6000*ph)*ph))
		}
		l := env*bed + 0.03*rnd() + 0.2*pinkL + fx
		r := env*bed*0.9 + 0.03*rnd() + 0.2*pinkR + 0.8*fx
		binary.LittleEndian.PutUint16(out[i*4:], uint16(clip(l)))
		binary.LittleEndian.PutUint16(out[i*4+2:], uint16(clip(r)))
	}
	return out
}
