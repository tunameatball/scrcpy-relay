//go:build cgo && !noaudioenc

package audioenc

/*
#cgo pkg-config: --static flac
#include <stdlib.h>
#include <string.h>
#include <FLAC/format.h>
#include <FLAC/stream_encoder.h>

#define RF_MAXIN 1024   // process 한 번에 넣는 샘플 상한(= 블록, 그래서 한 번에 프레임 하나까지 나온다)
#define RF_MAXF 4

typedef struct {
	FLAC__StreamEncoder *enc;
	unsigned char head[128]; size_t headLen;  // init 때 쓴 메타데이터(fLaC + 블록들)
	unsigned char *buf; size_t len, cap;      // 이번 process 에서 나온 프레임들
	size_t flen[RF_MAXF]; unsigned fsamples[RF_MAXF]; int nf;
	int overflow;
	FLAC__int32 tmp[2 * RF_MAXIN];
} rflac;

static FLAC__StreamEncoderWriteStatus rf_write(const FLAC__StreamEncoder *e, const FLAC__byte b[], size_t n,
		uint32_t samples, uint32_t cur, void *cd) {
	rflac *r = cd;
	if (samples == 0) { // 메타데이터(init 때만)
		if (r->headLen + n <= sizeof r->head) { memcpy(r->head + r->headLen, b, n); }
		r->headLen += n;
		return FLAC__STREAM_ENCODER_WRITE_STATUS_OK;
	}
	if (r->nf >= RF_MAXF) { r->overflow = 1; return FLAC__STREAM_ENCODER_WRITE_STATUS_OK; }
	if (r->len + n > r->cap) {
		size_t c = (r->len + n) * 2;
		unsigned char *p = realloc(r->buf, c);
		if (p == NULL) return FLAC__STREAM_ENCODER_WRITE_STATUS_FATAL_ERROR;
		r->buf = p; r->cap = c;
	}
	memcpy(r->buf + r->len, b, n);
	r->len += n;
	r->flen[r->nf] = n; r->fsamples[r->nf] = samples; r->nf++;
	return FLAC__STREAM_ENCODER_WRITE_STATUS_OK;
}

static rflac *rf_new(unsigned level, unsigned block, int *status) {
	rflac *r = calloc(1, sizeof(rflac));
	if (r == NULL) { *status = -1; return NULL; }
	r->enc = FLAC__stream_encoder_new();
	if (r->enc == NULL) { free(r); *status = -2; return NULL; }
	FLAC__stream_encoder_set_channels(r->enc, 2);
	FLAC__stream_encoder_set_bits_per_sample(r->enc, 16);
	FLAC__stream_encoder_set_sample_rate(r->enc, 48000);
	FLAC__stream_encoder_set_compression_level(r->enc, level);
	FLAC__stream_encoder_set_blocksize(r->enc, block);
	FLAC__stream_encoder_set_streamable_subset(r->enc, true);
	FLAC__stream_encoder_set_verify(r->enc, false);
	*status = FLAC__stream_encoder_init_stream(r->enc, rf_write, NULL, NULL, NULL, r);
	if (*status != FLAC__STREAM_ENCODER_INIT_STATUS_OK) {
		FLAC__stream_encoder_delete(r->enc); free(r);
		return NULL;
	}
	return r;
}

// rf_process 는 s16le 스테레오 [n] 샘플(n <= RF_MAXIN)을 넣는다. 나온 프레임은 buf·flen 에.
static int rf_process(rflac *r, const unsigned char *pcm, unsigned n) {
	for (unsigned i = 0; i < 2 * n; i++) {
		r->tmp[i] = (FLAC__int16)(pcm[2 * i] | (pcm[2 * i + 1] << 8));
	}
	r->len = 0; r->nf = 0; r->overflow = 0;
	return FLAC__stream_encoder_process_interleaved(r->enc, r->tmp, n) ? 0 : (int)FLAC__stream_encoder_get_state(r->enc) + 1;
}

static void rf_free(rflac *r) {
	r->nf = RF_MAXF; // delete 가 부르는 finish 의 마지막 프레임은 버린다
	FLAC__stream_encoder_delete(r->enc);
	free(r->buf);
	free(r);
}

static const char *rf_version(void) { return FLAC__VERSION_STRING; }
*/
import "C"

import (
	"bytes"
	"fmt"
	"unsafe"
)

