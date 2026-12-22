/*
 * assistd: the camera as a Home Assistant voice satellite (Wyoming protocol).
 *
 * Home Assistant's "wyoming" integration connects to TCP port 10700 (HA is the client). The mic
 * (/run/audio_in: A-law, rate measured from the frames, 16 kHz with the patched libboardav) goes as
 * 16-bit PCM audio-chunk events to openWakeWord (HA add-on, port 10400, /mnt/data/etc/assist.conf)
 * until it detects the wake word; then assistd asks HA for a pipeline from speech to text and sends
 * the mic to HA instead. HA does speech to text, the conversation agent and text to speech,
 * and sends the answer back as audio-start / audio-chunk / audio-stop (WAV PCM, usually 22050 Hz).
 * That is resampled to 16 kHz and played through talkd (127.0.0.1:8556, "P16K"), so the speaker
 * volume setting and talkd's steady player apply. On a wake word a short two-note chime plays.
 *
 * Wire format (Wyoming): one JSON header line {"type":..,"data":{..},"data_length":N,
 * "payload_length":M}\n, then N bytes of JSON data (merged over "data"), then M payload bytes.
 * Log: /tmp/assist.log. No secrets: HA connects here, nothing is stored on the camera.
 */
#include <dlfcn.h>
#include <errno.h>
#include <math.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <arpa/inet.h>
#include <pthread.h>
#include <signal.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#define PORT 10700
#define TALK_PORT 8556
#define LOGF "/tmp/assist.log"
/* every conversation, kept across restarts (flash): "YYYYMMDD-HHMMSS message", only the lines the
 * app's history needs. 256 KB then .1 (two files ≈ a few thousand talks). assist.cgi ?since= serves it */
#define HISTF "/mnt/data/assist_hist.log"

/* ───────────── log ───────────── */
static void alog(const char *fmt, ...) __attribute__((format(printf, 1, 2)));
static void alog(const char *fmt, ...)
{
    char msg[4096];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(msg, sizeof msg, fmt, ap);
    va_end(ap);
    time_t t = time(NULL);
    struct tm tm;
    localtime_r(&t, &tm);
    struct stat st;
    if (!stat(LOGF, &st) && st.st_size > 64 * 1024) rename(LOGF, LOGF ".1");
    FILE *f = fopen(LOGF, "a");
    if (f) {
        fprintf(f, "%02d:%02d:%02d %s\n", tm.tm_hour, tm.tm_min, tm.tm_sec, msg);
        fclose(f);
    }
    static const char *keep[] = { "wake word: ", "heard: ", "answer: ", "error: ", "back to wake word",
                                  "follow-up: speech", "timer started: ", "timer finished: ", "timer cancelled: ", NULL };
    for (int i = 0; keep[i]; i++) {
        if (strncmp(msg, keep[i], strlen(keep[i]))) continue;
        if (!stat(HISTF, &st) && st.st_size > 256 * 1024) rename(HISTF, HISTF ".1");
        FILE *h = fopen(HISTF, "a");
        if (h) {
            fprintf(h, "%04d%02d%02d-%02d%02d%02d %s\n", tm.tm_year + 1900, tm.tm_mon + 1, tm.tm_mday,
                    tm.tm_hour, tm.tm_min, tm.tm_sec, msg);
            fclose(h);
        }
        break;
    }
}

static long now_ms(void)
{
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000L + t.tv_nsec / 1000000L;
}
static void sleep_ms(long ms) { struct timespec t = { ms / 1000, (ms % 1000) * 1000000L }; nanosleep(&t, NULL); }

/* ───────────── camera audio libraries (as talkd) ───────────── */
static void *(*p_ev_default_loop)(unsigned int);
static int (*p_ev_run)(void *, int);
static void (*p_shbf_rcv_global_init)(void);
static int (*p_shbf_get_size)(void *);
static void (*p_shbf_free)(void *);
static void *(*p_shbfev_rcv_create)(void *, const char *);
static int (*p_shbfev_rcv_event)(void *, int, void *, void *);
static int (*p_shbfev_rcv_start)(void *);

static void *open_lib(const char *const *names)
{
    for (; *names; names++) {
        void *h = dlopen(*names, RTLD_NOW | RTLD_GLOBAL);
        if (h) return h;
    }
    return NULL;
}
static void *need_sym(void *lib, const char *name)
{
    void *s = dlsym(lib, name);
    if (!s) { alog("missing symbol %s", name); exit(2); }
    return s;
}
static void load_libs(void)
{
    static const char *const ev[] = { "libev.so.4", "/usr/lib/libev.so.4", NULL };
    static const char *const shbf[] = { "libshbf.so.0.1", "/mnt/data/lib/libshbf.so.0.2", NULL };
    static const char *const shbfev[] = { "libshbfev.so.0.1", "/mnt/data/lib/libshbfev.so.0.2", NULL };
    void *l_ev = open_lib(ev), *l_shbf = open_lib(shbf), *l_shbfev = open_lib(shbfev);
    if (!l_ev || !l_shbf || !l_shbfev) { alog("dlopen failed: %s", dlerror()); exit(2); }
    *(void **)&p_ev_default_loop = need_sym(l_ev, "ev_default_loop");
    *(void **)&p_ev_run = need_sym(l_ev, "ev_run");
    *(void **)&p_shbf_rcv_global_init = need_sym(l_shbf, "shbf_rcv_global_init");
    *(void **)&p_shbf_get_size = need_sym(l_shbf, "shbf_get_size");
    *(void **)&p_shbf_free = need_sym(l_shbf, "shbf_free");
    *(void **)&p_shbfev_rcv_create = need_sym(l_shbfev, "shbfev_rcv_create");
    *(void **)&p_shbfev_rcv_event = need_sym(l_shbfev, "shbfev_rcv_event");
    *(void **)&p_shbfev_rcv_start = need_sym(l_shbfev, "shbfev_rcv_start");
}

static int16_t alaw_dec(uint8_t a)
{
    a ^= 0x55;
    int t = (a & 0x0f) << 4, seg = (a & 0x70) >> 4;
    if (seg == 0) t += 8; else if (seg == 1) t += 0x108; else { t += 0x108; t <<= seg - 1; }
    return (int16_t)((a & 0x80) ? t : -t);
}

