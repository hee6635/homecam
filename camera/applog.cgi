#!/bin/sh
# applog.cgi: the app POSTs its Tailscale log here when logging in fails, so it can be read on
# the camera (/tmp/applog.txt, RAM only, at most 64 KB, replaced each time).
printf 'Content-Type: application/json\r\nCache-Control: no-store\r\n\r\n'
n=${CONTENT_LENGTH:-0}
case "$n" in ''|*[!0-9]*) n=0 ;; esac
[ "$n" -gt 65536 ] && n=65536
if [ "$n" -gt 0 ]; then
    head -c "$n" > /tmp/applog.txt
    echo '{"ok":true}'
else
    echo '{"ok":false}'
fi
