#!/bin/sh
# camctl.sh: pan/tilt with a known position, home position, sleep (park + no recording), LED.
#
# ptzd (our motor daemon, ptzd.c; the old motord is the fallback) moves the motors; with
# --calibrate (ptz_autostart.sh) it first drives to the end stops, so position 0 0 is the same
# physical spot after every start. ptzd keeps the position in /tmp/motor/pos itself, also when a
# move is cut short. Counted moves wait until /tmp/motor/status is rewritten.
#
#   camctl.sh move left|right|up|down|stop      joystick: run while held, stop on release
#   camctl.sh goto H V | home | savehome | savesleep | gosleeppos
#   camctl.sh park                              turn to the sleep position only (recording goes on)
#   camctl.sh sleep | wake | resume             park at the sleep position and pause recording /
#                                               back home / record again but stay parked (someone
#                                               opened the app: it offers a home button while parked)
#   camctl.sh led off|on|orange|blue            status LED (kept in cam.conf, applied at boot)
#   camctl.sh preset ID go|save|del | prename ID HEX | padd HEX
#                                               named positions (presets file: id h v hexname;
#                                               home and sleep always exist, home cannot be deleted)
#   camctl.sh calibrated                        camidle.sh calls it once motord --calibrate has finished
#   camctl.sh json                              status for cam.cgi
CONF=/mnt/data/etc/cam.conf
POS=/tmp/motor/pos
EV=/tmp/motor/event
ST=/tmp/motor/status
# Physical range after calibration (the motor library steps 0..141 / 0..36; calibration leaves
# 0 0 at 86 / 20 steps from the far ends). Going past an end stop loses steps, so stay inside.
HMIN=-54; HMAX=73
VMIN=-15; VMAX=20
# Never send motord anything but "pan|tilt forward|reverse N": an unknown word kills motord.

home_h=0; home_v=0; sleep_h=0; sleep_v=20; idle_mode=none; idle_delay=120; led=orange; led_last=orange
idle_pos=; idle_stop=
[ -f "$CONF" ] && . "$CONF"
# idle_pos (preset id or none) + idle_stop (pause recording) replace the old idle_mode
if [ -z "$idle_pos" ]; then
    case "$idle_mode" in
        home) idle_pos=home; idle_stop=0 ;;
        park) idle_pos=sleep; idle_stop=0 ;;
        sleep) idle_pos=sleep; idle_stop=1 ;;
        *) idle_pos=none; idle_stop=0 ;;
    esac
fi
idle_stop=${idle_stop:-0}
PRE=/mnt/data/etc/presets
# names are kept as hex of the UTF-8 text (the app encodes and decodes), so nothing needs escaping
if [ ! -f "$PRE" ]; then
    printf 'home %s %s eab8b0ebb3b820ec9c84ecb998\nsleep %s %s eca088eca08420ec9c84ecb998\n' "$home_h" "$home_v" "$sleep_h" "$sleep_v" > "$PRE"
fi

save_conf() {
    printf 'home_h=%s\nhome_v=%s\nsleep_h=%s\nsleep_v=%s\nidle_mode=%s\nidle_pos=%s\nidle_stop=%s\nidle_delay=%s\nled=%s\nled_last=%s\n' \
        "$home_h" "$home_v" "$sleep_h" "$sleep_v" "$idle_mode" "$idle_pos" "$idle_stop" "$idle_delay" "$led" "$led_last" > "$CONF.tmp" && mv "$CONF.tmp" "$CONF"
}

# PH PV of preset ID (empty if there is none)
preset_pos() {
    PH=; PV=
    while read _i _h _v _n; do [ "$_i" = "$1" ] && { PH=$_h; PV=$_v; }; done < "$PRE"
}

