/*
 * recorder.c - continuous recording to the SD card, inside camrtsp.
 *
 * Mode comes from /mnt/data/etc/record.conf ("mode=off|sd|ha", written by
 * cgi-bin/rec.cgi). In "sd" mode the mainstream video and the microphone are
 * written as fragmented MP4 (H.265 'hvc1' + FLAC sound decoded from the A-law mic), one file per
 * 5 minutes:   /mnt/sdcard/record/YYYYMMDD/HH-MM-SS.mp4
 * Fragments are one GOP (1 s) long, so a power cut loses at most a second.
 * When free space gets low the oldest files are deleted first. The card must be FAT32
 * (the kernel has no exFAT); it is mounted on first use and dropped when pulled out.
 *
 * /tmp/rec_on exists while recording (osdhook.so turns the icon red); in "ha"
 * mode it is on while Home Assistant (an ffmpeg RTSP client) is pulling the stream AND was asked to
 * record (/tmp/rec_until, see rec_until below). Status for rec.cgi is
 * kept in /tmp/rec_status.
 *
 * The libev thread only copies frames into a ring buffer; a separate thread
 * does all file work, so a slow card never stalls the live stream.
 */
#include <dirent.h>
#include <sys/mount.h>
#include <sys/stat.h>
#include <sys/statvfs.h>

#define REC_CONF      "/mnt/data/etc/record.conf"
#define REC_FLAG      "/tmp/rec_on"
#define REC_STATUS    "/tmp/rec_status"
#define SD_MOUNT      "/mnt/sdcard"
#define REC_DIR       SD_MOUNT "/record"
#define RING_SIZE     (1024 * 1024)  /* ~4 s of mainstream at 2 Mbps */
#define FRAME_MAX     (512 * 1024)
static int SEG_SECONDS = 300;        /* env REC_SEG_SECONDS overrides (testing) */
static int REC_AUDIO = 1;            /* env REC_NO_AUDIO=1 records video only */
static int REC_PCM = 1;              /* store sound as FLAC (16-bit, verbatim), env REC_ALAW=1 keeps A-law */

/* FLAC CRCs */
static uint8_t crc8(const uint8_t *p, int n)
{
    uint8_t c = 0;
    while (n--) { c ^= *p++; for (int i = 0; i < 8; i++) c = c & 0x80 ? (uint8_t)(c << 1 ^ 0x07) : (uint8_t)(c << 1); }
    return c;
}
static uint16_t crc16(const uint8_t *p, int n)
{
    uint16_t c = 0;
    while (n--) { c ^= (uint16_t)(*p++) << 8; for (int i = 0; i < 8; i++) c = c & 0x8000 ? (uint16_t)(c << 1 ^ 0x8005) : (uint16_t)(c << 1); }
    return c;
}

static int16_t alaw_to_s16(uint8_t a)
{
    a ^= 0x55;
    int t = (a & 0x0f) << 4, seg = (a & 0x70) >> 4;
    t = seg ? (t + 0x108) << (seg - 1) : t + 8;
    return (int16_t)((a & 0x80) ? t : -t);
}
static int MIN_FREE_MB = 400;        /* keep at least this much free ... (env REC_MIN_FREE_MB) */
#define MIN_FREE_PCT  5              /* ... and this share of the card */

enum { REC_OFF, REC_SD, REC_HA };

/* set by the main loop: an ffmpeg client (Home Assistant) is playing the stream */
static volatile int g_ha_streaming;
/* set by the main loop: /tmp/cam_sleep exists (camera parked, no recording) */
static volatile int g_cam_sleep;
enum { ITEM_VIDEO = 1, ITEM_AUDIO = 2 };

struct item { uint32_t len; uint8_t type, key; uint16_t pad; uint64_t us; };

static struct {
    pthread_mutex_t lk;
    pthread_cond_t cv;
    uint8_t *ring;
    uint32_t head, tail, used;      /* bytes */
    int active;                     /* writer wants frames */
    int drop_to_key;
} R = { PTHREAD_MUTEX_INITIALIZER, PTHREAD_COND_INITIALIZER, NULL, 0, 0, 0, 0, 0 };

/* ───────────── producer side (libev thread) ───────────── */

static void ring_put(const void *d, uint32_t n)
{
    const uint8_t *p = d;
    while (n) {
        uint32_t c = RING_SIZE - R.head < n ? RING_SIZE - R.head : n;
        memcpy(R.ring + R.head, p, c);
        R.head = (R.head + c) % RING_SIZE; p += c; n -= c;
    }
}

