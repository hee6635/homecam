/*
 * camrtsp - low-latency RTSP server for the Xiaomi MJSXJ02CM (SigmaStar MSC313E).
 *
 * Replaces the framegrabber -> FIFO -> rtspserver(LIVE555) chain with one process:
 *   fetch_av --(shbf shared buffer)--> camrtsp --(RTP, H.265)--> client
 *
 * - Frames are packetized and sent the moment fetch_av hands them over
 *   (no byte-stream parsing, no FIFO, no fixed-fps timestamps).
 * - RTP timestamps come from the real arrival time.
 * - A new viewer asks fetch_av for an IDR (REQ_IDR) so the picture appears at once.
 * - Slow TCP viewers drop whole frames up to the next IDR instead of building lag.
 *
 * Camera libraries (libev, libshbf, libshbfev) are loaded with dlopen at run time.
 * Audio: the microphone (G.711 A-law) is offered as a second track: PCMA/8000 (PT 8), or
 * PCMA/16000 (PT 97) when the patched libboardav runs the mic at 16 kHz (camera/ao16.md).
 * The rate is measured from the frames themselves (g_arate), so either library works.
 * Usage: camrtsp [-p port] [-v] [-n]  (-n: no audio)   URLs: rtsp://cam:port/mainstream, /substream
 */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

#define MAX_CLIENTS 8
#define RTP_MAX_PAYLOAD 1400
#define OBUF_MAX (384 * 1024)   /* per-client TCP backlog before frames are dropped */
#define RBUF_SIZE 4096
#define HDR_SIZE 0x20           /* shbf frame header in front of the H.265 data */

static int g_verbose = 0;
static int g_audio = 1;      /* offer the microphone track (-n disables) */
static volatile int g_arate = 8000;   /* microphone sample rate, measured in on_audio */
#define LOG(...) do { fprintf(stderr, __VA_ARGS__); fputc('\n', stderr); } while (0)
#define DBG(...) do { if (g_verbose) LOG(__VA_ARGS__); } while (0)

/* ---- camera libraries (dlopen) ---- */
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

/* presentation clock in µs: arrival-anchored, advanced by the encoder's capture-time steps */
struct capclock { uint32_t last_cap; int have; uint64_t ts_us; };

/* ---- streams ---- */
struct stream {
    const char *shbf_path;
    void *hdl;
    int id;
    uint8_t vps[128], sps[256], pps[128];
    int vps_len, sps_len, pps_len;
    time_t last_idr_req;
    int last_frame_no;
    unsigned long frames;
    time_t last_frame_time;
    struct capclock clock;
};
static struct stream g_streams[2] = {
    {.shbf_path = "/run/video_mainstream", .id = 0, .last_frame_no = -1},
    {.shbf_path = "/run/video_substream", .id = 1, .last_frame_no = -1},
};

/* ---- clients ---- */
#define TRACK_VIDEO 0
#define TRACK_AUDIO 1
struct track {
    int setup;
    int ch;                      /* interleaved RTP channel (RTCP = ch+1) */
    struct sockaddr_in udp_rtp, udp_rtcp;
    uint16_t seq;
    uint32_t ssrc, ts_off;
    uint32_t pkts, octets;
    time_t last_rtcp;
};
struct client {
    int used, dead, closing;
    int fd;
    int stream;
    int playing;
    int tcp;
    struct track tr[2];          /* video (H.265, PT 96) and audio (PCMA, PT 8) */
    int udp_fd;                  /* UDP mode: one socket for all tracks */
    int udp_port;                /* our local port */
    int wait_idr;
    int ffmpeg;                  /* User-Agent Lavf = Home Assistant (ffmpeg/PyAV) */
    int tl;                      /* User-Agent HomeCamTL = the HA timelapse add-on: allowed while asleep,
                                    not a viewer (does not wake the camera or keep it awake) */
    time_t last_seen;
    char session[20];
    char rbuf[RBUF_SIZE];
    int rlen;
    uint8_t *obuf;
    int olen;
};
static struct client g_clients[MAX_CLIENTS];
static time_t g_block_until;          /* refuse ffmpeg (Home Assistant) clients until then */
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static int g_port = 8555;

static uint64_t now_us(void)
{
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (uint64_t)t.tv_sec * 1000000ull + (uint64_t)t.tv_nsec / 1000ull;
}

static uint32_t rnd32(void)
{
    uint32_t v = 0;
    int fd = open("/dev/urandom", O_RDONLY);
    if (fd >= 0) { if (read(fd, &v, sizeof v) != sizeof v) v = 0; close(fd); }
    if (!v) v = (uint32_t)now_us() * 2654435761u;
    return v;
}