# rewrite the presets file: preset_set ID H V HEX (H empty = delete; a new ID is appended)
preset_set() {
    found=0
    while read _i _h _v _n; do
        if [ "$_i" = "$1" ]; then
            found=1; [ -n "$2" ] && echo "$_i $2 $3 $4"
        else
            echo "$_i $_h $_v $_n"
        fi
    done < "$PRE" > "$PRE.tmp"
    [ $found -eq 0 ] && [ -n "$2" ] && echo "$1 $2 $3 $4" >> "$PRE.tmp"
    mv "$PRE.tmp" "$PRE"
    # keep cam.conf's home / sleep in step (wake, calibration and older apps use them)
    preset_pos home; home_h=${PH:-$home_h}; home_v=${PV:-$home_v}
    preset_pos sleep; sleep_h=${PH:-$sleep_h}; sleep_v=${PV:-$sleep_v}
    save_conf
}

read_pos() { H=0; V=0; [ -f "$POS" ] && read H V < "$POS"; H=${H:-0}; V=${V:-0}; }

unparked() { [ -f /tmp/cam_parked ] && rm -f /tmp/cam_parked; }

# patrol: a background camctl.sh patrolloop visits the presets in turn while /tmp/patrol.pid
# holds its pid; any other move (joystick, goto, preset, home, sleep, wake) ends it
PATROL=/tmp/patrol.pid
patrol_stop() { rm -f "$PATROL"; }

lock() {
    n=0
    while ! mkdir /tmp/motor/lock 2>/dev/null; do
        n=$((n + 1)); [ $n -gt 300 ] && rm -rf /tmp/motor/lock   # stale lock (30 s)
        usleep 100000
    done
}
unlock() { rmdir /tmp/motor/lock 2>/dev/null; }

clamp() { v=$1; [ "$v" -lt "$2" ] && v=$2; [ "$v" -gt "$3" ] && v=$3; echo "$v"; }

# one motord move, waits until it is done (about 70 ms per step)
raw_move() {
    axis=$1; d=$2
    [ "$d" -eq 0 ] && return 0
    if [ "$d" -gt 0 ]; then cmd="$axis forward $d"; else cmd="$axis reverse $((-d))"; d=$((-d)); fi
    echo x > "$ST"
    echo "$cmd" > "$EV"
    n=$((d * 5 + 100))                  # timeout in 20 ms ticks
    s=x
    while [ $n -gt 0 ]; do
        read s < "$ST" 2>/dev/null; [ "$s" = x ] || break
        usleep 20000; n=$((n - 1))
    done
}

# move to H V (clamped); caller holds the lock
move_to() {
    th=$(clamp "$1" $HMIN $HMAX); tv=$(clamp "$2" $VMIN $VMAX)
    read_pos
    if pidof ptzd >/dev/null; then
        raw_move pan $((th - H)); read_pos
        raw_move tilt $((tv - V))
    else
        raw_move pan $((th - H))
        echo "$th $V" > "$POS"
        raw_move tilt $((tv - V))
        echo "$th $tv" > "$POS"
    fi
}

led_apply() {
    [ -d /sys/class/gpio/gpio78 ] || echo 78 > /sys/class/gpio/export
    echo out > /sys/class/gpio/gpio78/direction
    case "$led" in
        off)  echo 0 > /sys/class/gpio/gpio36/value; echo 0 > /sys/class/gpio/gpio78/value ;;
        blue) echo 1 > /sys/class/gpio/gpio36/value; echo 1 > /sys/class/gpio/gpio78/value ;;
        *)    echo 1 > /sys/class/gpio/gpio36/value; echo 0 > /sys/class/gpio/gpio78/value ;;
    esac
}

