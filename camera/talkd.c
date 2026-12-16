/*
 * talkd: plays the 홈캠 app's voice on the camera speaker (two-way talk).
 *
 * The app connects to TCP port 8556 and sends raw audio while the talk button is held: 16-bit
 * little-endian PCM, 8 kHz, mono, in real time. talkd converts it as /mnt/data/etc/talk.conf
 * says (see read_conf) and hands it to fetch_av as messages on /run/audio_play (fetch_av queues
 * each message and plays it with play_sound / MI_AO). One talker at a time. Log: /tmp/talk.log.
 * The camera mic goes back on the same connection as it comes (G.711 A-law, 8 kHz, 320-byte
 * frames), so the app can play the other side with almost no delay (conversation mode).
 *
 * Test: talkd -t [-c chunk bytes] [-b prebuffer messages] plays a 2 s 440 Hz A-law tone.
 */
#include <dlfcn.h>
#include <errno.h>
#include <math.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <pthread.h>
#include <signal.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

#define LOG(...) do { fprintf(stderr, "talkd: " __VA_ARGS__); fputc('\n', stderr); } while (0)
#define CHUNK 640

static void *(*p_ev_default_loop)(unsigned int);
static int (*p_ev_run)(void *, int);
static void (*p_shbf_rcv_global_init)(void);
static int (*p_shbf_get_size)(void *);
static void (*p_shbf_free)(void *);
static void *(*p_shbfev_rcv_create)(void *, const char *);
static int (*p_shbfev_rcv_event)(void *, int, void *, void *);
static int (*p_shbfev_rcv_start)(void *);
static int (*p_shbfev_rcv_send_message)(void *, const char *, int);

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
    if (!s) { LOG("missing symbol %s", name); exit(2); }
    return s;
}

static void load_libs(void)
{
    static const char *const ev[] = {"libev.so.4", "/usr/lib/libev.so.4", NULL};
    static const char *const shbf[] = {"libshbf.so.0.1", "/mnt/data/lib/libshbf.so.0.2", NULL};
    static const char *const shbfev[] = {"libshbfev.so.0.1", "/mnt/data/lib/libshbfev.so.0.2", NULL};
    void *l_ev = open_lib(ev), *l_shbf = open_lib(shbf), *l_shbfev = open_lib(shbfev);
    if (!l_ev || !l_shbf || !l_shbfev) { LOG("dlopen failed: %s", dlerror()); exit(2); }
    *(void **)&p_ev_default_loop = need_sym(l_ev, "ev_default_loop");
    *(void **)&p_ev_run = need_sym(l_ev, "ev_run");
    *(void **)&p_shbf_rcv_global_init = need_sym(l_shbf, "shbf_rcv_global_init");
    *(void **)&p_shbf_get_size = need_sym(l_shbf, "shbf_get_size");
    *(void **)&p_shbf_free = need_sym(l_shbf, "shbf_free");
    *(void **)&p_shbfev_rcv_create = need_sym(l_shbfev, "shbfev_rcv_create");
    *(void **)&p_shbfev_rcv_event = need_sym(l_shbfev, "shbfev_rcv_event");
    *(void **)&p_shbfev_rcv_start = need_sym(l_shbfev, "shbfev_rcv_start");
    *(void **)&p_shbfev_rcv_send_message = need_sym(l_shbfev, "shbfev_rcv_send_message");
}

static void *g_hdl;
static volatile int g_ready;
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;

static int on_data(int *user, void *buf) { (void)user; (void)buf; return 0; }

/* microphone level (to hear, from the camera itself, whether the speaker makes sound) */
static volatile int g_client = -1;              /* the talker: gets the mic back (A-law, as is) */
static FILE *volatile g_dump;                   /* test: raw A-law of the mic to /tmp/mic.raw */
static volatile double g_mic_sum;
static volatile long g_mic_n;
static int16_t alaw_dec(uint8_t a)
{
    a ^= 0x55;
    int t = (a & 0x0f) << 4, seg = (a & 0x70) >> 4;
    if (seg == 0) t += 8; else if (seg == 1) t += 0x108; else { t += 0x108; t <<= seg - 1; }
    return (int16_t)((a & 0x80) ? t : -t);
}
static uint8_t alaw(int16_t pcm)
{
    int sign = (pcm >> 8) & 0x80, v = pcm;
    if (sign) v = -v - 1;
    if (v > 32635) v = 32635;
    int exp = 7;
    for (int m = 0x4000; exp > 0 && !(v & m); exp--, m >>= 1) {}
    int mant = exp ? (v >> (exp + 3)) & 0x0f : (v >> 4) & 0x0f;
    return (uint8_t)((sign | (exp << 4) | mant) ^ 0xd5);
}