static void rec_push(int type, int key, uint64_t us, const uint8_t *const *parts, const int *lens, int nparts)
{
    if (!R.active || !R.ring) return;
    uint32_t total = 0;
    for (int i = 0; i < nparts; i++) total += lens[i];
    if (total > FRAME_MAX) return;
    struct item it = { total, (uint8_t)type, (uint8_t)key, 0, us };
    uint32_t need = (sizeof it + total + 3) & ~3u;
    pthread_mutex_lock(&R.lk);
    if (type == ITEM_VIDEO && R.drop_to_key && !key) { pthread_mutex_unlock(&R.lk); return; }
    if (R.used + need > RING_SIZE) {               /* card too slow: drop, resume at next key frame */
        if (type == ITEM_VIDEO) R.drop_to_key = 1;
        pthread_mutex_unlock(&R.lk);
        return;
    }
    if (type == ITEM_VIDEO) R.drop_to_key = 0;
    ring_put(&it, sizeof it);
    for (int i = 0; i < nparts; i++) ring_put(parts[i], lens[i]);
    static const uint8_t zero[4];
    ring_put(zero, need - sizeof it - total);
    R.used += need;
    pthread_cond_signal(&R.cv);
    pthread_mutex_unlock(&R.lk);
}

/* mainstream frame (Annex B); on key frames without parameter sets the cached ones are put in front */
static void rec_video(const struct stream *s, const uint8_t *data, int len, int key, int has_params, uint64_t us)
{
    static const uint8_t sc[4] = { 0, 0, 0, 1 };
    if (key && !has_params && s->vps_len && s->sps_len && s->pps_len) {
        const uint8_t *p[7] = { sc, s->vps, sc, s->sps, sc, s->pps, data };
        int l[7] = { 4, s->vps_len, 4, s->sps_len, 4, s->pps_len, len };
        rec_push(ITEM_VIDEO, 1, us, p, l, 7);
    } else {
        const uint8_t *p[1] = { data };
        int l[1] = { len };
        rec_push(ITEM_VIDEO, key, us, p, l, 1);
    }
}

static void rec_audio(const uint8_t *data, int len, uint64_t us)
{
    const uint8_t *p[1] = { data };
    int l[1] = { len };
    rec_push(ITEM_AUDIO, 0, us, p, l, 1);
}

/* ───────────── small byte writer ───────────── */

struct bw { uint8_t *p; int n, cap; };
static void bw_need(struct bw *b, int n)
{
    if (b->n + n <= b->cap) return;
    int cap = b->cap ? b->cap : 4096;
    while (cap < b->n + n) cap *= 2;
    uint8_t *q = realloc(b->p, cap);
    if (!q) { LOG("recorder: out of memory"); exit(6); }
    b->p = q; b->cap = cap;
}
static void u8(struct bw *b, int v) { bw_need(b, 1); b->p[b->n++] = (uint8_t)v; }
static void u16(struct bw *b, int v) { u8(b, v >> 8); u8(b, v); }
static void u32(struct bw *b, uint32_t v) { u16(b, v >> 16); u16(b, v & 0xffff); }
static void u64(struct bw *b, uint64_t v) { u32(b, (uint32_t)(v >> 32)); u32(b, (uint32_t)v); }
static void bytes(struct bw *b, const void *d, int n) { bw_need(b, n); memcpy(b->p + b->n, d, n); b->n += n; }
static void zeros(struct bw *b, int n) { bw_need(b, n); memset(b->p + b->n, 0, n); b->n += n; }
static void str4(struct bw *b, const char *s) { bytes(b, s, 4); }
static int box_open(struct bw *b, const char *type) { int at = b->n; u32(b, 0); str4(b, type); return at; }
static void box_close(struct bw *b, int at)
{
    uint32_t sz = b->n - at;
    b->p[at] = sz >> 24; b->p[at + 1] = sz >> 16; b->p[at + 2] = sz >> 8; b->p[at + 3] = sz;
}
static int fbox_open(struct bw *b, const char *type, int ver, int flags) { int at = box_open(b, type); u32(b, (uint32_t)ver << 24 | flags); return at; }

/* ───────────── HEVC parameter sets → hvcC ───────────── */

struct hevc_cfg { uint8_t ptl[12]; int w, h; };

