package hub

import (
	"sync/atomic"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/obs"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
)

// Viewer 는 Hub 에 붙은 받는 쪽 하나(세션 쪽이 만든다). 세션의 보내기 고루틴이 NextVideo·NextAudio 로 대기열을 꺼내
// 자기 미디어 길(udp·tcp-relay·웹)로 보낸다.
type Viewer struct {
	confPending bool   // 붙을 때 코덱을 몰라 부호기 설정을 미뤘다(hub.mu, announceCodecLocked 가 코덱 뒤에 넣는다)
	name        string // 로그용(session id)
	prefix      uint16
	h265        bool   // H.265 를 받을 수 있는지. Join 전에 SetCodecs
	vcodec      uint32 // 받고 있는 영상 코덱(hub.mu). 한 세션 동안 바뀌지 않는다
	web, own    bool   // 웹인지(접두는 앱·웹을 따로 센다), 실은 설정을 혼자일 때만 적용할지. Join 전에 SetOwn
	audio       bool   // 소리를 받을지(HELLO bit0)
	vq, aq      *pktQueue
	done        <-chan struct{}  // 시청자가 끝나면 닫힌다
	kick        func(why string) // Hub 가 이 시청자를 닫는다(ERR why). hub.mu 밖에서 부른다
	active      bool             // 패킷을 받는 중(hub.mu)
	gopMs       atomic.Int64     // 붙을 때 먼저 받은 GOP 길이(ms)

	wantAudio uint8 // 바라는 소리 꼴(attach audioCodec: 1 raw, 2 flac, 3 opus)
	track     uint8 // 실제로 받는 소리 꼴(audioTrack.codec, hub.mu). Join 이 한 번 정한다
	aud       audStat
	// 받는 동안의 원천 영상 수치(hub.mu): 창(세션 1분 줄이 비운다)과 붙은 뒤 전체(끝 줄)
	srcWin, srcAll SrcStat

	// 다시 맞추기. autoResync·pace 는 Join 전에 SetResync 가 한 번 정한다. lastResync·resyncWaitBy·resyncLog 는 hub.mu.
	autoResync                        bool         // HELLO bit6: 넘침 때 스스로 다시 맞춘다
	pace                              func() int64 // 이 시청자 영상 길의 보내기 속도 상한(bps, 0 은 없음: TCP·WS)
	lastResync                        time.Time
	resyncWaitBy                      map[string]int64 // 기다린 까닭별 수
	resyncLog                         obs.Counter
	stillWait                         string // 다음 키를 기다리는 까닭(비면 안 기다림, hub.mu). 그사이 화면이 멈추면 GOP 를 준다(stillCheck)
	stillArmed                        bool   // 다음 stillCheck 가 걸려 있다(hub.mu)
	resyncN, resyncWaitN, resyncBytes atomic.Int64
}

// audStat 은 시청자별 소리 지표(STATS aud_*): 받은 raw 블록마다 부호화 시간과 받은 소리 데이터 바이트. AudioStats 가 꺼내며 비운다.
type audStat struct {
	codec                    atomic.Uint32 // 받는 꼴(attach audioCodec)
	encNs, encMaxNs, n, size atomic.Int64
}

func (a *audStat) add(enc time.Duration, size int64) {
	ns := enc.Nanoseconds()
	a.encNs.Add(ns)
	a.n.Add(1)
	a.size.Add(size)
	for {
		m := a.encMaxNs.Load()
		if ns <= m || a.encMaxNs.CompareAndSwap(m, ns) {
			return
		}
	}
}

// AudioStats 는 지난번 부른 뒤로의 소리 지표: 받는 꼴(raw·flac·opus), raw 블록(21.33ms)마다 부호화 시간의 평균·최대(µs, raw 는 0),
// 받은 소리 데이터 바이트(scrcpy 머리 제외). STATS 의 aud_codec·aud_enc_us_avg·aud_enc_us_max·aud_enc_kbps.
func (v *Viewer) AudioStats() (codec string, encUsAvg, encUsMax, bytes int64) {
	a := &v.aud
	ns, n := a.encNs.Swap(0), a.n.Swap(0)
	if n > 0 {
		encUsAvg = ns / n / 1000
	}
	return proto.AudioCodecName(uint8(a.codec.Load())), encUsAvg, a.encMaxNs.Swap(0) / 1000, a.size.Swap(0)
}

