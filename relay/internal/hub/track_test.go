//go:build cgo && !noaudioenc

package hub

import (
	"bytes"
	"encoding/binary"
	"io"
	"strings"
	"testing"
	"time"

	mflac "github.com/mewkiz/flac"

	"github.com/tunameatball/scrcpy-relay/relay/internal/audioenc"
	"github.com/tunameatball/scrcpy-relay/relay/internal/fakeadb"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
	"github.com/tunameatball/scrcpy-relay/relay/internal/testutil"
)

func newTViewerAudio(name string, prefix uint16, want uint8) *tviewer {
	tv := newTViewer(name, prefix, true)
	tv.v.wantAudio = want
	return tv
}

// audioParts 는 시청자 소리 대기열에서 받은 것을 코덱 칸·설정 패킷·나머지 패킷으로 나눈다.
func (tv *tviewer) audioParts() (codecs []uint32, confs, pkts []proto.Packet) {
	for _, it := range tv.audios() {
		switch {
		case it.kind == qAudioCodec:
			codecs = append(codecs, it.codec)
		case it.p.IsConfig():
			confs = append(confs, it.p)
		default:
			pkts = append(pkts, it.p)
		}
	}
	return
}

// sendRaw 는 공유 서버 흉내가 raw 패킷 [n] 개(1024 샘플, 앱 소리 흉내 PCM)를 보내게 한다. 보낸 PCM 을 돌려준다.
func sendRaw(inst *fakeadb.Scrcpy, from, n int) []byte {
	pcm := testutil.GameLikePCM((from + n) * 1024)[from*4096:]
	for i := 0; i < n; i++ {
		inst.SendAudio(uint64(from+i)*1024*1_000_000/48000, pcm[i*4096:(i+1)*4096])
	}
	return pcm
}

func decodeFlacPkts(t *testing.T, conf proto.Packet, pkts []proto.Packet) []byte {
	t.Helper()
	var file bytes.Buffer
	file.Write(conf.Data)
	for _, p := range pkts {
		file.Write(p.Data)
	}
	s, err := mflac.New(&file)
	if err != nil {
		t.Fatal(err)
	}
	var out []byte
	for {
		f, err := s.ParseNext()
		if err == io.EOF {
			return out
		}
		if err != nil {
			t.Fatal(err)
		}
		for i := 0; i < f.Subframes[0].NSamples; i++ {
			out = binary.LittleEndian.AppendUint16(out, uint16(int16(f.Subframes[0].Samples[i])))
			out = binary.LittleEndian.AppendUint16(out, uint16(int16(f.Subframes[1].Samples[i])))
		}
	}
}

