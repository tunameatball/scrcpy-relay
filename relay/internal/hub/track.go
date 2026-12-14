package hub

// 시청자별 소리 꼴(PROTOCOL.md "Shared server · attach" 소리). 공유 서버는 늘 raw PCM 을 보내고, 시청자는 raw·flac·opus 중 하나를 받는다.
// 쓰는 꼴마다 트랙 하나(Hub.tracks): raw 는 그대로, flac·opus 는 부호기 하나를 그 꼴을 고른 시청자 모두가 나눠 쓴다.
// 그 꼴의 마지막 시청자가 나가면 부호기를 멈춘다(pruneTracksLocked).

import (
	"fmt"
	"log"
	"strconv"
	"sync"
	"sync/atomic"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/audioenc"
	"github.com/tunameatball/scrcpy-relay/relay/internal/obs"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
)

// audioTrack 은 시청자에게 보내는 소리 꼴 하나. 공유 서버의 raw 패킷을 받아 그 꼴의 패킷으로 바꾼다.
// feed 는 hub.mu 안에서 부르므로 막히면 안 된다: raw 는 곧바로 돌려주고, 부호기 트랙은 제 고루틴에 넘긴 뒤 nil 을 돌려주고
// 부호화한 것을 hub.mu 를 잡고 시청자 대기열에 넣는다(deliverAudio).
type audioTrack interface {
	codec() uint8                       // attach audioCodec 값(OK 에 싣는다)
	streamCodec(src uint32) uint32      // 시청자 소리 스트림의 첫 u32(scrcpy 코덱 id)
	feed(p proto.Packet) []proto.Packet // 공유 서버 패킷 하나 → 이 꼴의 패킷들(부호기 트랙은 늘 nil)
	config() *proto.Packet              // 늦게 붙는 시청자에게 먼저 보낼 설정 패킷(없으면 nil)
	reset()                             // 서버를 다시 띄울 때
	stop()                              // 마지막 시청자가 나갔을 때(hub.mu)
}

// rawTrack: raw PCM 그대로.
type rawTrack struct{ conf *proto.Packet }

func (t *rawTrack) codec() uint8                  { return proto.AudioCodecRaw }
func (t *rawTrack) streamCodec(src uint32) uint32 { return src }
func (t *rawTrack) config() *proto.Packet         { return t.conf }
func (t *rawTrack) reset()                        { t.conf = nil }
func (t *rawTrack) stop()                         {}
func (t *rawTrack) feed(p proto.Packet) []proto.Packet {
	if p.IsConfig() {
		t.conf = &p
	}
	return []proto.Packet{p}
}

// encInLen 은 부호기 고루틴 앞 대기 칸 수(raw 패킷 64개 = 1.4초). 넘치면 그 raw 패킷을 버리고 센다(enc_drop).
const encInLen = 64

type encIn struct {
	p     proto.Packet
	reset bool
}

// encTrack: raw → FLAC·Opus. 부호기는 제 고루틴 하나에서만 돈다.
type encTrack struct {
	h    *Hub
	c    uint8
	name string
	enc  audioenc.Encoder
	conf proto.Packet
	in   chan encIn
	done chan struct{} // 고루틴이 끝나면 닫힌다
	once sync.Once

	encNs, encN, outBytes, dropN atomic.Int64
	dropLog                      obs.Counter // drop 줄 묶기
	// 1분 stats 줄의 cpu(EncoderStats 만 쓴다, hub.mu)
	lastNs int64
	lastAt time.Time
}

func newEncTrack(h *Hub, c uint8) (*encTrack, error) {
	var enc audioenc.Encoder
	var err error
	switch c {
	case proto.AudioCodecFlac:
		enc, err = audioenc.NewFlac()
	case proto.AudioCodecOpus:
		enc, err = audioenc.NewOpus()
	default:
		return nil, fmt.Errorf("no encoder for audio codec %d", c)
	}
	if err != nil {
		return nil, err
	}
	t := &encTrack{h: h, c: c, name: proto.AudioCodecName(c), enc: enc, in: make(chan encIn, encInLen), done: make(chan struct{}), lastAt: time.Now()}
	t.conf = proto.Packet{Head: proto.ScrcpyConfig, N: uint32(len(enc.Config())), Data: enc.Config(), At: time.Now()}
	go t.run()
	return t, nil
}

