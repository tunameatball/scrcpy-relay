// Package logup 은 로그 올리기(PROTOCOL.md "Log upload")다: 앱이 보낸 진단 로그를 중계기가 Redroid `viewer-logs/<접두>/` 에 쓴다.
// 한 TCP 연결에 LOG_* 요청과 LOG_INFO 답이 여러 번 오간다. 오류는 ERR 를 보내고 연결을 닫는다.
//
// 셸 명령은 아래 고정 틀뿐이고, 틀에 들어가는 값은 검사한 접두(16진 4자리)·이름(허용 목록)·중계기가 셈한 숫자다(모두 작은따옴표 안).
// 앱이 보낸 데이터·줄은 명령에 넣지 않고 sync 로 임시 파일(`.in`)에 올린 뒤 cat 으로 붙인다. 올린 파일은 지우지 않는다:
// 지우는 것은 중계기의 임시 파일 `.in` 과, 이어 붙이기가 맞지 않을 때의 `.part` 뿐이다(규약).
package logup

import (
	"bufio"
	"errors"
	"fmt"
	"log"
	"net"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"github.com/tunameatball/scrcpy-relay/relay/internal/adb"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
)

const (
	logRoot       = "/data/local/tmp/viewer-logs"
	logMaxPut     = 512 << 10
	logMaxLine    = 512
	logMaxPrefix  = 0x7ffe
	logIdle       = 30 * time.Second
	logCmdTimeout = 10 * time.Second

	logListCmd   = "stat -c '%%s %%n' '%s'/* 2>/dev/null; echo end"
	logMkdirCmd  = "mkdir -p '%s'"
	logAppendCmd = "cat '%[1]s' >> '%[2]s' && rm -f '%[1]s' && stat -c %%s '%[2]s'"
	logMoveCmd   = "mv '%[1]s' '%[2]s' && stat -c %%s '%[2]s'"
	logTruncCmd  = "truncate -s %[2]d '%[1]s'"
	logRmCmd     = "rm -f '%s'"
)

// 이름 허용 목록: 고정 셋과 닫힌 조각 `[A-Za-z0-9._-]{1,64}.gz`(첫 글자는 영숫자 — 숨은 이름·`-` 로 시작하는 이름을 막는다).
var logNameRe = regexp.MustCompile(`^(active\.log\.gz|meta\.txt|marks\.log|[A-Za-z0-9][A-Za-z0-9._-]{0,63}\.gz)$`)

// 파일 하나·접두 폴더 합계의 상한. 시험은 작게 바꿔 쓴다(32MB·256MB 바이트를 만들면 느린 기계의 -race 에서 답이 5초를 넘길 수 있다).
var (
	logMaxFile int64 = 32 << 20
	logMaxDir  int64 = 256 << 20
)

func validLogName(n string) bool { return logNameRe.MatchString(n) && !strings.Contains(n, "..") }

// logReplaceable: COMMIT mode 0 이 있는 파일을 바꿔도 되는 이름(앱이 통째로 다시 올리는 것). 나머지는 처음 한 번만 쓴다.
func logReplaceable(n string) bool { return n == "active.log.gz" || n == "meta.txt" }

// 목록 출력 상한: 줄당 약 75B 라 64KiB 면 파일 870개쯤에서 end 가 잘린다.
const logOutMax = 4 << 20

var logPrefixLocks sync.Map // uint16 → *sync.Mutex

func logPrefixLock(p uint16) *sync.Mutex {
	m, _ := logPrefixLocks.LoadOrStore(p, &sync.Mutex{})
	return m.(*sync.Mutex)
}

func logDir(prefix uint16) string { return fmt.Sprintf("%s/%04x", logRoot, prefix) }

// logErr 는 앱에 보내는 ERR 까닭.
type logErr string

func (e logErr) Error() string { return string(e) }

type logConn struct {
	adbAddr  string
	c        net.Conn
	a        *adb.Conn
	made     map[uint16]bool
	ops      int
	putBytes int64
}