// flacEnc: libFLAC 스트림 부호기. 블록 1024, 단계 0.
//
// libFLAC 은 블록 + 1 샘플이 모여야 그 블록을 부호화한다(OVERREAD_, 스트림 끝을 알아보려고). 그대로면 1024 샘플 raw 패킷마다
// 프레임이 한 패킷(21.33ms) 늦게 나온다. 그래서 처음에 0 샘플 하나를 먼저 넣는다: 그 뒤로는 raw 패킷 하나가 들어올 때마다
// 프레임 하나(앞 패킷의 마지막 샘플 + 이번 패킷의 1023 샘플)가 곧바로 나온다. 늦음은 샘플 하나(20.8µs)뿐이고, 프레임 pts 는
// 그 첫 샘플의 pts(= raw pts − 20µs)다. 프레임은 모두 1024 샘플이다.
type flacEnc struct {
	r     *C.rflac
	clk   clock
	pj    pcmJoin
	start int64 // 다음 프레임 첫 샘플의 부호기 번호(0 번은 먼저 넣은 0 샘플)
	conf  []byte
}

// NewFlac 은 FLAC 부호기를 만든다.
func NewFlac() (Encoder, error) {
	var st C.int
	r := C.rf_new(C.uint(FlacLevel), C.uint(FlacBlock), &st)
	if r == nil {
		return nil, fmt.Errorf("libFLAC init status=%d", int(st))
	}
	e := &flacEnc{r: r}
	head := C.GoBytes(unsafe.Pointer(&r.head[0]), C.int(min(int(r.headLen), len(r.head))))
	// init 이 쓴 머리: "fLaC" · STREAMINFO 블록 머리(4B, 마지막 아님) · 34B · (VORBIS_COMMENT …).
	if len(head) < 42 || !bytes.Equal(head[:4], []byte("fLaC")) || head[4]&0x7f != 0 || head[5] != 0 || head[6] != 0 || head[7] != 34 {
		e.Close()
		return nil, fmt.Errorf("libFLAC header % x", head[:min(len(head), 8)])
	}
	// 설정 패킷 = "fLaC" + STREAMINFO(마지막 블록 비트를 세운다) — MediaCodec csd-0·WebCodecs description 에 그대로 쓴다.
	e.conf = append([]byte("fLaC\x80\x00\x00\x22"), head[8:42]...)
	var zero [frameBytes]byte
	if st := C.rf_process(r, (*C.uchar)(unsafe.Pointer(&zero[0])), 1); st != 0 {
		e.Close()
		return nil, fmt.Errorf("libFLAC prime state=%d", int(st)-1)
	}
	return e, nil
}

func (e *flacEnc) Config() []byte { return e.conf }
func (e *flacEnc) Lib() string    { return "libFLAC " + C.GoString(C.rf_version()) }
func (e *flacEnc) Resync()        { e.clk.ok = false }

func (e *flacEnc) Close() {
	if e.r != nil {
		C.rf_free(e.r)
		e.r = nil
	}
}

func (e *flacEnc) Encode(pts uint64, pcm []byte) ([]Frame, error) {
	pcm = e.pj.join(pcm)
	n := len(pcm) / frameBytes
	if n == 0 {
		return nil, nil
	}
	e.clk.in(int64(pts), n)
	var out []Frame
	for off := 0; off < n; off += FlacBlock {
		k := min(FlacBlock, n-off)
		if st := C.rf_process(e.r, (*C.uchar)(unsafe.Pointer(&pcm[off*frameBytes])), C.uint(k)); st != 0 {
			return out, fmt.Errorf("libFLAC process state=%d", int(st)-1)
		}
		if e.r.overflow != 0 {
			return out, fmt.Errorf("libFLAC: more than %d frames in one call", C.RF_MAXF)
		}
		var at C.size_t
		for i := 0; i < int(e.r.nf); i++ {
			l := e.r.flen[i]
			d := C.GoBytes(unsafe.Add(unsafe.Pointer(e.r.buf), at), C.int(l))
			at += l
			// 프레임 첫 샘플의 입력 번호 = 부호기 번호 − 1(먼저 넣은 0 샘플).
			out = append(out, Frame{Pts: uint64(e.clk.at(e.start - 1)), Data: d})
			e.start += int64(e.r.fsamples[i])
		}
	}
	return out, nil
}