/* ───────────── HA connection: writing events ───────────── */
static volatile int g_fd = -1;                  /* HA */
static pthread_mutex_t g_wlock = PTHREAD_MUTEX_INITIALIZER;
static volatile int g_stream;                   /* send the mic to HA */
static long g_t0;                               /* ms, for audio-chunk timestamps */

static int write_all(int fd, const void *p, size_t n)
{
    const char *c = p;
    while (n) {
        ssize_t w = send(fd, c, n, MSG_NOSIGNAL);
        if (w < 0 && errno == EINTR) continue;
        if (w <= 0) return -1;
        c += w; n -= (size_t)w;
    }
    return 0;
}

/* data: JSON object text or NULL */
static int send_event(const char *type, const char *data, const void *payload, int plen)
{
    char hdr[256];
    int dlen = data ? (int)strlen(data) : 0, h;
    if (dlen && !plen) h = snprintf(hdr, sizeof hdr, "{\"type\":\"%s\",\"version\":\"1.5.0\",\"data_length\":%d}\n", type, dlen);
    else if (dlen && plen) h = snprintf(hdr, sizeof hdr, "{\"type\":\"%s\",\"version\":\"1.5.0\",\"data_length\":%d,\"payload_length\":%d}\n", type, dlen, plen);
    else if (plen) h = snprintf(hdr, sizeof hdr, "{\"type\":\"%s\",\"version\":\"1.5.0\",\"payload_length\":%d}\n", type, plen);
    else h = snprintf(hdr, sizeof hdr, "{\"type\":\"%s\",\"version\":\"1.5.0\"}\n", type);
    pthread_mutex_lock(&g_wlock);
    int fd = g_fd, r = -1;
    if (fd >= 0) {
        r = write_all(fd, hdr, (size_t)h);
        if (!r && dlen) r = write_all(fd, data, (size_t)dlen);
        if (!r && plen) r = write_all(fd, payload, (size_t)plen);
        if (r) { shutdown(fd, SHUT_RDWR); g_stream = 0; }
    }
    pthread_mutex_unlock(&g_wlock);
    return r;
}

/* Wake word: assistd streams the mic to openWakeWord itself (WAKE mode) and asks HA for a pipeline
 * from speech-to-text only after a detection (ASK mode). Between questions no pipeline runs on HA,
 * so HA's chat session ends after 5 idle minutes and the next question starts a fresh conversation
 * (a pipeline waiting for the wake word kept one conversation alive for hours). */
enum { M_WAKE, M_ASK };
static volatile int g_mode = M_WAKE;
static volatile int g_sat;                      /* HA sent run-satellite (not paused) */
static volatile long g_ask_since;
static volatile int g_ans;                      /* the answer to this question has started */
static void fx_heard(void);
static char g_wake_host[64] = "192.168.50.243", g_wake_name[64] = "hey_jarvis";
static int g_wake_port = 10400;

/* follow-up: after an answer, listen up to 6 s more without the wake word. assistd checks the mic
 * itself (loudness) and asks HA for a new pipeline only once someone speaks, with 0.5 s of the
 * audio before that, so silence costs nothing. /mnt/data/etc/assist_follow.off turns it off. */
static volatile int g_fwait;                    /* waiting for speech after an answer */
static int g_followups;                         /* follow-ups since the wake word */
#define PRE (16000 / 2)
static int16_t g_pre[PRE];
static long g_pre_w;
static int g_loud;
static double floor_sum;                        /* room loudness in the first 0.8 s of the window */
static int floor_cnt;

/* state of the question HA is working on (watched by ww_thread) */
static volatile long g_run_at;                  /* pipeline requested */
static volatile long g_stop_at;                 /* end of speech: told by HA, or forced by us */
static volatile int g_voice, g_heard;           /* HA heard speech / HA sent the text */

static void send_run_pipeline(void)
{
    g_voice = 0; g_stop_at = 0; g_run_at = now_ms(); g_heard = 0;      /* g_heard last: it arms the watch */
    send_event("run-pipeline",
               "{\"start_stage\":\"asr\",\"end_stage\":\"tts\",\"restart_on_end\":false,"
               "\"snd_format\":{\"rate\":16000,\"width\":2,\"channels\":1}}", NULL, 0);
    g_stream = 1;
}

static void read_conf(void)
{
    /* /mnt/data/etc/assist.conf: wake_host=, wake_port=, wake= (openWakeWord model name) */
    FILE *f = fopen("/mnt/data/etc/assist.conf", "r");
    if (!f) return;
    char l[160];
    while (fgets(l, sizeof l, f)) {
        l[strcspn(l, "\r\n")] = 0;
        if (!strncmp(l, "wake_host=", 10)) snprintf(g_wake_host, sizeof g_wake_host, "%s", l + 10);
        else if (!strncmp(l, "wake_port=", 10)) g_wake_port = atoi(l + 10);
        else if (!strncmp(l, "wake=", 5)) snprintf(g_wake_name, sizeof g_wake_name, "%s", l + 5);
    }
    fclose(f);
}

/* openWakeWord connection (written by the mic callback, read by ww_thread) */
static volatile int g_ww = -1;
static pthread_mutex_t g_wwlock = PTHREAD_MUTEX_INITIALIZER;
static int ww_send(const char *type, const char *data, const void *payload, int plen)
{
    char hdr[256];
    int dlen = data ? (int)strlen(data) : 0, h;
    if (plen) h = snprintf(hdr, sizeof hdr, "{\"type\":\"%s\",\"data_length\":%d,\"payload_length\":%d}\n", type, dlen, plen);
    else h = snprintf(hdr, sizeof hdr, "{\"type\":\"%s\",\"data_length\":%d}\n", type, dlen);
    pthread_mutex_lock(&g_wwlock);
    int fd = g_ww, r = -1;
    if (fd >= 0) {
        r = write_all(fd, hdr, (size_t)h);
        if (!r && dlen) r = write_all(fd, data, (size_t)dlen);
        if (!r && plen) r = write_all(fd, payload, (size_t)plen);
        if (r) shutdown(fd, SHUT_RDWR);
    }
    pthread_mutex_unlock(&g_wwlock);
    return r;
}

