/*
 * osdhook.so - LD_PRELOAD shim for fetch_av that replaces the camera's
 * burned-in time stamp ("2026/12/11 23:02:46" on a black box with a Mi logo)
 * with a rounded pill:  [camera icon] 2026. 12. 11 (금) | 오후 11:02:46
 *
 * How the stock OSD works (learned with the probe build of this file):
 *   libboardav creates, per encoder channel (0 = mainstream, 3 = substream):
 *     - a black rectangle widget behind everything   MI_OSD_CreateRectWidgetEx(&h, chn, {x,y,w,h}, color, 1, 0)
 *     - a 36x48 / 12x16 logo YUV widget at x = 0     MI_OSD_CreateYuvWidget(&h, chn, buf, size, {x,y}, w, h)
 *     - a 420x48 / 140x16 time YUV widget            (same call)
 *   and calls MI_OSD_UpdateYuvWidget(h, buf, size, {x,y}, w, h) once a second.
 *   Widgets are NV12. A pixel with Y=0,U=0,V=0 is transparent (colour key);
 *   every other value is opaque.
 *
 * This shim enlarges/moves the time widget and draws its own image into it,
 * clears the logo, and shrinks the black rectangle out of the way. Glyphs come
 * from /mnt/data/data/font/osdfont.bin (made by gen_osdfont.ps1). If that file
 * is missing, every call is passed through unchanged.
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

typedef uint32_t u32;
typedef int (*fn8)(u32, u32, u32, u32, u32, u32, u32, u32);

#define FONT_PATH "/mnt/data/data/font/osdfont.bin"

/* ───────────── glyph atlas ───────────── */

struct glyph { u32 cp; int w; const unsigned char *a; };
struct gset { int h; int n; struct glyph *g; };
static struct gset g_set[2];
static int g_font_ok;

static void load_font(void)
{
    static int tried;
    if (tried) return;
    tried = 1;
    FILE *f = fopen(FONT_PATH, "rb");
    if (!f) return;
    static unsigned char *data;
    fseek(f, 0, SEEK_END);
    long n = ftell(f);
    fseek(f, 0, SEEK_SET);
    data = malloc(n);
    if (!data || fread(data, 1, n, f) != (size_t)n || n < 6 || memcmp(data, "OSDF", 4)) { fclose(f); return; }
    fclose(f);
    long p = 6;
    for (int s = 0; s < 2 && s < data[5]; s++) {
        struct gset *gs = &g_set[s];
        gs->h = data[p] | data[p + 1] << 8;
        gs->n = data[p + 2] | data[p + 3] << 8;
        p += 4;
        gs->g = calloc(gs->n, sizeof *gs->g);
        for (int i = 0; i < gs->n; i++) {
            if (p + 6 > n) return;
            gs->g[i].cp = data[p] | data[p + 1] << 8 | data[p + 2] << 16 | (u32)data[p + 3] << 24;
            gs->g[i].w = data[p + 4] | data[p + 5] << 8;
            gs->g[i].a = data + p + 6;
            p += 6 + (long)gs->g[i].w * gs->h;
            if (p > n) return;
        }
    }
    g_font_ok = g_set[0].n && g_set[1].n;
}

static const struct glyph *find_glyph(const struct gset *gs, u32 cp)
{
    for (int i = 0; i < gs->n; i++)
        if (gs->g[i].cp == cp) return &gs->g[i];
    return NULL;
}

/* ───────────── layout per stream ───────────── */

struct style {
    int set;            /* glyph set */
    int x, y;           /* widget position in the frame */
    int ph, radius;     /* pill height and corner radius */
    int pad_l, pad_r;   /* inner padding */
    int icon_gap;       /* after the icon */
    int space;          /* width of ' ' */
    int track;          /* extra space between glyphs */
    int div_gap, div_h; /* divider: gap on each side, height */
};

static const struct style st_main = { 0, 24, 24, 44, 14, 16, 18, 10, 7, 1, 12, 18 };
static const struct style st_sub  = { 1,  8,  8, 20,  6,  7,  8,  4, 3, 0,  5,  8 };

#define Y_BG   40      /* pill background (dark gray) */
#define Y_TEXT 235     /* white */
#define Y_DIV  110     /* divider line */
#define Y_RED  106     /* recording: icon turns red (BT.601 of 255,40,40) */
#define U_RED  96
#define V_RED  222
#define REC_FLAG "/tmp/rec_on"   /* exists while something is recording */

