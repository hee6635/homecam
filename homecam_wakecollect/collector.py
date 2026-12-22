"""홈캠 호출어 수집기.

The camera mic (RTSP audio, User-Agent HomeCamTL so the camera neither refuses it while asleep nor
counts it as a viewer) runs through the same wake model the camera uses, but with a LOW threshold.
Every candidate (score >= candidate_threshold) is cut as a 2.5 s clip and sent to HA's speech-to-text:
  pos/      the text has 홈캠 (or a near spelling)  -> more positives
  neg/      something else woke it (TV, talk, ...)  -> hard negatives, the best cure for false wakes
  unknown/  speech-to-text failed or heard nothing
Only these clips are stored (in /share/wakecollect), never the rest of the sound.
File name: YYYYMMDD_HHMMSS_<score>.wav; log.csv has time, score, folder, text.

Real wakes (1.1): the camera's assist.cgi?fx=1 is polled; every time the camera actually chimes, the
5 s before the wake word go to wakes/ and the rest of that talk (until the camera is done, at most
TALK_MAX_S) to talk/, both checked with speech-to-text. wakes.csv says per wake: was it really 홈캠,
what the camera heard and answered, or that it gave up. The rest of the sound only lives in memory
(about 20 s), nothing else is written. talk/ is kept TALK_KEEP_DAYS days. sensor.homecam_wakes has the
counts of today.
"""
import collections
import csv
import datetime
import io
import json
import os
import re
import subprocess
import threading
import time
import urllib.request
import wave

import numpy as np
from openwakeword.model import Model

opt = json.load(open("/data/options.json"))
os.environ["TZ"] = opt.get("timezone", "Asia/Seoul")
time.tzset()

CAM = opt["camera"]
LOW = float(opt["candidate_threshold"])
MAXDAY = int(opt["max_per_day"])
STT = opt["stt"]
LANG = opt["language"]
OUT = "/share/wakecollect"
RATE = 16000
CHUNK = 1280                      # 80 ms, what openWakeWord wants
PRE_S, POST_S = 2.0, 0.5          # clip = 2 s before the peak score + 0.5 s after
HOLD = int(POST_S * RATE / CHUNK)  # chunks to wait after the peak before cutting
TOKEN = os.environ.get("SUPERVISOR_TOKEN", "")
if not TOKEN:
    # under s6-overlay the add-on token is kept here rather than in our environment
    for p in ("/run/s6/container_environment/SUPERVISOR_TOKEN", "/var/run/s6/container_environment/SUPERVISOR_TOKEN"):
        try:
            TOKEN = open(p).read().strip()
            break
        except OSError:
            pass
# Whisper often writes a (child's) 홈캠 as 음캠, 공캠, 웅캠, 온캠...: those are calls too
HOMECAM = re.compile(r"홈\s*[캠켐컴깸캄갬]|(?<![가-힣])[음흠험훔옴엄공옹웅온퐁]\s*[캠켐]|home\s*cam", re.I)

for d in ("pos", "neg", "unknown", "wakes", "talk"):
    os.makedirs(f"{OUT}/{d}", exist_ok=True)
TALK_MAX_S = 90
TALK_KEEP_DAYS = int(opt.get("talk_keep_days", 14))


def log(*a):
    print(datetime.datetime.now().strftime("%m-%d %H:%M:%S"), *a, flush=True)


def camera_model():
    """the wake model the camera uses right now; the option is only the fallback"""
    try:
        with urllib.request.urlopen(f"http://{CAM}:8081/cgi-bin/assist.cgi", timeout=6) as r:
            m = re.search(r'"wake":"([\w-]+)"', r.read().decode("utf-8", "replace"))
        if m and os.path.exists(f"/share/openwakeword/{m.group(1)}.tflite"):
            return m.group(1)
    except Exception as e:  # noqa: BLE001
        log("camera model unknown:", e)
    return opt["model"]


mpath = f"/share/openwakeword/{camera_model()}.tflite"
model = Model(wakeword_models=[mpath], inference_framework="tflite")
NAME = list(model.models.keys())[0]
log(f"model {NAME} ({mpath}), candidates from score {LOW}, at most {MAXDAY} a day, stt {STT} {LANG}, HA access {'yes' if TOKEN else 'NO'}")