/* append to the client's ordered output queue (RTSP replies and interleaved RTP share it) */
static int queue_bytes(struct client *c, const void *d, int n)
{
    if (c->olen + n > OBUF_MAX) return -1;
    memcpy(c->obuf + c->olen, d, n);
    c->olen += n;
    return 0;
}

static void flush_client(struct client *c)
{
    int off = 0;
    while (off < c->olen) {
        ssize_t w = send(c->fd, c->obuf + off, c->olen - off, MSG_DONTWAIT | MSG_NOSIGNAL);
        if (w > 0) { off += (int)w; continue; }
        if (w < 0 && (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR)) break;
        c->dead = 1;
        break;
    }
    if (off > 0) {
        memmove(c->obuf, c->obuf + off, c->olen - off);
        c->olen -= off;
    }
    if (c->closing && c->olen == 0) c->dead = 1;
}

static void request_idr(struct stream *s)
{
    time_t t = time(NULL);
    if (!s->hdl || t == s->last_idr_req) return;   /* at most once per second */
    s->last_idr_req = t;
    p_shbfev_rcv_send_message(s->hdl, "REQ_IDR", 7);
    DBG("REQ_IDR stream %d", s->id);
}

/* ---- RTP / RTCP ---- */
static int send_packet(struct client *c, int ti, int rtcp, const uint8_t *pkt, int len)
{
    struct track *t = &c->tr[ti];
    if (c->tcp) {
        uint8_t h[4] = {'$', (uint8_t)(t->ch + rtcp), (uint8_t)(len >> 8), (uint8_t)len};
        if (c->olen + 4 + len > OBUF_MAX) return -1;
        queue_bytes(c, h, 4);
        queue_bytes(c, pkt, len);
        return 0;
    }
    const struct sockaddr_in *to = rtcp ? &t->udp_rtcp : &t->udp_rtp;
    sendto(c->udp_fd, pkt, len, MSG_DONTWAIT, (const struct sockaddr *)to, sizeof *to);
    return 0;
}

static int rtp_out(struct client *c, int ti, int pt, const uint8_t *ph, int phlen, const uint8_t *pl,
                   int pllen, uint32_t ts, int marker)
{
    struct track *tr = &c->tr[ti];
    uint8_t pkt[12 + 3 + RTP_MAX_PAYLOAD];
    uint32_t t = ts + tr->ts_off;
    pkt[0] = 0x80;
    pkt[1] = (uint8_t)(pt | (marker ? 0x80 : 0));
    pkt[2] = (uint8_t)(tr->seq >> 8); pkt[3] = (uint8_t)tr->seq;
    pkt[4] = (uint8_t)(t >> 24); pkt[5] = (uint8_t)(t >> 16); pkt[6] = (uint8_t)(t >> 8); pkt[7] = (uint8_t)t;
    pkt[8] = (uint8_t)(tr->ssrc >> 24); pkt[9] = (uint8_t)(tr->ssrc >> 16); pkt[10] = (uint8_t)(tr->ssrc >> 8); pkt[11] = (uint8_t)tr->ssrc;
    if (phlen) memcpy(pkt + 12, ph, phlen);
    memcpy(pkt + 12 + phlen, pl, pllen);
    if (send_packet(c, ti, 0, pkt, 12 + phlen + pllen) < 0) return -1;
    tr->seq++;
    tr->pkts++;
    tr->octets += phlen + pllen;
    return 0;
}

/* one H.265 NAL unit (no start code) -> single packet or FU fragments (RFC 7798) */
static int send_nal(struct client *c, const uint8_t *nal, int len, uint32_t ts, int last)
{
    if (len < 3) return 0;
    if (len <= RTP_MAX_PAYLOAD) return rtp_out(c, TRACK_VIDEO, 96, NULL, 0, nal, len, ts, last);
    uint8_t type = (nal[0] >> 1) & 0x3f;
    uint8_t fu[3] = {(uint8_t)((nal[0] & 0x81) | (49 << 1)), nal[1], 0};
    const uint8_t *p = nal + 2;
    int left = len - 2, first = 1;
    while (left > 0) {
        int n = left > RTP_MAX_PAYLOAD ? RTP_MAX_PAYLOAD : left;
        int end = (n == left);
        fu[2] = (uint8_t)((first ? 0x80 : 0) | (end ? 0x40 : 0) | type);
        if (rtp_out(c, TRACK_VIDEO, 96, fu, 3, p, n, ts, last && end) < 0) return -1;
        p += n; left -= n; first = 0;
    }
    return 0;
}

/* RTP clock for a track from the monotonic clock: 90 kHz video, the mic rate for audio */
static uint32_t rtp_clock(int ti, uint64_t us)
{
    return ti == TRACK_VIDEO ? (uint32_t)(us * 9 / 100) : (uint32_t)(us * (uint64_t)g_arate / 1000000);
}

