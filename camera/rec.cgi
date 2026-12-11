#!/bin/sh
# Recording control for the 홈캠 app and Home Assistant (busybox httpd, port 8081).
#   rec.cgi                 -> status JSON
#   rec.cgi?mode=off|sd|ha  -> choose where recording happens (camrtsp reads it within 5 s)
#   rec.cgi?rec=on|off      -> red camera icon on/off, used by Home Assistant in "ha" mode
CONF=/mnt/data/etc/record.conf
FLAG=/tmp/rec_on
STATUS=/tmp/rec_status

MODE=""
REC=""
OLD_IFS="$IFS"
IFS='&'
for kv in $QUERY_STRING; do
    key=${kv%%=*}
    val=${kv#*=}
    case "$key" in
        mode) case "$val" in off|sd|ha) MODE="$val" ;; esac ;;
        rec) case "$val" in on|off) REC="$val" ;; esac ;;
    esac
done
IFS="$OLD_IFS"

printf 'Content-Type: application/json\r\nCache-Control: no-store\r\n\r\n'

if [ -n "$MODE" ]; then
    echo "mode=$MODE" > "$CONF.tmp" && mv "$CONF.tmp" "$CONF" && sync
    # the flag belongs to the old mode; camrtsp sets it again for "sd" once a file is open
    rm -f "$FLAG"
fi
if [ -n "$REC" ]; then
    cur=$(sed -n 's/^mode=//p' "$CONF" 2>/dev/null)
    if [ "$cur" = "ha" ]; then
        if [ "$REC" = "on" ]; then touch "$FLAG"; else rm -f "$FLAG"; fi
    fi
fi

cur=$(sed -n 's/^mode=//p' "$CONF" 2>/dev/null)
[ -z "$cur" ] && cur=off
if [ -e "$FLAG" ]; then recording=true; else recording=false; fi
if [ -f "$STATUS" ]; then
    # camrtsp's status, with the flag read now (it may have changed since)
    sed -e "s/\"recording\":[a-z]*/\"recording\":$recording/" -e "s/\"mode\":\"[a-z]*\"/\"mode\":\"$cur\"/" "$STATUS"
else
    echo "{\"mode\":\"$cur\",\"recording\":$recording}"
fi
