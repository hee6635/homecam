# The camera speaker as a Music Assistant player: squeezelite (Slimproto, what MA's Squeezebox
# provider talks to) writes 16 kHz stereo PCM to stdout; this mixes it to mono and streams it to the
# camera's assistd music port. assistd stops reading while the voice assistant talks, which blocks
# this pipe and so pauses squeezelite until the answer is over.
import array
import json
import socket
import subprocess
import sys
import time

OPTS = json.load(open("/data/options.json", encoding="utf-8"))
CAM = OPTS.get("camera", "192.168.50.37")
PORT = int(OPTS.get("port", 8557))
GAIN = float(OPTS.get("gain", 1.0))


def log(msg):
    print(time.strftime("%H:%M:%S"), msg, flush=True)


cmd = [
    "squeezelite",
    "-n", OPTS.get("name", "홈캠"),
    "-M", "HomeCam",
    "-m", OPTS.get("mac", "02:48:43:4d:00:01"),
    "-o", "-", "-a", "16",
    "-r", "16000",
    "-b", "500:500",
]
if OPTS.get("server"):
    cmd += ["-s", OPTS["server"]]
log("starting " + " ".join(cmd))
sq = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=sys.stderr, bufsize=0)

sock = None
FRAME = 4 * 320  # 320 stereo frames = 20 ms


def connect():
    global sock
    while sock is None:
        try:
            s = socket.create_connection((CAM, PORT), timeout=10)
            s.settimeout(None)
            s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            sock = s
            log(f"connected to camera {CAM}:{PORT}")
        except OSError as e:
            log(f"camera not reachable ({e}), retrying")
            time.sleep(5)


rest = b""
zero_run = 32001  # start quiet
while True:
    data = sq.stdout.read(FRAME)
    if not data:
        log("squeezelite exited")
        sys.exit(1)
    data = rest + data
    usable = len(data) - len(data) % 4
    rest = data[usable:]
    st = array.array("h", data[:usable])
    mono = array.array("h", bytes(usable // 2))
    for i in range(len(mono)):
        v = int((st[2 * i] + st[2 * i + 1]) * 0.5 * GAIN)
        mono[i] = 32767 if v > 32767 else -32768 if v < -32768 else v
    # squeezelite keeps writing digital silence while idle: after 1 s of it send nothing, so the
    # camera knows no music is playing (it holds the speaker and turns to the veranda while we send)
    out = mono.tobytes()
    if out.count(0) == len(out):
        zero_run += len(out)
        if zero_run > 32000:
            time.sleep(len(out) / 32000)  # hold squeezelite to real time while we drop it
            continue
    else:
        zero_run = 0
    connect()
    try:
        sock.sendall(out)
    except OSError as e:
        log(f"camera connection lost ({e})")
        try:
            sock.close()
        except OSError:
            pass
        sock = None