/* ───────────── microphone → HA ───────────── */
static volatile int g_mic_rate = 16000;
static void measure_mic_rate(int len, uint32_t cap_us)
{
    static uint32_t t0; static long bytes; static int have, agree;
    if (!have) { t0 = cap_us; bytes = 0; have = 1; return; }
    bytes += len;
    uint32_t dt = cap_us - t0;
    if (dt > 10000000) { t0 = cap_us; bytes = 0; agree = 0; return; }
    if (dt < 2000000) return;
    int cand = (uint64_t)bytes * 1000000 / dt > 12000 ? 16000 : 8000;
    t0 = cap_us; bytes = 0;
    if (cand == g_mic_rate) { agree = 0; return; }
    if (++agree >= 2) { g_mic_rate = cand; agree = 0; alog("mic rate now %d Hz", cand); }
}

/* wake word recording for training (the app's "호출어 녹음" switch, assist.cgi ?rec=1): while
 * /tmp/assist_rec exists the camera mic goes as-is (A-law, g_mic_rate) to /tmp/wakerec/HHMMSS-16k.alaw.
 * Stops by itself after 10 min (RAM: 16 kHz is 9.6 MB). The PC fetches them from httpd :8081/wakerec/ */
#define REC_DIR "/tmp/wakerec"
#define REC_MAX_S 600
static FILE *g_rec;
static long g_rec_bytes, g_rec_check;
static void rec_stop(const char *why)
{
    if (!g_rec) return;
    fclose(g_rec); g_rec = NULL;
    alog("recording stopped (%s): %ld s", why, g_mic_rate ? g_rec_bytes / g_mic_rate : 0);
}
static void rec_feed(const uint8_t *d, int n)
{
    long t = now_ms();
    if (t - g_rec_check >= 500) {
        g_rec_check = t;
        int want = access("/tmp/assist_rec", F_OK) == 0;
        if (want && !g_rec) {
            mkdir(REC_DIR, 0755);
            char name[80];
            time_t now = time(NULL); struct tm tm; localtime_r(&now, &tm);
            snprintf(name, sizeof name, REC_DIR "/%02d%02d%02d-%dk.alaw", tm.tm_hour, tm.tm_min, tm.tm_sec, g_mic_rate / 1000);
            g_rec = fopen(name, "wb");
            g_rec_bytes = 0;
            if (g_rec) alog("recording the mic: %s", name); else alog("recording: cannot open %s", name);
        } else if (!want && g_rec) rec_stop("switched off");
    }
    if (!g_rec) return;
    fwrite(d, 1, n, g_rec);
    g_rec_bytes += n;
    if (g_rec_bytes >= (long)g_mic_rate * REC_MAX_S) { rec_stop("10 min limit"); unlink("/tmp/assist_rec"); unlink("/tmp/assist_test"); }
}

static int on_mic(int *user, void *buf)
{
    (void)user;
    if (!buf) return -1;
    int size = p_shbf_get_size(buf);
    if (size > 0x20) {
        uint32_t cap;
        memcpy(&cap, (const uint8_t *)buf + 0x10, 4);
        measure_mic_rate(size - 0x20, cap);
        rec_feed((const uint8_t *)buf + 0x20, size - 0x20);
        if (g_mode == M_ASK && g_fwait) {
            /* follow-up window: keep 0.5 s of audio. The first 0.8 s only measures the room (TV, the
             * tail of the answer); then speech is 300 ms clearly louder than that */
            const uint8_t *d = (const uint8_t *)buf + 0x20;
            int n = size - 0x20 > 2048 ? 2048 : size - 0x20;
            double e = 0;
            for (int i = 0; i < n; i++) { int16_t v = alaw_dec(d[i]); g_pre[g_pre_w++ % PRE] = v; e += (double)v * v; }
            double rms = n ? sqrt(e / n) : 0;
            if (now_ms() - g_ask_since < 800) {
                floor_sum += rms; floor_cnt++;
                p_shbf_free(buf);
                return 0;
            }
            double base = floor_cnt ? floor_sum / floor_cnt : 0;
            double thr = base * 2.5 > 500 ? base * 2.5 : 500;
            if (rms > thr) g_loud += n; else g_loud = g_loud > n / 2 ? g_loud - n / 2 : 0;
            if (g_loud >= g_mic_rate * 30 / 100) {
                g_fwait = 0;
                alog("follow-up: speech (room %.0f, limit %.0f)", base, thr);
                fx_heard();
                send_run_pipeline();
                char data[96];
                snprintf(data, sizeof data, "{\"rate\":%d,\"width\":2,\"channels\":1,\"timestamp\":%ld}", g_mic_rate, now_ms() - g_t0);
                long have = g_pre_w < PRE ? g_pre_w : PRE;
                static int16_t chunk[2048];
                for (long k = g_pre_w - have; k < g_pre_w; ) {
                    int c = 0;
                    while (c < 2048 && k < g_pre_w) chunk[c++] = g_pre[k++ % PRE];
                    send_event("audio-chunk", data, chunk, c * 2);
                }
            }
            p_shbf_free(buf);
            return 0;
        }
        int to_ha = g_mode == M_ASK && g_stream && g_fd >= 0, to_ww = g_mode == M_WAKE && g_ww >= 0;
        if (to_ha || to_ww) {
            static int16_t pcm[2048];
            const uint8_t *d = (const uint8_t *)buf + 0x20;
            int n = size - 0x20 > 2048 ? 2048 : size - 0x20;
            for (int i = 0; i < n; i++) pcm[i] = alaw_dec(d[i]);
            char data[96];
            snprintf(data, sizeof data, "{\"rate\":%d,\"width\":2,\"channels\":1,\"timestamp\":%ld}", g_mic_rate, now_ms() - g_t0);
            if (to_ha) send_event("audio-chunk", data, pcm, n * 2);
            else ww_send("audio-chunk", data, pcm, n * 2);
        }
    }
    p_shbf_free(buf);
    return 0;
}
static void on_closed(int *user) { (void)user; alog("audio_in closed (fetch_av restarted?)"); exit(5); }
static void on_start(int *user) { (void)user; }