func (t *encTrack) codec() uint8          { return t.c }
func (t *encTrack) config() *proto.Packet { return &t.conf }

func (t *encTrack) streamCodec(src uint32) uint32 {
	if src != proto.CodecRaw {
		return src // 0 꺼짐·1 오류는 그대로 알린다
	}
	if t.c == proto.AudioCodecFlac {
		return proto.CodecFlac
	}
	return proto.CodecOpus
}

func (t *encTrack) feed(p proto.Packet) []proto.Packet {
	if p.IsConfig() || t.h.acodec != proto.CodecRaw {
		return nil // raw 에는 설정 패킷이 없다. raw 가 아니면 부호화할 수 없다
	}
	select {
	case t.in <- encIn{p: p}:
	default:
		n := t.dropN.Add(1)
		// 첫 줄 뒤로는 10초에 한 줄로 묶는다: n=누적, in_10s=지난 줄 뒤로
		if k, ok := t.dropLog.Hit(time.Now(), 10*time.Second); ok {
			if n == 1 {
				log.Printf("%s_enc drop first=1 queue=%d", t.name, encInLen)
			} else {
				log.Printf("%s_enc drop n=%d in_10s=%d queue=%d", t.name, n, k, encInLen)
			}
		}
	}
	return nil
}

// reset: 다시 띄운 서버의 pts 로 다시 센다(차례를 지키려고 같은 칸으로 보낸다). 부호기 상태·설정 패킷은 그대로 — 앱 디코더는 이어 푼다.
func (t *encTrack) reset() {
	select {
	case t.in <- encIn{reset: true}:
	default: // 꽉 찼으면 pts 어긋남(50ms 넘음)으로 스스로 다시 센다
	}
}

func (t *encTrack) stop() {
	t.once.Do(func() { close(t.in) })
}

func (t *encTrack) run() {
	defer close(t.done)
	defer t.enc.Close()
	var errN int
	for it := range t.in {
		if it.reset {
			t.enc.Resync()
			continue
		}
		t0 := time.Now()
		frames, err := t.enc.Encode(it.p.Head&ptsMask, it.p.Data)
		d := time.Since(t0)
		t.encNs.Add(d.Nanoseconds())
		t.encN.Add(1)
		if err != nil {
			if errN++; errN == 1 || errN%1000 == 0 {
				log.Printf("%s_enc error n=%d err=%q", t.name, errN, err.Error())
			}
		}
		outs := make([]proto.Packet, len(frames))
		var nb int
		for i, f := range frames {
			outs[i] = proto.Packet{Head: f.Pts & ptsMask, N: uint32(len(f.Data)), Data: f.Data, At: it.p.At}
			nb += len(f.Data)
		}
		t.outBytes.Add(int64(nb))
		t.h.deliverAudio(t, outs, d)
	}
}

// ptsMask: scrcpy 머리 u64 의 pts 칸(위 세 비트는 세션·설정·키 비트).
const ptsMask = proto.ScrcpyKey - 1

// trackFor 는 바라는 꼴의 트랙(hub.mu). 없으면 만든다. 부호기를 못 만들면(이 빌드에 없음·초기화 실패) raw 를 준다 —
// attach OK 는 실제로 받는 꼴을 알린다.
func (h *Hub) trackFor(want uint8) audioTrack {
	if t := h.tracks[want]; t != nil {
		return t
	}
	if want == proto.AudioCodecFlac || want == proto.AudioCodecOpus {
		t, err := newEncTrack(h, want)
		if err == nil {
			h.tracks[want] = t
			switch want {
			case proto.AudioCodecFlac:
				log.Printf("flac_enc block=%d level=%d lib=%q", audioenc.FlacBlock, audioenc.FlacLevel, t.enc.Lib())
			case proto.AudioCodecOpus:
				log.Printf("opus_enc kbps=%d frame_ms=%d app=restricted_lowdelay pre_skip=%d lib=%q",
					audioenc.OpusKbps, audioenc.OpusFrame*1000/audioenc.SampleRate, audioenc.OpusPreSkip, t.enc.Lib())
			}
			return t
		}
		log.Printf("%s_enc start_fail err=%q (viewer gets raw)", proto.AudioCodecName(want), err.Error())
	}
	t := h.tracks[proto.AudioCodecRaw]
	if t == nil {
		t = &rawTrack{}
		h.tracks[proto.AudioCodecRaw] = t
	}
	return t
}