struct osd {
    const struct style *st;
    u32 handle;         /* time widget handle */
    u32 logo;           /* logo widget handle */
    int w, h;           /* widget size */
    unsigned char *buf; /* NV12, w*h*3/2 */
    u32 pos[2];
    long last_sec;      /* second currently drawn */
};
static struct osd g_osd[2];   /* 0 = mainstream (chn 0), 1 = substream (chn 3) */

static struct osd *osd_for_chn(u32 chn) { return chn == 0 ? &g_osd[0] : chn == 3 ? &g_osd[1] : NULL; }

/* Text as code points; 0xE000 = icon, '|' = divider. */
static int make_text(u32 *out, const struct tm *tm)
{
    static const u32 wd[7] = { 0xC77C, 0xC6D4, 0xD654, 0xC218, 0xBAA9, 0xAE08, 0xD1A0 };  /* 일월화수목금토 */
    char date[40], hm[12];
    int n = 0;
    out[n++] = 0xE000;
    snprintf(date, sizeof date, "%d. %d. %d (", tm->tm_year + 1900, tm->tm_mon + 1, tm->tm_mday);
    for (char *p = date; *p; p++) out[n++] = (unsigned char)*p;
    out[n++] = wd[tm->tm_wday % 7];
    out[n++] = ')';
    out[n++] = '|';
    out[n++] = 0xC624;                                   /* 오 */
    out[n++] = tm->tm_hour < 12 ? 0xC804 : 0xD6C4;       /* 전 / 후 */
    out[n++] = ' ';
    int h12 = tm->tm_hour % 12;
    snprintf(hm, sizeof hm, "%d:%02d:%02d", h12 ? h12 : 12, tm->tm_min, tm->tm_sec);
    for (char *p = hm; *p; p++) out[n++] = (unsigned char)*p;
    return n;
}

static int text_width(const struct style *st, const u32 *t, int n)
{
    const struct gset *gs = &g_set[st->set];
    int w = 0;
    for (int i = 0; i < n; i++) {
        if (t[i] == ' ') { w += st->space; continue; }
        if (t[i] == '|') { w += 2 * st->div_gap + 2; continue; }
        const struct glyph *g = find_glyph(gs, t[i]);
        if (!g) continue;
        w += g->w + (t[i] == 0xE000 ? st->icon_gap : st->track);
    }
    return w;
}

/* Widest possible pill, so the widget never has to change size. */
static int max_pill_width(const struct style *st)
{
    struct tm tm = { 0 };
    int best = 0;
    tm.tm_year = 2088 - 1900; tm.tm_mon = 11; tm.tm_mday = 28; tm.tm_hour = 22; tm.tm_min = 58; tm.tm_sec = 58;
    for (int wd = 0; wd < 7; wd++)
        for (int pm = 0; pm < 2; pm++) {
            u32 t[64];
            tm.tm_wday = wd; tm.tm_hour = pm ? 22 : 10;
            int n = make_text(t, &tm);
            int w = st->pad_l + text_width(st, t, n) + st->pad_r;
            if (w > best) best = w;
        }
    return best;
}

static int inside_pill(int x, int y, int pw, int ph, int r)
{
    if (x < 0 || y < 0 || x >= pw || y >= ph) return 0;
    int cx = x < r ? r : x >= pw - r ? pw - r - 1 : x;
    int cy = y < r ? r : y >= ph - r ? ph - r - 1 : y;
    int dx = x - cx, dy = y - cy;
    /* pixel centres: compare (dx+.5)^2 + (dy+.5)^2 with r^2, in quarter units */
    int ex = 2 * dx + (dx < 0 ? 1 : dx > 0 ? -1 : 0), ey = 2 * dy + (dy < 0 ? 1 : dy > 0 ? -1 : 0);
    return ex * ex + ey * ey <= 4 * r * r;
}