static void *ev_thread(void *arg)
{
    (void)arg;
    static int id = 3;
    p_shbf_rcv_global_init();
    void *loop = p_ev_default_loop(0);
    void *mh = p_shbfev_rcv_create(loop, "/run/audio_in");
    if (!mh) { alog("shbfev_rcv_create(/run/audio_in) failed"); exit(3); }
    p_shbfev_rcv_event(mh, 2, (void *)on_mic, &id);
    p_shbfev_rcv_event(mh, 1, (void *)on_closed, &id);
    p_shbfev_rcv_event(mh, 0, (void *)on_start, &id);
    p_shbfev_rcv_start(mh);
    p_ev_run(loop, 0);
    alog("event loop ended");
    exit(4);
    return NULL;
}

/* ───────────── speaker: ring buffer → talkd, paced in real time ───────────── */
/* 90 s at 16 kHz (2.9 MB, only the part used is touched). When it is full, ring_put blocks the
 * thread that reads HA, so HA's pings go unanswered and HA drops the answer after ~20 s: a news
 * answer of ~30 s was cut off with 12 s. Hold the whole answer instead. */
#define RING (16000 * 90)
static int16_t g_ring[RING];
static volatile long g_rd, g_wr;                /* sample counters (wr - rd = queued) */
static volatile int g_tts_active, g_tts_ended;  /* answer audio arriving / all arrived */
static pthread_mutex_t g_rlock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_rcond = PTHREAD_COND_INITIALIZER;

static pthread_mutex_t g_plock = PTHREAD_MUTEX_INITIALIZER;   /* one writer at a time */
static void ring_put(const int16_t *s, int n)
{
    pthread_mutex_lock(&g_plock);
    for (int i = 0; i < n; i++) {
        while (g_wr - g_rd >= RING) sleep_ms(20);   /* full: HA waits (TCP backpressure) */
        g_ring[g_wr % RING] = s[i];
        g_wr++;
    }
    pthread_mutex_unlock(&g_plock);
    pthread_mutex_lock(&g_rlock);
    pthread_cond_signal(&g_rcond);
    pthread_mutex_unlock(&g_rlock);
}

static void chime(void)
{
    /* two soft notes, "띠링": 880 Hz then 1320 Hz, with fades */
    static int16_t s[16000 * 45 / 100];
    int n = 0;
    const int seg[2][2] = { { 880, 16000 * 15 / 100 }, { 1320, 16000 * 30 / 100 } };
    for (int k = 0; k < 2; k++)
        for (int i = 0; i < seg[k][1]; i++) {
            double env = i < 160 ? i / 160.0 : 1.0;
            double rel = (double)(seg[k][1] - i) / seg[k][1];
            if (k == 1) env *= rel;
            s[n++] = (int16_t)(7000 * env * sin(2 * M_PI * seg[k][0] * i / 16000.0));
        }
    ring_put(s, n);
}

/* other cues: notes of {Hz, ms}, each fading out; amp is the loudness (chime: 7000) */
static void tones(const int (*nt)[2], int cnt, int amp)
{
    static int16_t s[16000];
    int n = 0;
    for (int k = 0; k < cnt; k++) {
        int len = 16000 * nt[k][1] / 1000;
        for (int i = 0; i < len && n < 16000; i++) {
            double env = (i < 160 ? i / 160.0 : 1.0) * (double)(len - i) / len;
            s[n++] = (int16_t)(amp * env * sin(2 * M_PI * nt[k][0] * i / 16000.0));
        }
    }
    ring_put(s, n);
}
static void cue_think(void) { static const int t[][2] = { { 1568, 220 } }; tones(t, 1, 5000); }                      /* 띵 */
static void cue_end(void)   { static const int t[][2] = { { 1320, 130 }, { 880, 280 } }; tones(t, 2, 5500); }        /* 띠롱 (down) */
static void cue_sleep(void) { static const int t[][2] = { { 880, 150 }, { 660, 150 }, { 440, 380 } }; tones(t, 3, 4500); }

static int talk_connect(void)
{
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) return -1;
    struct sockaddr_in a = { 0 };
    a.sin_family = AF_INET;
    a.sin_port = htons(TALK_PORT);
    a.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    if (connect(fd, (struct sockaddr *)&a, sizeof a)) { close(fd); return -1; }
    int one = 1;
    setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof one);
    if (write_all(fd, "P16K", 4)) { close(fd); return -1; }
    return fd;
}

/* ───────────── cues: LED and motion (camctl.sh assist listen|heard|think|speak|done) ─────────────
 * listen = wake word heard, ready (blue) → heard = someone is talking (orange) → think (blinking)
 * → speak (blue) → done */
enum { FX_IDLE, FX_LISTEN, FX_THINK, FX_SPEAK, FX_HEARD };
static volatile int g_fx;
static void fx(int state)
{
    static const char *const arg[] = { "done", "listen", "think", "speak", "heard" };
    if (state == g_fx) return;
    if (state == FX_THINK && (g_fx == FX_LISTEN || g_fx == FX_HEARD)) cue_think();   /* got the question: one ding while it thinks */
    g_fx = state;
    pid_t p = fork();
    if (p == 0) {
        setsid();
        for (int i = 3; i < 256; i++) close(i);       /* not the HA socket or the mic */
        execl("/bin/sh", "sh", "/mnt/data/bin/camctl.sh", "assist", arg[state], (char *)NULL);
        _exit(127);
    }
}

/* speech started while waiting for the question: orange */
static void fx_heard(void) { if (g_mode == M_ASK && g_fx == FX_LISTEN) fx(FX_HEARD); }

/* the question is over (answered, failed or timed out): listen for the wake word again */
static void back_to_wake(const char *why)
{
    if (g_mode != M_WAKE) { alog("back to wake word (%s)", why); if (strcmp(why, "paused")) cue_end(); }
    g_stream = 0;
    g_mode = M_WAKE;
    fx(FX_IDLE);
}