static int parse_sps(const uint8_t *sps, int len, struct hevc_cfg *cfg)
{
    uint8_t rb[256];
    int n = 0, z = 0;
    for (int i = 2; i < len && n < (int)sizeof rb; i++) {       /* skip the 2-byte NAL header, drop emulation bytes */
        if (z >= 2 && sps[i] == 3) { z = 0; continue; }
        rb[n++] = sps[i];
        z = sps[i] ? 0 : z + 1;
    }
    if (n < 16) return -1;
    if ((rb[0] >> 1) & 7) return -1;                             /* only sps_max_sub_layers_minus1 == 0 handled */
    memcpy(cfg->ptl, rb + 1, 12);
    int bp = 13 * 8;
#define BIT() (bp < n * 8 ? (rb[bp >> 3] >> (7 - (bp & 7))) & 1 : 0); bp++
    int lz, v;
#define UE(out) do { lz = 0; for (;;) { int b_ = BIT(); if (b_ || lz > 20) break; lz++; } v = 0; \
                     for (int j_ = 0; j_ < lz; j_++) { int b_ = BIT(); v = v << 1 | b_; } out = (1 << lz) - 1 + v; } while (0)
    int id, chroma, w, h;
    UE(id); UE(chroma);
    if (chroma == 3) { int b_ = BIT(); (void)b_; }
    UE(w); UE(h);
    (void)id;
    int conf = BIT();
    int cl = 0, cr = 0, ct = 0, cb = 0;
    if (conf) { UE(cl); UE(cr); UE(ct); UE(cb); }
#undef UE
#undef BIT
    int sub = chroma == 1 || chroma == 2 ? 2 : 1, subh = chroma == 1 ? 2 : 1;
    cfg->w = w - sub * (cl + cr);
    cfg->h = h - subh * (ct + cb);
    return 0;
}

/* ───────────── writer state ───────────── */

struct vsample { uint32_t off, size; uint64_t us; int key; };
struct asample { uint32_t off, size, dur; uint64_t us; };

static struct {
    FILE *fp;
    char path[96];
    time_t seg_start;
    uint64_t t0;                  /* µs of the first frame in the file */
    uint32_t frag_seq;
    struct hevc_cfg cfg;
    uint8_t vps[128], sps[256], pps[128];
    int vps_len, sps_len, pps_len;
    struct bw vdata, adata;       /* sample payloads of the open fragment */
    struct vsample *vs; int nvs, cvs;
    struct asample *as; int nas, cas;
    uint64_t a_next;              /* decode time (mic rate) of the next audio sample */
    int arate;                    /* mic rate this file was opened with (g_arate then) */
    long mvhd_dur_at, mehd_dur_at; /* file offsets patched with the duration on close */
    uint64_t last_us;             /* end of the last written fragment */
    int a_started;
} W;