// 서버 하나에 raw·flac·opus 시청자 셋: 저마다 고른 꼴을 받고(attach OK 가 그 꼴을 알린다), 영상은 모두 같다.
// flac 은 풀면 raw 와 비트까지 같고(앞 0 샘플 하나), opus 는 10ms 프레임이 샘플 수대로 나온다.
func TestHubThreeViewersRawFlacOpus(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	h := newTestHub(t, f.Addr(), 0)
	r := newTViewerAudio("r", 1, proto.AudioCodecRaw)
	fl := newTViewerAudio("f", 2, proto.AudioCodecFlac)
	op := newTViewerAudio("o", 3, proto.AudioCodecOpus)
	for _, x := range []struct {
		tv   *tviewer
		want uint8
	}{{r, proto.AudioCodecRaw}, {fl, proto.AudioCodecFlac}, {op, proto.AudioCodecOpus}} {
		if info := join(t, h, x.tv, defParams, false); info.AudioCodec != x.want {
			t.Fatalf("%s: attach audio %d want %d", x.tv.v.name, info.AudioCodec, x.want)
		}
		x.tv.drain()
	}
	inst := f.Instance(0)
	inst.SendVideo(proto.ScrcpyConfig, testutil.SPSPPS())
	inst.SendVideo(16667, testutil.IDRFrame(3000))
	const n = 20
	pcm := sendRaw(inst, 0, n)
	inst.SendVideo(33334, testutil.PFrame(500))

	testutil.WaitFor(t, "raw packets", 3*time.Second, func() bool { _, _, p := r.audioParts(); return len(p) == n })
	testutil.WaitFor(t, "flac frames", 3*time.Second, func() bool { _, _, p := fl.audioParts(); return len(p) == n })
	testutil.WaitFor(t, "opus frames", 3*time.Second, func() bool { _, _, p := op.audioParts(); return len(p) == n*1024/480 })

	rc, rconf, rp := r.audioParts()
	if len(rc) != 1 || rc[0] != proto.CodecRaw || len(rconf) != 0 {
		t.Fatalf("raw codec %x conf %d", rc, len(rconf))
	}
	for i, p := range rp {
		if !bytes.Equal(p.Data, pcm[i*4096:(i+1)*4096]) {
			t.Fatalf("raw packet %d differs", i)
		}
	}

	fc, fconf, fp := fl.audioParts()
	if len(fc) != 1 || fc[0] != proto.CodecFlac || len(fconf) != 1 || !bytes.HasPrefix(fconf[0].Data, []byte("fLaC\x80\x00\x00\x22")) || len(fconf[0].Data) != 42 {
		t.Fatalf("flac codec %x conf %+v", fc, fconf)
	}
	if fconf[0].Head != proto.ScrcpyConfig || fconf[0].N != 42 {
		t.Fatalf("flac config head %x n %d", fconf[0].Head, fconf[0].N)
	}
	if got, want := decodeFlacPkts(t, fconf[0], fp), append(make([]byte, 4), pcm[:len(pcm)-4]...); !bytes.Equal(got, want) {
		t.Fatalf("flac decoded %d bytes, want %d (bit-exact)", len(got), len(want))
	}
	for i, p := range fp {
		if p.N != uint32(len(p.Data)) || p.IsConfig() || p.Head != uint64(max(0, int64(i)*1024-1)*1_000_000/48000) {
			t.Fatalf("flac frame %d head %d n %d", i, p.Head, p.N)
		}
	}

	oc, oconf, opk := op.audioParts()
	if len(oc) != 1 || oc[0] != proto.CodecOpus || len(oconf) != 1 || !bytes.Equal(oconf[0].Data, audioenc.OpusHead()) {
		t.Fatalf("opus codec %x conf %+v", oc, oconf)
	}
	for i, p := range opk {
		if p.Head != uint64(i)*10_000 {
			t.Fatalf("opus frame %d pts %d", i, p.Head)
		}
	}

	// 영상은 셋 다 같다(소리 꼴과 상관없다).
	for _, tv := range []*tviewer{r, fl, op} {
		got := tv.waitVideo(t, 4)
		if got[2].p.Head != 16667 || got[3].p.Head != 33334 {
			t.Fatalf("%s video %x %x", tv.v.name, got[2].p.Head, got[3].p.Head)
		}
	}
	// 시청자별 소리 지표.
	if c, avg, mx, b := r.v.AudioStats(); c != "raw" || avg != 0 || mx != 0 || b != n*4096 {
		t.Fatalf("raw stats %s %d %d %d", c, avg, mx, b)
	}
	if c, _, mx, b := fl.v.AudioStats(); c != "flac" || mx <= 0 || b <= 0 || b >= n*4096 {
		t.Fatalf("flac stats %s max=%d bytes=%d", c, mx, b)
	}
	if c, _, mx, b := op.v.AudioStats(); c != "opus" || mx <= 0 || b <= 0 || b > n*4096/5 {
		t.Fatalf("opus stats %s max=%d bytes=%d", c, mx, b)
	}
	es := h.EncoderStats()
	if len(es) != 2 || es[0].Codec != "flac" || es[0].Viewers != 1 || es[1].Codec != "opus" || es[1].Viewers != 1 || es[0].CPUPct <= 0 {
		t.Fatalf("encoder stats %+v", es)
	}
	if s := FormatEncStats(es); !strings.HasPrefix(s, " enc_flac_cpu_pct=") || !strings.Contains(s, " enc_opus_viewers=1") {
		t.Fatalf("stats fields %q", s)
	}
	for _, want := range []string{"flac_enc block=1024 level=0 lib=\"libFLAC 1.", "opus_enc kbps=128 frame_ms=10 app=restricted_lowdelay pre_skip=120 lib=\"libopus 1."} {
		if !strings.Contains(logs.String(), want) {
			t.Fatalf("no %q in\n%s", want, logs)
		}
	}
}