static void *spk_thread(void *arg)
{
    (void)arg;
    static int16_t blk[640];
    static char junk[4096];
    for (;;) {
        pthread_mutex_lock(&g_rlock);
        while (g_wr == g_rd) pthread_cond_wait(&g_rcond, &g_rlock);
        pthread_mutex_unlock(&g_rlock);
        int fd = talk_connect();
        if (fd < 0) { alog("talkd not reachable"); g_rd = g_wr; sleep_ms(500); continue; }
        long start = now_ms(), sent = 0, idle_since = 0;
        for (;;) {
            /* keep at most ~200 ms ahead of real time (talkd drops what is too far ahead) */
            long ahead = sent * 1000 / 16000 - (now_ms() - start);
            while (recv(fd, junk, sizeof junk, MSG_DONTWAIT) > 0) {}   /* talkd sends the mic back */
            if (ahead > 200) { sleep_ms(ahead - 200 > 40 ? 40 : ahead - 200); continue; }
            long q = g_wr - g_rd;
            if (q > 0) {
                int n = q > 640 ? 640 : (int)q;
                for (int i = 0; i < n; i++) blk[i] = g_ring[(g_rd + i) % RING];
                g_rd += n;
                if (write_all(fd, blk, (size_t)n * 2)) break;
                sent += n;
                idle_since = 0;
                continue;
            }
            if (!idle_since) idle_since = now_ms();
            if (sent * 1000 / 16000 < now_ms() - start) start = now_ms() - sent * 1000 / 16000;   /* gap: no catch-up burst */
            if (g_tts_ended && !g_tts_active) {
                /* the answer is out of the queue: wait until it has played, then tell HA */
                sleep_ms(ahead > 0 ? ahead + 300 : 300);
                g_tts_ended = 0;
                send_event("played", NULL, NULL, 0);
                alog("answer played");
                if (g_mode == M_ASK && g_ans) {                                 /* not an announcement */
                    if (access("/mnt/data/etc/assist_follow.off", F_OK) == 0 || g_followups >= 4) back_to_wake("answered");
                    else {
                        g_followups++;
                        g_ans = 0; g_loud = 0; g_pre_w = 0; floor_sum = 0; floor_cnt = 0;
                        g_ask_since = now_ms();
                        fx(FX_LISTEN);
                        g_fwait = 1;
                        alog("answered, listening for a follow-up");
                    }
                }
                break;
            }
            if (!g_tts_active && now_ms() - idle_since > 600) break;       /* chime only */
            if (g_tts_active && now_ms() - idle_since > 15000) { alog("answer audio stalled"); g_tts_active = 0; if (g_mode == M_ASK) back_to_wake("stalled"); break; }
            sleep_ms(20);
        }
        close(fd);
    }
    return NULL;
}

/* answer audio from HA → 16 kHz mono */
static int g_in_rate = 22050, g_in_width = 2, g_in_ch = 1;
static double g_pos;                            /* resampler position in input samples */
static int16_t g_prev;
static void tts_audio(const uint8_t *p, int len)
{
    static int16_t out[8192];
    if (g_in_width != 2 || g_in_ch < 1) return;
    int frames = len / (2 * g_in_ch), n = 0;
    double step = (double)g_in_rate / 16000.0;
    /* g_pos is relative to this chunk; -1 is the last sample of the previous one (g_prev) */
    while (g_pos < frames - 1) {
        int i = (int)floor(g_pos);
        double f = g_pos - i;
        int16_t a = i < 0 ? g_prev : (int16_t)(p[2 * g_in_ch * i] | p[2 * g_in_ch * i + 1] << 8);
        int j = i + 1;
        int16_t b = (int16_t)(p[2 * g_in_ch * j] | p[2 * g_in_ch * j + 1] << 8);
        out[n++] = (int16_t)(a + (b - a) * f);
        if (n == 8192) { ring_put(out, n); n = 0; }
        g_pos += step;
    }
    if (frames > 0) g_prev = (int16_t)(p[2 * g_in_ch * (frames - 1)] | p[2 * g_in_ch * (frames - 1) + 1] << 8);
    g_pos -= frames;
    if (n) ring_put(out, n);
}

/* ───────────── HA connection: reading events ───────────── */
static int read_full(int fd, void *p, size_t n)
{
    char *c = p;
    while (n) {
        ssize_t r = recv(fd, c, n, 0);
        if (r < 0 && errno == EINTR) continue;
        if (r <= 0) return -1;
        c += r; n -= (size_t)r;
    }
    return 0;
}
static int read_line(int fd, char *buf, int max)
{
    int n = 0;
    for (;;) {
        char c;
        ssize_t r = recv(fd, &c, 1, 0);
        if (r < 0 && errno == EINTR) continue;
        if (r <= 0) return -1;
        if (c == '\n') { buf[n] = 0; return n; }
        if (n < max - 1) buf[n++] = c;
    }
}

/* tiny JSON lookups: first "key": in the text */
static const char *jfind(const char *j, const char *key)
{
    char pat[64];
    snprintf(pat, sizeof pat, "\"%s\"", key);
    const char *p = j ? strstr(j, pat) : NULL;
    if (!p) return NULL;
    p += strlen(pat);
    while (*p == ' ' || *p == ':') p++;
    return p;
}
static long jint(const char *j, const char *key, long def)
{
    const char *p = jfind(j, key);
    return p && (*p == '-' || (*p >= '0' && *p <= '9')) ? strtol(p, NULL, 10) : def;
}
static void jstr(const char *j, const char *key, char *out, int max)
{
    out[0] = 0;
    const char *p = jfind(j, key);
    if (!p || *p != '"') return;
    p++;
    int n = 0;
    while (*p && *p != '"' && n < max - 1) {
        if (*p == '\\' && p[1]) p++;
        out[n++] = *p++;
    }
    out[n] = 0;
}

