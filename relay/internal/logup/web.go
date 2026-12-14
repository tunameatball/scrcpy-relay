package logup

import (
	"fmt"
	"log"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
)

// 웹 로그(W_LOG). 앱은 LOG_PUT·LOG_COMMIT 으로 스스로 올리지만, 브라우저는 adb 를 못 하니 중계기가 대신 쓴다.
// 폴더는 앱 접두와 섞이지 않게 `viewer-logs/web-<접두 4자리>/`. 받은 gzip 멤버를 active.log.gz 끝에 그대로 이어 붙이고(이어 붙인 gzip 도 gzip),
// active 가 WebRotateBytes 를 넘으면 `seg-NNNNNN-<UTC 시각>.log.gz` 로 옮긴다(앱 SegmentLog 이름 꼴). 올린 것은 지우지 않는다.
// 상한은 앱과 같다(파일 32MB, 폴더 256MB). 명령은 앱 길과 같은 고정 틀만 쓴다.

// WebRotateBytes 는 active.log.gz 를 조각으로 옮기는 크기.
var WebRotateBytes int64 = 4 << 20

// WebAllMaxBytes 는 web-* 폴더 모두의 합 상한. 웹 접두는 브라우저 저장소를 지우면 새로 생겨 폴더 수에 끝이 없다(Redroid /data 지키기).
var WebAllMaxBytes int64 = 512 << 20

// webDuCmd 는 web-* 폴더마다 쓴 양(KiB, du -sk). 따옴표 밖의 web-* 가 펼쳐진다.
const webDuCmd = "du -sk '%s'/web-* 2>/dev/null; echo end"

// webAllEvery: 이만큼 붙일 때마다 전체 합을 다시 잰다(그 사이는 붙인 양을 더해 어림).
const webAllEvery = 20

var segRe = regexp.MustCompile(`^seg-(\d{6})-`)

func webDir(prefix uint16) string { return fmt.Sprintf("%s/web-%04x", logRoot, prefix) }

var webLocks sync.Map // uint16 → *sync.Mutex (앱 접두 잠금과 따로)

func webLock(p uint16) *sync.Mutex {
	m, _ := webLocks.LoadOrStore(p, &sync.Mutex{})
	return m.(*sync.Mutex)
}

// WebLog 는 웹 세션 하나의 로그 쓰기. adb 연결 하나를 세션 동안 다시 쓴다. 한 고루틴에서만 부른다.
type WebLog struct {
	lc       *logConn
	prefix   uint16
	made     bool
	n        int
	bytes    int64
	allBytes int64 // web-* 전체 합(어림), allAt 번째 붙이기에서 잼
	allAt    int
}

// NewWebLog 는 [prefix] 웹 폴더에 쓰는 것을 만든다(adb 는 처음 쓸 때 붙는다).
func NewWebLog(adbAddr string, prefix uint16) *WebLog {
	return &WebLog{lc: &logConn{adbAddr: adbAddr, made: map[uint16]bool{}}, prefix: prefix}
}