static void draw(struct osd *o, const struct tm *tm, int rec)
{
    const struct style *st = o->st;
    const struct gset *gs = &g_set[st->set];
    int W = o->w, H = o->h;
    unsigned char *Y = o->buf, *UV = o->buf + W * H;
    u32 t[64];
    int n = make_text(t, tm);
    int pw = st->pad_l + text_width(st, t, n) + st->pad_r;
    if (pw > W) pw = W;
    pw &= ~1;

    /* background: decide per 2x2 block (chroma is shared), key colour outside */
    for (int by = 0; by < H; by += 2)
        for (int bx = 0; bx < W; bx += 2) {
            int in = inside_pill(bx, by, pw, st->ph, st->radius) | inside_pill(bx + 1, by, pw, st->ph, st->radius) |
                     inside_pill(bx, by + 1, pw, st->ph, st->radius) | inside_pill(bx + 1, by + 1, pw, st->ph, st->radius);
            unsigned char yv = in ? Y_BG : 0, c = in ? 128 : 0;
            Y[by * W + bx] = Y[by * W + bx + 1] = Y[(by + 1) * W + bx] = Y[(by + 1) * W + bx + 1] = yv;
            UV[(by / 2) * W + bx] = UV[(by / 2) * W + bx + 1] = c;
        }

    /* glyphs, alpha-blended white over the background */
    int x = st->pad_l, top = (st->ph - gs->h) / 2;
    for (int i = 0; i < n; i++) {
        if (t[i] == ' ') { x += st->space; continue; }
        if (t[i] == '|') {
            int dx = x + st->div_gap, y0 = (st->ph - st->div_h) / 2;
            for (int yy = y0; yy < y0 + st->div_h; yy++)
                for (int k = 0; k < (st->set ? 1 : 2); k++)
                    if (dx + k < pw) Y[yy * W + dx + k] = Y_DIV;
            x += 2 * st->div_gap + 2;
            continue;
        }
        const struct glyph *g = find_glyph(gs, t[i]);
        if (!g) continue;
        int red = rec && t[i] == 0xE000, yt = red ? Y_RED : Y_TEXT;
        for (int yy = 0; yy < gs->h; yy++)
            for (int xx = 0; xx < g->w; xx++) {
                int a = g->a[yy * g->w + xx], px = x + xx, py = top + yy;
                if (!a || px >= pw || py < 0 || py >= st->ph) continue;
                unsigned char *d = &Y[py * W + px];
                *d = (unsigned char)(*d + ((yt - *d) * a + 127) / 255);
            }
        if (red)   /* colour: chroma per 2x2 block, by the strongest icon pixel in it */
            for (int yy = 0; yy < gs->h; yy++)
                for (int xx = 0; xx < g->w; xx++) {
                    int a = g->a[yy * g->w + xx], px = x + xx, py = top + yy;
                    if (!a || px >= pw || py < 0 || py >= st->ph) continue;
                    unsigned char *u = &UV[(py / 2) * W + (px & ~1)], *v = u + 1;
                    int cu = 128 + (U_RED - 128) * a / 255, cv = 128 + (V_RED - 128) * a / 255;
                    if (abs(cu - 128) > abs(*u - 128)) *u = (unsigned char)cu;
                    if (abs(cv - 128) > abs(*v - 128)) *v = (unsigned char)cv;
                }
        x += g->w + (t[i] == 0xE000 ? st->icon_gap : st->track);
    }
}

static void refresh(struct osd *o)
{
    time_t now = time(NULL);
    struct tm tm;
    localtime_r(&now, &tm);
    if ((long)now == o->last_sec) return;
    o->last_sec = (long)now;
    draw(o, &tm, access(REC_FLAG, F_OK) == 0);
}

/* ───────────── hooks ───────────── */

#define REAL(name) static fn8 real; if (!real) real = (fn8)dlsym(RTLD_NEXT, #name); if (!real) return -1

int MI_OSD_CreateRectWidgetEx(u32 a0, u32 a1, u32 a2, u32 a3, u32 a4, u32 a5, u32 a6, u32 a7)
{
    REAL(MI_OSD_CreateRectWidgetEx);
    load_font();
    struct osd *o = osd_for_chn(a1);
    if (g_font_ok && o && a2) {
        /* the black box: make it 2x2 and tuck it behind the pill */
        static u32 rect[2][4];
        u32 *r = rect[o == &g_osd[1]];
        memcpy(r, (void *)(uintptr_t)a2, sizeof rect[0]);
        const struct style *st = o == &g_osd[0] ? &st_main : &st_sub;
        r[0] = st->x + st->radius + 2; r[1] = st->y + st->ph / 2; r[2] = 2; r[3] = 2;
        a2 = (u32)(uintptr_t)r;
    }
    return real(a0, a1, a2, a3, a4, a5, a6, a7);
}

