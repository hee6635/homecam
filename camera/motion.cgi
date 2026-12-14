#!/bin/sh
# Motion data and settings for the 홈캠 app (busybox httpd, port 8081). camrtsp measures it (motion.c).
#   motion.cgi                 -> {"on":..,"thr":..,"post":..,"notify":..,"gap":..,"hook":true|false,"level":..,"active":..}
#   motion.cgi?live            -> last 600 s of levels, 1 byte each (binary)
#   motion.cgi?act=YYYYMMDD    -> that day's 10 s bins, 8640 bytes (binary)
#   motion.cgi?ev=YYYYMMDD     -> that day's events, "start end peak" per line (epoch s)
#   motion.cgi?set=1&on=&thr=&post=&notify=&gap=&hh=HOST:PORT&hid=WEBHOOK_ID   -> save, then status
CONF=/mnt/data/etc/motion.conf
DIR=/mnt/data/act

SET=""; LIVE=""; ACT=""; EV=""
ON=""; THR=""; POST=""; NOTIFY=""; GAP=""; HH=""; HID=""; HOOKSET=""
OLD_IFS="$IFS"
IFS='&'
for kv in $QUERY_STRING; do
    key=${kv%%=*}
    val=${kv#*=}
    num=1
    case "$val" in ''|*[!0-9]*) num=0 ;; esac
    case "$key" in
        set) SET=1 ;;
        live) LIVE=1 ;;
        act) case "$val" in [0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]) ACT="$val" ;; esac ;;
        ev) case "$val" in [0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]) EV="$val" ;; esac ;;
        on) [ $num = 1 ] && ON="$val" ;;
        thr) [ $num = 1 ] && THR="$val" ;;
        post) [ $num = 1 ] && POST="$val" ;;
        notify) [ $num = 1 ] && NOTIFY="$val" ;;
        gap) [ $num = 1 ] && GAP="$val" ;;
        hh) HOOKSET=1; case "$val" in *[!0-9.:]*) ;; *) HH="$val" ;; esac ;;
        hid) HOOKSET=1; case "$val" in *[!A-Za-z0-9_-]*) ;; *) HID="$val" ;; esac ;;
    esac
done
IFS="$OLD_IFS"

if [ -n "$LIVE" ]; then
    printf 'Content-Type: application/octet-stream\r\nCache-Control: no-store\r\n\r\n'
    cat /tmp/motion_live 2>/dev/null
    exit 0
fi

if [ -n "$ACT" ]; then
    printf 'Content-Type: application/octet-stream\r\nCache-Control: no-store\r\n\r\n'
    if [ "$ACT" = "$(date +%Y%m%d)" ] && [ -f /tmp/act_today ]; then cat /tmp/act_today
    else cat "$DIR/$ACT" 2>/dev/null; fi
    exit 0
fi

if [ -n "$EV" ]; then
    printf 'Content-Type: text/plain\r\nCache-Control: no-store\r\n\r\n'
    cat "$DIR/$EV.ev" 2>/dev/null
    # an event going on right now (not written yet)
    if [ "$EV" = "$(date +%Y%m%d)" ] && grep -q '^active=1' /tmp/motion_state 2>/dev/null; then
        s=$(sed -n 's/^since=//p' /tmp/motion_state)
        [ -n "$s" ] && echo "$s $(date +%s) 0 live"
    fi
    exit 0
fi

get() { sed -n "s/^$1=//p" "$CONF" 2>/dev/null; }

if [ -n "$SET" ]; then
    [ -z "$ON" ] && ON=$(get on)
    [ -z "$THR" ] && THR=$(get thr)
    [ -z "$POST" ] && POST=$(get post)
    [ -z "$NOTIFY" ] && NOTIFY=$(get notify)
    [ -z "$GAP" ] && GAP=$(get gap)
    HOOK=$(get hook)
    if [ -n "$HOOKSET" ]; then
        HOOK=""
        [ -n "$HH" ] && [ -n "$HID" ] && HOOK="http://$HH/api/webhook/$HID"
    fi
    {
        echo "on=${ON:-0}"
        echo "thr=${THR:-100}"
        echo "post=${POST:-30}"
        echo "notify=${NOTIFY:-0}"
        echo "gap=${GAP:-300}"
        [ -n "$HOOK" ] && echo "hook=$HOOK"
    } > "$CONF.tmp" && mv "$CONF.tmp" "$CONF"
fi

printf 'Content-Type: application/json\r\nCache-Control: no-store\r\n\r\n'
hook=false
[ -n "$(get hook)" ] && hook=true
# number from the config (or state) file, with a default
n() { v=$(sed -n "s/^$2=//p" "$1" 2>/dev/null); case "$v" in ''|*[!0-9]*) v=$3 ;; esac; echo "$v"; }
echo "{\"on\":$(n $CONF on 0),\"thr\":$(n $CONF thr 100),\"post\":$(n $CONF post 30),\"notify\":$(n $CONF notify 0),\"gap\":$(n $CONF gap 300),\"hook\":$hook,\"level\":$(n /tmp/motion_state level 0),\"active\":$(n /tmp/motion_state active 0)}"