case "$1" in
    move)
        # Joystick. ptzd (our motor daemon) runs the motor while "run DIR" keeps coming and stops
        # at "stop" (finger lifted) or when no "run" has come for 0.8 s; a tap still moves 3 steps.
        # Answers at once: nothing waits here, so no pile of shells however hard it is pressed.
        [ -f /tmp/motor/calibrating ] && exit 2
        patrol_stop
        case "$2" in
            left|right|up|down) cmd="run $2" ;;
            stop) cmd="stop" ;;
            *) exit 1 ;;
        esac
        if pidof ptzd >/dev/null; then
            echo "$cmd" > "$EV"
        elif [ "$2" != stop ] && mkdir /tmp/motor/lock 2>/dev/null; then
            # fallback for the old motord: a short counted move, dropped while one is running
            read_pos
            case "$2" in
                left)  move_to $((H + 5)) "$V" ;;
                right) move_to $((H - 5)) "$V" ;;
                up)    move_to "$H" $((V + 5)) ;;
                down)  move_to "$H" $((V - 5)) ;;
            esac
            unlock
        fi
        exit 0 ;;
    goto)
        [ -f /tmp/motor/calibrating ] && exit 2
        patrol_stop; unparked; lock; move_to "${2:-0}" "${3:-0}"; unlock ;;
    home)
        [ -f /tmp/motor/calibrating ] && exit 2
        patrol_stop; unparked; lock; move_to "$home_h" "$home_v"; unlock ;;
    patrol)     # patrol SECONDS | stop: visit every preset but the sleep position, SECONDS at each
        patrol_stop
        [ "$2" = stop ] && exit 0
        case "$2" in ''|*[!0-9]*) exit 1 ;; esac
        n=0; while read i h v nm; do [ "$i" = sleep ] || n=$((n + 1)); done < "$PRE"
        [ $n -lt 2 ] && exit 1
        cd /; ( setsid "$0" patrolloop "$2" >/dev/null 2>&1 </dev/null & )
        sleep 1 ;;
    patrolloop)
        echo $$ > "$PATROL"
        d=$2; [ "$d" -lt 5 ] && d=5; [ "$d" -gt 3600 ] && d=3600
        unparked
        while [ "$(cat "$PATROL" 2>/dev/null)" = "$$" ]; do
            for id in $(while read i h v nm; do [ "$i" = sleep ] || echo "$i"; done < "$PRE"); do
                [ "$(cat "$PATROL" 2>/dev/null)" = "$$" ] || exit 0
                if [ -f /tmp/motor/calibrating ] || [ -f /tmp/cam_sleep ]; then sleep 5; continue; fi
                preset_pos "$id"; [ -z "$PH" ] && continue
                lock; move_to "$PH" "$PV"; unlock
                t=0; while [ $t -lt "$d" ] && [ "$(cat "$PATROL" 2>/dev/null)" = "$$" ]; do sleep 1; t=$((t + 1)); done
            done
        done ;;
    savehome|savesleep)
        read_pos; id=home; [ "$1" = savesleep ] && id=sleep
        n=; while read i h v nm; do [ "$i" = $id ] && n=$nm; done < "$PRE"
        preset_set $id "$H" "$V" "$n" ;;
    preset)     # preset ID go|save|del
        id=$2; case "$id" in ''|*[!a-z0-9]*) exit 1 ;; esac
        preset_pos "$id"; [ -z "$PH" ] && exit 1
        case "$3" in
            go)
                [ -f /tmp/motor/calibrating ] && exit 2
                patrol_stop
                if [ "$id" = home ]; then unparked; else touch /tmp/cam_parked; fi
                lock; move_to "$PH" "$PV"; unlock ;;
            save)
                n=; while read i h v nm; do [ "$i" = "$id" ] && n=$nm; done < "$PRE"
                read_pos; preset_set "$id" "$H" "$V" "$n" ;;
            del)
                [ "$id" = home ] && exit 1
                preset_set "$id" "" "" ""
                [ "$idle_pos" = "$id" ] && { idle_pos=none; save_conf; } ;;
            *) exit 1 ;;
        esac ;;
    prename)    # prename ID HEX
        case "$2" in ''|*[!a-z0-9]*) exit 1 ;; esac
        case "$3" in ''|*[!0-9a-f]*) exit 1 ;; esac
        [ ${#3} -gt 120 ] && exit 1
        preset_pos "$2"; [ -z "$PH" ] && exit 1
        preset_set "$2" "$PH" "$PV" "$3" ;;
    padd)       # padd HEX: the current position as a new preset
        case "$2" in ''|*[!0-9a-f]*) exit 1 ;; esac
        [ ${#2} -gt 120 ] && exit 1
        [ $(wc -l < "$PRE") -ge 12 ] && exit 1
        read_pos; id=p$(date +%s); preset_set "$id" "$H" "$V" "$2" ;;
    gosleeppos)
        [ -f /tmp/motor/calibrating ] && exit 2
        lock; move_to "$sleep_h" "$sleep_v"; unlock ;;
    sleep|park)   # [ID]: turn to preset ID (default: the sleep position); sleep also pauses recording
        [ "$1" = sleep ] && touch /tmp/cam_sleep
        patrol_stop
        id=${2:-sleep}
        [ "$id" = home ] || touch /tmp/cam_parked
        [ -f /tmp/motor/calibrating ] && exit 0
        [ "$id" = none ] && exit 0
        preset_pos "$id"; [ -z "$PH" ] && { PH=$sleep_h; PV=$sleep_v; }
        lock; move_to "$PH" "$PV"; unlock ;;
    resume)
        rm -f /tmp/cam_sleep ;;
    wake)
        patrol_stop
        rm -f /tmp/cam_sleep /tmp/cam_parked
        [ -f /tmp/motor/calibrating ] && exit 0
        lock; move_to "$home_h" "$home_v"; unlock ;;
    calibrated)
        pidof ptzd >/dev/null || echo "0 0" > "$POS"     # ptzd writes it itself
        rm -f /tmp/motor/calibrating
        if [ -f /tmp/cam_sleep ]; then "$0" sleep "$idle_pos"; else "$0" home; fi ;;
    led)
        # on = back to the last colour (the app's LED button turns it off and on)
        case "$2" in
            off) led=off ;;
            on) led=$led_last ;;
            orange|blue) led=$2; led_last=$2 ;;
            *) exit 1 ;;
        esac
        save_conf; led_apply ;;
    ledapply)
        led_apply ;;
    assist)
        # voice assistant cues, called by assistd: listen (wake word heard, ready: blue) → heard (someone is talking: orange)
        # → think (blue/orange blinking, back to the home position and a nod) → speak (blue) → done (the LED setting again).
        # The LED setting in cam.conf is not changed. /mnt/data/etc/assist_fx.off turns this off.
        # The app's AI 비서 screen reads the state from /tmp/assist_fx (assist.cgi ?fx=1), LED cues or not.
        echo "$2 $(date +%s)" > /tmp/assist_fx
        [ -f /mnt/data/etc/assist_fx.off ] && exit 0
        FL=/tmp/assist_think
        led_rgb() {    # led_rgb BLUE(1/0): LED on in blue or orange
            [ -d /sys/class/gpio/gpio78 ] || echo 78 > /sys/class/gpio/export
            echo out > /sys/class/gpio/gpio78/direction
            echo 1 > /sys/class/gpio/gpio36/value; echo "$1" > /sys/class/gpio/gpio78/value
        }
        case "$2" in
            listen) rm -f $FL; led_rgb 1 ;;
            heard)  rm -f $FL; led_rgb 0 ;;
            speak)  rm -f $FL; usleep 100000; led_rgb 1 ;;
            done)   rm -f $FL; usleep 100000; led_apply; touch /tmp/assist_done ;;   # camidle: idle again in 30 s
            think)
                echo $$ > $FL
                (   # blink while thinking; give up after 30 s
                    n=0; c=1
                    while [ "$(cat $FL 2>/dev/null)" = "$$" ] && [ $n -lt 100 ]; do
                        c=$((1 - c)); led_rgb $c; usleep 300000; n=$((n + 1))
                    done
                    [ $n -ge 100 ] && { rm -f $FL; led_apply; }
                ) &
                # back home, then nod (down and up). A sleeping camera wakes up for it (camidle
                # puts it back to sleep after the idle delay if nobody watches).
                [ -f /tmp/motor/calibrating ] && exit 0
                patrol_stop; unparked; rm -f /tmp/cam_sleep; touch /tmp/assist_woke; lock
                move_to "$home_h" "$home_v"
                read_pos
                if [ $((V - 4)) -ge $VMIN ]; then raw_move tilt -4; raw_move tilt 4
                else raw_move tilt 4; raw_move tilt -4; fi
                unlock ;;
            *) exit 1 ;;
        esac ;;
    idle)   # idle MODE [DELAY]: none | home | park | sleep  (older apps)
        case "$2" in none|home|park|sleep) idle_mode=$2 ;; *) exit 1 ;; esac
        case "$2" in home) idle_pos=home; idle_stop=0 ;; park) idle_pos=sleep; idle_stop=0 ;;
            sleep) idle_pos=sleep; idle_stop=1 ;; *) idle_pos=none; idle_stop=0 ;; esac
        case "$3" in ''|*[!0-9]*) ;; *) idle_delay=$3 ;; esac
        [ "$idle_delay" -lt 10 ] && idle_delay=10
        save_conf ;;
    idle2)  # idle2 POS STOP DELAY: POS a preset id or none, STOP 0|1
        case "$2" in ''|*[!a-z0-9]*) exit 1 ;; esac
        idle_pos=$2; idle_stop=0; [ "$3" = 1 ] && idle_stop=1
        shift
        case "$3" in ''|*[!0-9]*) ;; *) idle_delay=$3 ;; esac
        [ "$idle_delay" -lt 10 ] && idle_delay=10
        save_conf ;;
    json)
        read_pos
        sl=false; [ -f /tmp/cam_sleep ] && sl=true
        pk=false; [ -f /tmp/cam_parked ] && pk=true
        ca=false; [ -f /tmp/motor/calibrating ] && ca=true
        vw=0; [ -f /tmp/viewers ] && read vw < /tmp/viewers
        pl=; while read id h v n; do pl="$pl${pl:+,}{\"id\":\"$id\",\"h\":$h,\"v\":$v,\"name\":\"$n\"}"; done < "$PRE"
        vol=6; [ -f /mnt/data/etc/spk_vol ] && read vol < /mnt/data/etc/spk_vol
        vq=0; [ -f /mnt/data/etc/vq ] && read vq < /mnt/data/etc/vq
        mic=5; [ -f /mnt/data/etc/mic_vol ] && read mic < /mnt/data/etc/mic_vol
        ib=-1; ic=-1; [ -f /mnt/data/etc/img ] && read ib ic < /mnt/data/etc/img
        pt=0; [ -f "$PATROL" ] && kill -0 "$(cat "$PATROL")" 2>/dev/null && pt=1
        printf '{"h":%s,"v":%s,"home_h":%s,"home_v":%s,"sleep_h":%s,"sleep_v":%s,"idle":"%s","idle_pos":"%s","idle_stop":%s,"delay":%s,"led":"%s","sleep":%s,"parked":%s,"calibrating":%s,"viewers":%s,"vol":%s,"vq":%s,"mic":%s,"img":[%s,%s],"patrol":%s,"presets":[%s]}\n' \
            "$H" "$V" "$home_h" "$home_v" "$sleep_h" "$sleep_v" "$idle_mode" "$idle_pos" "$idle_stop" "$idle_delay" "$led" "$sl" "$pk" "$ca" "${vw:-0}" "${vol:-6}" "${vq:-0}" "${mic:-5}" "${ib:--1}" "${ic:--1}" "$pt" "$pl" ;;
    *)
        echo "usage: $0 move|goto|home|savehome|sleep|wake|led|idle|json" >&2; exit 1 ;;
esac
exit 0