int MI_OSD_CreateYuvWidget(u32 a0, u32 a1, u32 a2, u32 a3, u32 a4, u32 a5, u32 a6, u32 a7)
{
    REAL(MI_OSD_CreateYuvWidget);
    load_font();
    struct osd *o = osd_for_chn(a1);
    if (!g_font_ok || !o) return real(a0, a1, a2, a3, a4, a5, a6, a7);

    int is_time = (a1 == 0 && a5 == 420 && a6 == 48) || (a1 == 3 && a5 == 140 && a6 == 16);
    if (!is_time) {
        /* logo: make it fully transparent */
        int r;
        if (a2 && a3) memset((void *)(uintptr_t)a2, 0, a3);
        r = real(a0, a1, a2, a3, a4, a5, a6, a7);
        if (r == 0 && a0) o->logo = *(u32 *)(uintptr_t)a0;
        return r;
    }

    o->st = o == &g_osd[0] ? &st_main : &st_sub;
    if (!o->buf) {
        o->w = (max_pill_width(o->st) + 15) & ~15;
        o->h = (o->st->ph + 1) & ~1;
        o->buf = calloc(1, o->w * o->h * 3 / 2);
        if (!o->buf) return real(a0, a1, a2, a3, a4, a5, a6, a7);
    }
    o->pos[0] = o->st->x;
    o->pos[1] = o->st->y;
    o->last_sec = -1;
    refresh(o);
    int r = real(a0, a1, (u32)(uintptr_t)o->buf, o->w * o->h * 3 / 2, (u32)(uintptr_t)o->pos, o->w, o->h, a7);
    if (r == 0 && a0) o->handle = *(u32 *)(uintptr_t)a0;
    return r;
}

/* ───────────── picture quality, picture tuning, microphone ───────────── */
/* Files (one line of ints each; written by cam.cgi), checked once a second from the OSD tick:
 *   /mnt/data/etc/vq       0..3   encoder quality: 0 = Xiaomi's (min QP I 24 / P 32), 1 and 2 let
 *                                 the encoder use lower QPs (sharper) and a higher bitrate ceiling;
 *                                 read when fetch_av creates the channels
 *   /mnt/data/etc/img      B C    brightness, contrast 0..100, -1 = Xiaomi's
 *   /mnt/data/etc/mic_vol  0..10  microphone level, 5 = Xiaomi's
 * Struct layouts (learned from libboardav's venc_VencChnAttrSet / Mstar_enable_wdr and checked by
 * the probe below, written to /tmp/isp_probe.txt at start):
 *   VENC chn attr: +0x30 max bitrate, +0x34 max I QP, +0x38 min I QP, +0x3c max P QP, +0x40 min P QP
 *   ISP brightness/contrast: { enable, op type (1 manual), auto[16], manual } = 0x4c bytes, by value
 */
typedef struct { u32 w[19]; } isp_lv;          /* 0x4c */
typedef int (*fn_get)(u32, void *);
typedef int (*fn_isp_set)(u32, isp_lv);
typedef int (*fn_vol)(int, int);

static int g_mic_def = 1000;                     /* value fetch_av set, 1000 = not seen yet */
static volatile int g_isp_reapply;

static void *mi(const char *name) { return dlsym(RTLD_DEFAULT, name); }
static void dump_rc(FILE *f);

static int file_ints(const char *path, time_t *mt, int *v, int n)
{
    struct stat st;
    if (stat(path, &st)) { if (*mt) { *mt = 0; for (int i = 0; i < n; i++) v[i] = -1; return 1; } return 0; }
    if (st.st_mtime == *mt) return 0;
    *mt = st.st_mtime;
    FILE *f = fopen(path, "r");
    for (int i = 0; i < n; i++) v[i] = -1;
    if (f) { for (int i = 0; i < n; i++) if (fscanf(f, "%d", &v[i]) != 1) { v[i] = -1; break; } fclose(f); }
    return 1;
}