static double now_msf(void)
{
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000.0 + t.tv_nsec / 1e6;
}

static long now_ms(void)
{
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000L + t.tv_nsec / 1000000L;
}

/* echo: while the speaker plays the talker's voice (and echo_tail ms after), the mic that goes
 * back to the talker is turned down to echo_gain %, so they don't hear themselves. The camera
 * knows exactly when its speaker plays, so this does not depend on the network delay. */
static volatile long g_spk_end;                 /* ms (now_ms) when the speaker queue runs out */
static volatile int g_echo_gain = 100, g_echo_tail = 400;
/* ALW2 talkers cancel the echo themselves: each mic frame goes back with the app sample index
 * the speaker was playing when the frame started (-1: nothing), so the app can line up what it
 * sent with what comes back, without guessing the network delay. */
static volatile int g_tagged;
static double g_mt0; static long g_mc; static volatile int g_mhave;   /* mic sample clock, reset per talker */
/* rates: the mic (measured from its frames: 8000, or 16000 with the patched libboardav) and the
 * talker (8000 for ALW1/ALW2/plain PCM apps, 16000 for ALW3). The mic goes back at the talker's
 * rate, and play indexes count talker samples. */
static volatile int g_mic_rate = 8000, g_app_rate = 8000;
static void tlog(const char *fmt, ...) __attribute__((format(printf, 1, 2)));
static void measure_mic_rate(int len, uint32_t cap_us)
{
    /* bytes per second of capture time over 2 s windows (frames come in bunches) */
    static uint32_t t0; static long bytes; static int have, agree;
    if (!have) { t0 = cap_us; bytes = 0; have = 1; return; }
    bytes += len;
    uint32_t dt = cap_us - t0;
    if (dt > 10000000) { t0 = cap_us; bytes = 0; agree = 0; return; }
    if (dt < 2000000) return;
    int cand = (uint64_t)bytes * 1000000 / dt > 12000 ? 16000 : 8000;
    t0 = cap_us; bytes = 0;
    if (cand == g_mic_rate) { agree = 0; return; }
    if (++agree >= 2) { g_mic_rate = cand; agree = 0; tlog("camera mic now %d Hz", cand); }
}
struct played { long idx; double start_ms; long len; };  /* app samples [idx, idx+len) start at start_ms (idx -1: silence) */
static struct played g_play[128];
static volatile unsigned g_play_n;
static long play_index(double t)
{
    unsigned n = g_play_n;
    for (unsigned k = 0; k < 128 && k < n; k++) {
        const struct played *p = &g_play[(n - 1 - k) % 128];
        /* past the end of a played chunk come the app samples that were skipped as silence, so
         * keep counting (the app has them as zeros); the real speaker also lags this estimate */
        if (p->start_ms <= t) return p->idx < 0 ? -1 : p->idx + (long)((t - p->start_ms) * (g_app_rate / 1000));
    }
    return -1;
}
static float g_cur_gain = 1;
static int on_mic(int *user, void *buf)
{
    (void)user;
    if (!buf) return -1;
    int size = p_shbf_get_size(buf);
    const uint8_t *d = (const uint8_t *)buf + 0x20;   /* header like camrtsp HDR_SIZE */
    if (size > 0x20) { uint32_t cap; memcpy(&cap, (const uint8_t *)buf + 0x10, 4); measure_mic_rate(size - 0x20, cap); }
    double s = 0;
    for (int i = 0; i < size - 0x20; i++) { double v = alaw_dec(d[i]); s += v * v; }
    pthread_mutex_lock(&g_lock);
    if (g_dump && size > 0x20) fwrite(d, 1, size - 0x20, g_dump);
    if (g_client >= 0 && size > 0x20) {
        static uint8_t o[4096], cv[4096];
        int n = size - 0x20 > 2048 ? 2048 : size - 0x20;
        /* to the talker's rate: 16 kHz mic to an 8 kHz app = pairs averaged, 8 kHz mic to a
         * 16 kHz app = each sample doubled (halfway + itself) */
        static int16_t mprev;
        if (g_mic_rate > g_app_rate) {
            int m = 0;
            for (int i = 0; i + 1 < n; i += 2) cv[m++] = alaw((int16_t)((alaw_dec(d[i]) + alaw_dec(d[i + 1])) / 2));
            d = cv; n = m;
        } else if (g_mic_rate < g_app_rate) {
            int m = 0;
            for (int i = 0; i < n; i++) { int16_t v = alaw_dec(d[i]); cv[m++] = alaw((int16_t)((mprev + v) / 2)); cv[m++] = d[i]; mprev = v; }
            d = cv; n = m;
        }
        float want = now_ms() < g_spk_end + g_echo_tail ? g_echo_gain / 100.0f : 1.0f;
        if (want == 1.0f && g_cur_gain >= 0.999f) memcpy(o, d, n);
        else for (int i = 0; i < n; i++) {
            /* fast down (2 ms), slow up (60 ms): no clicks, no first syllable of echo */
            g_cur_gain += (want - g_cur_gain) * (want < g_cur_gain ? 0.06f : 0.002f);
            o[i] = alaw((int16_t)(alaw_dec(d[i]) * g_cur_gain));
        }
        if (g_tagged) {
            /* frame: 'E' 'C', int32 index (LE) of the first sample, uint16 length, then A-law */
            static uint8_t fr[4096 + 8];
            /* the mic frames come in bunches, so arrival time jitters by tens of ms. The mic
             * itself runs at a steady rate (talker samples here): count its samples and take the
             * earliest-looking arrival as the clock (creeping up slowly for drift) */
            double spm = g_app_rate / 1000.0;          /* samples per ms */
            double cand = now_msf() - (g_mc + n) / spm;
            if (!g_mhave || cand < g_mt0) { g_mt0 = cand; g_mhave = 1; } else g_mt0 += 0.0005;   /* ~ 1 ms a minute */
            long idx = play_index(g_mt0 + g_mc / spm);
            g_mc += n;
            fr[0] = 'E'; fr[1] = 'C';
            for (int b = 0; b < 4; b++) fr[2 + b] = (uint8_t)(((unsigned long)idx >> (8 * b)) & 0xff);
            fr[6] = (uint8_t)(n & 0xff); fr[7] = (uint8_t)(n >> 8);
            memcpy(fr + 8, o, n);
            send(g_client, fr, n + 8, MSG_DONTWAIT | MSG_NOSIGNAL);
        } else
        send(g_client, o, n, MSG_DONTWAIT | MSG_NOSIGNAL);   /* never wait: a slow phone just misses audio */
    }
    g_mic_sum += s; g_mic_n += size > 0x20 ? size - 0x20 : 0;
    pthread_mutex_unlock(&g_lock);
    p_shbf_free(buf);
    return 0;
}
/* RMS of the mic since the last call */
static double mic_level(void)
{
    pthread_mutex_lock(&g_lock);
    double r = g_mic_n ? sqrt(g_mic_sum / g_mic_n) : -1;
    g_mic_sum = 0; g_mic_n = 0;
    pthread_mutex_unlock(&g_lock);
    return r;
}
static void on_closed(int *user) { (void)user; LOG("audio_play closed"); g_ready = 0; exit(5); }
static void on_start(int *user) { (void)user; LOG("audio_play connected"); g_ready = 1; }

