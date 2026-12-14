#!/bin/sh
# Recording control for the 홈캠 app and Home Assistant (busybox httpd, port 8081).
#   rec.cgi                 -> status JSON
#   rec.cgi?mode=off|sd|ha  -> choose where recording happens (camrtsp reads it within 5 s)
#   rec.cgi?stop=N          -> end Home Assistant's recording: drop it and refuse it for N s more
#   rec.cgi?start=SEC       -> Home Assistant was asked to record SEC s (only then is "ha" mode "recording")
CONF=/mnt/data/etc/record.conf
FLAG=/tmp/rec_on
STATUS=/tmp/rec_status

#   rec.cgi?list            -> every recording + card space
#   rec.cgi?dd=DAY&df=FILE  -> delete one recording (not the one being written)
#   rec.cgi?delday=DAY      -> delete a whole day (except the file being written)
MODE=""
LIST=""
DD=""
DF=""
DELDAY=""
OLD_IFS="$IFS"
IFS='&'
for kv in $QUERY_STRING; do
    key=${kv%%=*}
    val=${kv#*=}
    case "$key" in
        mode) case "$val" in off|sd|ha) MODE="$val" ;; esac ;;
        list) LIST=1 ;;
        dd) case "$val" in [0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]) DD="$val" ;; esac ;;
        df) case "$val" in [0-9][0-9]-[0-9][0-9]-[0-9][0-9].mp4) DF="$val" ;; esac ;;
        delday) case "$val" in [0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]) DELDAY="$val" ;; esac ;;
        stop) case "$val" in ''|*[!0-9]*) val=60 ;; esac
              [ "$val" -gt 3700 ] && val=3700
              rm -f /tmp/rec_until
              echo $(($(date +%s) + val + 15)) > /tmp/rec_block ;;
        start) case "$val" in ''|*[!0-9]*) val=600 ;; esac      # HA was asked to record SEC seconds
              [ "$val" -gt 3700 ] && val=3700
              echo $(($(date +%s) + val + 10)) > /tmp/rec_until.tmp && mv /tmp/rec_until.tmp /tmp/rec_until ;;
    esac
done
IFS="$OLD_IFS"

printf 'Content-Type: application/json\r\nCache-Control: no-store\r\n\r\n'

# rec.cgi?list -> every recording: {"files":[{"d":"20261212","f":"00-04-05.mp4","s":bytes},...]}
# files are served by httpd at /rec/<d>/<f> (www/rec is a link to the card's record folder)
REC=/mnt/sdcard/record
# the file camrtsp is writing right now (never deleted)
busy=""
[ -e "$FLAG" ] && busy=$(sed -n 's/.*"file":"\([^"]*\)".*/\1/p' "$STATUS" 2>/dev/null)

if [ -n "$DD" ] && [ -n "$DF" ]; then
    f="$REC/$DD/$DF"
    case "$busy" in *"$DD/$DF") echo '{"ok":false,"error":"recording"}'; exit 0 ;; esac
    if [ -f "$f" ] && rm -f "$f"; then
        rmdir "$REC/$DD" 2>/dev/null
        sync
        echo '{"ok":true}'
    else
        echo '{"ok":false,"error":"missing"}'
    fi
    exit 0
fi

if [ -n "$DELDAY" ]; then
    n=0
    for f in "$REC/$DELDAY"/*.mp4; do
        [ -f "$f" ] || continue
        case "$busy" in *"$DELDAY/${f##*/}") continue ;; esac
        rm -f "$f" && n=$((n + 1))
    done
    rmdir "$REC/$DELDAY" 2>/dev/null
    sync
    echo "{\"ok\":true,\"deleted\":$n}"
    exit 0
fi

if [ -n "$LIST" ]; then
    # card space in MB (fields counted from the end, in case df wraps a long device name)
    # (no card mounted -> 0 0, which the app shows as "no SD card")
    sp="0 0"
    grep -q ' /mnt/sdcard ' /proc/mounts && \
        sp=$(df -k /mnt/sdcard 2>/dev/null | tail -1 | awk '{ printf "%d %d", $(NF-4) / 1024, $(NF-2) / 1024 }')
    tot=${sp% *}; fre=${sp#* }
    case "$tot" in ''|*[!0-9]*) tot=0 ;; esac
    case "$fre" in ''|*[!0-9]*) fre=0 ;; esac
    ls -lR "$REC" 2>/dev/null | awk -v tot="$tot" -v fre="$fre" -v busy="$busy" '
        /:$/ { n = split(substr($0, 1, length($0) - 1), p, "/"); d = p[n]; next }
        $NF ~ /^[0-9][0-9]-[0-9][0-9]-[0-9][0-9]\.mp4$/ && d ~ /^[0-9]+$/ {
            b = (busy != "" && index(busy, d "/" $NF)) ? ",\"busy\":true" : ""
            printf "%s{\"d\":\"%s\",\"f\":\"%s\",\"s\":%s%s}", (c++ ? "," : ""), d, $NF, $5, b }
        BEGIN { printf "{\"files\":[" }
        END { printf "],\"total_mb\":%d,\"free_mb\":%d}\n", tot, fre }'
    exit 0
fi

if [ -n "$MODE" ]; then
    echo "mode=$MODE" > "$CONF.tmp" && mv "$CONF.tmp" "$CONF" && sync
    # the flag belongs to the old mode; camrtsp sets it again for "sd" once a file is open
    rm -f "$FLAG"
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