STT_LOCK = threading.Lock()   # one request at a time: a burst of parallel ones made the local Whisper time out


def stt(pcm: bytes):
    with STT_LOCK:
        return _stt(pcm)


def _stt(pcm: bytes):
    """HA speech-to-text on raw 16 kHz 16-bit mono PCM -> text, or None when it failed"""
    req = urllib.request.Request(
        f"http://supervisor/core/api/stt/{STT}", data=pcm, method="POST",
        headers={
            "Authorization": f"Bearer {TOKEN}",
            "X-Speech-Content": f"format=wav; codec=pcm; sample_rate={RATE}; bit_rate=16; channel=1; language={LANG}",
        })
    try:
        with urllib.request.urlopen(req, timeout=90) as r:
            j = json.loads(r.read().decode())
        return (j.get("text") or "").strip() if j.get("result") == "success" else None
    except urllib.error.HTTPError as e:
        body = e.read()[:200].decode(errors="replace").replace("\n", " ")
        log(f"stt failed: HTTP {e.code} {body}")
        return None
    except Exception as e:  # noqa: BLE001
        log("stt failed:", e)
        return None


def wav_bytes(pcm: bytes) -> bytes:
    b = io.BytesIO()
    with wave.open(b, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(RATE)
        w.writeframes(pcm)
    return b.getvalue()


day_count = collections.Counter()


def handle(stamp: datetime.datetime, score: float, pcm: bytes):
    day = stamp.strftime("%Y%m%d")
    day_count[day] += 1
    if day_count[day] > MAXDAY:
        if day_count[day] == MAXDAY + 1:
            log(f"{day}: {MAXDAY} clips today, the rest of the day is skipped")
        return
    text = stt(pcm)
    folder = "unknown" if not text else ("pos" if HOMECAM.search(text) else "neg")
    # _x: speech-to-text worked but found no words, so there is no point in trying again
    name = f"{stamp.strftime('%Y%m%d_%H%M%S')}_{int(score * 100):02d}{'_x' if text == '' else ''}.wav"
    with open(f"{OUT}/{folder}/{name}", "wb") as f:
        f.write(wav_bytes(pcm))
    with open(f"{OUT}/log.csv", "a", encoding="utf-8") as f:
        f.write(f"{stamp.isoformat(timespec='seconds')},{score:.2f},{folder},\"{(text or '').replace(chr(34), '')}\"\n")
    log(f"{folder:7s} {score:.2f} {name} {text or ''}")


def resort_unknown():
    """clips left in unknown/ (speech check failed earlier): try the speech check again and move them"""
    names = sorted(n for n in os.listdir(f"{OUT}/unknown") if n.endswith(".wav") and not n.endswith("_x.wav"))[:20]
    if not names or not TOKEN:
        return
    moved = {"pos": 0, "neg": 0}
    for name in names:
        try:
            with wave.open(f"{OUT}/unknown/{name}", "rb") as w:
                pcm = w.readframes(w.getnframes())
        except Exception:  # noqa: BLE001
            continue
        text = stt(pcm)
        if text is None:
            break        # speech-to-text is busy or down: leave the rest for the next hour
        if not text:
            os.replace(f"{OUT}/unknown/{name}", f"{OUT}/unknown/{name[:-4]}_x.wav")
            continue
        folder = "pos" if HOMECAM.search(text) else "neg"
        os.replace(f"{OUT}/unknown/{name}", f"{OUT}/{folder}/{name}")
        moved[folder] += 1
        with open(f"{OUT}/log.csv", "a", encoding="utf-8") as f:
            f.write(f"{name[:15]},{name[16:18]},{folder},\"{text.replace(chr(34), '')}\",resorted\n")
        log(f"re-sorted {name} -> {folder} {text}")
    log(f"re-sorted old clips: {moved['pos']} homecam, {moved['neg']} other, {len(names) - sum(moved.values())} still unknown")


def resort_loop():
    while True:
        resort_unknown()
        time.sleep(3600)   # clips that timed out get another try every hour


threading.Thread(target=resort_loop, daemon=True).start()


def export_server():
    """GET /wakecollect.zip -> pos/, neg/, unknown/ and log.csv (for retraining on the PC); nothing else"""
    import http.server
    import zipfile

    class H(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            if self.path.split("?")[0] != "/wakecollect.zip":
                self.send_error(404)
                return
            b = io.BytesIO()
            with zipfile.ZipFile(b, "w", zipfile.ZIP_STORED) as z:
                for d in ("pos", "neg", "unknown", "wakes"):
                    for name in sorted(os.listdir(f"{OUT}/{d}")):
                        if name.endswith(".wav"):
                            z.write(f"{OUT}/{d}/{name}", f"{d}/{name}")
                for name in ("log.csv", "wakes.csv"):
                    if os.path.exists(f"{OUT}/{name}"):
                        z.write(f"{OUT}/{name}", name)
            data = b.getvalue()
            self.send_response(200)
            self.send_header("Content-Type", "application/zip")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
            log(f"export: sent {len(data) // 1024} KB to {self.client_address[0]}")

        def log_message(self, *a):
            pass

    http.server.ThreadingHTTPServer(("0.0.0.0", 8765), H).serve_forever()


threading.Thread(target=export_server, daemon=True).start()


# ───────────── real wakes: what made the camera chime, and the talk after it ─────────────
HIST_S = 20
hist = collections.deque(maxlen=int(HIST_S * RATE / CHUNK))   # (local time, chunk, score), memory only
rec_lock = threading.Lock()
rec = None          # the wake being recorded: dict(at, chunks, stop_at, q0, ...)
wake_day = collections.Counter()   # "YYYYMMDD homecam|other|unknown|answered|gave_up"
wake_last = collections.deque(maxlen=10)


def cam_fx():
    with urllib.request.urlopen(f"http://{CAM}:8081/cgi-bin/assist.cgi?fx=1", timeout=4) as r:
        return json.loads(r.read().decode("utf-8", "replace"))


def watch_camera():
    """poll the camera's assistant state; 'listen' with a new time = the camera just chimed"""
    global rec
    last_at, idle = None, False    # idle: the camera was done since the last wake (a follow-up also says listen)
    while True:
        try:
            j = cam_fx()
        except Exception:  # noqa: BLE001
            time.sleep(2)
            continue
        off = j["now"] - time.time()             # camera clock - our clock
        fx, at = j.get("fx"), j.get("at", 0)
        if last_at is not None and idle and fx == "listen" and at != last_at:   # (the state found at start is not a wake)
            t_wake = at - off
            with rec_lock:
                if rec is None:
                    pre = [h for h in hist if h[0] >= t_wake - 7]
                    rec = {"t_wake": t_wake, "stamp": datetime.datetime.fromtimestamp(t_wake),
                           "chunks": pre, "stop_at": None, "q0": j.get("q", ""), "a0": j.get("a", "")}
                    log(f"wake: camera chimed at {rec['stamp'].strftime('%H:%M:%S')}, recording")
        with rec_lock:
            if rec is not None and rec["stop_at"] is None and (fx == "done" or time.time() - rec["t_wake"] > TALK_MAX_S):
                rec["q"], rec["a"] = j.get("q", ""), j.get("a", "")
                rec["stop_at"] = time.time() + 3   # the mic stream lags the camera a little
        last_at, idle = at, fx == "done"
        time.sleep(0.5)


def publish_wakes():
    day = datetime.date.today().strftime("%Y%m%d")
    c = {k.split(" ")[1]: v for k, v in wake_day.items() if k.startswith(day)}
    body = json.dumps({"state": sum(c.get(k, 0) for k in ("homecam", "other", "unknown")),
                       "attributes": {"friendly_name": "홈캠 호출 (오늘)", "unit_of_measurement": "회",
                                      "icon": "mdi:account-voice", "real": c.get("homecam", 0),
                                      "false": c.get("other", 0), "unclear": c.get("unknown", 0),
                                      "answered": c.get("answered", 0), "gave_up": c.get("gave_up", 0),
                                      "last": list(wake_last)}}).encode()
    req = urllib.request.Request("http://supervisor/core/api/states/sensor.homecam_wakes", data=body, method="POST",
                                 headers={"Authorization": f"Bearer {TOKEN}", "Content-Type": "application/json"})
    try:
        urllib.request.urlopen(req, timeout=10).read()
    except Exception as e:  # noqa: BLE001
        log("sensor update failed:", e)


def finish_wake(r):
    """cut the 5 s before the wake word and the talk after it, check both with speech-to-text"""
    items = r["chunks"]
    if not items:
        return
    tw = r["t_wake"]
    # the stream lags the camera: the wake word is the best score from 2 s before to 8 s after the chime
    near = [(i, s) for i, (t, _, s) in enumerate(items) if tw - 2 <= t <= tw + 8]
    best_i, best = max(near, key=lambda x: x[1]) if near else (None, 0.0)
    if best_i is None or best < 0.1:            # model didn't see it: assume a 2 s lag
        best_i = min(range(len(items)), key=lambda i: abs(items[i][0] - (tw + 2)))
    hold = int(0.5 * RATE / CHUNK)
    end = min(len(items), best_i + 1 + hold)
    wake_pcm = b"".join(b for _, b, _ in items[max(0, end - int(5 * RATE / CHUNK)):end])
    talk_pcm = b"".join(b for _, b, _ in items[end:])
    st = r["stamp"].strftime("%Y%m%d_%H%M%S")
    wname = f"{st}_{int(best * 100):02d}.wav"
    with open(f"{OUT}/wakes/{wname}", "wb") as f:
        f.write(wav_bytes(wake_pcm))
    text = stt(wake_pcm)
    verdict = "unknown" if not text else ("homecam" if HOMECAM.search(text) else "other")
    answered = r.get("q") and (r.get("q") != r["q0"] or r.get("a") != r["a0"])
    tname, ttext = "", ""
    if len(talk_pcm) > RATE * 2:
        tname = f"{st}.wav"
        with open(f"{OUT}/talk/{tname}", "wb") as f:
            f.write(wav_bytes(talk_pcm))
        ttext = stt(talk_pcm) or ""
    if verdict == "other" and answered:
        verdict = "unknown"      # somebody did talk to it: the local speech-to-text may have misheard the call
    q = r.get("q", "") if answered else ""
    a = r.get("a", "") if answered else ""
    day = r["stamp"].strftime("%Y%m%d")
    wake_day[f"{day} {verdict}"] += 1
    wake_day[f"{day} {'answered' if answered else 'gave_up'}"] += 1
    clean = lambda s: (s or "").replace('"', "").replace("\n", " ")  # noqa: E731
    with open(f"{OUT}/wakes.csv", "a", encoding="utf-8") as f:
        f.write(f"{r['stamp'].isoformat(timespec='seconds')},{best:.2f},{verdict},\"{clean(text)}\","
                f"{'answered' if answered else 'gave_up'},\"{clean(q)}\",\"{clean(a)}\",{tname},\"{clean(ttext)}\"\n")
    v = {"homecam": "진짜 홈캠", "other": "잘못 깸", "unknown": "모름"}[verdict]
    wake_last.appendleft(f"{r['stamp'].strftime('%m-%d %H:%M')} {v} ({clean(text)[:30]})"
                         + (f" → {clean(q)[:40]}" if q else " → 대답 없이 끝남"))
    log(f"wake {st}: score {best:.2f}, {verdict} '{text or ''}', {'answered: ' + q if answered else 'camera gave up'}"
        f"{', talk ' + str(len(talk_pcm) // (RATE * 2)) + ' s: ' + ttext if tname else ''}")
    publish_wakes()


def finish_safely(r):
    try:
        finish_wake(r)
    except Exception as e:  # noqa: BLE001
        log("wake: failed", e)


def wake_loop():
    """started from the audio loop: hands a finished recording to finish_wake"""
    global rec
    while True:
        time.sleep(0.5)
        with rec_lock:
            r = rec
            if r is None or r["stop_at"] is None or time.time() < r["stop_at"]:
                continue
            rec = None
        # speech-to-text can take minutes: never let it hold up the end of the next recording
        threading.Thread(target=finish_safely, args=(r,), daemon=True).start()


def load_wake_counts():
    """today's counts survive a restart (from wakes.csv)"""
    try:
        for p in csv.reader(open(f"{OUT}/wakes.csv", encoding="utf-8")):
            if len(p) > 4:
                day = p[0][:10].replace("-", "")
                wake_day[f"{day} {p[2]}"] += 1
                wake_day[f"{day} {p[4]}"] += 1
    except OSError:
        pass


def prune_talk():
    while True:
        cut = (datetime.date.today() - datetime.timedelta(days=TALK_KEEP_DAYS)).strftime("%Y%m%d")
        for name in os.listdir(f"{OUT}/talk"):
            if name[:8] < cut:
                os.remove(f"{OUT}/talk/{name}")
        time.sleep(6 * 3600)


load_wake_counts()
publish_wakes()
for fn in (watch_camera, wake_loop, prune_talk):
    threading.Thread(target=fn, daemon=True).start()


def frames():
    """camera mic as 16 kHz mono PCM, reconnecting forever"""
    cmd = ["ffmpeg", "-nostdin", "-hide_banner", "-loglevel", "error", "-user_agent", "HomeCamTL",
           "-rtsp_transport", "tcp", "-timeout", "15000000", "-allowed_media_types", "audio",
           "-i", f"rtsp://{CAM}:8554/mainstream", "-vn", "-ac", "1", "-ar", str(RATE), "-f", "s16le", "-"]
    while True:
        p = subprocess.Popen(cmd, stdout=subprocess.PIPE)
        log("listening to the camera mic")
        while True:
            b = p.stdout.read(CHUNK * 2)
            if not b or len(b) < CHUNK * 2:
                break
            yield b
        p.kill()
        p.wait()
        log("mic stream ended, again in 10 s")
        time.sleep(10)


CLIP = int((PRE_S + POST_S) * RATE / CHUNK)   # chunks in a clip
ring = collections.deque(maxlen=CLIP + 80)     # ~6 s more than a clip, for a score that stays high
n = 0                                          # chunks so far
peak, peak_at, peak_n = 0.0, None, 0
beat_t, beat_rms, beat_max, beat_n = time.time(), 0.0, 0.0, 0
for b in frames():
    ring.append(b)
    n += 1
    a = np.frombuffer(b, dtype=np.int16)
    score = float(model.predict(a)[NAME])
    now_t = time.time()
    hist.append((now_t, b, score))
    with rec_lock:
        if rec is not None and (rec["stop_at"] is None or now_t < rec["stop_at"]) and len(rec["chunks"]) < (TALK_MAX_S + 20) * RATE // CHUNK:
            rec["chunks"].append((now_t, b, score))
    # every 10 min: how loud it was and the best score, so a quiet room is told from a dead stream
    beat_rms += float(np.sqrt(np.mean(a.astype(np.float32) ** 2)))
    beat_max = max(beat_max, score)
    beat_n += 1
    if time.time() - beat_t >= 600:
        log(f"10 min: {beat_n * CHUNK / RATE:.0f} s of sound, level {beat_rms / max(beat_n, 1):.0f}, best score {beat_max:.2f}, today {day_count[datetime.date.today().strftime('%Y%m%d')]} clips")
        beat_t, beat_rms, beat_max, beat_n = time.time(), 0.0, 0.0, 0
    if score >= LOW and score > peak:
        peak, peak_at, peak_n = score, datetime.datetime.now(), n
    # cut once the score is low again and POST_S has passed since the peak (or the ring is nearly full)
    if peak > 0 and ((score < LOW and n - peak_n >= HOLD) or n - peak_n >= ring.maxlen - CLIP):
        end = len(ring) - (n - peak_n) + HOLD          # ring index just after peak + POST_S
        chunks = list(ring)[max(0, end - CLIP):end]
        threading.Thread(target=handle, args=(peak_at, peak, b"".join(chunks)), daemon=True).start()
        peak, peak_at = 0.0, None
        if rec is None:      # (a reset would hide the score of a wake being recorded)
            model.reset()
