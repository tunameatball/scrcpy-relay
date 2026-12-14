#!/bin/bash
# 에뮬레이터 앱으로 세션 하나: 중계기 sessions 확인 → transport 설정 → 보기 화면 → N초 → 뒤로 → 요약.
# 사용: RELAY_HOST=192.0.2.10 RELAY_SSH=user@192.0.2.10 emu_session.sh <이름> <초> <udp|tcp> [raw|flac|opus]
#   RELAY_HOST: 앱이 붙을 중계기 주소. RELAY_SSH: 중계기 컨테이너가 도는 호스트(ssh, 컨테이너 이름은 RELAY_CONTAINER, 기본 scrcpy-relay).
NAME=$1; SECS=$2; TR=$3; AC=${4:-raw}
E="adb -s emulator-5554"
S=${OUT:-$PWD}   # 로그(run-<이름>.log)를 둘 곳
PKG=${PKG:-io.github.tunameatball.scrcpyrelay}
HOST=${RELAY_HOST:?set RELAY_HOST}
SSH=${RELAY_SSH:-$HOST}
CT=${RELAY_CONTAINER:-scrcpy-relay}
P=/data/data/$PKG/shared_prefs/main.xml
sess() { ssh "$SSH" "docker exec $CT /scrcpy-relay healthcheck" | grep -oE "sessions=[0-9]+" | cut -d= -f2; }
[ -z "$NOCHECK" ] && [ "$(sess)" != "0" ] && { echo "$NAME relay sessions busy STOP"; exit 1; }
$E root >/dev/null 2>&1
$E shell am force-stop $PKG
$E shell "grep -q 'name=\"transport\"' $P && sed -i 's#<string name=\"transport\">[^<]*</string>#<string name=\"transport\">$TR</string>#' $P || sed -i 's#</map>#    <string name=\"transport\">$TR</string>\n</map>#' $P"
$E shell "grep -q 'name=\"audio_codec\"' $P && sed -i 's#<string name=\"audio_codec\">[^<]*</string>#<string name=\"audio_codec\">$AC</string>#' $P || sed -i 's#</map>#    <string name=\"audio_codec\">$AC</string>\n</map>#' $P"
$E logcat -c
t0=$(date +%H:%M:%S)
$E shell am start -n $PKG/io.github.tunameatball.scrcpyrelay.ViewerActivity --es host "$HOST" > /dev/null
sleep "$SECS"
$E logcat -d > "$S/run-$NAME.log"
$E shell input keyevent KEYCODE_BACK
sleep 4
t1=$(date +%H:%M:%S)
L="$S/run-$NAME.log"
g() { grep -oE "$1" "$L" | tail -1; }
echo "$NAME $t0-$t1 $(g 'transport=[a-z>-]+') $(g 'first_frame after_header_ms=[0-9]+') $(g 'Session shared [^ ]+ [^ ]+ [^ ]+') $(g 'catchup ms=[0-9]+ frames=[0-9]+ span_ms=[0-9]+ backlog_max_ms=[0-9]+') $(g 'render_fps=[0-9.]+') $(g 'header codec=[a-z0-9]+') $(g 'decoder name=[^ ]+ csd_bytes=[0-9]+ codec=[a-z]+') $(g 'audio_codec_fallback[^"]*') $(g 'aud_dec_us_avg=[0-9-]+') $(g 'aud_enc_us_avg=[0-9-]+') $(g 'aud_enc_kbps=[0-9-]+') $(g 'codecs flac=[^ ]+ opus=[^ ]+') $(g 'aud_kbps=[0-9]+') $(g 'aud_underrun_n=[0-9]+') $(g 'aud_hold_ms=[0-9]+') $(g 'av_diff_ms=-?[0-9-]+') $(g 'aud_udp_recovered_n=[0-9-]+') $(g 'aud_udp_lost_n=[0-9-]+') $(g 'aud_udp_lost_whole_n=[0-9-]+') $(g 'gop_ms=[0-9]+') $(g 'viewers=[0-9]+') errors=$(grep -c 'RV.Session: error' "$L")"
ssh "$SSH" "docker logs --since 2m $CT 2>&1" | grep -E 'session (start|id=[0-9a-f]+ (ready|end))|shared (start|restart|stop)' | tail -4 | cut -c1-230 | sed 's/^/  relay: /'