static void send_rtcp_sr(struct client *c, int ti)
{
    struct track *t = &c->tr[ti];
    struct timespec rt;
    clock_gettime(CLOCK_REALTIME, &rt);
    uint32_t ntp_hi = (uint32_t)rt.tv_sec + 2208988800u;
    uint32_t ntp_lo = (uint32_t)(((uint64_t)rt.tv_nsec << 32) / 1000000000ull);
    uint32_t rtp_ts = rtp_clock(ti, now_us()) + t->ts_off;
    uint32_t v[6] = {t->ssrc, ntp_hi, ntp_lo, rtp_ts, t->pkts, t->octets};
    uint8_t pkt[28] = {0x80, 200, 0, 6};
    for (int i = 0; i < 6; i++) {
        pkt[4 + i * 4] = (uint8_t)(v[i] >> 24); pkt[5 + i * 4] = (uint8_t)(v[i] >> 16);
        pkt[6 + i * 4] = (uint8_t)(v[i] >> 8);  pkt[7 + i * 4] = (uint8_t)v[i];
    }
    send_packet(c, ti, 1, pkt, sizeof pkt);
}

static void maybe_rtcp(struct client *c, int ti)
{
    time_t now = time(NULL);
    if (now - c->tr[ti].last_rtcp >= 2) { c->tr[ti].last_rtcp = now; send_rtcp_sr(c, ti); }
}

static uint64_t capclock_step(struct capclock *k, uint32_t cap_us)
{
    uint64_t arrival = now_us();
    uint32_t step = cap_us - k->last_cap;
    if (!k->have || step == 0 || step > 2000000u) {
        k->ts_us = arrival;
    } else {
        k->ts_us += step;
        if (k->ts_us > arrival + 500000 || k->ts_us + 500000 < arrival) k->ts_us = arrival;  /* drift guard */
    }
    k->last_cap = cap_us;
    k->have = 1;
    return k->ts_us;
}

/* ---- H.265 helpers ---- */
#define MAX_NALS 32
struct nalref { const uint8_t *p; int len; int type; };

static int split_nals(const uint8_t *d, int n, struct nalref *out)
{
    int count = 0, i = 0, start = -1;
    while (i + 3 <= n) {
        if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) {
            if (start >= 0 && count < MAX_NALS) {
                int end = i;
                while (end > start && d[end - 1] == 0) end--;
                out[count].p = d + start; out[count].len = end - start; count++;
            }
            i += 3; start = i;
            continue;
        }
        i++;
    }
    if (start >= 0 && start < n && count < MAX_NALS) {
        out[count].p = d + start; out[count].len = n - start; count++;
    }
    for (int k = 0; k < count; k++) out[k].type = out[k].len ? (out[k].p[0] >> 1) & 0x3f : -1;
    return count;
}

static void remember_param(uint8_t *dst, int cap, int *dlen, const struct nalref *n)
{
    if (n->len > 0 && n->len <= cap) { memcpy(dst, n->p, n->len); *dlen = n->len; }
}

static void send_frame(struct client *c, struct stream *s, const struct nalref *nals, int count,
                       int key, int has_params, uint32_t ts)
{
    if (c->wait_idr) {
        if (!key) return;
        c->wait_idr = 0;
        DBG("client %d starts at IDR", (int)(c - g_clients));
    }
    if (c->tcp) {   /* not enough room for this frame: drop to the next IDR instead of lagging */
        int est = 0;
        for (int i = 0; i < count; i++) est += nals[i].len + (nals[i].len / RTP_MAX_PAYLOAD + 1) * 20;
        if (key && !has_params) est += s->vps_len + s->sps_len + s->pps_len + 60;
        if (c->olen + est > OBUF_MAX) {
            c->wait_idr = 1;
            request_idr(s);
            DBG("client %d backlog %d, dropping to next IDR", (int)(c - g_clients), c->olen);
            return;
        }
    }
    if (key && !has_params && s->vps_len && s->sps_len && s->pps_len) {
        send_nal(c, s->vps, s->vps_len, ts, 0);
        send_nal(c, s->sps, s->sps_len, ts, 0);
        send_nal(c, s->pps, s->pps_len, ts, 0);
    }
    for (int i = 0; i < count; i++) {
        if (send_nal(c, nals[i].p, nals[i].len, ts, i == count - 1) < 0) {
            c->wait_idr = 1;
            request_idr(s);
            return;
        }
    }
    maybe_rtcp(c, TRACK_VIDEO);
}

/* ---- SD card recording (separate writer thread) ---- */
#include "recorder.c"

/* ---- motion level / events (own thread) ---- */
#include "motion.c"

