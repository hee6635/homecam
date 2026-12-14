#!/bin/sh
# Home Assistant device link (hamqtt) settings for the 홈캠 app (busybox httpd, port 8081).
#   GET                      -> {"configured":true|false,"host":"..","user":"HEX","state":"ok|auth|down|noconf"}
#   POST host=IP&user=HEX&pass=HEX   (pass empty = keep the saved one)  -> save, then status
#   POST clear=1             -> forget the login
# The password is stored only in /mnt/data/etc/mqtt.conf (mode 600) and never sent back.
CONF=/mnt/data/etc/mqtt.conf
get() { sed -n "s/^$1=//p" "$CONF" 2>/dev/null; }

if [ "$REQUEST_METHOD" = POST ]; then
    LEN=${CONTENT_LENGTH:-0}
    case "$LEN" in ''|*[!0-9]*) LEN=0 ;; esac
    [ "$LEN" -gt 2000 ] && LEN=0
    BODY=$(head -c "$LEN")
    H=""; U=""; P=""; CLR=""
    OLD_IFS="$IFS"; IFS='&'
    for kv in $BODY; do
        key=${kv%%=*}; val=${kv#*=}
        case "$key" in
            host) case "$val" in *[!0-9.]*|'') ;; *) H="$val" ;; esac ;;
            user) case "$val" in *[!0-9a-f]*) ;; *) U="$val" ;; esac ;;
            pass) case "$val" in *[!0-9a-f]*) ;; *) P="$val" ;; esac ;;
            clear) CLR=1 ;;
        esac
    done
    IFS="$OLD_IFS"
    if [ -n "$CLR" ]; then
        rm -f "$CONF"
    elif [ -n "$H" ] && [ -n "$U" ]; then
        [ -z "$P" ] && P=$(get pass)
        umask 077
        { echo "host=$H"; echo "port=1883"; echo "user=$U"; echo "pass=$P"; } > "$CONF.tmp" && mv "$CONF.tmp" "$CONF"
        chmod 600 "$CONF"
        echo connecting > /tmp/mqtt_state
        sleep 3                       # hamqtt notices the new file within a second
    fi
fi

printf 'Content-Type: application/json\r\nCache-Control: no-store\r\n\r\n'
st=$(cat /tmp/mqtt_state 2>/dev/null); st=${st:-down}
pidof hamqtt >/dev/null 2>&1 || st=stopped
if [ -f "$CONF" ]; then
    echo "{\"configured\":true,\"host\":\"$(get host)\",\"user\":\"$(get user)\",\"state\":\"$st\"}"
else
    echo "{\"configured\":false,\"host\":\"\",\"user\":\"\",\"state\":\"$st\"}"
fi