static void *ev_thread(void *arg)
{
    (void)arg;
    static int id = 1;
    p_shbf_rcv_global_init();
    void *loop = p_ev_default_loop(0);
    g_hdl = p_shbfev_rcv_create(loop, "/run/audio_play");
    if (!g_hdl) { LOG("shbfev_rcv_create(/run/audio_play) failed"); exit(3); }
    p_shbfev_rcv_event(g_hdl, 2, (void *)on_data, &id);
    p_shbfev_rcv_event(g_hdl, 1, (void *)on_closed, &id);
    p_shbfev_rcv_event(g_hdl, 0, (void *)on_start, &id);
    p_shbfev_rcv_start(g_hdl);
    static int mic_id = 2;
    void *mh = p_shbfev_rcv_create(loop, "/run/audio_in");
    if (mh) { p_shbfev_rcv_event(mh, 2, (void *)on_mic, &mic_id); p_shbfev_rcv_start(mh); }
    g_ready = 1;   /* some builds never call on_start for a sender-only receiver */
    p_ev_run(loop, 0);
    LOG("event loop ended");
    exit(4);
    return NULL;
}

static int send_msg(const void *p, int n)
{
    pthread_mutex_lock(&g_lock);
    int r = p_shbfev_rcv_send_message(g_hdl, (const char *)p, n);
    pthread_mutex_unlock(&g_lock);
    return r;
}