/* ---- shbf callbacks (run on the libev thread) ---- */
static int on_video(int *user, void *buf)
{
    if (!buf) return -1;
    struct stream *s = &g_streams[*user ? 1 : 0];
    int size = p_shbf_get_size(buf);
    if (size <= HDR_SIZE) { p_shbf_free(buf); return 0; }
    const uint8_t *base = buf;
    const uint8_t *data = base + HDR_SIZE;
    int len = size - HDR_SIZE;
    int frame_no, key_flag;
    uint32_t cap_us;
    memcpy(&frame_no, base + 4, 4);
    memcpy(&cap_us, base + 8, 4);        /* encoder capture time in microseconds (wraps) */
    memcpy(&key_flag, base + 0x14, 4);
    uint64_t us = capclock_step(&s->clock, cap_us);
    uint32_t ts = rtp_clock(TRACK_VIDEO, us);

    if (g_verbose && s->frames < 8) {
        const uint32_t *w = (const uint32_t *)base;
        LOG("stream %d frame %d len %d hdr %08x %08x %08x %08x %08x %08x %08x %08x", s->id, frame_no, len,
            w[0], w[1], w[2], w[3], w[4], w[5], w[6], w[7]);
    }
    if (s->last_frame_no != -1 && frame_no - s->last_frame_no != 1)
        DBG("stream %d frame gap %d -> %d", s->id, s->last_frame_no, frame_no);
    s->last_frame_no = frame_no;
    s->frames++;
    s->last_frame_time = time(NULL);

    struct nalref nals[MAX_NALS];
    int count = split_nals(data, len, nals);
    int key = (key_flag == 1), has_params = 0;
    for (int i = 0; i < count; i++) {
        switch (nals[i].type) {
        case 32: remember_param(s->vps, sizeof s->vps, &s->vps_len, &nals[i]); has_params = 1; break;
        case 33: remember_param(s->sps, sizeof s->sps, &s->sps_len, &nals[i]); break;
        case 34: remember_param(s->pps, sizeof s->pps, &s->pps_len, &nals[i]); break;
        case 19: case 20: case 21: key = 1; break;
        }
    }

    pthread_mutex_lock(&g_lock);
    for (int i = 0; i < MAX_CLIENTS; i++) {
        struct client *c = &g_clients[i];
        if (!c->used || c->dead || !c->playing || c->stream != s->id || !c->tr[TRACK_VIDEO].setup) continue;
        send_frame(c, s, nals, count, key, has_params, ts);
        if (c->tcp) flush_client(c);
    }
    pthread_mutex_unlock(&g_lock);

    if (s->id == 0) {
        rec_video(s, data, len, key, has_params, us);   /* record the mainstream */
        motion_frame(len, key);
    }
    p_shbf_free(buf);
    return 0;
}

/* microphone: G.711 A-law mono, 320-byte frames (40 ms at 8 kHz, 20 ms at 16 kHz), capture
 * time (µs) at +0x10. The rate follows the frames: bytes per second of capture time over 2 s
 * windows (frames come in bunches), snapped to 8000 or 16000 once two windows in a row agree
 * (fetch_av may restart with the other library). */
static unsigned long g_audio_frames;
static struct capclock g_audio_clock;
static void measure_arate(int len, uint32_t cap_us)
{
    static uint32_t t0; static long bytes; static int have, agree;
    if (!have) { t0 = cap_us; bytes = 0; have = 1; return; }
    bytes += len;
    uint32_t dt = cap_us - t0;
    if (dt > 10000000) { t0 = cap_us; bytes = 0; agree = 0; return; }   /* a gap or a restart */
    if (dt < 2000000) return;
    int cand = (uint64_t)bytes * 1000000 / dt > 12000 ? 16000 : 8000;
    t0 = cap_us; bytes = 0;
    if (cand == g_arate) { agree = 0; return; }
    if (++agree >= 2) { LOG("microphone rate %d -> %d Hz", g_arate, cand); g_arate = cand; agree = 0; }
}
static int on_audio(int *user, void *buf)
{
    (void)user;
    if (!buf) return -1;
    int size = p_shbf_get_size(buf);
    if (size <= HDR_SIZE || size - HDR_SIZE > RTP_MAX_PAYLOAD) { p_shbf_free(buf); return 0; }
    const uint8_t *data = (const uint8_t *)buf + HDR_SIZE;
    int len = size - HDR_SIZE;
    uint32_t cap_us;
    memcpy(&cap_us, (const uint8_t *)buf + 0x10, 4);
    measure_arate(len, cap_us);
    uint64_t us = capclock_step(&g_audio_clock, cap_us);
    uint32_t ts = rtp_clock(TRACK_AUDIO, us);
    g_audio_frames++;
    rec_audio(data, len, us);

    pthread_mutex_lock(&g_lock);
    for (int i = 0; i < MAX_CLIENTS; i++) {
        struct client *c = &g_clients[i];
        if (!c->used || c->dead || !c->playing || !c->tr[TRACK_AUDIO].setup) continue;
        if (c->tcp && c->olen + len + 32 > OBUF_MAX) continue;   /* backlogged: skip, never lag */
        rtp_out(c, TRACK_AUDIO, g_arate == 16000 ? 97 : 8, NULL, 0, data, len, ts, 0);
        maybe_rtcp(c, TRACK_AUDIO);
        if (c->tcp) flush_client(c);
    }
    pthread_mutex_unlock(&g_lock);

    p_shbf_free(buf);
    return 0;
}