// 시청자가 꼴을 바꿔 다시 붙으면(flac → opus) 그 사이 다른 시청자의 소리·영상은 빠짐없이 이어지고, flac 부호기는 마지막 시청자가
// 나갈 때 멈춘다. 같은 꼴의 두 시청자는 부호기 하나를 나눠 쓴다.
func TestHubViewerChangesCodec(t *testing.T) {
	logs := testutil.CaptureLog(t)
	f := fakeadb.NewRedroid(t)
	h := newTestHub(t, f.Addr(), 0)
	r := newTViewerAudio("r", 1, proto.AudioCodecRaw)
	a := newTViewerAudio("a", 2, proto.AudioCodecFlac)
	b := newTViewerAudio("b", 3, proto.AudioCodecFlac)
	for _, tv := range []*tviewer{r, a, b} {
		join(t, h, tv, defParams, false)
		tv.drain()
	}
	inst := f.Instance(0)
	inst.SendVideo(1, testutil.IDRFrame(100))
	sendRaw(inst, 0, 10)
	testutil.WaitFor(t, "flac to both", 3*time.Second, func() bool {
		_, _, pa := a.audioParts()
		_, _, pb := b.audioParts()
		return len(pa) == 10 && len(pb) == 10
	})
	_, _, pa := a.audioParts()
	_, _, pb := b.audioParts()
	for i := range pa {
		if !bytes.Equal(pa[i].Data, pb[i].Data) || pa[i].Head != pb[i].Head {
			t.Fatalf("shared encoder: frame %d differs between viewers", i)
		}
	}
	h.mu.Lock()
	et := h.tracks[proto.AudioCodecFlac].(*encTrack)
	h.mu.Unlock()

	// a 가 나간다: b 가 아직 쓰므로 부호기는 돈다.
	h.Leave(a.v)
	a.close()
	h.mu.Lock()
	still := h.tracks[proto.AudioCodecFlac] == et
	h.mu.Unlock()
	if !still {
		t.Fatal("flac encoder stopped while b still uses it")
	}
	// b 가 opus 로 바꿔 다시 붙는다(앱은 새 세션으로 다시 붙는다).
	h.Leave(b.v)
	b.close()
	select {
	case <-et.done:
	case <-time.After(3 * time.Second):
		t.Fatal("flac encoder goroutine did not stop after its last viewer left")
	}
	if !strings.Contains(logs.String(), "flac_enc stop blocks=10") {
		t.Fatalf("no stop line:\n%s", logs)
	}
	b2 := newTViewerAudio("b2", 3, proto.AudioCodecOpus)
	if info := join(t, h, b2, defParams, false); info.AudioCodec != proto.AudioCodecOpus || info.Viewers != 2 {
		t.Fatalf("rejoin %+v", info)
	}
	b2.drain()
	inst.SendVideo(2, testutil.PFrame(100))
	sendRaw(inst, 10, 10)
	testutil.WaitFor(t, "raw viewer all 20", 3*time.Second, func() bool { _, _, p := r.audioParts(); return len(p) == 20 })
	testutil.WaitFor(t, "opus after switch", 3*time.Second, func() bool { _, _, p := b2.audioParts(); return len(p) == 10*1024/480 })
	rc, _, rp := r.audioParts()
	if len(rc) != 1 {
		t.Fatalf("raw viewer saw codec items %x", rc)
	}
	for i, p := range rp {
		if p.Head != uint64(i)*1024*1_000_000/48000 {
			t.Fatalf("raw viewer packet %d pts %d (gap or reorder)", i, p.Head)
		}
	}
	if v := r.waitVideo(t, 3); !v[0].p.IsMeta() || v[1].p.Head != 1 || v[2].p.Head != 2 {
		t.Fatalf("raw viewer video %x %x %x", v[0].p.Head, v[1].p.Head, v[2].p.Head)
	}
	bc, bconf, _ := b2.audioParts()
	if len(bc) != 1 || bc[0] != proto.CodecOpus || len(bconf) != 1 {
		t.Fatalf("b2 codec %x conf %d", bc, len(bconf))
	}
	h.mu.Lock()
	_, hasFlac := h.tracks[proto.AudioCodecFlac]
	h.mu.Unlock()
	if hasFlac {
		t.Fatal("flac track still present")
	}
	// 마지막 opus 시청자가 나가면 opus 부호기도 멈춘다.
	h.mu.Lock()
	ot := h.tracks[proto.AudioCodecOpus].(*encTrack)
	h.mu.Unlock()
	h.Leave(b2.v)
	b2.close()
	select {
	case <-ot.done:
	case <-time.After(3 * time.Second):
		t.Fatal("opus encoder did not stop")
	}
}