static void probe(void)
{
    FILE *f = fopen("/tmp/isp_probe.txt", "w");
    if (!f) return;
    static const char *isp[] = { "MI_ISP_GetBrightness", "MI_ISP_GetContrast", "MI_ISP_GetSaturation", "MI_ISP_GetSharpness" };
    static unsigned char buf[2048];
    for (int k = 0; k < 4; k++) {
        fn_get g = (fn_get)mi(isp[k]);
        if (!g) { fprintf(f, "%s missing\n", isp[k]); continue; }
        memset(buf, 0xA5, sizeof buf);
        int r = g(0, buf), last = -1;
        for (int i = 0; i < (int)sizeof buf; i++) if (buf[i] != 0xA5) last = i;
        fprintf(f, "%s ret=%d size~%d:", isp[k], r, last + 1);
        for (int i = 0; i < 24 && i * 4 < last + 1; i++) fprintf(f, " %u", ((u32 *)buf)[i]);
        fprintf(f, "\n");
    }
    for (int c = 0; c < 4; c += 3) {
        fn_get g = (fn_get)mi("MI_VENC_GetChnAttr");
        if (!g) break;
        memset(buf, 0, sizeof buf);
        int r = g(c, buf);
        fprintf(f, "venc %d ret=%d:", c, r);
        for (int i = 0; i < 26; i++) fprintf(f, " %u", ((u32 *)buf)[i]);
        fprintf(f, "\n");
    }
    typedef int (*fn_gv)(int, int *);
    fn_gv gv = (fn_gv)mi("MI_AI_GetVolume");
    int v = 0;
    if (gv) fprintf(f, "ai volume ret=%d v=%d (set by fetch_av: %d)\n", gv(0, &v), v, g_mic_def);
    dump_rc(f);
    fclose(f);
}

/* encoder quality on channels 0 (main) and 3 (sub). MI_VENC_SetChnAttr refuses (-1) while the
 * channel runs, so the level is put into the attributes when fetch_av creates the channel
 * (cam.cgi ?vq= restarts fetch_av). */
static int read_vq(void)
{
    int lv = 0;
    FILE *f = fopen("/mnt/data/etc/vq", "r");
    if (f) { if (fscanf(f, "%d", &lv) != 1) lv = 0; fclose(f); }
    return lv < 0 ? 0 : lv > 3 ? 3 : lv;
}

/* per level: min I QP, min P QP, bitrate ceiling in eighths of Xiaomi's (2 Mbps main / 500 kbps sub).
 * Measured main stream: 0 about 0.33 Mbps, 1 about 1 Mbps, 3 about 3 Mbps (at its ceiling, ~1 s lag) */
static const u32 g_vq[4][3] = { { 24, 32, 8 }, { 22, 27, 10 }, { 21, 25, 9 }, { 20, 24, 12 } };

int MI_VENC_CreateChn(u32 chn, void *attr)
{
    typedef int (*fn_c)(u32, void *);
    static fn_c real;
    if (!real) real = (fn_c)dlsym(RTLD_NEXT, "MI_VENC_CreateChn");
    if (!real) return -1;
    u32 *a = attr;
    int lv = read_vq();
    /* only touch the layout learned from venc_VencChnAttrSet (H.265 VBR: Xiaomi's 48/24/48/32) */
    if (lv && a && a[12] >= 100000 && a[12] <= 8000000 && a[13] == 48 && a[14] == 24 && a[15] == 48 && a[16] == 32) {
        static u32 copy[64];
        memcpy(copy, a, sizeof copy);
        copy[12] = a[12] * g_vq[lv][2] / 8;
        copy[14] = g_vq[lv][0];
        copy[16] = g_vq[lv][1];
        FILE *log = fopen("/tmp/vq.log", "a");
        if (log) { fprintf(log, "create chn %u level %d: max %u kbps, min QP I %u P %u\n", chn, lv, copy[12] / 1000, copy[14], copy[16]); fclose(log); }
        return real(chn, copy);
    }
    return real(chn, attr);
}

static void dump_rc(FILE *f)
{
    fn_get g = (fn_get)mi("MI_VENC_GetRcParamEx");
    static u32 b[256];
    for (int c = 0; g && c < 4; c += 3) {
        memset(b, 0xA5, sizeof b);
        int r = g(c, b), last = -1;
        for (int i = 0; i < (int)sizeof b; i++) if (((unsigned char *)b)[i] != 0xA5) last = i;
        fprintf(f, "rcparam %d ret=%d size~%d:", c, r, last + 1);
        for (int i = 0; i < 40 && i * 4 < last + 1; i++) fprintf(f, " %d", (int)b[i]);
        fprintf(f, "\n");
    }
}

