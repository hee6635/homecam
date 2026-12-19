#!/bin/sh
# camidle.sh: when nobody watches (camrtsp writes the number of viewers to /tmp/viewers; Home
# Assistant does not count) for idle_delay seconds, turn back to the home position or go to
# sleep (idle_mode in cam.conf). Someone starts watching again -> record again, but stay where it is:
# the app offers a button to turn back home.
# Started by ptz_autostart.sh; one copy only.
CTL=/mnt/data/bin/camctl.sh
last_seen=$(cut -d. -f1 /proc/uptime)
acted=0
cal=0
lk=0
while :; do
    sleep 3
    # a move lock held for over 30 s is stale (its shell was killed): remove it
    if [ -d /tmp/motor/lock ]; then lk=$((lk + 1)); [ $lk -ge 10 ] && { rmdir /tmp/motor/lock; lk=0; }; else lk=0; fi
    # calibration (ptz_autostart.sh) takes about 20-25 s; ptzd writes /tmp/motor/ready when done,
    # the old motord does not (then wait 33 s); then set the position and go home
    if [ -f /tmp/motor/calibrating ]; then
        cal=$((cal + 1))
        if [ -f /tmp/motor/ready ] || [ $cal -ge 11 ]; then cal=0; $CTL calibrated; fi
        continue
    fi
    cal=0
    idle_mode=none; idle_delay=120; idle_pos=; idle_stop=0
    [ -f /mnt/data/etc/cam.conf ] && . /mnt/data/etc/cam.conf
    if [ -z "$idle_pos" ]; then
        case "$idle_mode" in home) idle_pos=home ;; park) idle_pos=sleep ;; sleep) idle_pos=sleep; idle_stop=1 ;; *) idle_pos=none ;; esac
    fi
    now=$(cut -d. -f1 /proc/uptime)
    vw=0; [ -f /tmp/viewers ] && read vw < /tmp/viewers
    if [ "${vw:-0}" -gt 0 ]; then
        last_seen=$now
        acted=0
        talked=0
        [ -f /tmp/cam_sleep ] && $CTL resume
        continue
    fi
    # the voice assistant woke it up (camctl.sh assist think): count the idle time again, and once
    # the talk is over (camctl.sh assist done) go back to the idle position 30 s later
    if [ -f /tmp/assist_woke ]; then rm -f /tmp/assist_woke; last_seen=$now; acted=0; woke=1; fi
    if [ -f /tmp/assist_done ]; then
        rm -f /tmp/assist_done
        if [ "$woke" = 1 ]; then woke=0; acted=0; last_seen=$((now - ${idle_delay:-120} + 30)); talked=1; fi
    fi
    [ $acted -eq 1 ] && continue
    [ $((now - last_seen)) -lt "${idle_delay:-120}" ] && continue
    acted=1
    # after a voice talk, assistd plays a short "going to sleep" sound
    if [ "$talked" = 1 ] && [ "$idle_pos" != none ]; then echo sleep > /tmp/assist_sound; fi
    talked=0
    # go to the chosen preset (none = stay); idle_stop also pauses recording
    if [ "$idle_stop" = 1 ]; then $CTL sleep "$idle_pos"
    elif [ "$idle_pos" = home ]; then $CTL home
    elif [ "$idle_pos" != none ]; then $CTL park "$idle_pos"
    fi
done
