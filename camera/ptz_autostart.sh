#!/bin/sh
# PTZ autostart/watchdog for MJSXJ02CM (ptzd + busybox httpd + camidle), run by cron every minute.
# ptzd (our motor daemon; the old motord if ptzd is missing) starts with --calibrate: it drives to
# the end stops first, so position 0 0 is always the same spot; camctl.sh calibrated then turns to
# the home position (or stays parked when asleep).
export LD_LIBRARY_PATH=/mnt/data/lib:/usr/lib:/lib
if ! pidof ptzd >/dev/null 2>&1 && ! pidof motord >/dev/null 2>&1; then
  mkdir -p /tmp/motor
  rm -rf /tmp/motor/lock
  rm -f /tmp/motor/ready
  touch /tmp/motor/calibrating
  /mnt/data/bin/camctl.sh ledapply
  if [ -x /mnt/data/bin/ptzd ]; then
    ( cd /tmp/motor && setsid /mnt/data/bin/ptzd --calibrate >/dev/null 2>&1 </dev/null & )
  else
    ( cd /tmp/motor && setsid /mnt/data/bin/motord --calibrate >/dev/null 2>&1 </dev/null & )
  fi
fi
if ! netstat -tln 2>/dev/null | grep -q ':8081 '; then
  /bin/busybox httpd -p 8081 -h /mnt/data/webctl/www
fi
if ! ps | grep -q '[c]amidle.sh'; then
  ( setsid /mnt/data/bin/camidle.sh >/dev/null 2>&1 </dev/null & )
fi
# two-way talk: plays the app's voice on the speaker (port 8556)
if [ -x /mnt/data/bin/talkd ] && ! pidof talkd >/dev/null 2>&1; then
  ( setsid /mnt/data/bin/talkd >/dev/null 2>&1 </dev/null & )
fi
# voice assistant: Home Assistant connects to port 10700 (Wyoming satellite); off with /mnt/data/etc/assist.off
if [ -x /mnt/data/bin/assistd ] && [ ! -f /mnt/data/etc/assist.off ] && ! pidof assistd >/dev/null 2>&1; then
  ( cd /; setsid /mnt/data/bin/assistd >/dev/null 2>&1 </dev/null & )
fi
# Home Assistant device over MQTT (login set from the app, mqtt.cgi)
if [ -x /mnt/data/bin/hamqtt ] && ! pidof hamqtt >/dev/null 2>&1; then
  ( setsid /mnt/data/bin/hamqtt >/dev/null 2>&1 </dev/null & )
fi
exit 0