static void sleep_us(long us) { struct timespec t = {us / 1000000, (us % 1000000) * 1000}; nanosleep(&t, NULL); }

/* test tone: 2 s of 440 Hz, G.711 A-law at the speaker rate `rate` (1 byte per sample),
 * `chunk` bytes per message, the first `pre` messages at once, the rest in real time */
static void tone(int chunk, int pre, int pcm, int rate)
{
    static uint8_t buf[16384];
    if (chunk > (int)sizeof buf) chunk = sizeof buf;
    int k = 0;
    long period = (long)((pcm ? 0.5 : 1.0) * chunk * 1000000.0 / rate);   /* µs per message */
    int frames = (int)(2000000L / period);
    struct timespec t0; clock_gettime(CLOCK_MONOTONIC, &t0);
    for (int f = 0; f < frames; f++) {
        if (pcm) for (int i = 0; i < chunk / 2; i++, k++) ((int16_t *)buf)[i] = (int16_t)(9000 * sin(2 * M_PI * 440 * k / (double)rate));
        else for (int i = 0; i < chunk; i++, k++) buf[i] = alaw((int16_t)(9000 * sin(2 * M_PI * 440 * k / (double)rate)));
        send_msg(buf, chunk);
        if (f >= pre) {
            long due = (long)(f + 1 - pre) * period;
            struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t);
            long el = (t.tv_sec - t0.tv_sec) * 1000000L + (t.tv_nsec - t0.tv_nsec) / 1000;
            if (due > el) sleep_us(due - el);
        }
    }
    LOG("tone: chunk %d pre %d, %d messages", chunk, pre, frames);
}
/* ---- settings: /mnt/data/etc/talk.conf, read again for every talker, so the sound can be
 * tuned on the camera without an app update. Lines key=value:
 *   fmt=pcm|alaw   what is sent to fetch_av (the app always sends PCM16 8 kHz mono)
 *   chunk=N        bytes per message to fetch_av
 *   pre=N          messages collected before the first one is sent (cushion against gaps)
 *   gain=P         volume in percent (100 = as recorded)
 *   aec=on|off     fetch_av's echo canceller while talking (off needs libosdhook /tmp/noaec)
 *   max_ahead=MS   most audio queued at the speaker; more is dropped so delay cannot grow
 *   echo_gain=P    mic sent back while the speaker plays the talker (percent; 100 = off)
 *   echo_tail=MS   ... and this long after (room echo, speaker latency)
 *   rate=8000|16000  the speaker's sample rate (16000 needs the patched libboardav: AO at 16 kHz).
 *                  8 kHz talkers are doubled up, 16 kHz ones ("P16K", "ALW3") as is. The mic rate
 *                  is measured from its frames and converted to the talker's rate on the way back */
struct conf { int alaw, chunk, pre, gain, aec, max_ahead, echo_gain, echo_tail, rate; };

