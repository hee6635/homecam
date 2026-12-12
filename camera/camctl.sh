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
[ -f "$CONF" ] && . "$CONF"

save_conf() {
    printf 'home_h=%s\nhome_v=%s\nsleep_h=%s\nsleep_v=%s\nidle_mode=%s\nidle_delay=%s\nled=%s\nled_last=%s\n' \
        "$home_h" "$home_v" "$sleep_h" "$sleep_v" "$idle_mode" "$idle_delay" "$led" "$led_last" > "$CONF.tmp" && mv "$CONF.tmp" "$CONF"
}

read_pos() { H=0; V=0; [ -f "$POS" ] && read H V < "$POS"; H=${H:-0}; V=${V:-0}; }

unparked() { [ -f /tmp/cam_parked ] && rm -f /tmp/cam_parked; }

lock() {
    n=0
    while ! mkdir /tmp/motor/lock 2>/dev/null; do
        n=$((n + 1)); [ $n -gt 300 ] && rm -rf /tmp/motor/lock   # stale lock (30 s)
        usleep 100000
    done
}
ununparked() { [ -f /tmp/cam_parked ] && rm -f /tmp/cam_parked; }

lock() { rmdir /tmp/motor/lock 2>/dev/null; }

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
        exit 0 ;;    goto)
        [ -f /tmp/motor/calibrating ] && exit 2
        unparked; lock; move_to "${2:-0}" "${3:-0}"; unlock ;;
    home)
        [ -f /tmp/motor/calibrating ] && exit 2
        unparked; lock; move_to "$home_h" "$home_v"; unlock ;;
    savehome)
        read_pos; home_h=$H; home_v=$V; save_conf ;;
    savesleep)  # where to turn when going to sleep (default: the ceiling; the lens cannot turn into the body)
        read_pos; sleep_h=$H; sleep_v=$V; save_conf ;;
    gosleeppos)
        [ -f /tmp/motor/calibrating ] && exit 2
        lock; move_to "$sleep_h" "$sleep_v"; unlock ;;
    sleep)
        touch /tmp/cam_sleep /tmp/cam_parked
        [ -f /tmp/motor/calibrating ] && exit 0
        lock; move_to "$sleep_h" "$sleep_v"; unlock ;;
    park)
        touch /tmp/cam_parked
        [ -f /tmp/motor/calibrating ] && exit 0
        lock; move_to "$sleep_h" "$sleep_v"; unlock ;;
    resume)
        rm -f /tmp/cam_sleep ;;
    wake)
        rm -f /tmp/cam_sleep /tmp/cam_parked
        [ -f /tmp/motor/calibrating ] && exit 0
        lock; move_to "$home_h" "$home_v"; unlock ;;
    calibrated)
        pidof ptzd >/dev/null || echo "0 0" > "$POS"     # ptzd writes it itself
        rm -f /tmp/motor/calibrating
        if [ -f /tmp/cam_sleep ]; then "$0" sleep; else "$0" home; fi ;;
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
    idle)   # idle MODE [DELAY]: none | home | park | sleep
        case "$2" in none|home|park|sleep) idle_mode=$2 ;; *) exit 1 ;; esac
        case "$3" in ''|*[!0-9]*) ;; *) idle_delay=$3 ;; esac
        [ "$idle_delay" -lt 10 ] && idle_delay=10
        save_conf ;;
    json)
        read_pos
        sl=false; [ -f /tmp/cam_sleep ] && sl=true
        pk=false; [ -f /tmp/cam_parked ] && pk=true
        ca=false; [ -f /tmp/motor/calibrating ] && ca=true
        vw=0; [ -f /tmp/viewers ] && read vw < /tmp/viewers
        printf '{"h":%s,"v":%s,"home_h":%s,"home_v":%s,"sleep_h":%s,"sleep_v":%s,"idle":"%s","delay":%s,"led":"%s","sleep":%s,"parked":%s,"calibrating":%s,"viewers":%s}\n' \
            "$H" "$V" "$home_h" "$home_v" "$sleep_h" "$sleep_v" "$idle_mode" "$idle_delay" "$led" "$sl" "$pk" "$ca" "${vw:-0}" ;;
    *)
        echo "usage: $0 move|goto|home|savehome|sleep|wake|led|idle|json" >&2; exit 1 ;;
esac
exit 0