static void on_closed(int *user) { LOG("shbf receiver %d closed", user ? *user : -1); }
static void on_start(int *user) { LOG("shbf stream %d started", user ? *user : -1); }

static void *ev_thread(void *arg)
{
    (void)arg;
    static int ids[2] = {0, 1};
    p_shbf_rcv_global_init();
    void *loop = p_ev_default_loop(0);
    for (int i = 0; i < 2; i++) {
        struct stream *s = &g_streams[i];
        s->hdl = p_shbfev_rcv_create(loop, s->shbf_path);
        if (!s->hdl) { LOG("shbfev_rcv_create(%s) failed", s->shbf_path); exit(3); }
        p_shbfev_rcv_event(s->hdl, 2, (void *)on_video, &ids[i]);
        p_shbfev_rcv_event(s->hdl, 1, (void *)on_closed, &ids[i]);
        p_shbfev_rcv_event(s->hdl, 0, (void *)on_start, &ids[i]);
        p_shbfev_rcv_start(s->hdl);
    }
    static int audio_id = 100;
    void *ah = p_shbfev_rcv_create(loop, "/run/audio_in");
    if (ah) {
        p_shbfev_rcv_event(ah, 2, (void *)on_audio, &audio_id);
        p_shbfev_rcv_event(ah, 1, (void *)on_closed, &audio_id);
        p_shbfev_rcv_event(ah, 0, (void *)on_start, &audio_id);
        p_shbfev_rcv_start(ah);
    }
    p_ev_run(loop, 0);
    LOG("event loop ended");
    exit(4);
    return NULL;
}

