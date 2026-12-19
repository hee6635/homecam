#!/bin/sh
# assist.cgi: the voice assistant (assistd) for the app's "AI 비서" screen.
#   GET               -> {"running":..,"wake":"..","test":..,"lines":["HH:MM:SS text", ...]}  (last 300 log lines)
#   GET ?test=1|0     -> test mode on/off (wake word only chimes), then the same answer
#   GET ?rec=1|0      -> wake word recording on/off (assistd saves the mic to /tmp/wakerec; test mode
#                        goes with it so a call only chimes). "rec_s" = seconds saved so far in all files
printf 'Content-Type: application/json; charset=utf-8\r\nCache-Control: no-store\r\n\r\n'
#   GET ?fx=1         -> just {"fx":"listen|heard|think|speak|done","at":unix seconds,"now":..,"q":"last question","a":"last answer"}
#                        (polled every second by the AI 비서 screen)
case "$QUERY_STRING" in
    *fx=1*)
        set -- $(cat /tmp/assist_fx 2>/dev/null)
        js() { tr -d '\r' | sed 's/\\/\\\\/g; s/"/\\"/g; s/\t/ /g' | head -c 600; }
        q=$(grep 'heard: ' /tmp/assist.log 2>/dev/null | tail -n 1 | sed 's/^.*heard: //' | js)
        a=$(grep 'answer: ' /tmp/assist.log 2>/dev/null | tail -n 1 | sed 's/^.*answer: //' | js)
        printf '{"fx":"%s","at":%d,"now":%d,"q":"%s","a":"%s"}\n' "${1:-done}" "${2:-0}" "$(date +%s)" "$q" "$a"
        exit 0 ;;
esac
case "$QUERY_STRING" in
    *test=1*) touch /tmp/assist_test ;;
    *test=0*) rm -f /tmp/assist_test ;;
    *rec=1*) touch /tmp/assist_test /tmp/assist_rec ;;
    *rec=0*) rm -f /tmp/assist_rec /tmp/assist_test ;;
esac
run=false; pidof assistd >/dev/null 2>&1 && run=true
test=false; [ -f /tmp/assist_test ] && test=true
rec=false; [ -f /tmp/assist_rec ] && rec=true
recb=$(cat /tmp/wakerec/*.alaw 2>/dev/null | wc -c)
wake=$(sed -n 's/^wake=//p' /mnt/data/etc/assist.conf 2>/dev/null | head -n 1)
[ -n "$wake" ] || wake=hey_jarvis
printf '{"running":%s,"test":%s,"rec":%s,"rec_s":%d,"wake":"%s","lines":[' "$run" "$test" "$rec" $((recb / 16000)) "$wake"
tail -n 300 /tmp/assist.log 2>/dev/null | tr -d '\r' | sed 's/\\/\\\\/g; s/"/\\"/g; s/\t/ /g; s/.*/"&"/' | sed '$!s/$/,/'
printf ']'
# ?since=YYYYMMDD-HHMMSS (0 = everything): the saved conversations from then on (same second included,
# the app drops the ones it has), at most 5000 lines a time
case "$QUERY_STRING" in
    *since=*)
        since=$(echo "$QUERY_STRING" | sed -n 's/.*since=\([0-9-]*\).*/\1/p')
        [ -n "$since" ] || since=0
        printf ',"hist":['
        cat /mnt/data/assist_hist.log.1 /mnt/data/assist_hist.log 2>/dev/null | tr -d '\r' | awk -v s="$since" '$1 >= s' | head -n 5000 |
            sed 's/\\/\\\\/g; s/"/\\"/g; s/\t/ /g; s/.*/"&"/' | sed '$!s/$/,/'
        printf ']' ;;
esac
printf '}\n'