// Serve 는 첫 LOG_* 틀([typ]·[p], 중계기가 이미 읽었다)부터 연결이 닫힐 때까지 답하고 연결을 닫는다. adb 는 [adbAddr] 에 붙는다.
func Serve(c net.Conn, typ byte, p []byte, adbAddr string) {
	t0 := time.Now()
	lc := &logConn{adbAddr: adbAddr, c: c, made: map[uint16]bool{}}
	defer func() {
		if lc.a != nil {
			lc.a.Close(nil)
		}
		c.Close()
	}()
	r := bufio.NewReader(c)
	var err error
	for {
		var info proto.LogInfo
		info, err = lc.do(typ, p)
		if err != nil {
			_ = c.SetWriteDeadline(time.Now().Add(5 * time.Second))
			_ = proto.WriteFrame(c, proto.TypeErr, []byte(errReason(err)))
			break
		}
		lc.ops++
		_ = c.SetWriteDeadline(time.Now().Add(10 * time.Second))
		if err = proto.WriteFrame(c, proto.TypeLogInfo, info.Encode()); err != nil {
			break
		}
		_ = c.SetReadDeadline(time.Now().Add(logIdle))
		if typ, p, err = proto.ReadFrame(r); err != nil {
			err = nil // 앱이 닫았다(보통)
			break
		}
	}
	e := "-"
	if err != nil {
		e = strconv.Quote(err.Error())
	}
	log.Printf("logup end from=%s ops=%d put_bytes=%d ms=%d err=%s", c.RemoteAddr(), lc.ops, lc.putBytes, time.Since(t0).Milliseconds(), e)
}

func errReason(err error) string {
	var le logErr
	if errors.As(err, &le) {
		return string(le)
	}
	return "adb_fail"
}

// from 은 로그 줄의 보낸 쪽(앱 연결 주소, 웹은 "web").
func (lc *logConn) from() string {
	if lc.c == nil {
		return "web"
	}
	return lc.c.RemoteAddr().String()
}

func (lc *logConn) adb() (*adb.Conn, error) {
	if lc.a != nil {
		select {
		case <-lc.a.Closed():
			lc.a = nil
		default:
			return lc.a, nil
		}
	}
	a, err := adb.Dial(lc.adbAddr, 3*time.Second)
	if err != nil {
		return nil, logErr("adb_unreachable")
	}
	lc.a = a
	return a, nil
}

// run 은 고정 틀 하나를 shell v2 로 돌린다. 0 이 아닌 종료는 오류.
func (lc *logConn) run(cmd string) (string, error) {
	a, err := lc.adb()
	if err != nil {
		return "", err
	}
	r, err := a.ShellV2RunMax(cmd, logCmdTimeout, logOutMax)
	if err != nil {
		return "", err
	}
	if r.Exit != 0 {
		return r.Stdout, fmt.Errorf("exit=%d stderr=%q", r.Exit, strings.TrimSpace(r.Stderr))
	}
	return r.Stdout, nil
}

func (lc *logConn) push(path string, data []byte) error {
	a, err := lc.adb()
	if err != nil {
		return err
	}
	return a.Push(path, data, 0o644, logCmdTimeout)
}

// list 는 접두 폴더의 파일 크기(이름 → 바이트)와 합계.
func (lc *logConn) list(prefix uint16) (map[string]int64, int64, error) {
	return lc.listDir(logDir(prefix))
}

// listDir 은 폴더 하나의 파일 크기와 합계(앱 폴더·웹 폴더가 같이 쓴다).
func (lc *logConn) listDir(dir string) (map[string]int64, int64, error) {
	out, err := lc.run(fmt.Sprintf(logListCmd, dir))
	if err != nil {
		return nil, 0, err
	}
	sizes := map[string]int64{}
	var total int64
	for _, ln := range strings.Split(out, "\n") {
		sz, path, ok := strings.Cut(strings.TrimSpace(ln), " ")
		if !ok {
			continue
		}
		n, err := strconv.ParseInt(sz, 10, 64)
		if err != nil || !strings.HasPrefix(path, dir+"/") {
			continue
		}
		sizes[path[len(dir)+1:]] = n
		total += n
	}
	if !strings.Contains(out, "end") {
		return nil, 0, fmt.Errorf("list: unexpected output %q", out)
	}
	return sizes, total, nil
}

