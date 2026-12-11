#!/bin/sh
# RTSP autostart/watchdog for MJSXJ02CM (run every minute from /etc/crontab)
# camrtsp reads frames straight from fetch_av and serves RTSP on 8554
# (replaces framegrabber -> FIFO -> rtspserver). Original: rtsp_autostart.sh.orig
export LD_LIBRARY_PATH=/mnt/data/lib:/usr/lib:/lib
pidof camrtsp >/dev/null 2>&1 && exit 0
killall rtspserver framegrabber 2>/dev/null
setsid /mnt/data/bin/camrtsp -p 8554 >/dev/null 2>&1 </dev/null &
exit 0
