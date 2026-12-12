/*
 * talkd: plays the 홈캠 app's voice on the camera speaker (two-way talk).
 *
 * The app connects to TCP port 8556 and sends raw audio: 16-bit little-endian PCM, 8 kHz, mono,
 * in real time. talkd hands it to fetch_av in 640-byte (40 ms) messages on /run/audio_play
 * (fetch_av queues each message and plays it with MI_AO). One talker at a time; a new
 * connection waits until the current talker stops.
 *
 * Test: talkd -t [-r rate] [-c chunk bytes] [-b prebuffer messages] plays a 2 s 440 Hz tone.
 */
#include <dlfcn.h>
#include <errno.h>
#include <math.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <pthread.h>
#include <signal.h>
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
    *(void **)&p_shbfev_rcv_create = need_sym(l_shbfev, "shbfev_rcv_create");
    *(void **)&p_shbfev_rcv_event = need_sym(l_shbfev, "shbfev_rcv_event");
    *(void **)&p_shbfev_rcv_start = need_sym(l_shbfev, "shbfev_rcv_start");
    *(void **)&p_shbfev_rcv_send_message = need_sym(l_shbfev, "shbfev_rcv_send_message");
}

static void *g_hdl;
static volatile int g_ready;
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;

static int on_data(int *user, void *buf) { (void)user; (void)buf; return 0; }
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

static void sleep_us(long us) { struct timespec t = {us / 1000000, (us % 1000000) * 1000}; nanosleep(&t, NULL); }

/* test tone: 2 s of 440 Hz, 8 kHz G.711 A-law (what the speaker plays: 1 byte per sample),
 * `chunk` bytes per message, the first `pre` messages at once, the rest in real time */
static void tone(int chunk, int pre)
{
    static uint8_t buf[8192];
    if (chunk > (int)sizeof buf) chunk = sizeof buf;
    int k = 0;
    long period = 125L * chunk;                       /* µs: 8000 bytes per second */
    int frames = (int)(2000000L / period);
    struct timespec t0; clock_gettime(CLOCK_MONOTONIC, &t0);
    for (int f = 0; f < frames; f++) {
        for (int i = 0; i < chunk; i++, k++) buf[i] = alaw((int16_t)(9000 * sin(2 * M_PI * 440 * k / 8000.0)));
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
static int read_full(int fd, uint8_t *p, int n)
{
    int got = 0;
    while (got < n) {
        int r = (int)recv(fd, p + got, n - got, 0);
        if (r <= 0) return got;
        got += r;
    }
    return got;
}

int main(int argc, char **argv)
{
    int port = 8556, test = 0, rate = 8000, chunk = CHUNK, pre = 0;
    for (int i = 1; i < argc; i++) {
        if (!strcmp(argv[i], "-p") && i + 1 < argc) port = atoi(argv[++i]);
        else if (!strcmp(argv[i], "-t")) test = 1;
        else if (!strcmp(argv[i], "-r") && i + 1 < argc) rate = atoi(argv[++i]);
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

    if (test) { (void)rate; tone(chunk, pre); sleep_us(500000); return 0; }

    int ls = socket(AF_INET, SOCK_STREAM, 0), one = 1;
    setsockopt(ls, SOL_SOCKET, SO_REUSEADDR, &one, sizeof one);
    struct sockaddr_in a = {0};
    a.sin_family = AF_INET; a.sin_port = htons(port); a.sin_addr.s_addr = htonl(INADDR_ANY);
    if (bind(ls, (struct sockaddr *)&a, sizeof a) || listen(ls, 2)) { LOG("listen %d: %s", port, strerror(errno)); return 1; }
    LOG("listening on %d", port);
    for (;;) {
        int c = accept(ls, NULL, NULL);
        if (c < 0) continue;
        setsockopt(c, IPPROTO_TCP, TCP_NODELAY, &one, sizeof one);
        struct timeval tv = {5, 0};                  /* a silent talker for 5 s is gone */
        setsockopt(c, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv);
        LOG("talker connected");
        FILE *f = fopen("/tmp/talking", "w"); if (f) fclose(f);
        send_msg("SOUND_UNBAN", 11);
        uint8_t buf[CHUNK];
        unsigned long n = 0;
        for (;;) {
            int r = read_full(c, buf, CHUNK);
            if (r < CHUNK) break;
            send_msg(buf, CHUNK);
            n++;
        }
        close(c);
        unlink("/tmp/talking");
        LOG("talker gone after %lu chunks (%.1f s)", n, n * 0.04);
    }
}