static void write_init(void)
{
    struct bw b = { 0 };
    int f = box_open(&b, "ftyp"); str4(&b, "iso6"); u32(&b, 0); str4(&b, "iso6"); str4(&b, "mp41"); str4(&b, "isom"); box_close(&b, f);
    int moov = box_open(&b, "moov");
    int mvhd = fbox_open(&b, "mvhd", 0, 0);
    u32(&b, 0); u32(&b, 0); u32(&b, 1000); u32(&b, 0); u32(&b, 0x10000); u16(&b, 0x100); zeros(&b, 10);
    static const uint32_t mx[9] = { 0x10000, 0, 0, 0, 0x10000, 0, 0, 0, 0x40000000 };
    for (int i = 0; i < 9; i++) u32(&b, mx[i]);
    zeros(&b, 24); u32(&b, REC_AUDIO ? 3 : 2);
    box_close(&b, mvhd);
    W.mvhd_dur_at = mvhd + 24;

    for (int tr = 1; tr <= 1 + REC_AUDIO; tr++) {
        int video = tr == 1;
        int trak = box_open(&b, "trak");
        int tkhd = fbox_open(&b, "tkhd", 0, 3);
        u32(&b, 0); u32(&b, 0); u32(&b, tr); u32(&b, 0); u32(&b, 0); zeros(&b, 8);
        u16(&b, 0); u16(&b, video ? 0 : 1); u16(&b, video ? 0 : 0x100); u16(&b, 0);
        for (int i = 0; i < 9; i++) u32(&b, mx[i]);
        u32(&b, video ? (uint32_t)W.cfg.w << 16 : 0); u32(&b, video ? (uint32_t)W.cfg.h << 16 : 0);
        box_close(&b, tkhd);
        int mdia = box_open(&b, "mdia");
        int mdhd = fbox_open(&b, "mdhd", 0, 0);
        u32(&b, 0); u32(&b, 0); u32(&b, video ? 90000 : (uint32_t)W.arate); u32(&b, 0); u16(&b, 0x55c4); u16(&b, 0);
        box_close(&b, mdhd);
        int hdlr = fbox_open(&b, "hdlr", 0, 0);
        u32(&b, 0); str4(&b, video ? "vide" : "soun"); zeros(&b, 12); bytes(&b, video ? "Video" : "Sound", 6);
        box_close(&b, hdlr);
        int minf = box_open(&b, "minf");
        if (video) { int v = fbox_open(&b, "vmhd", 0, 1); zeros(&b, 8); box_close(&b, v); }
        else { int s = fbox_open(&b, "smhd", 0, 0); zeros(&b, 4); box_close(&b, s); }
        int dinf = box_open(&b, "dinf");
        int dref = fbox_open(&b, "dref", 0, 0); u32(&b, 1);
        int url = fbox_open(&b, "url ", 0, 1); box_close(&b, url);
        box_close(&b, dref); box_close(&b, dinf);
        int stbl = box_open(&b, "stbl");
        int stsd = fbox_open(&b, "stsd", 0, 0); u32(&b, 1);
        if (video) {
            int hvc1 = box_open(&b, "hvc1");
            zeros(&b, 6); u16(&b, 1); zeros(&b, 16); u16(&b, W.cfg.w); u16(&b, W.cfg.h);
            u32(&b, 0x480000); u32(&b, 0x480000); u32(&b, 0); u16(&b, 1); zeros(&b, 32); u16(&b, 0x18); u16(&b, 0xffff);
            int hvcc = box_open(&b, "hvcC");
            u8(&b, 1); bytes(&b, W.cfg.ptl, 12);
            u16(&b, 0xf000); u8(&b, 0xfc); u8(&b, 0xfd); u8(&b, 0xf8); u8(&b, 0xf8); u16(&b, 0);
            u8(&b, 0x0f); u8(&b, 3);
            const uint8_t *ps[3] = { W.vps, W.sps, W.pps };
            int pl[3] = { W.vps_len, W.sps_len, W.pps_len };
            for (int i = 0; i < 3; i++) { u8(&b, 0x80 | (32 + i)); u16(&b, 1); u16(&b, pl[i]); bytes(&b, ps[i], pl[i]); }
            box_close(&b, hvcc);
            box_close(&b, hvc1);
        } else {
            int ase = box_open(&b, REC_PCM ? "fLaC" : "alaw");
            uint32_t r = (uint32_t)W.arate;
            zeros(&b, 6); u16(&b, 1); zeros(&b, 8); u16(&b, 1); u16(&b, 16); u16(&b, 0); u16(&b, 0); u32(&b, r << 16);
            if (REC_PCM) {   /* dfLa: one STREAMINFO block, 320-sample blocks, mono 16-bit */
                int dfla = fbox_open(&b, "dfLa", 0, 0);
                u8(&b, 0x80); u8(&b, 0); u16(&b, 34);
                u16(&b, 320); u16(&b, 320); u8(&b, 0); u16(&b, 0); u8(&b, 0); u16(&b, 0);
                /* 20 bits rate, 3 bits channels-1, 5 bits bps-1, 36 bits total samples */
                u8(&b, r >> 12); u8(&b, (r >> 4) & 0xff); u8(&b, (r & 0xf) << 4 | 0 << 1 | (15 >> 4)); u8(&b, (15 & 0xf) << 4);
                zeros(&b, 4); zeros(&b, 16);
                box_close(&b, dfla);
            }
            box_close(&b, ase);
        }
        box_close(&b, stsd);
        const char *empty[4] = { "stts", "stsc", "stsz", "stco" };
        for (int i = 0; i < 4; i++) { int e = fbox_open(&b, empty[i], 0, 0); u32(&b, 0); if (i == 2) u32(&b, 0); box_close(&b, e); }
        box_close(&b, stbl); box_close(&b, minf); box_close(&b, mdia); box_close(&b, trak);
    }
    int mvex = box_open(&b, "mvex");
    int mehd = fbox_open(&b, "mehd", 0, 0); W.mehd_dur_at = b.n; u32(&b, 0); box_close(&b, mehd);
    for (int tr = 1; tr <= 1 + REC_AUDIO; tr++) {
        int trex = fbox_open(&b, "trex", 0, 0);
        u32(&b, tr); u32(&b, 1); u32(&b, 0); u32(&b, 0); u32(&b, 0);
        box_close(&b, trex);
    }
    box_close(&b, mvex);
    box_close(&b, moov);
    fwrite(b.p, 1, b.n, W.fp);
    free(b.p);
}