// pruneTracksLocked 는 아무 시청자도 쓰지 않는 부호기 트랙을 멈춘다(hub.mu). raw 트랙은 둔다(부호기가 없다).
func (h *Hub) pruneTracksLocked() {
	for c, t := range h.tracks {
		if c == proto.AudioCodecRaw {
			continue
		}
		used := false
		for v := range h.viewers {
			if v.track == c {
				used = true
				break
			}
		}
		if !used {
			et := t.(*encTrack)
			delete(h.tracks, c)
			t.stop()
			log.Printf("%s_enc stop blocks=%d enc_ms=%d out_bytes=%d drop_n=%d", et.name, et.encN.Load(), et.encNs.Load()/1e6, et.outBytes.Load(), et.dropN.Load())
		}
	}
}

// deliverAudio 는 부호기 고루틴이 낸 패킷을 그 꼴의 시청자 대기열에 넣는다. 그새 멈춘 트랙이면 버린다.
func (h *Hub) deliverAudio(t *encTrack, outs []proto.Packet, enc time.Duration) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.tracks[t.c] != t {
		return
	}
	h.pushAudioLocked(t.c, outs, enc)
}

// pushAudioLocked 는 [c] 꼴을 받는 시청자 모두에게 소리 패킷을 넣고 시청자별 소리 지표(STATS aud_*)를 센다(hub.mu).
func (h *Hub) pushAudioLocked(c uint8, outs []proto.Packet, enc time.Duration) {
	var nb int64
	for _, o := range outs {
		nb += int64(len(o.Data))
	}
	for v := range h.viewers {
		if !v.active || v.aq == nil || v.track != c {
			continue
		}
		for _, o := range outs {
			v.aq.push(Item{kind: qAudio, p: o})
		}
		v.aud.add(enc, nb)
	}
}

// EncStat 은 1분 stats 줄의 부호기 하나(enc_<codec>_cpu_pct·enc_<codec>_viewers).
type EncStat struct {
	Codec   string
	CPUPct  float64 // 지난번 부른 뒤로 부호화에 쓴 시간 / 지난 시간(코어 하나 기준 %)
	Viewers int
}

// EncoderStats 는 지금 도는 부호기들(1분 stats 줄).
func (h *Hub) EncoderStats() []EncStat {
	h.mu.Lock()
	defer h.mu.Unlock()
	now := time.Now()
	var out []EncStat
	for _, c := range []uint8{proto.AudioCodecFlac, proto.AudioCodecOpus} {
		t, ok := h.tracks[c].(*encTrack)
		if !ok {
			continue
		}
		ns := t.encNs.Load()
		var pct float64
		if el := now.Sub(t.lastAt); el > 0 {
			pct = float64(ns-t.lastNs) / float64(el.Nanoseconds()) * 100
		}
		t.lastNs, t.lastAt = ns, now
		n := 0
		for v := range h.viewers {
			if v.track == c {
				n++
			}
		}
		out = append(out, EncStat{Codec: t.name, CPUPct: pct, Viewers: n})
	}
	return out
}

// FormatEncStats 는 1분 stats 줄에 붙일 칸(` enc_flac_cpu_pct=0.08 enc_flac_viewers=1`, 부호기가 없으면 빈 글).
func FormatEncStats(s []EncStat) string {
	var b []byte
	for _, e := range s {
		b = fmt.Appendf(b, " enc_%s_cpu_pct=%s enc_%s_viewers=%d", e.Codec, strconv.FormatFloat(e.CPUPct, 'f', 2, 64), e.Codec, e.Viewers)
	}
	return string(b)
}
