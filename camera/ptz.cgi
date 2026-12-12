#!/bin/sh
# ptz.cgi?dir=left|right|up|down&steps=N  -> camctl.sh move (waits until the move is done)
PTZ_CONF="/mnt/data/webctl/ptz.conf"
DEFAULT_STEPS=5
INVERT_PAN=0
INVERT_TILT=0
[ -f "$PTZ_CONF" ] && . "$PTZ_CONF"
DIR=""
STEPS="$DEFAULT_STEPS"
OLD_IFS="$IFS"
IFS='&'
for kv in $QUERY_STRING; do
    key=${kv%%=*}
    val=${kv#*=}
    case "$key" in
        dir) DIR="$val" ;;
        steps) case "$val" in ''|*[!0-9]*) ;; *) STEPS="$val" ;; esac ;;
    esac
done
IFS="$OLD_IFS"
[ "$STEPS" -gt 50 ] && STEPS=50
case "$DIR" in
    left)  [ "$INVERT_PAN" = "1" ] && DIR=right ;;
    right) [ "$INVERT_PAN" = "1" ] && DIR=left ;;
    up)    [ "$INVERT_TILT" = "1" ] && DIR=down ;;
    down)  [ "$INVERT_TILT" = "1" ] && DIR=up ;;
    stop)  ;;                                  # finger lifted: cut the running move short
    *) DIR="" ;;
esac
printf 'Content-Type: application/json\r\nCache-Control: no-store\r\n\r\n'
if [ -z "$DIR" ]; then echo '{"ok":false,"error":"bad dir"}'; exit 0; fi
if ! pidof ptzd >/dev/null && ! pidof motord >/dev/null; then echo '{"ok":false,"error":"motord not running"}'; exit 0; fi
# answers at once; the newest command replaces whatever is still moving
/mnt/data/bin/camctl.sh move "$DIR" "$STEPS"
case $? in
    0) read H V < /tmp/motor/pos; echo "{\"ok\":true,\"h\":$H,\"v\":$V}" ;;
    2) echo '{"ok":false,"error":"calibrating"}' ;;
    *) echo '{"ok":false,"error":"move failed"}' ;;
esac
