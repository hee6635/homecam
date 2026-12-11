/*
 * osdhook.so - LD_PRELOAD shim for fetch_av (probe build).
 *
 * Logs every MI_OSD_* call that libboardav makes (arguments and the
 * memory behind pointer arguments) to /tmp/osdhook.log, then forwards
 * the call unchanged. Used to learn the widget format before replacing
 * the time stamp drawing.
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <stdio.h>
#include <stdint.h>
#include <string.h>
#include <stdarg.h>
#include <pthread.h>
#include <unistd.h>

typedef uint32_t u32;
typedef int (*fn8)(u32, u32, u32, u32, u32, u32, u32, u32);

static pthread_mutex_t g_lk = PTHREAD_MUTEX_INITIALIZER;
static FILE *g_log;

static void logf_(const char *fmt, ...)
{
    if (!g_log) {
        g_log = fopen("/tmp/osdhook.log", "a");
        if (!g_log) return;
        setvbuf(g_log, NULL, _IOLBF, 0);
    }
    va_list ap;
    va_start(ap, fmt);
    vfprintf(g_log, fmt, ap);
    va_end(ap);
}

/* Safe read of our own memory: fails cleanly for bad pointers. */
static int g_pipe[2] = { -1, -1 };
static int peek(u32 addr, void *dst, size_t n)
{
    /* write() from a bad pointer returns EFAULT instead of crashing */
    if (g_pipe[0] < 0 && pipe(g_pipe) != 0) return 0;
    unsigned char *d = dst;
    while (n) {
        size_t c = n > 4096 ? 4096 : n;
        if (write(g_pipe[1], (void *)(uintptr_t)addr, c) != (ssize_t)c) return 0;
        if (read(g_pipe[0], d, c) != (ssize_t)c) return 0;
        d += c; addr += c; n -= c;
    }
    return 1;
}

static void dump_ptr(int i, u32 v, size_t n)
{
    unsigned char b[256];
    if (v < 0x10000 || n > sizeof b || !peek(v, b, n)) return;
    logf_("    a%d@%08x:", i, v);
    for (size_t k = 0; k < n; k++) logf_("%s%02x", (k % 32) ? " " : "\n      ", b[k]);
    logf_("\n");
}

/* Dump a big buffer once to a file for offline inspection. */
static void save_buf(const char *tag, u32 addr, size_t n)
{
    static unsigned char tmp[4096];
    char path[96];
    snprintf(path, sizeof path, "/tmp/osd_%s_%08x.bin", tag, addr);
    FILE *f = fopen(path, "wb");
    if (!f) return;
    size_t done = 0;
    while (done < n) {
        size_t c = n - done > sizeof tmp ? sizeof tmp : n - done;
        if (!peek(addr + done, tmp, c)) break;
        fwrite(tmp, 1, c, f);
        done += c;
    }
    fclose(f);
    logf_("    saved %zu bytes -> %s\n", done, path);
}

