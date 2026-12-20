"""홈캠 호출어 수집기.

The camera mic (RTSP audio, User-Agent HomeCamTL so the camera neither refuses it while asleep nor
counts it as a viewer) runs through the same wake model the camera uses, but with a LOW threshold.
Every candidate (score >= candidate_threshold) is cut as a 2.5 s clip and sent to HA's speech-to-text:
  pos/      the text has 홈캠 (or a near spelling)  -> more positives
  neg/      something else woke it (TV, talk, ...)  -> hard negatives, the best cure for false wakes
  unknown/  speech-to-text failed or heard nothing
Only these clips are stored (in /share/wakecollect), never the rest of the sound.
File name: YYYYMMDD_HHMMSS_<score>.wav; log.csv has time, score, folder, text.
"""
import collections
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
HOMECAM = re.compile(r"홈\s*[캠켐컴깸캄갬]|home\s*cam", re.I)

for d in ("pos", "neg", "unknown"):
    os.makedirs(f"{OUT}/{d}", exist_ok=True)


def log(*a):
    print(datetime.datetime.now().strftime("%m-%d %H:%M:%S"), *a, flush=True)


mpath = f"/share/openwakeword/{opt['model']}.tflite"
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
    name = f"{stamp.strftime('%Y%m%d_%H%M%S')}_{int(score * 100):02d}.wav"
    with open(f"{OUT}/{folder}/{name}", "wb") as f:
        f.write(wav_bytes(pcm))
    with open(f"{OUT}/log.csv", "a", encoding="utf-8") as f:
        f.write(f"{stamp.isoformat(timespec='seconds')},{score:.2f},{folder},\"{(text or '').replace(chr(34), '')}\"\n")
    log(f"{folder:7s} {score:.2f} {name} {text or ''}")


def resort_unknown():
    """clips left in unknown/ (speech check failed earlier): try the speech check again and move them"""
    names = sorted(n for n in os.listdir(f"{OUT}/unknown") if n.endswith(".wav"))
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
        if not text:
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
                for d in ("pos", "neg", "unknown"):
                    for name in sorted(os.listdir(f"{OUT}/{d}")):
                        if name.endswith(".wav"):
                            z.write(f"{OUT}/{d}/{name}", f"{d}/{name}")
                if os.path.exists(f"{OUT}/log.csv"):
                    z.write(f"{OUT}/log.csv", "log.csv")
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
        model.reset()
