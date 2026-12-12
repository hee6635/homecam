#!/bin/sh
# cam.cgi: position / home / sleep / LED / idle behaviour for the app. Always answers with the status JSON.
#   ?home  ?savehome  ?savesleep  ?gosleeppos  ?goto=H,V  ?sleep  ?wake  ?led=off|on|orange|blue  ?idle=none|home|park|sleep&delay=SEC
CTL=/mnt/data/bin/camctl.sh
printf 'Content-Type: application/json\r\nCache-Control: no-store\r\n\r\n'
IDLE=""; DELAY=""
OLD_IFS="$IFS"; IFS='&'
for kv in $QUERY_STRING; do
    key=${kv%%=*}; val=${kv#*=}
    case "$key" in
        home)     $CTL home ;;
        savehome) $CTL savehome ;;
        savesleep) $CTL savesleep ;;
        gosleeppos) $CTL gosleeppos ;;
        goto)     h=${val%%,*}; v=${val#*,}
                  case "$h$v" in *[!0-9-]*|'') ;; *) $CTL goto "$h" "$v" ;; esac ;;
        sleep)    $CTL sleep ;;
        wake)     $CTL wake ;;
        led)      $CTL led "$val" ;;
        idle)     IDLE=$val ;;
        delay)    DELAY=$val ;;
    esac
done
IFS="$OLD_IFS"
[ -n "$IDLE" ] && $CTL idle "$IDLE" "$DELAY"
$CTL json