func (lc *logConn) mkdir(prefix uint16) error {
	if lc.made[prefix] {
		return nil
	}
	if _, err := lc.run(fmt.Sprintf(logMkdirCmd, logDir(prefix))); err != nil {
		return err
	}
	lc.made[prefix] = true
	return nil
}

func sizeOr(m map[string]int64, name string) int64 {
	if n, ok := m[name]; ok {
		return n
	}
	return -1
}

// parseSize 는 append·move 틀 끝의 `stat -c %s` 줄.
func parseSize(out string) (int64, error) {
	f := strings.Fields(out)
	if len(f) == 0 {
		return 0, fmt.Errorf("no size in %q", out)
	}
	return strconv.ParseInt(f[len(f)-1], 10, 64)
}

func (lc *logConn) tooBig(prefix uint16, name string, size, total int64) error {
	log.Printf("logup too_big from=%s prefix=%04x name=%s size=%d total=%d max_file=%d max_dir=%d", lc.from(), prefix, name, size, total, logMaxFile, logMaxDir)
	return logErr("too_big")
}

func serverMs() uint64 { return uint64(time.Now().UnixMilli()) }

// do 는 요청 하나를 처리한다.
func (lc *logConn) do(typ byte, p []byte) (proto.LogInfo, error) {
	switch typ {
	case proto.TypeLogStat, proto.TypeLogPut, proto.TypeLogCommit, proto.TypeLogMark:
	default:
		return proto.LogInfo{}, logErr("bad_frame")
	}
	r, err := proto.DecodeLog(typ, p)
	if err != nil {
		return proto.LogInfo{}, logErr("bad_frame")
	}
	if r.Prefix > logMaxPrefix {
		return proto.LogInfo{}, logErr("bad_prefix")
	}
	if typ != proto.TypeLogMark && !validLogName(r.Name) {
		return proto.LogInfo{}, logErr("bad_name")
	}
	// 같은 접두의 틀은 한 번에 하나(연결이 둘이면 같은 .in 을 쓰고, 상한 검사와 쓰기 사이가 벌어진다).
	mu := logPrefixLock(r.Prefix)
	mu.Lock()
	defer mu.Unlock()
	dir := logDir(r.Prefix)
	switch typ {
	case proto.TypeLogStat:
		sizes, total, err := lc.list(r.Prefix)
		if err != nil {
			return proto.LogInfo{}, err
		}
		return proto.LogInfo{Size: sizeOr(sizes, r.Name), DirTotal: uint64(total), ServerMs: serverMs()}, nil

	case proto.TypeLogPut:
		if len(r.Data) > logMaxPut {
			return proto.LogInfo{}, logErr("bad_frame")
		}
		sizes, total, err := lc.list(r.Prefix)
		if err != nil {
			return proto.LogInfo{}, err
		}
		partName := r.Name + ".part"
		part := sizeOr(sizes, partName)
		have := max(part, 0)
		if r.Offset > uint64(have) {
			return proto.LogInfo{}, logErr(fmt.Sprintf("mismatch %d", part))
		}
		newSize := int64(r.Offset) + int64(len(r.Data))
		newTotal := total - have + newSize
		if newSize > logMaxFile || newTotal > logMaxDir {
			return proto.LogInfo{}, lc.tooBig(r.Prefix, partName, newSize, newTotal)
		}
		if err := lc.mkdir(r.Prefix); err != nil {
			return proto.LogInfo{}, err
		}
		partPath := dir + "/" + partName
		if r.Offset == 0 {
			if err := lc.push(partPath, r.Data); err != nil {
				return proto.LogInfo{}, err
			}
		} else {
			if int64(r.Offset) < have {
				if _, err := lc.run(fmt.Sprintf(logTruncCmd, partPath, r.Offset)); err != nil {
					return proto.LogInfo{}, err
				}
			}
			if len(r.Data) > 0 {
				in := partPath + ".in"
				if err := lc.push(in, r.Data); err != nil {
					return proto.LogInfo{}, err
				}
				out, err := lc.run(fmt.Sprintf(logAppendCmd, in, partPath))
				if err != nil {
					return proto.LogInfo{}, err
				}
				if got, err := parseSize(out); err != nil || got != newSize {
					return proto.LogInfo{}, fmt.Errorf("put size %q want %d", out, newSize)
				}
			}
		}
		lc.putBytes += int64(len(r.Data))
		return proto.LogInfo{Size: newSize, DirTotal: uint64(newTotal), ServerMs: serverMs()}, nil

	case proto.TypeLogCommit:
		if r.Mode > 1 {
			return proto.LogInfo{}, logErr("bad_frame")
		}
		sizes, total, err := lc.list(r.Prefix)
		if err != nil {
			return proto.LogInfo{}, err
		}
		partPath := dir + "/" + r.Name + ".part"
		namePath := dir + "/" + r.Name
		part := sizeOr(sizes, r.Name+".part")
		if part < 0 {
			return proto.LogInfo{}, logErr("no_part")
		}
		cur := sizeOr(sizes, r.Name)
		if r.Mode == 0 && cur >= 0 && !logReplaceable(r.Name) {
			// 올린 로그는 지우지 않는다: 닫힌 조각·marks.log 는 바꾸지 않는다. 같은 크기면 다시 보낸 것으로 보고 .part 만 지운다.
			if cur != part {
				return proto.LogInfo{}, logErr("exists")
			}
			if _, err := lc.run(fmt.Sprintf(logRmCmd, partPath)); err != nil {
				return proto.LogInfo{}, err
			}
			return proto.LogInfo{Size: cur, DirTotal: uint64(total - part), ServerMs: serverMs()}, nil
		}
		if r.Mode == 0 {
			out, err := lc.run(fmt.Sprintf(logMoveCmd, partPath, namePath))
			if err != nil {
				return proto.LogInfo{}, err
			}
			n, err := parseSize(out)
			if err != nil {
				return proto.LogInfo{}, err
			}
			return proto.LogInfo{Size: n, DirTotal: uint64(total - max(cur, 0)), ServerMs: serverMs()}, nil
		}
		// 이어 붙이기: name 의 지금 크기가 expect 일 때만(없으면 0 으로 본다). 아니면 .part 를 지우고 mismatch.
		if max(cur, 0) != r.Expect {
			if _, err := lc.run(fmt.Sprintf(logRmCmd, partPath)); err != nil {
				return proto.LogInfo{}, err
			}
			return proto.LogInfo{}, logErr(fmt.Sprintf("mismatch %d", cur))
		}
		if max(cur, 0)+part > logMaxFile {
			return proto.LogInfo{}, lc.tooBig(r.Prefix, r.Name, max(cur, 0)+part, total)
		}
		out, err := lc.run(fmt.Sprintf(logAppendCmd, partPath, namePath))
		if err != nil {
			return proto.LogInfo{}, err
		}
		n, err := parseSize(out)
		if err != nil {
			return proto.LogInfo{}, err
		}
		return proto.LogInfo{Size: n, DirTotal: uint64(total), ServerMs: serverMs()}, nil

	default: // tLogMark
		line := r.Line
		if line == "" || len(line) > logMaxLine || !utf8.ValidString(line) || strings.ContainsAny(line, "\r\n\x00") {
			return proto.LogInfo{}, logErr("bad_line")
		}
		sizes, total, err := lc.list(r.Prefix)
		if err != nil {
			return proto.LogInfo{}, err
		}
		cur := max(sizeOr(sizes, "marks.log"), 0)
		add := int64(len(line) + 1)
		if cur+add > logMaxFile || total+add > logMaxDir {
			return proto.LogInfo{}, lc.tooBig(r.Prefix, "marks.log", cur+add, total+add)
		}
		if err := lc.mkdir(r.Prefix); err != nil {
			return proto.LogInfo{}, err
		}
		marks := dir + "/marks.log"
		in := marks + ".in"
		if err := lc.push(in, []byte(line+"\n")); err != nil {
			return proto.LogInfo{}, err
		}
		out, err := lc.run(fmt.Sprintf(logAppendCmd, in, marks))
		if err != nil {
			return proto.LogInfo{}, err
		}
		n, err := parseSize(out)
		if err != nil {
			return proto.LogInfo{}, err
		}
		return proto.LogInfo{Size: n, DirTotal: uint64(total + add), ServerMs: serverMs()}, nil
	}
}