static void read_conf(struct conf *c)
{
    c->alaw = 0; c->chunk = 2048; c->pre = 2; c->gain = 100; c->aec = 1; c->max_ahead = 500; c->echo_gain = 5; c->echo_tail = 400; c->rate = 8000;
    FILE *f = fopen("/mnt/data/etc/talk.conf", "r");
    if (!f) return;
    char line[128];
    while (fgets(line, sizeof line, f)) {
        char *v = strchr(line, '=');
        if (!v) continue;
        *v++ = 0;
        if (!strcmp(line, "fmt")) c->alaw = !strncmp(v, "alaw", 4);
        else if (!strcmp(line, "chunk")) c->chunk = atoi(v);
        else if (!strcmp(line, "pre")) c->pre = atoi(v);
        else if (!strcmp(line, "gain")) c->gain = atoi(v);
        else if (!strcmp(line, "aec")) c->aec = strncmp(v, "off", 3) != 0;
        else if (!strcmp(line, "max_ahead")) c->max_ahead = atoi(v);
        else if (!strcmp(line, "echo_gain")) c->echo_gain = atoi(v);
        else if (!strcmp(line, "echo_tail")) c->echo_tail = atoi(v);
        else if (!strcmp(line, "rate")) c->rate = atoi(v) == 16000 ? 16000 : 8000;
    }
    fclose(f);
    if (c->chunk < 64) c->chunk = 64;
    if (c->chunk > 16000) c->chunk = 16000;
    if (c->pre < 0) c->pre = 0;
    if (c->pre > 20) c->pre = 20;
    if (c->gain < 0) c->gain = 0;
    if (c->gain > 800) c->gain = 800;
}

static FILE *g_log;
static void tlog(const char *fmt, ...)
{
    if (!g_log) g_log = fopen("/tmp/talk.log", "a");
    if (!g_log) return;
    time_t t = time(NULL); struct tm tm; localtime_r(&t, &tm);
    fprintf(g_log, "%02d:%02d:%02d ", tm.tm_hour, tm.tm_min, tm.tm_sec);
    va_list ap; va_start(ap, fmt); vfprintf(g_log, fmt, ap); va_end(ap);
    fputc('\n', g_log); fflush(g_log);
}

/* ---- steady speaker feed (ALW2): the speaker gets exactly one chunk every chunk-duration from
 * talkd's own clock, silence when there is no voice. The delay from talkd to the speaker then
 * stays the same for the whole talk, which is what the app's echo canceller needs. Received
 * voice waits in a small jitter buffer (pre chunks; more than max_ahead ms extra is dropped). */
static struct {
    pthread_mutex_t m;
    uint8_t buf[65536];
    int len;
    long idx;                                       /* app sample index of buf[0] */
    volatile int run;
    struct conf cf;
    unsigned long played, silent, dropped, under;
} g_jb = { PTHREAD_MUTEX_INITIALIZER };

static void *player(void *arg)
{
    (void)arg;
    const struct conf *cf = &g_jb.cf;
    int bps = cf->alaw ? 1 : 2, chunk = cf->chunk, samples = chunk / bps;   /* speaker samples */
    int app = (int)((long)samples * g_app_rate / cf->rate);   /* the same, in the talker's samples */
    double period = samples * 1000.0 / cf->rate;
    static uint8_t msg[16384], sil[16384];
    memset(sil, cf->alaw ? 0xd5 : 0, sizeof sil);
    int target = chunk * (cf->pre + 1), maxlen = target + cf->max_ahead * (cf->rate / 1000) * bps;
    if (maxlen > (int)sizeof g_jb.buf) maxlen = sizeof g_jb.buf;
    int started = 0;
    /* the speaker's clock runs a little faster than ours: start its queue with extra silence
     * so it never runs dry (a dry queue shifts the delay, and the app's echo canceller with it) */
    for (int i = 0; i < 3; i++) send_msg(sil, chunk);
    double T0 = now_msf() + 5;
    for (long k = 0; g_jb.run; k++) {
        double due = T0 + k * period, now = now_msf();
        if (due > now) sleep_us((long)((due - now) * 1000));
        long idx = -1;
        const uint8_t *p = sil;
        pthread_mutex_lock(&g_jb.m);
        while (g_jb.len > maxlen) {                 /* fell behind: drop the oldest, keep the delay */
            memmove(g_jb.buf, g_jb.buf + chunk, g_jb.len - chunk); g_jb.len -= chunk; g_jb.idx += app; g_jb.dropped++;
        }
        if (!started && g_jb.len >= target) started = 1;
        if (started && g_jb.len >= chunk) {
            memcpy(msg, g_jb.buf, chunk);
            memmove(g_jb.buf, g_jb.buf + chunk, g_jb.len - chunk); g_jb.len -= chunk;
            idx = g_jb.idx; g_jb.idx += app; p = msg; g_jb.played++;
        } else { if (started) g_jb.under++; started = 0; g_jb.silent++; }
        pthread_mutex_unlock(&g_jb.m);
        send_msg(p, chunk);
        unsigned n = g_play_n;
        g_play[n % 128] = (struct played){ idx, due, app };
        g_play_n = n + 1;
    }
    return NULL;
}

