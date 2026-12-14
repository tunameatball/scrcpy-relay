package relay

// 웹 로그(W_LOG). 브라우저가 30초마다·끊을 때 보내는 gzip 로그 묶음:
// - LOG_UPLOAD 를 켠 중계기: 묶음 그대로 Redroid `viewer-logs/web-<접두>/active.log.gz` 끝에 붙이고(logup.WebLog) LOG_INFO 로 답한다.
//   실패하면 LOG_INFO size=-1(브라우저는 그 묶음을 들고 있다가 다시 보낸다). 올리기는 세션 고루틴 하나가 차례로 한다(조작 길을 막지 않는다).
//   LOG_UPLOAD 를 끈 중계기(기본)는 올리지 않고 LOG_INFO size=0 으로만 답한다(브라우저는 그 묶음을 버린다).
// - 중계기 자기 로그에는 Session·Stats 줄만 `session id=… web …` 로 남긴다.
// 브라우저 로그 줄에는 좌표·입력 글자가 없다(지표·단계·오류만).

import (
	"bufio"
	"bytes"
	"compress/gzip"
	"fmt"
	"io"
	"strconv"
	"strings"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/logup"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
)

const (
	webLogMaxIn    = 512 << 10 // W_LOG 상한(PROTOCOL)
	webLogMaxOut   = 2 << 20   // 풀었을 때 상한(압축 폭탄 막기)
	webLogMaxLines = 2000
	webLogMaxLine  = 1500 // 중계기 로그에 남기는 줄(Stats 줄 약 700자)
	webLogQueue    = 4    // 올리기를 기다리는 묶음(넘치면 size=-1 로 답한다)
)

// webLogTags 는 중계기 자기 로그에 남기는 브라우저 줄의 꼬리표(나머지는 viewer-logs 파일에만).
var webLogTags = []string{" Session ", " Stats "}

func (ss *session) webLog(p []byte) {
	if len(p) > webLogMaxIn {
		ss.logf("web_log_drop reason=too_big n=%d", len(p))
		return
	}
	zr, err := gzip.NewReader(bytes.NewReader(p))
	if err != nil {
		ss.logf("web_log_drop reason=bad_gzip")
		return
	}
	body, err := io.ReadAll(io.LimitReader(zr, webLogMaxOut+1))
	if err != nil || len(body) > webLogMaxOut {
		ss.logf("web_log_drop reason=bad_body n=%d", len(body))
		return
	}
	sc := bufio.NewScanner(bytes.NewReader(body))
	sc.Buffer(make([]byte, 0, 4096), webLogMaxOut)
	n := 0
	for sc.Scan() {
		line := strings.TrimSpace(sc.Text())
		if line == "" {
			continue
		}
		if n++; n > webLogMaxLines {
			ss.logf("web_log_drop reason=too_many_lines")
			return
		}
		if hasTag(line) {
			if len(line) > webLogMaxLine {
				line = line[:webLogMaxLine]
			}
			// 따옴표·제어 글자는 Quote 가 막는다(줄 하나가 로그 줄 하나).
			q := strconv.Quote(line)
			ss.logf("web %s", q[1:len(q)-1])
		}
	}
	if ss.srv.cfg.LogUpload {
		ss.webLogEnqueue(p)
		return
	}
	// 올리기를 끈 중계기(기본): 받았다고만 답한다(size 0). 브라우저가 묶음을 들고 다시 보내지 않게.
	_ = ss.sendCtrl(proto.TypeLogInfo, proto.LogInfo{Size: 0, ServerMs: uint64(nowMs())}.Encode())
}

func nowMs() int64 { return time.Now().UnixMilli() }

func hasTag(line string) bool {
	for _, t := range webLogTags {
		if strings.Contains(line, t) {
			return true
		}
	}
	return false
}

// webLogEnqueue 는 묶음을 올리기 줄에 넣는다(처음이면 올리기 고루틴을 띄운다). 줄이 차면 바로 size=-1 로 답한다.
func (ss *session) webLogEnqueue(p []byte) {
	ss.wlogOnce.Do(func() {
		ss.wlogCh = make(chan []byte, webLogQueue)
		go ss.webLogUploader()
	})
	select {
	case ss.wlogCh <- append([]byte(nil), p...):
	default:
		ss.logf("web_log_up_fail err=queue_full")
		_ = ss.sendCtrl(proto.TypeLogInfo, proto.LogInfo{Size: -1, ServerMs: uint64(nowMs())}.Encode())
	}
}

func (ss *session) webLogUploader() {
	w := logup.NewWebLog(ss.srv.cfg.AdbAddr, ss.hello.Prefix)
	defer w.Close(fmt.Sprintf("%08x", ss.id))
	fails := 0
	for {
		select {
		case <-ss.closed:
			// 끊을 때 브라우저는 마지막 묶음을 보내고 바로 닫는다: 줄에 남은 것은 답 없이 마저 올린다.
			for {
				select {
				case gz := <-ss.wlogCh:
					if _, err := w.Append(gz); err != nil {
						ss.logf("web_log_up_fail err=%q at=close", logup.ErrReason(err)+": "+err.Error())
					}
				default:
					return
				}
			}
		case gz := <-ss.wlogCh:
			info, err := w.Append(gz)
			if err != nil {
				if fails++; fails <= 3 || fails%20 == 0 {
					ss.logf("web_log_up_fail err=%q n=%d", logup.ErrReason(err)+": "+err.Error(), fails)
				}
				info = proto.LogInfo{Size: -1, ServerMs: uint64(nowMs())}
			}
			_ = ss.sendCtrl(proto.TypeLogInfo, info.Encode())
		}
	}
}
