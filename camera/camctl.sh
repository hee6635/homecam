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
CHUNK=3             # first joystick chunk: 3 steps (~0.2 s) so a tap or a new direction is quick
BIGCHUNK=10         # while the same direction is held: 10 steps (~0.7 s) per motord command.
                    # Every motord command has a ~0.07 s stop-and-start built in (measured; sending
                    # the next one early does not help), so bigger = fewer breaks but a later stop.
# Only ever send motord "pan|tilt forward|reverse N": an unknown word ("pan stop") kills motord.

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
        # Joystick: the newest command wins. It is written to /tmp/motor/next; whoever holds the lock
        # moves in small chunks and checks "next" between chunks, so a new direction (or "stop" when
        # the finger lifts) replaces the rest of the old move within about 0.2 s. A request that finds
        # the lock taken returns at once: no shell is left waiting (a pile of waiting requests once
        # ran the camera out of memory and the hardware watchdog rebooted it).
        # The mover runs in the background so the HTTP answer is immediate.
        [ -f /tmp/motor/calibrating ] && exit 2
        case "$2" in left|right|up|down|stop) ;; *) exit 1 ;; esac
        echo "$2 ${3:-5}" > /tmp/motor/next.tmp && mv /tmp/motor/next.tmp /tmp/motor/next
        [ -d /tmp/motor/lock ] && exit 0          # a mover is running and will take it
        # start-stop-daemon -b: a plain "&" child keeps busybox httpd from answering until it ends
        start-stop-daemon -S -b -x /mnt/data/bin/camctl.sh -- mover
        exit 0 ;;
    mover)
        # motord cannot cut a move short, and every motord command costs a ~0.1 s stop-and-start.
        # So: the first chunk is small (a tap moves a little and a new direction cuts in fast);
        # while the same direction keeps coming (finger held) the chunks grow to $BIGCHUNK and the
        # remaining steps add up, so the motor runs on with few breaks. A different direction or
        # "stop" takes over at the end of the running chunk.
        # (names jd/jn/jc/pd: raw_move and move_to use d, n, c themselves)
        while mkdir /tmp/motor/lock 2>/dev/null; do
            pd=""; jn=0; streak=0
            while :; do
                if [ -f /tmp/motor/next ]; then
                    read nd nn < /tmp/motor/next; rm -f /tmp/motor/next
                    case "$nn" in ''|*[!0-9]*) nn=5 ;; esac
                    [ "$nn" -gt 50 ] && nn=50
                    if [ "$nd" = "$pd" ]; then
                        cap=20; [ "$nn" -gt $cap ] && cap=$nn
                        jn=$((jn + nn)); [ "$jn" -gt $cap ] && jn=$cap
                        streak=1
                    else
                        pd=$nd; jn=$nn; streak=0
                    fi
                fi
                [ "$pd" = stop ] && jn=0
                [ "$jn" -gt 0 ] || break
                jc=$CHUNK; [ $streak -eq 1 ] && jc=$BIGCHUNK
                [ "$jn" -lt $jc ] && jc=$jn
                read_pos
                case "$pd" in
                    left)  move_to $((H + jc)) "$V" ;;      # motord "pan forward" turns the view left
                    right) move_to $((H - jc)) "$V" ;;
                    up)    move_to "$H" $((V + jc)) ;;
                    down)  move_to "$H" $((V - jc)) ;;
                esac
                jn=$((jn - jc))
            done
            unlock
            # a command that came in just before the unlock: pick it up
            [ -f /tmp/motor/next ] || break
        done
        exit 0 ;;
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