/* write the open fragment; next_us = time of the frame that follows it (for the last duration) */
static void flush_fragment(uint64_t next_us)
{
    if (!W.fp || !W.nvs) { W.nvs = W.nas = 0; W.vdata.n = W.adata.n = 0; return; }
    struct bw b = { 0 };
    int moof = box_open(&b, "moof");
    int mfhd = fbox_open(&b, "mfhd", 0, 0); u32(&b, ++W.frag_seq); box_close(&b, mfhd);
    int voff_at, aoff_at = -1;
    /* video */
    int traf = box_open(&b, "traf");
    int tfhd = fbox_open(&b, "tfhd", 0, 0x020000); u32(&b, 1); box_close(&b, tfhd);
    int tfdt = fbox_open(&b, "tfdt", 1, 0); u64(&b, (W.vs[0].us - W.t0) * 9 / 100); box_close(&b, tfdt);
    int trun = fbox_open(&b, "trun", 0, 0x000701); u32(&b, W.nvs); voff_at = b.n; u32(&b, 0);
    for (int i = 0; i < W.nvs; i++) {
        uint64_t a = (W.vs[i].us - W.t0) * 9 / 100;
        uint64_t nx = i + 1 < W.nvs ? W.vs[i + 1].us : next_us;
        uint64_t z = nx > W.t0 ? (nx - W.t0) * 9 / 100 : a;
        uint32_t d = z > a ? (uint32_t)(z - a) : 9000;
        if (d > 90000) d = 9000;
        u32(&b, d); u32(&b, W.vs[i].size); u32(&b, W.vs[i].key ? 0x02000000 : 0x01010000);
    }
    box_close(&b, trun); box_close(&b, traf);
    if (next_us > W.t0) W.last_us = next_us;
    /* audio */
    if (W.nas) {
        traf = box_open(&b, "traf");
        tfhd = fbox_open(&b, "tfhd", 0, 0x020000); u32(&b, 2); box_close(&b, tfhd);
        tfdt = fbox_open(&b, "tfdt", 1, 0); u64(&b, W.a_next); box_close(&b, tfdt);
        trun = fbox_open(&b, "trun", 0, 0x000301); u32(&b, W.nas); aoff_at = b.n; u32(&b, 0);
        for (int i = 0; i < W.nas; i++) {
            uint32_t dur = W.as[i].dur;
            u32(&b, dur); u32(&b, W.as[i].size); W.a_next += dur;
        }
        box_close(&b, trun); box_close(&b, traf);
    }
    box_close(&b, moof);
    uint32_t voff = b.n + 8, aoff = voff + W.vdata.n;
    b.p[voff_at] = voff >> 24; b.p[voff_at + 1] = voff >> 16; b.p[voff_at + 2] = voff >> 8; b.p[voff_at + 3] = voff;
    if (aoff_at >= 0) { b.p[aoff_at] = aoff >> 24; b.p[aoff_at + 1] = aoff >> 16; b.p[aoff_at + 2] = aoff >> 8; b.p[aoff_at + 3] = aoff; }
    u32(&b, 8 + W.vdata.n + W.adata.n); str4(&b, "mdat");
    int ok = fwrite(b.p, 1, b.n, W.fp) == (size_t)b.n &&
             fwrite(W.vdata.p, 1, W.vdata.n, W.fp) == (size_t)W.vdata.n &&
             (!W.adata.n || fwrite(W.adata.p, 1, W.adata.n, W.fp) == (size_t)W.adata.n);
    fflush(W.fp);
    free(b.p);
    W.nvs = W.nas = 0; W.vdata.n = W.adata.n = 0;
    if (!ok) { LOG("recorder: write failed on %s", W.path); fclose(W.fp); W.fp = NULL; }
}

static void close_file(void)
{
    if (!W.fp) return;
    /* fill in the duration (ms) so players that want it up front can open the file */
    if (W.last_us > W.t0) {
        uint32_t ms = (uint32_t)((W.last_us - W.t0) / 1000);
        uint8_t be[4] = { ms >> 24, ms >> 16, ms >> 8, ms };
        fseek(W.fp, W.mvhd_dur_at, SEEK_SET); fwrite(be, 1, 4, W.fp);
        fseek(W.fp, W.mehd_dur_at, SEEK_SET); fwrite(be, 1, 4, W.fp);
    }
    fsync(fileno(W.fp));
    fclose(W.fp);
    W.fp = NULL;
    LOG("recorder: closed %s", W.path);
}

static int open_file(time_t now)
{
    struct tm tm;
    localtime_r(&now, &tm);
    char dir[64];
    snprintf(dir, sizeof dir, REC_DIR "/%04d%02d%02d", tm.tm_year + 1900, tm.tm_mon + 1, tm.tm_mday);
    mkdir(REC_DIR, 0755);
    mkdir(dir, 0755);
    snprintf(W.path, sizeof W.path, "%s/%02d-%02d-%02d.mp4", dir, tm.tm_hour, tm.tm_min, tm.tm_sec);
    W.fp = fopen(W.path, "wb");
    if (!W.fp) { LOG("recorder: cannot create %s: %s", W.path, strerror(errno)); return -1; }
    W.seg_start = now;
    W.frag_seq = 0;
    W.a_next = 0;
    W.a_started = 0;
    W.last_us = 0;
    W.arate = g_arate;
    write_init();
    LOG("recorder: writing %s (%dx%d)", W.path, W.cfg.w, W.cfg.h);
    return 0;
}