static void talk(int c)
{
    struct conf cf;
    read_conf(&cf);
    if (cf.aec) unlink("/tmp/noaec"); else { FILE *f = fopen("/tmp/noaec", "w"); if (f) fclose(f); }
    tlog("talker connected: fmt=%s chunk=%d pre=%d gain=%d aec=%s echo_gain=%d echo_tail=%d", cf.alaw ? "alaw" : "pcm", cf.chunk, cf.pre, cf.gain, cf.aec ? "on" : "off", cf.echo_gain, cf.echo_tail);
    double quiet = mic_level();                     /* camera mic before the voice */
    g_echo_gain = cf.echo_gain; g_echo_tail = cf.echo_tail; g_spk_end = 0;
    FILE *f = fopen("/tmp/talking", "w"); if (f) fclose(f);
    send_msg("SOUND_UNBAN", 11);

    static uint8_t out[16000 * (20 + 1)];          /* room for the cushion + one message */
    int olen = 0, started = 0;
    unsigned long in_bytes = 0, msgs = 0, dropped = 0, skipped_quiet = 0;
    long q_end = 0, max_q = 0;
    long peak = 0;
    int16_t in[512];
    int carry = 0;                                  /* odd byte left from the last read */
    uint8_t *inb = (uint8_t *)in;
    /* the app may start with "ALW1": then it sends A-law (half the data, for slow links);
     * "P16K": PCM16 at 16 kHz (voice broadcast / music, for the 16 kHz speaker) */
    int in_alaw = 0, in_rate = 8000;
    {
        uint8_t hdr[4]; int got = 0;
        while (got < 4) { int r = (int)recv(c, hdr + got, 4 - got, MSG_PEEK); if (r <= 0) break; got = r; if (got < 4) sleep_us(5000); }
        if (got == 4 && (!memcmp(hdr, "ALW1", 4) || !memcmp(hdr, "ALW2", 4) || !memcmp(hdr, "ALW3", 4))) {
            recv(c, hdr, 4, 0); in_alaw = 1;
            /* ALW2 / ALW3: the app cancels the echo itself; ALW3 talks (and listens) at 16 kHz */
            if (hdr[3] != '1') { g_tagged = 1; g_echo_gain = 100; }
            if (hdr[3] == '3') in_rate = 16000;
        } else if (got == 4 && !memcmp(hdr, "P16K", 4)) {
            recv(c, hdr, 4, 0); in_rate = 16000;
        }
    }
    g_app_rate = in_rate;
    /* to the speaker rate: 8 kHz in, 16 kHz out = each sample doubled (halfway + itself);
     * 16 kHz in, 8 kHz out = pairs averaged */
    int up = cf.rate > in_rate, down = in_rate > cf.rate;
    int16_t prev = 0, half = 0; int half_have = 0;
    long in_samples = 0;
    tlog("input: %s %d Hz, speaker %d Hz, mic %d Hz%s", in_alaw ? "A-law" : "PCM16", in_rate, cf.rate, g_mic_rate, g_tagged ? ", app cancels echo" : "");
    long app_idx = 0, out_idx = 0;                 /* app samples received / first app sample in out[] */
    /* steady feed also for "P16K" (voice broadcast / music): pauses between words are exact zeros
     * (Edge voices), and skipping them let the speaker queue run dry and click at every pause */
    pthread_t pl; int steady = (g_tagged || (!in_alaw && in_rate == 16000)) && cf.chunk <= 16384;
    if (steady) {
        g_jb.cf = cf; g_jb.len = 0; g_jb.idx = 0; g_jb.run = 1;
        g_jb.played = g_jb.silent = g_jb.dropped = g_jb.under = 0;
        pthread_create(&pl, NULL, player, NULL);
    }
    pthread_mutex_lock(&g_lock); g_client = c; g_mhave = 0; g_mc = 0; pthread_mutex_unlock(&g_lock);   /* mic goes back from now on */
    static int16_t dec[1024], rs[2048];
    for (;;) {
        int r = (int)recv(c, inb + carry, sizeof in - carry, 0);
        if (r <= 0) break;
        int n;
        const int16_t *src;
        if (in_alaw) {
            in_bytes += 2L * r;                         /* counted as PCM bytes (seconds stay right) */
            for (int i = 0; i < r; i++) dec[i] = alaw_dec(inb[i]);
            n = r; src = dec;
            app_idx += n;
        } else {
            in_bytes += r;
            n = (r + carry) / 2;
            carry = (r + carry) & 1;
            src = in;
            app_idx += n;
        }
        in_samples += n;
        int m = 0;
        if (up) for (int i = 0; i < n; i++) { rs[m++] = (int16_t)((prev + src[i]) / 2); rs[m++] = src[i]; prev = src[i]; }
        else if (down) for (int i = 0; i < n; i++) {
            if (half_have) { rs[m++] = (int16_t)((half + src[i]) / 2); half_have = 0; } else { half = src[i]; half_have = 1; }
        }
        else { memcpy(rs, src, n * sizeof *src); m = n; }
        if (!in_alaw && carry) inb[0] = inb[n * 2];     /* before rs/out reuse: keep the odd byte */
        for (int i = 0; i < m; i++) {
            long v = (long)rs[i] * cf.gain / 100;
            if (v > 32767) v = 32767;
            if (v < -32768) v = -32768;
            if (v > peak) peak = v; else if (-v > peak) peak = -v;
            if (cf.alaw) out[olen++] = alaw((int16_t)v);
            else { out[olen++] = (uint8_t)(v & 0xff); out[olen++] = (uint8_t)((v >> 8) & 0xff); }
        }
        if (steady) {                                /* the player thread takes it from here */
            pthread_mutex_lock(&g_jb.m);
            if (g_jb.len + olen > (int)sizeof g_jb.buf) {   /* cannot happen with max_ahead; be safe */
                int drop = g_jb.len + olen - (int)sizeof g_jb.buf;
                drop = (drop + cf.chunk - 1) / cf.chunk * cf.chunk; if (drop > g_jb.len) drop = g_jb.len;
                memmove(g_jb.buf, g_jb.buf + drop, g_jb.len - drop); g_jb.len -= drop; g_jb.idx += (cf.alaw ? drop : drop / 2) * (long)g_app_rate / cf.rate;
            }
            memcpy(g_jb.buf + g_jb.len, out, olen); g_jb.len += olen;
            pthread_mutex_unlock(&g_jb.m);
            olen = 0;
            continue;
        }
        if (!started && olen >= cf.chunk * (cf.pre + 1)) started = 1;
        int sent = 0;
        while (started && olen - sent >= cf.chunk) {
            /* the speaker plays cf.rate samples a second: keep track of where its queue ends and
             * never let it run more than max_ahead ms ahead (a slow speaker must not add delay
             * that keeps growing). Pure silence is not sent at all, so the queue drains. */
            long now = now_ms();
            if (q_end < now) q_end = now;
            int silent = 1;
            for (int i = 0; i < cf.chunk && silent; i++)
                if (cf.alaw ? (out[sent + i] != 0xd5 && out[sent + i] != 0x55) : out[sent + i] != 0) silent = 0;
            int samples = cf.alaw ? cf.chunk : cf.chunk / 2;
            if (silent) skipped_quiet++;
            else if (q_end - now > cf.max_ahead) dropped++;
            else {
                send_msg(out + sent, cf.chunk);
                {
                    unsigned k = g_play_n;
                    g_play[k % 128] = (struct played){ out_idx + (cf.alaw ? sent : sent / 2), (double)q_end, samples };
                    g_play_n = k + 1;
                }
                q_end += samples * 1000L / cf.rate;
                g_spk_end = q_end;
                msgs++;
                if (q_end - now > max_q) max_q = q_end - now;
            }
            sent += cf.chunk;
        }
        if (sent) { memmove(out, out + sent, olen - sent); olen -= sent; out_idx += cf.alaw ? sent : sent / 2; }
        if (olen > (int)sizeof out - 2048) olen = 0;   /* never: bounded by chunk * (pre + 1) */
    }
    if (steady) {
        sleep_us(cf.pre * 70000 + 100000);          /* let the last voice play */
        g_jb.run = 0; pthread_join(pl, NULL);
        msgs = g_jb.played; dropped = g_jb.dropped; skipped_quiet = g_jb.silent;
        tlog("steady feed: %lu voice chunks, %lu silent, %lu underruns, %lu dropped", g_jb.played, g_jb.silent, g_jb.under, g_jb.dropped);
    }
    pthread_mutex_lock(&g_lock); g_client = -1; g_tagged = 0; g_play_n = 0; g_app_rate = 8000; pthread_mutex_unlock(&g_lock);
    if (olen > 0 && started) { send_msg(out, olen); msgs++; }
    unlink("/tmp/talking");
    sleep_us(300000);
    (void)in_bytes;
    tlog("talker gone: %.1f s of voice, %lu messages, %lu quiet skipped, %lu dropped (ahead), max queue %ld ms, peak %ld, camera mic %.0f before, %.0f while talking",
         in_samples / (double)in_rate, msgs, skipped_quiet, dropped, max_q, peak, quiet, mic_level());
}

