/*
 * assistd: the camera as a Home Assistant voice satellite (Wyoming protocol).
 *
 * Home Assistant's "wyoming" integration connects to TCP port 10700 (HA is the client). When HA
 * sends run-satellite, assistd asks for a pipeline that starts at the wake word stage on HA's side
 * (openWakeWord), so the camera itself only streams its microphone: /run/audio_in (A-law, rate
 * measured from the frames, 16 kHz with the patched libboardav) goes to HA as 16-bit PCM
 * audio-chunk events. HA does wake word, speech to text, the conversation agent and text to speech,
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

/* ───────────── log ───────────── */
static void alog(const char *fmt, ...) __attribute__((format(printf, 1, 2)));
static void alog(const char *fmt, ...)
{
    struct stat st;
    if (!stat(LOGF, &st) && st.st_size > 64 * 1024) rename(LOGF, LOGF ".1");
    FILE *f = fopen(LOGF, "a");
    if (!f) return;
    time_t t = time(NULL);
    struct tm tm;
    localtime_r(&t, &tm);
    fprintf(f, "%02d:%02d:%02d ", tm.tm_hour, tm.tm_min, tm.tm_sec);
    va_list ap;
    va_start(ap, fmt);
    vfprintf(f, fmt, ap);
    va_end(ap);
    fputc('\n', f);
    fclose(f);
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

static void send_run_pipeline(void)
{
    send_event("run-pipeline",
               "{\"start_stage\":\"wake\",\"end_stage\":\"tts\",\"restart_on_end\":true,"
               "\"snd_format\":{\"rate\":16000,\"width\":2,\"channels\":1}}", NULL, 0);
    g_stream = 1;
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

static int on_mic(int *user, void *buf)
{
    (void)user;
    if (!buf) return -1;
    int size = p_shbf_get_size(buf);
    if (size > 0x20) {
        uint32_t cap;
        memcpy(&cap, (const uint8_t *)buf + 0x10, 4);
        measure_mic_rate(size - 0x20, cap);
        if (g_stream && g_fd >= 0) {
            static int16_t pcm[2048];
            const uint8_t *d = (const uint8_t *)buf + 0x20;
            int n = size - 0x20 > 2048 ? 2048 : size - 0x20;
            for (int i = 0; i < n; i++) pcm[i] = alaw_dec(d[i]);
            char data[96];
            snprintf(data, sizeof data, "{\"rate\":%d,\"width\":2,\"channels\":1,\"timestamp\":%ld}", g_mic_rate, now_ms() - g_t0);
            send_event("audio-chunk", data, pcm, n * 2);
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
#define RING (16000 * 12)                       /* 12 s at 16 kHz */
static int16_t g_ring[RING];
static volatile long g_rd, g_wr;                /* sample counters (wr - rd = queued) */
static volatile int g_tts_active, g_tts_ended;  /* answer audio arriving / all arrived */
static pthread_mutex_t g_rlock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_rcond = PTHREAD_COND_INITIALIZER;

static void ring_put(const int16_t *s, int n)
{
    for (int i = 0; i < n; i++) {
        while (g_wr - g_rd >= RING) sleep_ms(20);   /* full: HA waits (TCP backpressure) */
        g_ring[g_wr % RING] = s[i];
        g_wr++;
    }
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

/* ───────────── cues: LED and motion (camctl.sh assist listen|think|speak|done) ───────────── */
enum { FX_IDLE, FX_LISTEN, FX_THINK, FX_SPEAK };
static volatile int g_fx;
static void fx(int state)
{
    static const char *const arg[] = { "done", "listen", "think", "speak" };
    if (state == g_fx) return;
    g_fx = state;
    pid_t p = fork();
    if (p == 0) {
        setsid();
        for (int i = 3; i < 256; i++) close(i);       /* not the HA socket or the mic */
        execl("/bin/sh", "sh", "/mnt/data/bin/camctl.sh", "assist", arg[state], (char *)NULL);
        _exit(127);
    }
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
                if (g_fx == FX_SPEAK) fx(FX_IDLE);   /* not an announcement heard while listening */
                break;
            }
            if (!g_tts_active && now_ms() - idle_since > 600) break;       /* chime only */
            if (g_tts_active && now_ms() - idle_since > 15000) { alog("answer audio stalled"); g_tts_active = 0; break; }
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
        else if (!strcmp(type, "run-satellite")) { alog("run-satellite"); send_run_pipeline(); }
        else if (!strcmp(type, "pause-satellite")) { alog("pause-satellite"); g_stream = 0; }
        else if (!strcmp(type, "detection")) { char n[64]; jstr(data, "name", n, sizeof n); alog("wake word: %s", n); fx(FX_LISTEN); chime(); }
        else if (!strcmp(type, "voice-stopped")) { if (g_fx == FX_LISTEN) fx(FX_THINK); }
        else if (!strcmp(type, "transcript")) { char t[512]; jstr(data, "text", t, sizeof t); alog("heard: %s", t); if (g_fx != FX_THINK) fx(FX_THINK); }
        else if (!strcmp(type, "synthesize")) { char t[1024]; jstr(data, "text", t, sizeof t); alog("answer: %s", t); }
        else if (!strcmp(type, "audio-start")) {
            g_in_rate = (int)jint(data, "rate", 22050); g_in_width = (int)jint(data, "width", 2); g_in_ch = (int)jint(data, "channels", 1);
            if (g_in_rate < 4000 || g_in_rate > 96000) g_in_rate = 22050;
            g_pos = 0; g_prev = 0; g_tts_ended = 0; g_tts_active = 1;
            if (g_fx == FX_LISTEN || g_fx == FX_THINK) fx(FX_SPEAK);
            alog("answer audio %d Hz %d-bit %d ch", g_in_rate, g_in_width * 8, g_in_ch);
        }
        else if (!strcmp(type, "audio-chunk")) { if (g_tts_active && got) tts_audio(payload, got); }
        else if (!strcmp(type, "audio-stop")) { g_tts_ended = 1; g_tts_active = 0; pthread_mutex_lock(&g_rlock); pthread_cond_signal(&g_rcond); pthread_mutex_unlock(&g_rlock); }
        else if (!strcmp(type, "error")) {
            /* after an error HA does not restart the pipeline by itself. Errors in a row (a
             * broken pipeline setting) back off up to 30 s and are logged once per streak */
            static long last_err; static int backoff = 500, streak;
            char t[256]; jstr(data, "text", t, sizeof t);
            long now = now_ms();
            if (now - last_err > 60000) { backoff = 500; streak = 0; }
            if (!streak++) alog("error: %s", t);
            else if (streak == 5) alog("error repeats, retrying more slowly: %s", t);
            last_err = now;
            fx(FX_IDLE);
            if (g_stream) { sleep_ms(backoff); send_run_pipeline(); }
            backoff = backoff * 2 > 30000 ? 30000 : backoff * 2;
        }
        else if (!strcmp(type, "transcribe") || !strcmp(type, "detect") || !strcmp(type, "voice-started") ||
                 !strcmp(type, "pong")) {}
        else alog("event %s", type);
    }
out:
    alog("HA disconnected");
}

int main(int argc, char **argv)
{
    (void)argc; (void)argv;
    signal(SIGPIPE, SIG_IGN);
    signal(SIGCHLD, SIG_IGN);                       /* cue scripts reap themselves */
    load_libs();
    g_t0 = now_ms();
    pthread_t t1, t2;
    pthread_create(&t1, NULL, ev_thread, NULL);
    pthread_create(&t2, NULL, spk_thread, NULL);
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
        if (g_fd == fd) g_fd = -1;
        pthread_mutex_unlock(&g_wlock);
        g_stream = 0;
        close(fd);
    }
}
