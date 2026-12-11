#!/bin/sh
# Clock sync from an HTTP "Date:" header (replaces the Xiaomi cloud time sync).
# Run every minute from /etc/crontab: syncs right away after boot, then twice an hour.
y=$(date +%Y); m=$(date +%M)
[ "$y" -ge 2024 ] && [ "$m" != "00" ] && [ "$m" != "30" ] && exit 0
for u in http://192.168.50.1/ http://connectivitycheck.gstatic.com/generate_204; do
  d=$(wget -S -O /dev/null -T 5 "$u" 2>&1 | sed -n 's/^ *Date: *//p' | head -n1)
  [ -n "$d" ] && date -u -s "$d" -D "%a, %d %b %Y %H:%M:%S GMT" >/dev/null 2>&1 && exit 0
done
exit 1