int main(int argc, char **argv)
{
    int port = 8556, test = 0, chunk = 1024, pre = 0, pcm = 0;
    for (int i = 1; i < argc; i++) {
        if (!strcmp(argv[i], "-p") && i + 1 < argc) port = atoi(argv[++i]);
        else if (!strcmp(argv[i], "-t")) test = 1;
        else if (!strcmp(argv[i], "-P")) pcm = 1;
        else if (!strcmp(argv[i], "-c") && i + 1 < argc) chunk = atoi(argv[++i]);
        else if (!strcmp(argv[i], "-b") && i + 1 < argc) pre = atoi(argv[++i]);
    }
    signal(SIGPIPE, SIG_IGN);
    load_libs();
    pthread_t th;
    pthread_create(&th, NULL, ev_thread, NULL);
    for (int i = 0; i < 50 && !g_ready; i++) sleep_us(20000);
    sleep_us(200000);
    send_msg("SOUND_UNBAN", 11);

    if (test) {
        g_dump = fopen("/tmp/mic.raw", "w");
        sleep_us(300000); mic_level(); sleep_us(1000000);
        double quiet = mic_level();
        struct conf tc; read_conf(&tc);
        tone(chunk, pre, pcm, tc.rate);
        double during = mic_level();
        sleep_us(500000);
        LOG("mic level: quiet %.0f, during tone %.0f", quiet, during);
        pthread_mutex_lock(&g_lock); if (g_dump) fclose(g_dump); g_dump = NULL; pthread_mutex_unlock(&g_lock);
        return 0;
    }

    int ls = socket(AF_INET, SOCK_STREAM, 0), one = 1;
    setsockopt(ls, SOL_SOCKET, SO_REUSEADDR, &one, sizeof one);
    struct sockaddr_in a = {0};
    a.sin_family = AF_INET; a.sin_port = htons(port); a.sin_addr.s_addr = htonl(INADDR_ANY);
    if (bind(ls, (struct sockaddr *)&a, sizeof a) || listen(ls, 2)) { LOG("listen %d: %s", port, strerror(errno)); return 1; }
    tlog("talkd listening on %d", port);
    for (;;) {
        int c = accept(ls, NULL, NULL);
        if (c < 0) continue;
        setsockopt(c, IPPROTO_TCP, TCP_NODELAY, &one, sizeof one);
        int sb = 4096;                               /* mic back to the phone: drop, never pile up */
        setsockopt(c, SOL_SOCKET, SO_SNDBUF, &sb, sizeof sb);
        struct timeval tv = {3, 0};                  /* a talker silent for 3 s is gone */
        setsockopt(c, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv);
        talk(c);
        close(c);
    }
}