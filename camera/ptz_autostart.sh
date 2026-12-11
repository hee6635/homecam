#!/bin/sh
# PTZ autostart/watchdog for MJSXJ02CM (motord + busybox httpd + camidle), run by cron every minute.
# motord starts with --calibrate: it drives to the end stops first, so position 0 0 is always the
# same spot; camctl.sh calibrated then turns to the home position (or stays parked when asleep).
export LD_LIBRARY_PATH=/mnt/data/lib:/usr/lib:/lib
if ! pidof motord >/dev/null 2>&1; then
  mkdir -p /tmp/motor
  rm -rf /tmp/motor/lock
  touch /tmp/motor/calibrating
  /mnt/data/bin/camctl.sh ledapply
  ( cd /tmp/motor && setsid /mnt/data/bin/motord --calibrate >/dev/null 2>&1 </dev/null & )
  ( (sleep 30; /mnt/data/bin/camctl.sh calibrated) >/dev/null 2>&1 </dev/null & )
fi
if ! netstat -tln 2>/dev/null | grep -q ':8081 '; then
  /bin/busybox httpd -p 8081 -h /mnt/data/webctl/www
fi
if ! pgrep -f camidle.sh >/dev/null 2>&1; then
  ( setsid /mnt/data/bin/camidle.sh >/dev/null 2>&1 </dev/null & )
fi
exit 0