/* ───────────── wake word: mic → openWakeWord (Wyoming "detect") ───────────── */
static void on_wake(const char *name)
{
    if (g_mode != M_WAKE) return;
    /* test mode (touch /tmp/assist_test): chime only, no question, keep listening for the wake word */
    if (access("/tmp/assist_test", F_OK) == 0) { alog("wake word (test): %s", name); chime(); return; }
    if (!g_sat || g_fd < 0) { alog("wake word %s, but HA is not connected", name); return; }
    alog("wake word: %s", name);
    g_ans = 0; g_fwait = 0; g_followups = 0; g_heard = 1;
    g_mode = M_ASK;
    g_ask_since = now_ms();
    fx(FX_LISTEN);
    chime();
    send_run_pipeline();
}

static int ww_connect(void)
{
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) return -1;
    struct sockaddr_in a = { 0 };
    a.sin_family = AF_INET;
    a.sin_port = htons((uint16_t)g_wake_port);
    if (inet_pton(AF_INET, g_wake_host, &a.sin_addr) != 1 || connect(fd, (struct sockaddr *)&a, sizeof a)) { close(fd); return -1; }
    int one = 1;
    setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof one);
    struct timeval tv = { 3, 0 }, rtv = { 1, 0 };
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof tv);
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &rtv, sizeof rtv);
    return fd;
}

static void *ww_thread(void *arg)
{
    (void)arg;
    static char line[4096], data[8192];
    int fails = 0;
    for (;;) {
        /* HA must turn the question into text soon. No speech for 15 s (20 s in all): tell HA the
         * audio is over. Still no text or error 10 s after the end of speech: HA hangs, so go back to
         * the wake word and drop the connection; HA reconnects with a fresh satellite. */
        if (g_mode == M_ASK && !g_fwait && !g_heard && !g_ans) {
            long t = now_ms();
            if (!g_stop_at && t - g_run_at > (g_voice ? 20000 : 15000)) {
                alog("listening too long (%s), ending the question", g_voice ? "speech never ended" : "no speech");
                g_stream = 0;
                g_stop_at = t;
                send_event("audio-stop", NULL, NULL, 0);
            } else if (g_stop_at && t - g_stop_at > 10000) {
                back_to_wake("HA does not answer");
                pthread_mutex_lock(&g_wlock);
                if (g_fd >= 0) shutdown(g_fd, SHUT_RDWR);
                pthread_mutex_unlock(&g_wlock);
            }
        }
        /* text sent, but no answer audio within 60 s */
        if (g_mode == M_ASK && !g_ans && now_ms() - g_ask_since > 60000) back_to_wake("timeout");
        if (g_mode == M_ASK && g_fwait && now_ms() - g_ask_since > 6800) { g_fwait = 0; back_to_wake("no follow-up"); }
        if (g_mode != M_WAKE || !g_sat) { sleep_ms(200); continue; }
        int fd = ww_connect();
        if (fd < 0) {
            if (!fails++ || fails % 60 == 0) alog("openWakeWord %s:%d not reachable", g_wake_host, g_wake_port);
            sleep_ms(fails < 5 ? 1000 : 5000);
            continue;
        }
        if (fails) alog("openWakeWord connected");
        fails = 0;
        pthread_mutex_lock(&g_wwlock); g_ww = fd; pthread_mutex_unlock(&g_wwlock);
        char d[160];
        snprintf(d, sizeof d, "{\"names\":[\"%s\"]}", g_wake_name);
        ww_send("detect", d, NULL, 0);
        snprintf(d, sizeof d, "{\"rate\":%d,\"width\":2,\"channels\":1}", g_mic_rate);
        ww_send("audio-start", d, NULL, 0);
        /* read events until a detection, an error, or the mode changes */
        char n[64] = "";
        while (g_mode == M_WAKE && g_sat) {
            errno = 0;
            int r = read_line(fd, line, sizeof line);
            if (r < 0) {
                if (errno == EAGAIN || errno == EWOULDBLOCK) continue;   /* 1 s receive timeout */
                alog("openWakeWord connection lost");
                break;
            }
            char type[48];
            jstr(line, "type", type, sizeof type);
            long dlen = jint(line, "data_length", 0), plen = jint(line, "payload_length", 0);
            data[0] = 0;
            if (dlen > 0 && dlen < (long)sizeof data) { if (read_full(fd, data, dlen)) break; data[dlen] = 0; }
            else if (dlen > 0) break;
            if (plen > 0) { static char skip[4096]; long k = plen; int bad = 0; while (k > 0) { int c = k > 4096 ? 4096 : (int)k; if (read_full(fd, skip, c)) { bad = 1; break; } k -= c; } if (bad) break; }
            if (!strcmp(type, "detection")) { jstr(data[0] ? data : line, "name", n, sizeof n); break; }
            if (!strcmp(type, "error")) { char t[200]; jstr(data[0] ? data : line, "text", t, sizeof t); alog("openWakeWord error: %s", t); sleep_ms(2000); break; }
        }
        pthread_mutex_lock(&g_wwlock); g_ww = -1; pthread_mutex_unlock(&g_wwlock);
        shutdown(fd, SHUT_RDWR);
        close(fd);
        if (n[0]) on_wake(n);
    }
    return NULL;
}

/* timers HA started on this satellite: id -> name (timer-finished carries only the id) */
static struct { char id[64], name[128]; } g_tm[8];
static void timer_put(const char *id, const char *name)
{
    int slot = 0;
    for (int i = 0; i < 8; i++) if (!g_tm[i].id[0] || !strcmp(g_tm[i].id, id)) { slot = i; break; }
    snprintf(g_tm[slot].id, sizeof g_tm[slot].id, "%s", id);
    snprintf(g_tm[slot].name, sizeof g_tm[slot].name, "%s", name);
}
static const char *timer_take(const char *id)
{
    static char out[128];
    out[0] = 0;
    for (int i = 0; i < 8; i++)
        if (g_tm[i].id[0] && !strcmp(g_tm[i].id, id)) { snprintf(out, sizeof out, "%s", g_tm[i].name); g_tm[i].id[0] = 0; }
    return out;
}

static const char INFO[] =
    "{\"satellite\":{\"name\":\"홈캠\",\"attribution\":{\"name\":\"homecam\",\"url\":\"https://github.com/hee6635/homecam\"},"
    "\"installed\":true,\"description\":\"홈캠 카메라 음성 비서\",\"version\":\"1.0.0\",\"area\":null,"
    "\"has_vad\":false,\"active_wake_words\":[],\"max_active_wake_words\":1,\"supports_trigger\":false},"
    "\"asr\":[],\"tts\":[],\"handle\":[],\"intent\":[],\"wake\":[]}";