/* brightness / contrast / saturation: manual value, or back to what the IQ file set */
static void apply_isp(const int *v)
{
    /* saturation is not here: its struct is 472 bytes of tables, not this simple shape */
    static const char *nm[2][2] = { { "MI_ISP_GetBrightness", "MI_ISP_SetBrightness" },
                                    { "MI_ISP_GetContrast",   "MI_ISP_SetContrast" } };
    static isp_lv orig[2];
    static int have[2];
    FILE *log = fopen("/tmp/vq.log", "a");
    for (int k = 0; k < 2; k++) {
        fn_get get = (fn_get)mi(nm[k][0]);
        fn_isp_set set = (fn_isp_set)mi(nm[k][1]);
        if (!get || !set) continue;
        isp_lv cur;
        memset(&cur, 0, sizeof cur);
        if (get(0, &cur)) continue;
        if (!have[k] || g_isp_reapply) {
            /* what is set now is the IQ file's (we never leave it in manual when v = -1) */
            if (!have[k] || cur.w[1] == 0) { orig[k] = cur; have[k] = 1; }
        }
        isp_lv want = orig[k];
        if (v[k] >= 0) {
            int x = v[k] > 100 ? 100 : v[k];
            want.w[0] = 1; want.w[1] = 1; want.w[18] = (u32)x;
        }
        if (!memcmp(&want, &cur, sizeof cur)) continue;
        int r = set(0, want);
        if (log) fprintf(log, "%s %d -> %d\n", nm[k][1], v[k], r);
    }
    if (log) fclose(log);
}

static void apply_mic(int lv)
{
    if (g_mic_def == 1000) return;
    fn_vol set = (fn_vol)mi("MI_AI_SetVolume");
    if (!set) return;
    if (lv < 0 || lv > 10) lv = 5;
    int r = set(0, g_mic_def + (lv - 5) * 3);
    FILE *log = fopen("/tmp/vq.log", "a");
    if (log) { fprintf(log, "mic level %d: %d dB -> %d\n", lv, g_mic_def + (lv - 5) * 3, r); fclose(log); }
}

static void settings_tick(void)
{
    static long last;
    static int probed;
    static time_t mt_img, mt_mic;
    static int img[2] = { -1, -1 }, mic[1] = { -1 };
    long now = (long)time(NULL);
    if (now == last) return;
    last = now;
    if (!probed) { probed = 1; probe(); }
    int img_changed = file_ints("/mnt/data/etc/img", &mt_img, img, 2);
    if (img_changed || g_isp_reapply) { apply_isp(img); g_isp_reapply = 0; }
    if (file_ints("/mnt/data/etc/mic_vol", &mt_mic, mic, 1)) apply_mic(mic[0]);
}

/* fetch_av sets the microphone level once at start: remember it, then use ours */
int MI_AI_SetVolume(int dev, int db)
{
    static fn_vol real;
    if (!real) real = (fn_vol)dlsym(RTLD_NEXT, "MI_AI_SetVolume");
    if (!real) return -1;
    if (g_mic_def == 1000) {
        g_mic_def = db;
        int lv = 5;
        FILE *f = fopen("/mnt/data/etc/mic_vol", "r");
        if (f) { if (fscanf(f, "%d", &lv) != 1) lv = 5; fclose(f); }
        if (lv < 0 || lv > 10) lv = 5;
        db += (lv - 5) * 3;
    }
    return real(dev, db);
}

/* day/night switch reloads the IQ file: put our picture settings back afterwards */
int Mstar_set_isp_dnmode(int mode)
{
    typedef int (*fn1)(int);
    static fn1 real;
    if (!real) real = (fn1)dlsym(RTLD_NEXT, "Mstar_set_isp_dnmode");
    if (!real) return -1;
    int r = real(mode);
    g_isp_reapply = 1;
    return r;
}