static void add_video(const uint8_t *d, int n, int key, uint64_t us)
{
    struct nalref nals[MAX_NALS];
    int count = split_nals(d, n, nals);
    if (key) {
        for (int i = 0; i < count; i++) {
            if (nals[i].type == 32) remember_param(W.vps, sizeof W.vps, &W.vps_len, &nals[i]);
            if (nals[i].type == 33) remember_param(W.sps, sizeof W.sps, &W.sps_len, &nals[i]);
            if (nals[i].type == 34) remember_param(W.pps, sizeof W.pps, &W.pps_len, &nals[i]);
        }
        flush_fragment(us);
        time_t now = time(NULL);
        if (W.fp && now - W.seg_start >= SEG_SECONDS) close_file();
        if (!W.fp) {
            if (!W.sps_len || !W.vps_len || !W.pps_len || parse_sps(W.sps, W.sps_len, &W.cfg)) return;
            if (open_file(now)) return;
            W.t0 = us;
        }
    }
    if (!W.fp) return;
    if (W.nvs == W.cvs) { W.cvs = W.cvs ? W.cvs * 2 : 64; W.vs = realloc(W.vs, W.cvs * sizeof *W.vs); }
    struct vsample *s = &W.vs[W.nvs++];
    s->off = W.vdata.n; s->us = us < W.t0 ? W.t0 : us; s->key = key;
    for (int i = 0; i < count; i++) {
        if (nals[i].type >= 32 && nals[i].type <= 35) continue;   /* parameter sets live in hvcC; drop AUD */
        u32(&W.vdata, nals[i].len);
        bytes(&W.vdata, nals[i].p, nals[i].len);
    }
    s->size = W.vdata.n - s->off;
}

static void add_audio(const uint8_t *d, int n, uint64_t us)
{
    if (!REC_AUDIO || !W.fp || !W.nvs || us < W.t0) return;
    if (!W.a_started) { W.a_next = (us - W.t0) * (uint64_t)W.arate / 1000000; W.a_started = 1; }
    if (W.nas == W.cas) { W.cas = W.cas ? W.cas * 2 : 64; W.as = realloc(W.as, W.cas * sizeof *W.as); }
    struct asample *s = &W.as[W.nas++];
    s->off = W.adata.n; s->us = us; s->dur = n;
    if (REC_PCM) {   /* one FLAC frame, VERBATIM subframe */
        static uint32_t frame_no;
        uint8_t h[16];
        int k = 0;
        h[k++] = 0xff; h[k++] = 0xf8;                   /* sync, fixed block size */
        h[k++] = W.arate == 16000 ? 0x75 : 0x74;        /* block size: 16-bit field follows; rate 16 / 8 kHz */
        h[k++] = 0x08;                                  /* mono, 16 bit */
        uint32_t fn = frame_no++ & 0x7fffffff;          /* UTF-8 style frame number */
        if (fn < 0x80) h[k++] = fn;
        else if (fn < 0x800) { h[k++] = 0xc0 | fn >> 6; h[k++] = 0x80 | (fn & 0x3f); }
        else if (fn < 0x10000) { h[k++] = 0xe0 | fn >> 12; h[k++] = 0x80 | ((fn >> 6) & 0x3f); h[k++] = 0x80 | (fn & 0x3f); }
        else if (fn < 0x200000) { h[k++] = 0xf0 | fn >> 18; h[k++] = 0x80 | ((fn >> 12) & 0x3f); h[k++] = 0x80 | ((fn >> 6) & 0x3f); h[k++] = 0x80 | (fn & 0x3f); }
        else { frame_no = 0; h[k++] = 0; }
        h[k++] = (uint8_t)((n - 1) >> 8); h[k++] = (uint8_t)(n - 1);
        h[k] = crc8(h, k); k++;
        int start = W.adata.n;
        bytes(&W.adata, h, k);
        u8(&W.adata, 0x02);                             /* subframe: VERBATIM, no wasted bits */
        for (int i = 0; i < n; i++) u16(&W.adata, (uint16_t)alaw_to_s16(d[i]));
        uint16_t c = crc16(W.adata.p + start, W.adata.n - start);
        u16(&W.adata, c);
        s->size = W.adata.n - start;
    } else {
        s->size = n;
        bytes(&W.adata, d, n);
    }
}

/* ───────────── card, config, space ───────────── */