static void serve(int fd)
{
    static char line[8192], data[16384];
    static uint8_t payload[65536];
    alog("HA connected");
    for (;;) {
        if (read_line(fd, line, sizeof line) < 0) break;
        char type[48];
        jstr(line, "type", type, sizeof type);
        long dlen = jint(line, "data_length", 0), plen = jint(line, "payload_length", 0);
        data[0] = 0;
        if (dlen > 0) {
            if (dlen >= (long)sizeof data) {             /* too big: skip it */
                long k = dlen; while (k > 0) { int c = k > 4096 ? 4096 : (int)k; if (read_full(fd, payload, c)) goto out; k -= c; }
            } else { if (read_full(fd, data, dlen)) break; data[dlen] = 0; }
        } else {
            const char *d = jfind(line, "data");          /* inline data object */
            if (d) snprintf(data, sizeof data, "%s", d);
        }
        int got = 0;
        if (plen > 0) {
            if (plen > (long)sizeof payload) { long k = plen; while (k > 0) { int c = k > 4096 ? 4096 : (int)k; if (read_full(fd, payload, c)) goto out; k -= c; } }
            else { if (read_full(fd, payload, plen)) break; got = (int)plen; }
        }

        if (!strcmp(type, "describe")) send_event("info", INFO, NULL, 0);
        else if (!strcmp(type, "ping")) { char t[128]; jstr(data, "text", t, sizeof t); char d[200]; snprintf(d, sizeof d, "{\"text\":\"%s\"}", t); send_event("pong", t[0] ? d : NULL, NULL, 0); }
        else if (!strcmp(type, "run-satellite")) { alog("run-satellite"); g_sat = 1; }
        else if (!strcmp(type, "pause-satellite")) { alog("pause-satellite"); g_sat = 0; back_to_wake("paused"); }
        else if (!strcmp(type, "voice-started")) { g_voice = 1; fx_heard(); }
        else if (!strcmp(type, "voice-stopped")) { if (g_mode == M_ASK && !g_stop_at) { g_stop_at = now_ms(); alog("speech ended"); } if (g_fx == FX_LISTEN || g_fx == FX_HEARD) fx(FX_THINK); }
        else if (!strcmp(type, "transcript")) {
            char t[512]; jstr(data, "text", t, sizeof t); alog("heard: %s", t);
            g_stream = 0;                                     /* HA has the question */
            g_heard = 1; g_ask_since = now_ms();
            if (g_mode == M_ASK && g_fx != FX_THINK) fx(FX_THINK);
        }
        else if (!strcmp(type, "synthesize")) { char t[1024]; jstr(data, "text", t, sizeof t); alog("answer: %s", t); }
        else if (!strcmp(type, "audio-start")) {
            g_in_rate = (int)jint(data, "rate", 22050); g_in_width = (int)jint(data, "width", 2); g_in_ch = (int)jint(data, "channels", 1);
            if (g_in_rate < 4000 || g_in_rate > 96000) g_in_rate = 22050;
            g_pos = 0; g_prev = 0; g_tts_ended = 0; g_tts_active = 1;
            if (g_mode == M_ASK) { g_ans = 1; fx(FX_SPEAK); }
            alog("answer audio %d Hz %d-bit %d ch", g_in_rate, g_in_width * 8, g_in_ch);
        }
        else if (!strcmp(type, "audio-chunk")) { if (g_tts_active && got) tts_audio(payload, got); }
        else if (!strcmp(type, "audio-stop")) { g_tts_ended = 1; g_tts_active = 0; pthread_mutex_lock(&g_rlock); pthread_cond_signal(&g_rcond); pthread_mutex_unlock(&g_rlock); }
        else if (!strcmp(type, "error")) {
            /* the question failed (nothing heard, agent error...): back to the wake word */
            char t[256], c[64]; jstr(data, "text", t, sizeof t); jstr(data, "code", c, sizeof c);
            alog("error: %s %s", c, t);
            back_to_wake("error");
        }
        else if (!strcmp(type, "timer-started")) {
            char id[64], nm[128]; jstr(data, "id", id, sizeof id); jstr(data, "name", nm, sizeof nm);
            long sec = jint(data, "total_seconds", 0);
            timer_put(id, nm);
            alog("timer started: %s (%ld s)", nm[0] ? nm : "-", sec);
        }
        else if (!strcmp(type, "timer-cancelled")) {
            char id[64]; jstr(data, "id", id, sizeof id);
            alog("timer cancelled: %s", timer_take(id));
        }
        else if (!strcmp(type, "timer-finished")) {
            /* ring here, then let HA say it: hamqtt sends /tmp/assist_timer to HA over MQTT */
            char id[64]; jstr(data, "id", id, sizeof id);
            char nm[128]; snprintf(nm, sizeof nm, "%s", timer_take(id));
            alog("timer finished: %s", nm[0] ? nm : "-");
            FILE *f = fopen("/tmp/assist_timer.tmp", "w");
            if (f) { fprintf(f, "%s\n", nm); fclose(f); rename("/tmp/assist_timer.tmp", "/tmp/assist_timer"); }
            for (int k = 0; k < 3; k++) { chime(); sleep_ms(700); }
        }
        else if (!strcmp(type, "timer-updated")) {}
        else if (!strcmp(type, "transcribe") || !strcmp(type, "detect") || !strcmp(type, "voice-started") ||
                 !strcmp(type, "detection") || !strcmp(type, "pong")) {}
        else alog("event %s", type);
    }
out:
    alog("HA disconnected");
}

/* ───────────── music: raw PCM16 16 kHz mono on MUSIC_PORT (the HA "홈캠 스피커" add-on) ─────────────
 * talkd serves one talker at a time, so music goes through our speaker queue too. While the assistant
 * is busy (a question, an answer or an announcement) the socket is simply not read: TCP backpressure
 * stops the player, and it carries on from the same spot once we are back to the wake word. */
