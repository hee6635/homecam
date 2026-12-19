#!/bin/sh
# assist.cgi: the voice assistant (assistd) for the app's "AI 비서" screen.
#   GET               -> {"running":..,"wake":"..","test":..,"lines":["HH:MM:SS text", ...]}  (last 300 log lines)
#   GET ?test=1|0     -> test mode on/off (wake word only chimes), then the same answer
printf 'Content-Type: application/json; charset=utf-8\r\nCache-Control: no-store\r\n\r\n'
case "$QUERY_STRING" in
    *test=1*) touch /tmp/assist_test ;;
    *test=0*) rm -f /tmp/assist_test ;;
esac
run=false; pidof assistd >/dev/null 2>&1 && run=true
test=false; [ -f /tmp/assist_test ] && test=true
wake=$(sed -n 's/^wake=//p' /mnt/data/etc/assist.conf 2>/dev/null | head -n 1)
[ -n "$wake" ] || wake=hey_jarvis
printf '{"running":%s,"test":%s,"wake":"%s","lines":[' "$run" "$test" "$wake"
tail -n 300 /tmp/assist.log 2>/dev/null | tr -d '\r' | sed 's/\\/\\\\/g; s/"/\\"/g; s/\t/ /g; s/.*/"&"/' | sed '$!s/$/,/'
printf ']}\n'