int MI_OSD_UpdateYuvWidget(u32 a0, u32 a1, u32 a2, u32 a3, u32 a4, u32 a5, u32 a6, u32 a7)
{
    REAL(MI_OSD_UpdateYuvWidget);
    settings_tick();
    for (int i = 0; i < 2; i++) {
        struct osd *o = &g_osd[i];
        if (!o->buf) continue;
        if (a0 == o->handle) {
            refresh(o);
            return real(a0, (u32)(uintptr_t)o->buf, o->w * o->h * 3 / 2, (u32)(uintptr_t)o->pos, o->w, o->h, a6, a7);
        }
        if (a0 == o->logo && a1 && a2) memset((void *)(uintptr_t)a1, 0, a2);
    }
    return real(a0, a1, a2, a3, a4, a5, a6, a7);
}

/* ───────────── speaker (two-way talk) ───────────── */
/* While /tmp/playlog.on exists, every play_sound(buf, len) that fetch_av makes is timed and
 * logged to /tmp/playlog (to see why talk audio comes out choppy). */
static long now_us(void)
{
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000000L + t.tv_nsec / 1000;
}

/* Speaker volume: level 0..10 in /mnt/data/etc/spk_vol (written by cam.cgi ?vol=), applied with
 * MI_AO_SetVolume(dev 0, dB) at the start of each burst of sound (first play_sound after 1 s
 * without any), never in the middle of one, so it cannot click mid-speech.
 * Xiaomi's default is -7 dB = level 6; no file = leave it alone. */
static const int g_vol_db[11] = { -30, -24, -19, -15, -12, -9, -7, -5, -3, 0, 4 };
static long now_us(void);
static void apply_volume(void)
{
    static long last_play;
    static time_t mtime;
    static int db = 1000;
    long t = now_us(), idle = t - last_play;
    last_play = t;
    if (idle < 1000000) return;
    struct stat st;
    if (stat("/mnt/data/etc/spk_vol", &st)) return;
    int changed = st.st_mtime != mtime;
    if (changed) {
        mtime = st.st_mtime;
        FILE *f = fopen("/mnt/data/etc/spk_vol", "r");
        int lv = 6;
        if (f) { if (fscanf(f, "%d", &lv) != 1) lv = 6; fclose(f); }
        if (lv < 0) lv = 0;
        if (lv > 10) lv = 10;
        db = g_vol_db[lv];
    }
    typedef int (*fnv)(int, int);
    static fnv setvol;
    if (!setvol) setvol = (fnv)dlsym(RTLD_DEFAULT, "MI_AO_SetVolume");
    if (setvol && db != 1000) setvol(0, db);
}

int play_sound(void *buf, int len)
{
    typedef int (*fn2)(void *, int);
    static fn2 real;
    if (!real) real = (fn2)dlsym(RTLD_NEXT, "play_sound");
    if (!real) return -1;
    apply_volume();
    if (access("/tmp/playlog.on", F_OK)) return real(buf, len);
    long t0 = now_us();
    int r = real(buf, len);
    long t1 = now_us();
    FILE *f = fopen("/tmp/playlog", "a");
    if (f) {
        const short *s = (const short *)buf;
        fprintf(f, "%ld.%03ld len=%d dur=%ldus ret=%d s0=%d s1=%d\n", (t0 / 1000) % 100000, t0 % 1000, len, t1 - t0, r, len > 1 ? s[0] : 0, len > 3 ? s[1] : 0);
        fclose(f);
    }
    return r;
}

/* While /tmp/noaec exists, fetch_av's echo canceller is not switched on for speaker playback
 * (test: is AEC what makes talk audio choppy?). Calls are logged to /tmp/playlog. */
static int pass4(const char *name, u32 a, u32 b, u32 c, u32 d)
{
    typedef int (*fn4)(u32, u32, u32, u32);
    fn4 real = (fn4)dlsym(RTLD_NEXT, name);
    int skip = !access("/tmp/noaec", F_OK);
    if (!access("/tmp/playlog.on", F_OK)) {
        FILE *f = fopen("/tmp/playlog", "a");
        if (f) { fprintf(f, "%s(%u,%u)%s\n", name, a, b, skip ? " skipped" : ""); fclose(f); }
    }
    if (skip || !real) return 0;
    return real(a, b, c, d);
}
int enable_aec(u32 a, u32 b, u32 c, u32 d) { return pass4("enable_aec", a, b, c, d); }
int disable_aec(u32 a, u32 b, u32 c, u32 d) { return pass4("disable_aec", a, b, c, d); }
