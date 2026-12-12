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
# split into vertical + horizontal part (diagonals: upleft upright downleft downright)
VP=""; HP=""
case "$DIR" in
    stop) ;;                                   # finger lifted: stop the running move
    up*) VP=up; HP=${DIR#up} ;;
    down*) VP=down; HP=${DIR#down} ;;
    *) HP=$DIR ;;
esac
case "$HP" in ''|left|right) ;; *) DIR="" ;; esac
if [ -n "$DIR" ] && [ "$DIR" != stop ]; then
    [ "$INVERT_PAN" = "1" ] && case "$HP" in left) HP=right ;; right) HP=left ;; esac
    [ "$INVERT_TILT" = "1" ] && case "$VP" in up) VP=down ;; down) VP=up ;; esac
    DIR="$VP$HP"
fi
printf 'Content-Type: application/json\r\nCache-Control: no-store\r\n\r\n'
if [ -z "$DIR" ]; then echo '{"ok":false,"error":"bad dir"}'; exit 0; fi
if [ -f /tmp/motor/calibrating ]; then echo '{"ok":false,"error":"calibrating"}'; exit 0; fi
# ptzd running (it writes /tmp/motor/ready): hand it the command right here, shell builtins only,
# no other process. A joystick sends this several times a second from every phone, and a pile of
# processes once ran the camera out of memory (the hardware watchdog then reboots it).
[ -f /tmp/cam_parked ] && rm -f /tmp/cam_parked    # moved by hand: no home button
if [ -f /tmp/motor/ready ]; then
    if [ "$DIR" = stop ]; then echo stop > /tmp/motor/event; else echo "run $DIR" > /tmp/motor/event; fi
    read H V < /tmp/motor/pos
    echo "{\"ok\":true,\"h\":$H,\"v\":$V}"
    exit 0
fi
if ! pidof motord >/dev/null; then echo '{"ok":false,"error":"motor daemon not running"}'; exit 0; fi
case "$DIR" in up?*|down?*) DIR=${DIR%%[lr]*} ;; esac   # old motord: no diagonals
/mnt/data/bin/camctl.sh move "$DIR" "$STEPS"
case $? in
    0) read H V < /tmp/motor/pos; echo "{\"ok\":true,\"h\":$H,\"v\":$V}" ;;
    2) echo '{"ok":false,"error":"calibrating"}' ;;
    *) echo '{"ok":false,"error":"move failed"}' ;;
esac
