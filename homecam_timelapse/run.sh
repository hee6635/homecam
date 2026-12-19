#!/bin/bash
# 홈캠 타임랩스: the camera's main stream (key frames only, 1 a second) keeps /tmp/latest.jpg fresh;
# every INTERVAL s, while the camera looks at the veranda (its sleep position), that frame is kept.
# Each finished hour is encoded to /data/hours/DAY/HH.mp4 (30 fps) and the frames are deleted; the
# hours of a day are joined into /media/timelapse/DAY.mp4 (what the app plays). KEEP days are kept.
# The camera lets the User-Agent "HomeCamTL" stream while it sleeps and does not count it as a viewer.
O=/data/options.json
CAM=$(jq -r .camera $O)
IV=$(jq -r .interval $O)
KEEP=$(jq -r .keep_days $O)
ONLY=$(jq -r .only_veranda $O)
W=$(jq -r .width $O)
CRF=$(jq -r .crf $O)
export TZ=$(jq -r '.timezone // "Asia/Seoul"' $O)   # the container runs in UTC otherwise
OUT=/media/timelapse
RAW=/data/raw
HR=/data/hours
LATEST=/tmp/latest.jpg
mkdir -p "$OUT" "$RAW" "$HR"

log() { echo "$(date '+%m-%d %H:%M:%S') $*"; }

grab() {
    while true; do
        ffmpeg -nostdin -hide_banner -loglevel error -user_agent HomeCamTL -rtsp_transport tcp -timeout 15000000 \
            -skip_frame nokey -i "rtsp://$CAM:8554/mainstream" -an -vf "scale=$W:-2" -q:v 3 \
            -f image2 -update 1 -y "$LATEST"
        log "stream ended, again in 10 s"
        sleep 10
    done
}

at_veranda() {
    [ "$ONLY" = true ] || return 0
    local j
    j=$(curl -s -m 4 "http://$CAM:8081/cgi-bin/cam.cgi") || return 1
    echo "$j" | jq -e '.h == .sleep_h and .v == .sleep_v and (.calibrating | not)' >/dev/null 2>&1
}