// Append 는 gzip 멤버 하나를 active.log.gz 끝에 붙이고 LOG_INFO(size = active 크기, 폴더 합계, 중계기 벽시계)를 돌려준다.
// 오류 까닭은 ERR 틀에 그대로 쓸 수 있다(too_big·adb_unreachable·adb_fail).
func (w *WebLog) Append(gz []byte) (proto.LogInfo, error) {
	if len(gz) == 0 || len(gz) > logMaxPut {
		return proto.LogInfo{}, logErr("bad_frame")
	}
	if w.prefix > logMaxPrefix {
		return proto.LogInfo{}, logErr("bad_prefix")
	}
	mu := webLock(w.prefix)
	mu.Lock()
	defer mu.Unlock()
	dir := webDir(w.prefix)
	sizes, total, err := w.lc.listDir(dir)
	if err != nil {
		return proto.LogInfo{}, err
	}
	cur := max(sizeOr(sizes, "active.log.gz"), 0)
	add := int64(len(gz))
	if cur+add > logMaxFile || total+add > logMaxDir {
		return proto.LogInfo{}, w.lc.tooBig(w.prefix, "web/active.log.gz", cur+add, total+add)
	}
	if w.n == 0 || w.n-w.allAt >= webAllEvery {
		all, err := w.allTotal()
		if err != nil {
			return proto.LogInfo{}, err
		}
		w.allBytes, w.allAt = all, w.n
	}
	if w.allBytes+add > WebAllMaxBytes {
		return proto.LogInfo{}, w.lc.tooBig(w.prefix, "web-*", w.allBytes+add, w.allBytes+add)
	}
	if !w.made {
		if _, err := w.lc.run(fmt.Sprintf(logMkdirCmd, dir)); err != nil {
			return proto.LogInfo{}, err
		}
		w.made = true
	}
	active := dir + "/active.log.gz"
	in := active + ".in"
	if err := w.lc.push(in, gz); err != nil {
		return proto.LogInfo{}, err
	}
	out, err := w.lc.run(fmt.Sprintf(logAppendCmd, in, active))
	if err != nil {
		return proto.LogInfo{}, err
	}
	n, err := parseSize(out)
	if err != nil {
		return proto.LogInfo{}, err
	}
	if n != cur+add {
		return proto.LogInfo{}, fmt.Errorf("web append size %d want %d", n, cur+add)
	}
	w.n++
	w.bytes += add
	w.allBytes += add
	total += add
	// 이어 붙이기는 끝났다: 여기부터 실패해도 성공으로 답한다(다시 보내면 같은 내용이 두 번 붙는다). 옮기기는 다음 붙이기 때 다시 한다.
	if n > WebRotateBytes {
		if err := w.rotate(dir, active, sizes, n); err != nil {
			log.Printf("logup web_rotate_fail prefix=%04x bytes=%d err=%q", w.prefix, n, err.Error())
		} else {
			n = 0
		}
	}
	return proto.LogInfo{Size: n, DirTotal: uint64(total), ServerMs: serverMs()}, nil
}

// rotate 는 active 를 새 조각으로 옮긴다. 번호는 있는 조각 번호 가운데 가장 큰 것 + 1(조각이 빠져도 겹치지 않는다),
// 그 이름이 이미 있으면 옮기지 않는다(mv 는 말없이 덮어쓴다 — 올린 것을 지우지 않는다는 규칙).
func (w *WebLog) rotate(dir, active string, sizes map[string]int64, n int64) error {
	seq := 0
	for name := range sizes {
		if m := segRe.FindStringSubmatch(name); m != nil {
			if v, _ := strconv.Atoi(m[1]); v > seq {
				seq = v
			}
		}
	}
	seg := fmt.Sprintf("seg-%06d-%s.log.gz", seq+1, time.Now().UTC().Format("20060102-150405"))
	if _, exists := sizes[seg]; exists {
		return fmt.Errorf("seg exists %s", seg)
	}
	if _, err := w.lc.run(fmt.Sprintf(logMoveCmd, active, dir+"/"+seg)); err != nil {
		return err
	}
	log.Printf("logup web_rotate prefix=%04x seg=%s bytes=%d", w.prefix, seg, n)
	return nil
}

// allTotal 은 web-* 폴더 모두의 합(바이트, du 의 KiB × 1024).
func (w *WebLog) allTotal() (int64, error) {
	out, err := w.lc.run(fmt.Sprintf(webDuCmd, logRoot))
	if err != nil {
		return 0, err
	}
	if !strings.Contains(out, "end") {
		return 0, fmt.Errorf("du: unexpected output %q", out)
	}
	var sum int64
	for _, ln := range strings.Split(out, "\n") {
		f := strings.Fields(ln)
		if len(f) < 2 {
			continue
		}
		if kb, err := strconv.ParseInt(f[0], 10, 64); err == nil {
			sum += kb << 10
		}
	}
	return sum, nil
}

// Close 는 adb 연결을 닫고 세션 동안 쓴 양을 한 줄 남긴다.
func (w *WebLog) Close(session string) {
	if w.lc.a != nil {
		w.lc.a.Close(nil)
		w.lc.a = nil
	}
	if w.n > 0 {
		log.Printf("logup web_end session=%s prefix=%04x appends=%d bytes=%d", session, w.prefix, w.n, w.bytes)
	}
}

// ErrReason 은 Append 오류를 ERR 틀 까닭으로(앱 길과 같은 말).
func ErrReason(err error) string { return errReason(err) }