#define MUSIC_PORT 8557
static int assistant_busy(void) { return g_mode != M_WAKE || g_tts_active || g_tts_ended; }

static void *music_thread(void *arg)
{
    (void)arg;
    int ls = socket(AF_INET, SOCK_STREAM, 0), one = 1;
    setsockopt(ls, SOL_SOCKET, SO_REUSEADDR, &one, sizeof one);
    struct sockaddr_in a = { 0 };
    a.sin_family = AF_INET;
    a.sin_port = htons(MUSIC_PORT);
    a.sin_addr.s_addr = htonl(INADDR_ANY);
    if (bind(ls, (struct sockaddr *)&a, sizeof a) || listen(ls, 1)) { alog("music port %d busy", MUSIC_PORT); return NULL; }
    static int16_t sbuf[641];                       /* 640 samples + room for a split byte */
    uint8_t *buf = (uint8_t *)sbuf;
    for (;;) {
        int fd = accept(ls, NULL, NULL);
        if (fd < 0) { sleep_ms(200); continue; }
        int sb = 8192;                                  /* small: pausing must stop the player quickly */
        setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &sb, sizeof sb);
        alog("music: player connected");
        int have = 0;
        long quiet_since = 0, last_data = 0;
        for (;;) {
            if (assistant_busy()) { quiet_since = 0; last_data = 0; sleep_ms(50); continue; }
            /* after an answer let the end cue finish before the music comes back */
            if (!quiet_since) quiet_since = now_ms();
            if (now_ms() - quiet_since < 700) { sleep_ms(50); continue; }
            if (have < 2) {
                ssize_t r = recv(fd, buf + have, 1280 - have, 0);
                if (r < 0 && errno == EINTR) continue;
                if (r <= 0) break;
                have += (int)r;
                if (have < 2) continue;
            }
            /* keep ~300 ms queued: enough to ride over jitter, little enough to pause at once */
            while (g_wr - g_rd > 16000 * 3 / 10 && !assistant_busy()) sleep_ms(20);
            if (assistant_busy()) continue;             /* the wake word came while we waited: keep it for later */
            int n = have / 2;
            /* music (re)starts: no need to face the room, look at the veranda (the sleep position,
             * "park" keeps recording). The wake word turns the camera home; this turns it back. */
            if (now_ms() - last_data > 5000 && access("/mnt/data/etc/music_park.off", F_OK)) {
                alog("music: playing, camera to the veranda");
                pid_t p = fork();
                if (p == 0) {
                    setsid();
                    for (int i = 3; i < 256; i++) close(i);
                    execl("/bin/sh", "sh", "/mnt/data/bin/camctl.sh", "park", (char *)NULL);
                    _exit(127);
                }
            }
            last_data = now_ms();
            ring_put(sbuf, n);
            if (have & 1) { buf[0] = buf[have - 1]; have = 1; } else have = 0;
        }
        alog("music: player gone");
        close(fd);
    }
    return NULL;
}

/* sounds asked for by scripts: camidle.sh writes "sleep" to /tmp/assist_sound when it goes to sleep
 * after a talk */
static void *cue_thread(void *arg)
{
    (void)arg;
    for (;;) {
        sleep_ms(300);
        FILE *f = fopen("/tmp/assist_sound", "r");
        if (!f) continue;
        char w[32] = "";
        if (!fgets(w, sizeof w, f)) w[0] = 0;
        fclose(f);
        unlink("/tmp/assist_sound");
        if (!strncmp(w, "sleep", 5)) { alog("cue: sleep"); cue_sleep(); }
        else if (!strncmp(w, "end", 3)) cue_end();
        else if (!strncmp(w, "think", 5)) cue_think();
        else if (!strncmp(w, "ask", 3)) on_wake("manual");      /* for testing without the wake word */
    }
    return NULL;
}

int main(int argc, char **argv)
{
    (void)argc; (void)argv;
    signal(SIGPIPE, SIG_IGN);
    signal(SIGCHLD, SIG_IGN);                       /* cue scripts reap themselves */
    load_libs();
    read_conf();
    alog("wake word %s via openWakeWord %s:%d", g_wake_name, g_wake_host, g_wake_port);
    g_t0 = now_ms();
    pthread_t t1, t2, t3, t4, t5;
    pthread_create(&t4, NULL, cue_thread, NULL);
    pthread_create(&t5, NULL, music_thread, NULL);
    pthread_create(&t1, NULL, ev_thread, NULL);
    pthread_create(&t2, NULL, spk_thread, NULL);
    pthread_create(&t3, NULL, ww_thread, NULL);
    int ls = socket(AF_INET, SOCK_STREAM, 0);
    int one = 1;
    setsockopt(ls, SOL_SOCKET, SO_REUSEADDR, &one, sizeof one);
    struct sockaddr_in a = { 0 };
    a.sin_family = AF_INET;
    a.sin_port = htons(PORT);
    a.sin_addr.s_addr = htonl(INADDR_ANY);
    if (bind(ls, (struct sockaddr *)&a, sizeof a) || listen(ls, 2)) { alog("port %d busy", PORT); return 1; }
    alog("listening on %d", PORT);
    for (;;) {
        int fd = accept(ls, NULL, NULL);
        if (fd < 0) { if (errno == EINTR) continue; sleep_ms(200); continue; }
        setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof one);
        struct timeval tv = { 3, 0 }, rtv = { 20, 0 };   /* HA pings every ~2 s */
        setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof tv);
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &rtv, sizeof rtv);
        /* one HA at a time: a new connection replaces the old one */
        pthread_mutex_lock(&g_wlock);
        int old = g_fd;
        if (old >= 0) shutdown(old, SHUT_RDWR);
        g_fd = fd;
        pthread_mutex_unlock(&g_wlock);
        g_stream = 0;
        serve(fd);
        pthread_mutex_lock(&g_wlock);
        int mine = g_fd == fd;
        if (mine) g_fd = -1;
        pthread_mutex_unlock(&g_wlock);
        if (mine) { g_sat = 0; back_to_wake("HA disconnected"); }
        g_stream = 0;
        close(fd);
    }
}