// 서버를 다시 띄워도(캡처 리셋) 부호기 시청자는 같은 코덱 칸을 한 번 더 받고(설정 패킷은 다시 오지 않는다 — 같은 디코더로 이어 푼다),
// 새 서버의 pts 로 프레임이 이어진다.
func TestHubEncoderAcrossRestart(t *testing.T) {
	f := fakeadb.NewRedroid(t)
	h := newTestHub(t, f.Addr(), 0)
	a := newTViewerAudio("a", 1, proto.AudioCodecOpus)
	join(t, h, a, defParams, false)
	a.drain()
	inst0 := f.Instance(0)
	sendRaw(inst0, 0, 5)
	testutil.WaitFor(t, "opus before", 3*time.Second, func() bool { _, _, p := a.audioParts(); return len(p) == 10 })
	inst0.Out("[server] INFO: Video capture reset")
	inst1 := f.Instance(1)
	testutil.WaitFor(t, "old server killed", 3*time.Second, inst0.IsDead)
	const base = 50_000_000
	for i := 0; i < 5; i++ {
		inst1.SendAudio(base+uint64(i)*21333, make([]byte, 4096))
	}
	testutil.WaitFor(t, "opus after", 3*time.Second, func() bool { _, _, p := a.audioParts(); return len(p) >= 20 })
	codecs, confs, pkts := a.audioParts()
	if len(codecs) != 2 || codecs[1] != proto.CodecOpus || len(confs) != 1 {
		t.Fatalf("codecs %x confs %d", codecs, len(confs))
	}
	if p := pkts[len(pkts)-10]; p.Head != base {
		t.Fatalf("first frame after restart pts %d want %d", p.Head, base)
	}
}

// 서버를 막 띄울 때(코덱을 아직 모를 때) 붙은 flac 시청자가 부호기 설정을 코덱보다 먼저 받아, UDP 로 codec=0 인
// 설정 패킷이 가고 앱이 소리를 껐다. 코덱을 모르면 설정을 미루고, 코덱을 알게 되면 코덱 → 설정 차례다.
func TestHubColdJoinSendsCodecBeforeEncoderConfig(t *testing.T) {
	h := New(Config{AdbAddr: "127.0.0.1:1"})
	tv := newTViewerAudio("f", 2, proto.AudioCodecFlac)
	h.mu.Lock()
	h.viewers[tv.v] = struct{}{}
	tv.v.track = h.trackFor(tv.v.wantAudio).codec()
	h.prefillLocked(tv.v) // acodecOK 는 아직 false
	tv.v.active = true
	h.mu.Unlock()
	t.Cleanup(func() { h.mu.Lock(); h.removeLocked(tv.v); h.mu.Unlock(); h.Shutdown() })
	tv.drain()
	time.Sleep(50 * time.Millisecond)
	if got := tv.audios(); len(got) != 0 {
		t.Fatalf("before codec: %d audio items (config must wait for the codec)", len(got))
	}
	h.mu.Lock()
	h.announceCodecLocked(proto.CodecRaw)
	h.mu.Unlock()
	testutil.WaitFor(t, "codec+config", 2*time.Second, func() bool { return len(tv.audios()) >= 2 })
	got := tv.audios()
	if c, ok := got[0].Codec(); !ok || c != proto.CodecFlac {
		t.Fatalf("first item codec=%x ok=%v", c, ok)
	}
	if !got[1].Packet().IsConfig() || !bytes.HasPrefix(got[1].Packet().Data, []byte("fLaC")) {
		t.Fatalf("second item is not the flac config: %+v", got[1].Packet())
	}
	// 코덱을 알고 난 뒤 붙는 시청자는 미리 넣기에서 코덱 → 설정을 함께 받는다.
	tv2 := newTViewerAudio("f2", 3, proto.AudioCodecFlac)
	h.mu.Lock()
	h.viewers[tv2.v] = struct{}{}
	tv2.v.track = h.trackFor(tv2.v.wantAudio).codec()
	h.prefillLocked(tv2.v)
	tv2.v.active = true
	h.mu.Unlock()
	t.Cleanup(func() { h.mu.Lock(); h.removeLocked(tv2.v); h.mu.Unlock() })
	tv2.drain()
	testutil.WaitFor(t, "prefill codec+config", 2*time.Second, func() bool { return len(tv2.audios()) >= 2 })
	if c, ok := tv2.audios()[0].Codec(); !ok || c != proto.CodecFlac || !tv2.audios()[1].Packet().IsConfig() {
		t.Fatal("prefill order")
	}
}