# join the hours of DAY into /media/timelapse/DAY.mp4
build_day() {
    local day=$1 list=/tmp/concat_$1.txt
    ls "$HR/$day"/*.mp4 >/dev/null 2>&1 || return
    : > "$list"
    for f in "$HR/$day"/*.mp4; do echo "file '$f'" >> "$list"; done
    if ffmpeg -nostdin -hide_banner -loglevel error -y -f concat -safe 0 -i "$list" -c copy -movflags +faststart \
        -f mp4 "$OUT/.$day.part"; then
        # frame times for the whole day: one HHMMSS per frame (hours from before this existed get
        # their frames spread evenly over the hour)
        local f t n i sec hh
        : > "$OUT/.$day.times"
        for f in "$HR/$day"/*.mp4; do
            t="${f%.mp4}.txt"
            if [ -s "$t" ]; then
                cat "$t" >> "$OUT/.$day.times"
            else
                n=$(ffprobe -v error -count_packets -select_streams v:0 -show_entries stream=nb_read_packets -of csv=p=0 "$f")
                hh=$(basename "$f" .mp4)
                for ((i = 0; i < ${n:-0}; i++)); do
                    sec=$(( i * 3600 / n ))
                    printf '%s%02d%02d\n' "$hh" $((sec / 60)) $((sec % 60)) >> "$OUT/.$day.times"
                done
            fi
        done
        mv -f "$OUT/.$day.part" "$OUT/$day.mp4"
        # HA only serves media files, so the list rides inside a 1-pixel SVG (lines between the comment marks)
        mkdir -p "$OUT/times"
        { echo '<svg xmlns="http://www.w3.org/2000/svg" width="1" height="1"><!--'; cat "$OUT/.$day.times"; echo '--></svg>'; } > "$OUT/times/$day.svg"
        rm -f "$OUT/.$day.times" "$OUT/$day.times.txt"
    else
        rm -f "$OUT/.$day.part"
    fi
    rm -f "$list"
}

# encode every finished hour of frames (all but CUR = "DAY/HH")
encode_pending() {
    local cur=$1 d day hh n t0
    mkdir /tmp/enc.lock 2>/dev/null || return
    for d in "$RAW"/*/*; do
        [ -d "$d" ] || continue
        hh=$(basename "$d"); day=$(basename "$(dirname "$d")")
        [ "$day/$hh" = "$cur" ] && continue
        n=$(ls "$d"/*.jpg 2>/dev/null | wc -l)
        if [ "$n" -gt 0 ]; then
            mkdir -p "$HR/$day"
            t0=$(date +%s)
            if ffmpeg -nostdin -hide_banner -loglevel error -y -framerate 30 -pattern_type glob -i "$d/*.jpg" \
                -vf "scale=trunc(iw/2)*2:trunc(ih/2)*2" -c:v libx264 -preset slow -crf "$CRF" -pix_fmt yuv420p \
                -movflags +faststart -f mp4 "$HR/$day/$hh.part"; then
                mv -f "$HR/$day/$hh.part" "$HR/$day/$hh.mp4"
                # the real time of each frame (HHMMSS, same order as the glob), for the app's timeline
                ls "$d"/*.jpg | sed 's#.*/##; s/\.jpg$//' > "$HR/$day/$hh.txt"
                log "$day $hh: $n frames -> $(( $(stat -c %s "$HR/$day/$hh.mp4") / 1024 )) KB in $(( $(date +%s) - t0 )) s"
                build_day "$day"
            else
                rm -f "$HR/$day/$hh.part"
                log "$day $hh: encoding failed, frames kept"
                continue
            fi
        fi
        rm -rf "$d"
        rmdir "$RAW/$day" 2>/dev/null
    done
    # older than KEEP days
    local cut
    cut=$(date -d "@$(( $(date +%s) - KEEP * 86400 ))" +%Y%m%d)
    for f in "$OUT"/*.mp4; do
        [ -e "$f" ] || continue
        day=$(basename "$f" .mp4)
        [[ "$day" =~ ^[0-9]{8}$ ]] && [ "$day" \< "$cut" ] && { rm -f "$f" "$OUT/times/$day.svg"; log "removed $day"; }
    done
    for d in "$HR"/* "$RAW"/*; do
        [ -d "$d" ] || continue
        day=$(basename "$d")
        [[ "$day" =~ ^[0-9]{8}$ ]] && [ "$day" \< "$cut" ] && rm -rf "$d"
    done
    rmdir /tmp/enc.lock
}

log "camera $CAM, every $IV s, keep $KEEP days, only veranda $ONLY, width $W, crf $CRF"
rm -rf /tmp/enc.lock
# days made before frame times existed: write their times file once
for d in "$HR"/*; do
    [ -d "$d" ] || continue
    day=$(basename "$d")
    [ -e "$OUT/times/$day.svg" ] || build_day "$day"
done
grab &
encode_pending "$(date +%Y%m%d/%H)" &

last=""
kept=0
while true; do
    now=$(date +%s)
    key=$(date -d "@$now" +%Y%m%d/%H)
    if [ -n "$last" ] && [ "$key" != "$last" ]; then
        log "${last}: kept $kept frames"
        kept=0
        encode_pending "$key" &
    fi
    last=$key
    if [ -s "$LATEST" ] && [ $(( now - $(stat -c %Y "$LATEST") )) -le 5 ] && at_veranda; then
        mkdir -p "$RAW/$key"
        f="$RAW/$key/$(date -d "@$now" +%H%M%S).jpg"
        # ffmpeg rewrites latest.jpg in place every second: keep the copy only if it is a whole JPEG
        if cp "$LATEST" "$f" && [ "$(tail -c 2 "$f" | od -An -tx1 | tr -d ' \n')" = "ffd9" ]; then
            kept=$((kept + 1))
        else
            rm -f "$f"
        fi
    fi
    sleep $(( IV - $(date +%s) % IV ))
done