/* ---- RTSP ---- */
static void b64(const uint8_t *in, int n, char *out)
{
    static const char t[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    int o = 0;
    for (int i = 0; i < n; i += 3) {
        uint32_t v = (uint32_t)in[i] << 16 | (i + 1 < n ? in[i + 1] << 8 : 0) | (i + 2 < n ? in[i + 2] : 0);
        out[o++] = t[(v >> 18) & 63];
        out[o++] = t[(v >> 12) & 63];
        out[o++] = i + 1 < n ? t[(v >> 6) & 63] : '=';
        out[o++] = i + 2 < n ? t[v & 63] : '=';
    }
    out[o] = 0;
}

static int header_value(const char *req, const char *name, char *out, int cap)
{
    int nl = (int)strlen(name);
    for (const char *p = req; *p; ) {
        const char *eol = strstr(p, "\r\n");
        if (!eol) break;
        if (eol - p > nl && strncasecmp(p, name, nl) == 0 && p[nl] == ':') {
            const char *v = p + nl + 1;
            while (*v == ' ') v++;
            int n = (int)(eol - v);
            if (n >= cap) n = cap - 1;
            memcpy(out, v, n); out[n] = 0;
            return 1;
        }
        p = eol + 2;
    }
    out[0] = 0;
    return 0;
}

static void reply(struct client *c, const char *cseq, const char *status, const char *extra,
                  const char *body)
{
    char head[1024];
    int blen = body ? (int)strlen(body) : 0;
    int n = snprintf(head, sizeof head, "RTSP/1.0 %s\r\nCSeq: %s\r\nServer: camrtsp\r\n%s", status, cseq,
                     extra ? extra : "");
    if (body) n += snprintf(head + n, sizeof head - n, "Content-Length: %d\r\n", blen);
    n += snprintf(head + n, sizeof head - n, "\r\n");
    queue_bytes(c, head, n);
    if (body) queue_bytes(c, body, blen);
}

static int url_stream(const char *url) { return strstr(url, "sub") ? 1 : 0; }

static void handle_request(struct client *c, char *req)
{
    char method[32] = "", url[512] = "", cseq[32], tmp[512], extra[512];
    sscanf(req, "%31s %511s", method, url);
    header_value(req, "CSeq", cseq, sizeof cseq);
    c->last_seen = time(NULL);
    if (header_value(req, "User-Agent", tmp, sizeof tmp)) {
        if (!strncmp(tmp, "Lavf", 4)) c->ffmpeg = 1;
        else if (!strncmp(tmp, "HomeCamTL", 9)) c->tl = 1;
    }
    if (c->ffmpeg && (time(NULL) < g_block_until || g_cam_sleep)) {          /* HA recording was stopped from the app */
        reply(c, cseq, "503 Service Unavailable", NULL, NULL);
        c->closing = 1;
        return;
    }
    DBG("client %d: %s %s", (int)(c - g_clients), method, url);

    if (!strcmp(method, "OPTIONS")) {
        reply(c, cseq, "200 OK", "Public: OPTIONS, DESCRIBE, SETUP, PLAY, PAUSE, TEARDOWN, GET_PARAMETER\r\n", NULL);
    } else if (!strcmp(method, "DESCRIBE")) {
        struct stream *s = &g_streams[url_stream(url)];
        char sdp[2048], fmtp[1200] = "";
        struct sockaddr_in me; socklen_t ml = sizeof me;
        getsockname(c->fd, (struct sockaddr *)&me, &ml);
        /* g_lock is already held by the main loop here */
        if (s->vps_len && s->sps_len && s->pps_len) {
            char v[200], sp[360], pp[200];
            b64(s->vps, s->vps_len, v); b64(s->sps, s->sps_len, sp); b64(s->pps, s->pps_len, pp);
            snprintf(fmtp, sizeof fmtp, "a=fmtp:96 sprop-vps=%s;sprop-sps=%s;sprop-pps=%s\r\n", v, sp, pp);
        }
        snprintf(sdp, sizeof sdp,
                 "v=0\r\no=- %u 1 IN IP4 %s\r\ns=camrtsp\r\nc=IN IP4 0.0.0.0\r\nt=0 0\r\n"
                 "a=control:*\r\na=range:npt=0-\r\nm=video 0 RTP/AVP 96\r\na=rtpmap:96 H265/90000\r\n%s"
                 "a=control:track1\r\n%s",
                 rnd32() & 0xffff, inet_ntoa(me.sin_addr), fmtp,
                 !g_audio ? "" : g_arate == 16000
                     ? "m=audio 0 RTP/AVP 97\r\na=rtpmap:97 PCMA/16000/1\r\na=ptime:20\r\na=control:track2\r\n"
                     : "m=audio 0 RTP/AVP 8\r\na=rtpmap:8 PCMA/8000/1\r\na=ptime:40\r\na=control:track2\r\n");
        snprintf(extra, sizeof extra, "Content-Base: %s/\r\nContent-Type: application/sdp\r\n", url);
        reply(c, cseq, "200 OK", extra, sdp);
    } else if (!strcmp(method, "SETUP")) {
        header_value(req, "Transport", tmp, sizeof tmp);
        int ti = strstr(url, "track2") ? TRACK_AUDIO : TRACK_VIDEO;
        if (ti == TRACK_AUDIO && !g_audio) { reply(c, cseq, "404 Not Found", NULL, NULL); return; }
        struct track *tr = &c->tr[ti];
        if (ti == TRACK_VIDEO) c->stream = url_stream(url);
        if (!c->session[0]) snprintf(c->session, sizeof c->session, "%08X", rnd32());
        if (strstr(tmp, "RTP/AVP/TCP")) {
            int a = ti * 2, b = a + 1;
            const char *il = strstr(tmp, "interleaved=");
            if (il) sscanf(il, "interleaved=%d-%d", &a, &b);
            c->tcp = 1; tr->ch = a; tr->setup = 1;
            snprintf(extra, sizeof extra, "Transport: RTP/AVP/TCP;unicast;interleaved=%d-%d\r\nSession: %s;timeout=60\r\n",
                     a, a + 1, c->session);
        } else {
            int a = 0, b = 0;
            const char *cp = strstr(tmp, "client_port=");
            if (!cp || sscanf(cp, "client_port=%d-%d", &a, &b) < 1) {
                reply(c, cseq, "461 Unsupported Transport", NULL, NULL);
                return;
            }
            if (!b) b = a + 1;
            struct sockaddr_in peer; socklen_t pl = sizeof peer;
            getpeername(c->fd, (struct sockaddr *)&peer, &pl);
            if (c->udp_fd < 0) {
                c->udp_fd = socket(AF_INET, SOCK_DGRAM, 0);
                struct sockaddr_in me = {.sin_family = AF_INET};
                bind(c->udp_fd, (struct sockaddr *)&me, sizeof me);
                socklen_t ml = sizeof me;
                getsockname(c->udp_fd, (struct sockaddr *)&me, &ml);
                c->udp_port = ntohs(me.sin_port);
            }
            tr->udp_rtp = peer;  tr->udp_rtp.sin_port = htons((uint16_t)a);
            tr->udp_rtcp = peer; tr->udp_rtcp.sin_port = htons((uint16_t)b);
            tr->setup = 1;
            c->tcp = 0;
            snprintf(extra, sizeof extra,
                     "Transport: RTP/AVP;unicast;client_port=%d-%d;server_port=%d-%d\r\nSession: %s;timeout=60\r\n",
                     a, b, c->udp_port, c->udp_port, c->session);
        }
        reply(c, cseq, "200 OK", extra, NULL);
    } else if (!strcmp(method, "PLAY")) {
        snprintf(extra, sizeof extra, "Session: %s\r\nRange: npt=0.000-\r\n", c->session);
        reply(c, cseq, "200 OK", extra, NULL);
        c->playing = 1;
        c->wait_idr = 1;
        request_idr(&g_streams[c->stream]);
    } else if (!strcmp(method, "PAUSE")) {
        c->playing = 0;
        snprintf(extra, sizeof extra, "Session: %s\r\n", c->session);
        reply(c, cseq, "200 OK", extra, NULL);
    } else if (!strcmp(method, "TEARDOWN")) {
        c->playing = 0;
        snprintf(extra, sizeof extra, "Session: %s\r\n", c->session);
        reply(c, cseq, "200 OK", extra, NULL);
        c->closing = 1;
    } else if (!strcmp(method, "GET_PARAMETER") || !strcmp(method, "SET_PARAMETER")) {
        snprintf(extra, sizeof extra, "Session: %s\r\n", c->session);
        reply(c, cseq, "200 OK", extra, NULL);
    } else {
        reply(c, cseq, "501 Not Implemented", NULL, NULL);
    }
}

/* parse as many complete requests (or interleaved RTCP blocks) as rbuf holds */
static void process_input(struct client *c)
{
    for (;;) {
        if (c->rlen >= 1 && c->rbuf[0] == '$') {
            if (c->rlen < 4) return;
            int n = 4 + (((uint8_t)c->rbuf[2] << 8) | (uint8_t)c->rbuf[3]);
            if (c->rlen < n) return;
            memmove(c->rbuf, c->rbuf + n, c->rlen - n);
            c->rlen -= n;
            c->last_seen = time(NULL);
            continue;
        }
        c->rbuf[c->rlen] = 0;
        char *end = strstr(c->rbuf, "\r\n\r\n");
        if (!end) {
            if (c->rlen >= RBUF_SIZE - 1) c->dead = 1;
            return;
        }
        int hlen = (int)(end - c->rbuf) + 4;
        char cl[16];
        end[2] = 0;
        int body = header_value(c->rbuf, "Content-Length", cl, sizeof cl) ? atoi(cl) : 0;
        end[2] = '\r';
        if (body < 0 || hlen + body > RBUF_SIZE - 1) { c->dead = 1; return; }
        if (c->rlen < hlen + body) return;
        char save = c->rbuf[hlen];
        c->rbuf[hlen] = 0;
        handle_request(c, c->rbuf);
        c->rbuf[hlen] = save;
        memmove(c->rbuf, c->rbuf + hlen + body, c->rlen - hlen - body);
        c->rlen -= hlen + body;
    }
}

static void free_client(struct client *c)
{
    close(c->fd);
    if (c->udp_fd >= 0) close(c->udp_fd);
    free(c->obuf);
    DBG("client %d closed", (int)(c - g_clients));
    memset(c, 0, sizeof *c);
}

int main(int argc, char **argv)
{
    int opt;
    while ((opt = getopt(argc, argv, "p:vn")) != -1) {
        if (opt == 'n') { g_audio = 0; continue; }
        if (opt == 'p') g_port = atoi(optarg);
        else if (opt == 'v') g_verbose = 1;
        else { fprintf(stderr, "usage: %s [-p port] [-v] [-n]\n", argv[0]); return 1; }
    }
    signal(SIGPIPE, SIG_IGN);
    load_libs();
    rec_start();
    motion_start();

    int ls = socket(AF_INET, SOCK_STREAM, 0);
    int one = 1;
    setsockopt(ls, SOL_SOCKET, SO_REUSEADDR, &one, sizeof one);
    struct sockaddr_in addr;
    memset(&addr, 0, sizeof addr);
    addr.sin_family = AF_INET;
    addr.sin_port = htons((uint16_t)g_port);
    if (bind(ls, (struct sockaddr *)&addr, sizeof addr) < 0 || listen(ls, 8) < 0) {
        LOG("cannot listen on port %d: %s", g_port, strerror(errno));
        return 1;
    }

    pthread_t th;
    if (pthread_create(&th, NULL, ev_thread, NULL) != 0) { LOG("pthread_create failed"); return 1; }
    LOG("camrtsp listening on %d", g_port);
    time_t started = time(NULL);

    for (;;) {
        struct pollfd pfd[MAX_CLIENTS + 1];
        int map[MAX_CLIENTS + 1], n = 0;
        pfd[n].fd = ls; pfd[n].events = POLLIN; map[n++] = -1;

        pthread_mutex_lock(&g_lock);
        for (int i = 0; i < MAX_CLIENTS; i++) {
            struct client *c = &g_clients[i];
            if (!c->used) continue;
            pfd[n].fd = c->fd;
            pfd[n].events = POLLIN | (c->olen ? POLLOUT : 0);
            map[n++] = i;
        }
        pthread_mutex_unlock(&g_lock);

        poll(pfd, n, 250);
        time_t now = time(NULL);

        pthread_mutex_lock(&g_lock);
        for (int k = 1; k < n; k++) {
            struct client *c = &g_clients[map[k]];
            if (pfd[k].revents & (POLLERR | POLLHUP | POLLNVAL)) c->dead = 1;
            if (!c->dead && (pfd[k].revents & POLLIN)) {
                ssize_t r = recv(c->fd, c->rbuf + c->rlen, RBUF_SIZE - 1 - c->rlen, MSG_DONTWAIT);
                if (r > 0) { c->rlen += (int)r; process_input(c); }
                else if (r == 0 || (errno != EAGAIN && errno != EINTR)) c->dead = 1;
            }
            if (!c->dead && c->olen) flush_client(c);
            if (!c->dead && !c->tcp && c->playing && now - c->last_seen > 65) c->dead = 1;  /* UDP keepalive */
            if (c->dead) free_client(c);
        }
        if (pfd[0].revents & POLLIN) {
            int fd = accept(ls, NULL, NULL);
            if (fd >= 0) {
                int slot = -1;
                for (int i = 0; i < MAX_CLIENTS; i++) if (!g_clients[i].used) { slot = i; break; }
                uint8_t *ob = slot >= 0 ? malloc(OBUF_MAX) : NULL;
                if (!ob) {
                    close(fd);
                } else {
                    struct client *c = &g_clients[slot];
                    memset(c, 0, sizeof *c);
                    c->used = 1; c->fd = fd; c->udp_fd = -1; c->obuf = ob;
                    for (int t = 0; t < 2; t++) {
                        c->tr[t].ssrc = rnd32(); c->tr[t].ts_off = rnd32(); c->tr[t].seq = (uint16_t)rnd32();
                    }
                    c->last_seen = now;
                    setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof one);
                    int sndbuf = 128 * 1024;
                    setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &sndbuf, sizeof sndbuf);
                    DBG("client %d connected", slot);
                }
            }
        }
        {   /* Home Assistant pulling the stream? (red icon in "ha" recording mode) */
            /* rec.cgi?stop=N writes /tmp/rec_block = epoch until which ffmpeg clients are refused:
               dropping HA alone is not enough, its stream worker reconnects ~10 s later */
            int kick = 0;
            static time_t last_block_check;
            if (now != last_block_check) {
                last_block_check = now;
                FILE *bf = fopen("/tmp/rec_block", "r");
                if (bf) {
                    long until = 0;
                    if (fscanf(bf, "%ld", &until) == 1) g_block_until = until;
                    fclose(bf);
                    unlink("/tmp/rec_block");
                    kick = 1;
                }
                g_cam_sleep = access("/tmp/cam_sleep", F_OK) == 0;
            }
            /* sleep mode (camctl.sh sleep creates /tmp/cam_sleep): Home Assistant is kept off too */
            static int was_asleep;
            int asleep = g_cam_sleep;
            if (asleep && !was_asleep) kick = 1;
            was_asleep = asleep;
            int ha = 0, viewers = 0;
            for (int i = 0; i < MAX_CLIENTS && kick; i++)
                if (g_clients[i].used && g_clients[i].ffmpeg) { g_clients[i].dead = 1; LOG("rec: stop, dropping ffmpeg client %d", i); }
            for (int i = 0; i < MAX_CLIENTS; i++) {
                if (!g_clients[i].used || g_clients[i].dead || !g_clients[i].playing) continue;
                if (g_clients[i].ffmpeg) ha = 1; else if (!g_clients[i].tl) viewers++;
            }
            g_ha_streaming = ha;
            /* people watching (the app, VLC; not Home Assistant), for camidle.sh */
            static int last_viewers = -1;
            static time_t last_viewers_write;
            if (viewers != last_viewers || now - last_viewers_write >= 5) {
                FILE *vf = fopen("/tmp/viewers.tmp", "w");
                if (vf) { fprintf(vf, "%d\n", viewers); fclose(vf); rename("/tmp/viewers.tmp", "/tmp/viewers"); }
                last_viewers = viewers;
                last_viewers_write = now;
            }
        }
        /* fetch_av gone (restarted / crashed)? exit so the watchdog restarts us */
        int stale = 1;
        for (int i = 0; i < 2; i++)
            if (now - (g_streams[i].last_frame_time ? g_streams[i].last_frame_time : started) < 30) stale = 0;
        pthread_mutex_unlock(&g_lock);
        if (stale) { LOG("no frames for 30 s, exiting"); return 5; }
    }
}