static int read_mode(void)
{
    FILE *f = fopen(REC_CONF, "r");
    char line[64] = "";
    int mode = REC_OFF;
    if (f) {
        while (fgets(line, sizeof line, f))
            if (!strncmp(line, "mode=", 5)) {
                if (!strncmp(line + 5, "sd", 2)) mode = REC_SD;
                else if (!strncmp(line + 5, "ha", 2)) mode = REC_HA;
            }
        fclose(f);
    }
    return mode;
}

static int sd_mounted(void)
{
    FILE *f = fopen("/proc/mounts", "r");
    char line[256];
    int found = 0;
    if (!f) return 0;
    while (fgets(line, sizeof line, f))
        if (strstr(line, " " SD_MOUNT " ")) { found = 1; break; }
    fclose(f);
    return found;
}

static int try_mount(void)
{
    static const char *devs[] = { "/dev/mmcblk0p1", "/dev/mmcblk0" };
    static const char *fs[] = { "vfat", "exfat" };
    for (unsigned d = 0; d < 2; d++) {
        if (access(devs[d], F_OK)) continue;
        for (unsigned k = 0; k < 2; k++)
            if (!mount(devs[d], SD_MOUNT, fs[k], MS_NOATIME, fs[k][0] == 'v' ? "utf8,errors=continue" : "")) {
                LOG("recorder: mounted %s (%s) on " SD_MOUNT, devs[d], fs[k]);
                return 1;
            }
        LOG("recorder: cannot mount %s: %s", devs[d], strerror(errno));
    }
    return 0;
}

/* oldest entry name in a directory (names sort by time); returns 0 if empty */
static int oldest_in(const char *dir, char *out, int cap, int want_dir)
{
    DIR *d = opendir(dir);
    if (!d) return 0;
    struct dirent *e;
    int found = 0;
    while ((e = readdir(d))) {
        if (e->d_name[0] == '.') continue;
        char p[160];
        struct stat st;
        snprintf(p, sizeof p, "%s/%s", dir, e->d_name);
        if (stat(p, &st) || (want_dir != !!S_ISDIR(st.st_mode))) continue;
        if (!found || strcmp(e->d_name, out) < 0) { snprintf(out, cap, "%s", e->d_name); found = 1; }
    }
    closedir(d);
    return found;
}

static void make_room(void)
{
    for (int guard = 0; guard < 200; guard++) {
        struct statvfs v;
        if (statvfs(SD_MOUNT, &v)) return;
        uint64_t total = (uint64_t)v.f_blocks * v.f_frsize, avail = (uint64_t)v.f_bavail * v.f_frsize;
        if (avail >= (uint64_t)MIN_FREE_MB << 20 && avail * 100 >= total * MIN_FREE_PCT) return;
        char day[64], file[64], p[200];
        if (!oldest_in(REC_DIR, day, sizeof day, 1)) return;
        snprintf(p, sizeof p, REC_DIR "/%s", day);
        if (!oldest_in(p, file, sizeof file, 0)) { rmdir(p); continue; }
        char fp[200];
        snprintf(fp, sizeof fp, "%s/%s", p, file);
        if (W.fp && !strcmp(fp, W.path)) return;               /* never delete the file being written */
        unlink(fp);
        LOG("recorder: deleted %s (card full)", fp);
        rmdir(p);                                               /* succeeds only when the day is empty */
    }
}

static void write_status(int mode, int mounted)
{
    struct statvfs v;
    unsigned long total = 0, avail = 0;
    if (mounted && !statvfs(SD_MOUNT, &v)) {
        total = (unsigned long)((uint64_t)v.f_blocks * v.f_frsize >> 20);
        avail = (unsigned long)((uint64_t)v.f_bavail * v.f_frsize >> 20);
    }
    FILE *f = fopen(REC_STATUS ".tmp", "w");
    if (!f) return;
    fprintf(f, "{\"mode\":\"%s\",\"sd\":%s,\"sd_total_mb\":%lu,\"sd_free_mb\":%lu,\"recording\":%s,\"file\":\"%s\"}\n",
            mode == REC_SD ? "sd" : mode == REC_HA ? "ha" : "off", mounted ? "true" : "false", total, avail,
            access(REC_FLAG, F_OK) == 0 ? "true" : "false", W.fp ? W.path : "");
    fclose(f);
    rename(REC_STATUS ".tmp", REC_STATUS);
}

/* "ha" mode: Home Assistant pulling the stream is not proof of recording (a dashboard live view
 * pulls it too). /tmp/rec_until holds the epoch until which HA was asked to record: written by
 * rec.cgi?start=SEC (the app's record button) and by motion.c when it triggers a motion clip. */
