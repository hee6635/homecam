#!/bin/sh
# camctl.sh: pan/tilt with a known position, home position, sleep (park + no recording), LED.
#
# motord moves the motors; with --calibrate (ptz_autostart.sh) it first drives to the end stops,
# so its position 0 0 is the same physical spot after every start. motord refuses a move that
# would leave H -73..73 / V -20..20; we clamp to the same range and keep the position in
# /tmp/motor/pos. Every move waits until motord has finished it (motord rewrites
# /tmp/motor/status after each move), so no command is lost and the position stays right.
#
#   camctl.sh move left|right|up|down STEPS     relative move (the app's joystick)
#   camctl.sh goto H V | home | savehome | savesleep | gosleeppos
#   camctl.sh sleep | wake                      park at the ceiling and pause recording / back home
#   camctl.sh led off|orange|blue               status LED (kept in cam.conf, applied at boot)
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

home_h=0; home_v=0; sleep_h=0; sleep_v=20; idle_mode=none; idle_delay=120; led=orange
[ -f "$CONF" ] && . "$CONF"

save_conf() {
    printf 'home_h=%s\nhome_v=%s\nsleep_h=%s\nsleep_v=%s\nidle_mode=%s\nidle_delay=%s\nled=%s\n' \
        "$home_h" "$home_v" "$sleep_h" "$sleep_v" "$idle_mode" "$idle_delay" "$led" > "$CONF.tmp" && mv "$CONF.tmp" "$CONF"
}

read_pos() { H=0; V=0; [ -f "$POS" ] && read H V < "$POS"; H=${H:-0}; V=${V:-0}; }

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
    n=$((d * 2 + 40))                   # timeout in 50 ms ticks
    while [ "$(cat "$ST" 2>/dev/null)" = x ] && [ $n -gt 0 ]; do usleep 50000; n=$((n - 1)); done
}

# move to H V (clamped); caller holds the lock
move_to() {
    th=$(clamp "$1" $HMIN $HMAX); tv=$(clamp "$2" $VMIN $VMAX)
    read_pos
    raw_move pan $((th - H))
    echo "$th $V" > "$POS"
    raw_move tilt $((tv - V))
    echo "$th $tv" > "$POS"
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
        [ -f /tmp/motor/calibrating ] && exit 2
        s=${3:-5}
        case "$2" in
            left)  dh=$s; dv=0 ;;           # motord "pan forward" turns the view left
            right) dh=$((-s)); dv=0 ;;
            up)    dh=0; dv=$s ;;
            down)  dh=0; dv=$((-s)) ;;
            *) exit 1 ;;
        esac
        # joystick: if a move is still running, drop this one instead of waiting. Waiting requests
        # piled up (kids holding the joystick on several phones) until memory ran out and the
        # hardware watchdog rebooted the camera.
        mkdir /tmp/motor/lock 2>/dev/null || exit 3
        read_pos; move_to $((H + dh)) $((V + dv)); unlock ;;
    goto)
        [ -f /tmp/motor/calibrating ] && exit 2
        lock; move_to "${2:-0}" "${3:-0}"; unlock ;;
    home)
        [ -f /tmp/motor/calibrating ] && exit 2
        lock; move_to "$home_h" "$home_v"; unlock ;;
    savehome)
        read_pos; home_h=$H; home_v=$V; save_conf ;;
    savesleep)  # where to turn when going to sleep (default: the ceiling; the lens cannot turn into the body)
        read_pos; sleep_h=$H; sleep_v=$V; save_conf ;;
    gosleeppos)
        [ -f /tmp/motor/calibrating ] && exit 2
        lock; move_to "$sleep_h" "$sleep_v"; unlock ;;
    sleep)
        touch /tmp/cam_sleep
        [ -f /tmp/motor/calibrating ] && exit 0
        lock; move_to "$sleep_h" "$sleep_v"; unlock ;;
    wake)
        rm -f /tmp/cam_sleep
        [ -f /tmp/motor/calibrating ] && exit 0
        lock; move_to "$home_h" "$home_v"; unlock ;;
    calibrated)
        echo "0 0" > "$POS"
        rm -f /tmp/motor/calibrating
        if [ -f /tmp/cam_sleep ]; then "$0" sleep; else "$0" home; fi ;;
    led)
        case "$2" in off|orange|blue) led=$2; save_conf; led_apply ;; *) exit 1 ;; esac ;;
    ledapply)
        led_apply ;;
    idle)   # idle MODE [DELAY]: none | home | sleep
        case "$2" in none|home|sleep) idle_mode=$2 ;; *) exit 1 ;; esac
        case "$3" in ''|*[!0-9]*) ;; *) idle_delay=$3 ;; esac
        [ "$idle_delay" -lt 10 ] && idle_delay=10
        save_conf ;;
    json)
        read_pos
        sl=false; [ -f /tmp/cam_sleep ] && sl=true
        ca=false; [ -f /tmp/motor/calibrating ] && ca=true
        vw=0; [ -f /tmp/viewers ] && read vw < /tmp/viewers
        printf '{"h":%s,"v":%s,"home_h":%s,"home_v":%s,"sleep_h":%s,"sleep_v":%s,"idle":"%s","delay":%s,"led":"%s","sleep":%s,"calibrating":%s,"viewers":%s}\n' \
            "$H" "$V" "$home_h" "$home_v" "$sleep_h" "$sleep_v" "$idle_mode" "$idle_delay" "$led" "$sl" "$ca" "${vw:-0}" ;;
    *)
        echo "usage: $0 move|goto|home|savehome|sleep|wake|led|idle|json" >&2; exit 1 ;;
esac
exit 0