// NewViewer 는 시청자를 만든다. [done] 은 시청자가 끝나면 닫히고, [kick] 은 Hub 가 이 시청자를 닫을 때(ERR why) 부른다.
func NewViewer(name string, prefix uint16, audio bool, wantAudio uint8, done <-chan struct{}, kick func(string)) *Viewer {
	v := &Viewer{name: name, prefix: prefix, audio: audio, wantAudio: wantAudio, done: done, kick: kick,
		vq: newPktQueue(true, viewerQueueBytes, viewerQueueAge)}
	v.vq.owner = name
	if audio {
		v.aq = newPktQueue(false, viewerQueueBytes, viewerQueueAge)
		v.aq.owner = name
	}
	return v
}

// SetCodecs 는 받을 수 있는 영상 코덱 비트(proto.CodecBit*). 부르지 않으면 H.264 만. Join 전에.
func (v *Viewer) SetCodecs(bits uint8) { v.h265 = bits&proto.CodecBitH265 != 0 }

// SetOwn 은 이 시청자의 종류와 "혼자면 적용"(HELLO caps bit4, W_HELLO ownIfAlone). Join 전에 한 번 부른다.
func (v *Viewer) SetOwn(web, own bool) { v.web, v.own = web, own }

func (v *Viewer) sameDevice(o *Viewer) bool { return v.web == o.web && v.prefix == o.prefix }

// SetResync 는 다시 맞추기 설정: [auto] 면(HELLO bit6) 영상 대기열이 넘칠 때 다음 키까지 건너뛰기 전에 다시 맞추기를 해 본다.
// [pace] 는 이 시청자 영상 길의 보내기 속도 상한(bps)을 돌려준다(UDP·WT 는 PACE_MBPS, TCP·WS 는 0, nil 이면 0). hub.mu 안에서
// 부르니 잠금을 잡지 않는 것이어야 한다. Join 전에 한 번 부른다.
func (v *Viewer) SetResync(auto bool, pace func() int64) {
	v.autoResync, v.pace = auto, pace
}

// ResyncCounts 는 다시 맞추기 셈(누적): 보낸 수, 기다린 수, 다시 넣은 바이트(세션 끝·1분 줄 resync_n·resync_wait_n·resync_kb).
func (v *Viewer) ResyncCounts() (n, waitN, bytes int64) {
	return v.resyncN.Load(), v.resyncWaitN.Load(), v.resyncBytes.Load()
}

// QueuePeak 은 지난번 부른 뒤로 대기열(실시간 패킷)이 가장 컸을 때의 KB(영상, 소리). 세션 1분 줄 q_v_max_kb·q_a_max_kb.
func (v *Viewer) QueuePeak() (videoKB, audioKB int) {
	videoKB = v.vq.takePeak() >> 10
	if v.aq != nil {
		audioKB = v.aq.takePeak() >> 10
	}
	return videoKB, audioKB
}

// HasAudio 는 소리 대기열이 있는지(HELLO bit0).
func (v *Viewer) HasAudio() bool { return v.aq != nil }

// NextVideo 는 영상 대기열에서 하나를 꺼낸다(비었으면 기다린다). [done] 이 닫히면 false.
func (v *Viewer) NextVideo(done <-chan struct{}) (Item, bool) { return v.vq.pop(done) }

// NextAudio 는 소리 대기열에서 하나를 꺼낸다(HasAudio 일 때만). [done] 이 닫히면 false.
func (v *Viewer) NextAudio(done <-chan struct{}) (Item, bool) { return v.aq.pop(done) }

// GopMs 는 붙을 때 먼저 받은 GOP 길이(ms).
func (v *Viewer) GopMs() int64 { return v.gopMs.Load() }

// Counts 는 영상 건너뛰기 횟수와 버린 패킷 수(영상 + 소리).
func (v *Viewer) Counts() (skipN, dropN int64) {
	skipN, dropN = v.vq.counts()
	if v.aq != nil {
		_, ad := v.aq.counts()
		dropN += ad
	}
	return skipN, dropN
}

// JoinInfo 는 attach OK 에 싣는 것.
type JoinInfo struct {
	Name       string
	VideoCodec uint32
	Params     proto.ServerParams
	AudioCodec uint8 // 이 시청자가 실제로 받는 소리 꼴
	Viewers    int
	Settings   proto.OKSettings // HELLO bit7 시청자에게만 보낸다
}
