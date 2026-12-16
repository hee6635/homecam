#!/bin/sh
# restart_av.sh: restart fetch_av (Xiaomi's watchdog starts it again, video is back after about
# 25 s) so settings it reads at start take effect (picture quality, /mnt/data/etc/vq), then
# restart talkd, which talks to the new fetch_av. One at a time.
mkdir /tmp/restart_av.lock 2>/dev/null || exit 0
p=$(pidof fetch_av)
[ -n "$p" ] && kill $p
n=0
while [ $n -lt 60 ]; do
    sleep 1; n=$((n + 1))
    q=$(pidof fetch_av)
    [ -n "$q" ] && [ "$q" != "$p" ] && break
done
sleep 20
killall talkd 2>/dev/null
cd /
( setsid /mnt/data/bin/talkd >/dev/null 2>&1 </dev/null & )
# assistd exits with the old fetch_av; start it again at once (cron would within a minute)
if [ -x /mnt/data/bin/assistd ] && [ ! -f /mnt/data/etc/assist.off ] && ! pidof assistd >/dev/null; then
    ( setsid /mnt/data/bin/assistd >/dev/null 2>&1 </dev/null & )
fi
rmdir /tmp/restart_av.lock