#define REC_UNTIL "/tmp/rec_until"

static time_t rec_until(void)
{
    long v = 0;
    FILE *f = fopen(REC_UNTIL, "r");
    if (f) { if (fscanf(f, "%ld", &v) != 1) v = 0; fclose(f); }
    return (time_t)v;
}

static void rec_until_extend(time_t t)
{
    if (rec_until() >= t) return;
    FILE *f = fopen(REC_UNTIL ".tmp", "w");
    if (!f) return;
    fprintf(f, "%ld\n", (long)t);
    fclose(f);
    rename(REC_UNTIL ".tmp", REC_UNTIL);
}

static void set_flag(int on)
{
    if (on) { int fd = open(REC_FLAG, O_CREAT | O_WRONLY, 0644); if (fd >= 0) close(fd); }
    else unlink(REC_FLAG);
}

/* ───────────── writer thread ───────────── */

static void *rec_thread(void *arg)
{
    (void)arg;
    uint8_t *frame = malloc(FRAME_MAX);
    R.ring = malloc(RING_SIZE);
    if (!frame || !R.ring) { LOG("recorder: no memory, recording disabled"); return NULL; }
    mkdir(SD_MOUNT, 0755);
    int mode = -1;
    time_t last_check = 0;
    for (;;) {
        time_t now = time(NULL);
        if (now - last_check >= 5 || now < last_check) {
            last_check = now;
            mode = read_mode();
            int mounted = sd_mounted();
            if (mounted && access("/dev/mmcblk0", F_OK) && !getenv("REC_TEST_NOCARD")) {   /* card pulled out */
                if (W.fp) { fclose(W.fp); W.fp = NULL; W.nvs = W.nas = 0; W.vdata.n = W.adata.n = 0; }
                umount2(SD_MOUNT, MNT_DETACH);
                LOG("recorder: card removed, unmounted " SD_MOUNT);
                mounted = 0;
            }
            if (!mounted && mode == REC_SD) mounted = try_mount();
            struct tm tm;
            localtime_r(&now, &tm);
            int want = mode == REC_SD && mounted && tm.tm_year + 1900 >= 2024   /* wait for a real clock */
                       && !g_cam_sleep;                                        /* paused while asleep */
            if (want) make_room();
            pthread_mutex_lock(&R.lk);
            R.active = want;
            if (!want) { R.head = R.tail = R.used = 0; }
            pthread_mutex_unlock(&R.lk);
            if (!want && W.fp) { flush_fragment(0); close_file(); }
            if (mode == REC_SD) set_flag(want && W.fp);
            else if (mode == REC_HA) set_flag(g_ha_streaming && now < rec_until());
            else set_flag(0);
            write_status(mode, mounted);
        }
        /* take one item */
        pthread_mutex_lock(&R.lk);
        if (!R.used) {
            struct timespec ts;
            clock_gettime(CLOCK_REALTIME, &ts);
            ts.tv_sec += 1;
            pthread_cond_timedwait(&R.cv, &R.lk, &ts);
        }
        if (!R.used) { pthread_mutex_unlock(&R.lk); continue; }
        struct item it;
        uint32_t t = R.tail;
        for (uint32_t i = 0; i < sizeof it; i++) ((uint8_t *)&it)[i] = R.ring[(t + i) % RING_SIZE];
        t = (t + sizeof it) % RING_SIZE;
        for (uint32_t i = 0; i < it.len; i++) frame[i] = R.ring[(t + i) % RING_SIZE];
        uint32_t need = (sizeof it + it.len + 3) & ~3u;
        R.tail = (R.tail + need) % RING_SIZE;
        R.used -= need;
        pthread_mutex_unlock(&R.lk);

        if (it.type == ITEM_VIDEO) add_video(frame, it.len, it.key, it.us);
        else add_audio(frame, it.len, it.us);
        if (mode == REC_SD && W.fp && access(REC_FLAG, F_OK)) set_flag(1);
    }
    return NULL;
}

static void rec_start(void)
{
    const char *e;
    if ((e = getenv("REC_SEG_SECONDS")) && atoi(e) > 0) SEG_SECONDS = atoi(e);
    if ((e = getenv("REC_NO_AUDIO")) && atoi(e)) REC_AUDIO = 0;
    if ((e = getenv("REC_ALAW")) && atoi(e)) REC_PCM = 0;
    if ((e = getenv("REC_MIN_FREE_MB")) && atoi(e) >= 0) MIN_FREE_MB = atoi(e);
    pthread_t th;
    if (pthread_create(&th, NULL, rec_thread, NULL) != 0) LOG("recorder: thread failed");
    else pthread_detach(th);
}
