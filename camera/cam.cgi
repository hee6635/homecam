#!/bin/sh
# cam.cgi: position / home / sleep / LED / idle behaviour for the app. Always answers with the status JSON.
#   ?home  ?savehome  ?savesleep  ?gosleeppos  ?goto=H,V  ?sleep  ?wake  ?led=off|on|orange|blue  ?idle=none|home|park|sleep&delay=SEC
#   ?pgo=ID ?psave=ID ?pdel=ID ?pren=ID,HEXNAME ?padd=HEXNAME   ?ipos=ID|none&istop=0|1&delay=SEC
#   ?vol=0..10  speaker volume (libosdhook applies it in fetch_av; 6 = Xiaomi's -7 dB)
#   ?vq=0..3  picture quality (0 Xiaomi's ... 3 sharpest)   ?mic=0..10 (5 = Xiaomi's)   ?img=B,C brightness, contrast (0..100, -1 = Xiaomi's)
#   ?patrol=SECONDS|stop  visit the presets in turn
CTL=/mnt/data/bin/camctl.sh
printf 'Content-Type: application/json\r\nCache-Control: no-store\r\n\r\n'
IDLE=""; DELAY=""; IPOS=""; ISTOP=0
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
        ipos)     IPOS=$val ;;
        istop)    ISTOP=$val ;;
        pgo)      $CTL preset "$val" go ;;
        psave)    $CTL preset "$val" save ;;
        pdel)     $CTL preset "$val" del ;;
        pren)     $CTL prename "${val%%,*}" "${val#*,}" ;;
        padd)     $CTL padd "$val" ;;
        delay)    DELAY=$val ;;
        vol)      case "$val" in [0-9]|10) echo "$val" > /mnt/data/etc/spk_vol ;; esac ;;
        vq)       # read when fetch_av starts: restart it (video is back after about 25 s)
                  case "$val" in [0-3])
                      old=0; [ -f /mnt/data/etc/vq ] && read old < /mnt/data/etc/vq
                      if [ "$val" != "$old" ]; then
                          echo "$val" > /mnt/data/etc/vq
                          ( cd /; setsid /mnt/data/bin/restart_av.sh >/dev/null 2>&1 </dev/null & )
                      fi ;;
                  esac ;;
        mic)      case "$val" in [0-9]|10) echo "$val" > /mnt/data/etc/mic_vol ;; esac ;;
        img)      b=${val%%,*}; c=${val#*,}
                  ok=1; for x in "$b" "$c"; do case "$x" in -1|[0-9]|[1-9][0-9]|100) ;; *) ok=0 ;; esac; done
                  [ $ok = 1 ] && echo "$b $c" > /mnt/data/etc/img ;;
        patrol)   $CTL patrol "$val" ;;
    esac
done
IFS="$OLD_IFS"
[ -n "$IDLE" ] && $CTL idle "$IDLE" "$DELAY"
[ -n "$IPOS" ] && $CTL idle2 "$IPOS" "$ISTOP" "$DELAY"
$CTL json