#define HOOK(name)                                                              \
    int name(u32 a0, u32 a1, u32 a2, u32 a3, u32 a4, u32 a5, u32 a6, u32 a7)    \
    {                                                                           \
        static fn8 real;                                                        \
        static int calls;                                                       \
        if (!real) real = (fn8)dlsym(RTLD_NEXT, #name);                         \
        u32 a[8] = { a0, a1, a2, a3, a4, a5, a6, a7 };                          \
        pthread_mutex_lock(&g_lk);                                              \
        int verbose = calls++ < 12;                                             \
        if (verbose) {                                                          \
            logf_("%s #%d args %08x %08x %08x %08x %08x %08x %08x %08x\n", #name, calls, \
                  a0, a1, a2, a3, a4, a5, a6, a7);                                      \
            for (int i = 0; i < 8; i++) dump_ptr(i, a[i], 64);                  \
            extra_##name(a, calls);                                             \
        }                                                                       \
        pthread_mutex_unlock(&g_lk);                                            \
        tweak_##name(a);                                                        \
        int r = real ? real(a[0], a[1], a[2], a[3], a[4], a[5], a[6], a[7]) : -1; \
        if (verbose) {                                                          \
            pthread_mutex_lock(&g_lk);                                          \
            logf_("  -> %d\n", r);                                              \
            for (int i = 0; i < 4; i++) dump_ptr(i, a[i], 16);                  \
            pthread_mutex_unlock(&g_lk);                                        \
        }                                                                       \
        return r;                                                               \
    }

static void extra_none(u32 *a, int calls) { (void)a; (void)calls; }

/* For YUV widget updates, save the pointed-to structures' first pointer
 * targets (the pixel buffer is probably referenced from a struct). */
static void extra_yuv(u32 *a, int calls)
{
    /* Create: a2 = pixel buffer, a3 = size. Update: a1 = buffer, a2 = size */
    char tag[32];
    if (calls > 4) return;
    snprintf(tag, sizeof tag, "n%d", calls);
    if (a[3] > 0 && a[3] < 0x40000 && a[2] > 0x10000) save_buf(tag, a[2], a[3]);
    if (a[2] > 0 && a[2] < 0x40000 && a[1] > 0x10000) save_buf(tag, a[1], a[2]);
}

/* Experiment: rect colour 0x80 instead of 0xff; main time widget gets test bands */
static void tweak_none(u32 *a) { (void)a; }
static void tweak_rect(u32 *a)
{
    static u32 rect[2][4];
    static int n;
    u32 *r = rect[n++ & 1];
    memcpy(r, (void *)(uintptr_t)a[2], 16);
    r[2] = 2; r[3] = 2;              /* shrink the black box to 2x2 */
    a[2] = (u32)(uintptr_t)r;
}
static void probe_getters(void)
{
    static const char *names[] = { "MI_OSD_GetAlphaConfig", "MI_OSD_GetColorKeyConfig",
                                    "MI_OSD_GetPalette", "MI_OSD_GetInvertColor" };
    for (int n = 0; n < 4; n++) {
        fn8 f = (fn8)dlsym(RTLD_DEFAULT, names[n]);
        if (!f) { logf_("%s: not found\n", names[n]); continue; }
        for (int chn = 0; chn < 4; chn += 3) {
            static u32 buf[2048];
            for (int i = 0; i < 2048; i++) buf[i] = 0xa5a5a5a5;
            int r = f(chn, (u32)(uintptr_t)buf, 0, 0, 0, 0, 0, 0);
            int last = -1;
            for (int i = 0; i < 2048; i++) if (buf[i] != 0xa5a5a5a5) last = i;
            logf_("%s(chn=%d, buf) -> %d, words changed up to %d:\n ", names[n], chn, r, last);
            for (int i = 0; i <= last && i < 64; i++) logf_(" %08x", buf[i]);
            logf_("\n");
        }
    }
}
static void tweak_upd(u32 *a)
{
    static int probed;
    (void)probed;
    if (a[4] != 420 || a[5] != 48) return;
    unsigned char *y = (unsigned char *)(uintptr_t)a[1];
    unsigned char *uv = y + 420 * 48;
    static const unsigned char band[8][3] = {
        { 0, 128, 128 }, { 1, 128, 128 }, { 8, 128, 128 }, { 0, 0, 0 },
        { 16, 0, 0 }, { 255, 255, 255 }, { 0, 255, 255 }, { 235, 128, 128 } };
    for (int r = 0; r < 48; r++)
        for (int x = 0; x < 416; x++) {
            const unsigned char *b = band[x / 52];
            y[r * 420 + x] = b[0];
            if (!(r & 1)) { uv[(r / 2) * 420 + (x & ~1)] = b[1]; uv[(r / 2) * 420 + (x | 1)] = b[2]; }
        }
}
#define tweak_MI_OSD_CreateYuvWidget     tweak_none
#define tweak_MI_OSD_UpdateYuvWidget     tweak_upd
#define tweak_MI_OSD_CreateRectWidgetEx  tweak_rect
#define tweak_MI_OSD_UpdateRectWidget    tweak_none
#define tweak_MI_OSD_SetWidgetVisible    tweak_none
#define tweak_MI_OSD_DestroyWidget       tweak_none

#define extra_MI_OSD_CreateYuvWidget     extra_yuv
#define extra_MI_OSD_UpdateYuvWidget     extra_yuv
#define extra_MI_OSD_CreateRectWidgetEx  extra_none
#define extra_MI_OSD_UpdateRectWidget    extra_none
#define extra_MI_OSD_SetWidgetVisible    extra_none
#define extra_MI_OSD_DestroyWidget       extra_none

HOOK(MI_OSD_CreateYuvWidget)
HOOK(MI_OSD_UpdateYuvWidget)
HOOK(MI_OSD_CreateRectWidgetEx)
HOOK(MI_OSD_UpdateRectWidget)
HOOK(MI_OSD_SetWidgetVisible)
HOOK(MI_OSD_DestroyWidget)

__attribute__((constructor)) static void init(void)
{
    logf_("osdhook loaded in pid %d\n", getpid());
}
