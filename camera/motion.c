/*
 * motion.c - motion level from the encoder's output size (included by camrtsp.c).
 *
 * A still scene gives small P-frames; movement makes them grow. Every second:
 *   avg   = mainstream P-frame bytes per frame (so 20 fps by day and 10 fps by night compare)
 *   base  = slow average of avg while nothing moves (adapts to light, noise, night mode)
 *   level = avg / base * 50, capped at 255   (50 = normal, 100 = twice as busy)
 * While the camera turns (ptzd writes /tmp/motor/pos per step) the level is 0.
 *
 * Files:
 *   /tmp/motion_live        last 600 s of levels, 1 byte each, oldest first
 *   /tmp/motion_state       "level base thr active since" (text)
 *   /tmp/act_today          today's 10 s bins (8640 bytes, max level per bin)
 *   /mnt/data/act/YYYYMMDD  the same, flushed every 15 min and at midnight (kept 14 days)
 *   /mnt/data/act/YYYYMMDD.ev  one line per motion event: "start end peak" (epoch seconds)
 * Config /mnt/data/etc/motion.conf (reread when it changes):
 *   on=0|1  thr=LEVEL  post=SECONDS  notify=0|1  gap=SECONDS  hook=http://host:port/api/webhook/ID
 * When on and a hook is set, every event start POSTs {"dur":60,"notify":0|1} to the hook
 * (Home Assistant webhook automation -> camera.record), again every ~57 s while it goes on.
 */
#include <dirent.h>
#include <sys/stat.h>
#include <sys/time.h>

#define MO_CONF   "/mnt/data/etc/motion.conf"
#define MO_DIR    "/mnt/data/act"
#define MO_BINS   8640
#define MO_LIVE   600
#define MO_CHUNK  60

static volatile uint32_t mo_bytes, mo_frames;

/* called on the libev thread for every mainstream frame */
static void motion_frame(int len, int key)
{
    if (key) return;
    mo_bytes += (uint32_t)len;
    mo_frames++;
}

static struct {
    int on, thr, post, notify, gap;
    char host[64], path[160];
    int port;
    time_t mtime;
} mc = { 0, 100, 30, 0, 300, "", "", 80, 0 };

static void mo_read_conf(void)
{
    struct stat st;
    if (stat(MO_CONF, &st) != 0) { mc.on = 0; mc.host[0] = 0; mc.mtime = 0; return; }
    if (st.st_mtime == mc.mtime) return;
    mc.mtime = st.st_mtime;
    FILE *f = fopen(MO_CONF, "r");
    if (!f) return;
    char line[256];
    mc.on = 0; mc.host[0] = 0;
    while (fgets(line, sizeof line, f)) {
        line[strcspn(line, "\r\n")] = 0;
        char *v = strchr(line, '=');
        if (!v) continue;
        *v++ = 0;
        if (!strcmp(line, "on")) mc.on = atoi(v);
        else if (!strcmp(line, "thr")) { int t = atoi(v); if (t >= 55 && t <= 250) mc.thr = t; }
        else if (!strcmp(line, "post")) { int p = atoi(v); if (p >= 5 && p <= 600) mc.post = p; }
        else if (!strcmp(line, "notify")) mc.notify = atoi(v);
        else if (!strcmp(line, "gap")) { int g = atoi(v); if (g >= 0) mc.gap = g; }
        else if (!strcmp(line, "hook") && !strncmp(v, "http://", 7)) {
            char *h = v + 7, *slash = strchr(h, '/');
            if (!slash) continue;
            snprintf(mc.path, sizeof mc.path, "%s", slash);
            *slash = 0;
            char *colon = strchr(h, ':');
            mc.port = 80;
            if (colon) { *colon = 0; mc.port = atoi(colon + 1); }
            snprintf(mc.host, sizeof mc.host, "%s", h);
        }
    }
    fclose(f);
    LOG("motion: on=%d thr=%d post=%d notify=%d hook=%s", mc.on, mc.thr, mc.post, mc.notify, mc.host[0] ? "set" : "none");
}

struct mo_post { char host[64], path[160]; int port; char body[96]; };

static void *mo_post_thread(void *arg)
{
    struct mo_post *p = arg;
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    if (fd >= 0) {
        struct sockaddr_in a;
        memset(&a, 0, sizeof a);
        a.sin_family = AF_INET;
        a.sin_port = htons((uint16_t)p->port);
        struct timeval tv = { 4, 0 };
        setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof tv);
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv);
        if (inet_aton(p->host, &a.sin_addr) && connect(fd, (struct sockaddr *)&a, sizeof a) == 0) {
            char req[512];
            int n = snprintf(req, sizeof req,
                "POST %s HTTP/1.1\r\nHost: %s:%d\r\nContent-Type: application/json\r\nContent-Length: %d\r\nConnection: close\r\n\r\n%s",
                p->path, p->host, p->port, (int)strlen(p->body), p->body);
            if (send(fd, req, n, 0) == n) {
                char resp[64] = "";
                int r = recv(fd, resp, sizeof resp - 1, 0);
                if (r > 0) resp[r] = 0;
                char *eol = strchr(resp, '\r');
                if (eol) *eol = 0;
                LOG("motion: hook %s -> %s", p->body, resp);
            }
        } else LOG("motion: hook connect failed");
        close(fd);
    }
    free(p);
    return NULL;
}

static void mo_hook(int notify)
{
    if (!mc.host[0]) return;
    struct mo_post *p = malloc(sizeof *p);
    if (!p) return;
    snprintf(p->host, sizeof p->host, "%s", mc.host);
    snprintf(p->path, sizeof p->path, "%s", mc.path);
    p->port = mc.port;
    snprintf(p->body, sizeof p->body, "{\"dur\":%d,\"notify\":%d}", MO_CHUNK, notify);
    rec_until_extend(time(NULL) + MO_CHUNK + 10);    /* "recording" while HA records this chunk */
    pthread_t th;
    pthread_attr_t at;
    pthread_attr_init(&at);
    pthread_attr_setdetachstate(&at, PTHREAD_CREATE_DETACHED);
    pthread_attr_setstacksize(&at, 64 * 1024);
    if (pthread_create(&th, &at, mo_post_thread, p) != 0) free(p);
    pthread_attr_destroy(&at);
}

static void mo_write(const char *path, const void *d, int n)
{
    char tmp[96];
    snprintf(tmp, sizeof tmp, "%s.tmp", path);
    FILE *f = fopen(tmp, "w");
    if (!f) return;
    fwrite(d, 1, n, f);
    fclose(f);
    rename(tmp, path);
}

static void mo_day_name(time_t t, char *out, int cap, const char *suffix)
{
    struct tm tm;
    localtime_r(&t, &tm);
    snprintf(out, cap, MO_DIR "/%04d%02d%02d%s", tm.tm_year + 1900, tm.tm_mon + 1, tm.tm_mday, suffix);
}

/* keep 14 days of activity files */
static void mo_prune(time_t now)
{
    char keep[64];
    mo_day_name(now - 14 * 86400, keep, sizeof keep, "");
    const char *cut = keep + strlen(MO_DIR) + 1;
    DIR *d = opendir(MO_DIR);
    if (!d) return;
    struct dirent *e;
    while ((e = readdir(d))) {
        if (e->d_name[0] < '0' || e->d_name[0] > '9') continue;
        if (strncmp(e->d_name, cut, 8) < 0) {
            char p[128];
            snprintf(p, sizeof p, MO_DIR "/%s", e->d_name);
            unlink(p);
        }
    }
    closedir(d);
}

static void *motion_thread(void *arg)
{
    (void)arg;
    static uint8_t bins[MO_BINS], live[MO_LIVE];
    int live_pos = 0;
    double base = 0;
    int day = -1, dirty = 0, above = 0;
    time_t last_flush = time(NULL), ev_start = 0, ev_last = 0, chunk_end = 0, last_notify = 0;
    int ev_peak = 0;
    mkdir(MO_DIR, 0755);

    for (;;) {
        sleep(1);
        time_t now = time(NULL);
        struct tm tm;
        localtime_r(&now, &tm);
        mo_read_conf();

        /* new day: save yesterday, load today (after a restart) */
        if (tm.tm_yday != day) {
            if (day != -1) {
                char p[64];
                mo_day_name(now - 3600, p, sizeof p, "");
                mo_write(p, bins, MO_BINS);
            }
            memset(bins, 0, sizeof bins);
            char p[64];
            mo_day_name(now, p, sizeof p, "");
            FILE *f = fopen(p, "r");
            if (f) { if (fread(bins, 1, MO_BINS, f) != MO_BINS) {} fclose(f); }
            day = tm.tm_yday;
            mo_prune(now);
        }

        uint32_t b = mo_bytes, fr = mo_frames;
        mo_bytes = 0; mo_frames = 0;
        int level = 0;
        struct stat st;
        int turning = stat("/tmp/motor/pos", &st) == 0 && now - st.st_mtime < 4;
        if (fr > 0 && !turning && !g_cam_sleep) {
            double avg = (double)b / fr;
            if (base <= 0) base = avg;
            double r = avg / base;
            level = (int)(r * 50 + 0.5);
            if (level > 255) level = 255;
            /* learn the still scene; follow a lasting change slowly */
            if (r < 1.5) base = base * 0.97 + avg * 0.03;
            else base = base * 0.998 + avg * 0.002;
        }

        live[live_pos] = (uint8_t)level;
        live_pos = (live_pos + 1) % MO_LIVE;
        int bi = (tm.tm_hour * 3600 + tm.tm_min * 60 + tm.tm_sec) / 10;
        if (level > bins[bi]) { bins[bi] = (uint8_t)level; dirty = 1; }

        /* events: 2 s above the threshold starts one, `post` s below ends it */
        above = level >= mc.thr ? above + 1 : 0;
        if (above >= 2) {
            if (!ev_start) {
                ev_start = now - 1;
                ev_peak = 0;
                if (mc.on && !g_cam_sleep && now >= g_block_until) {
                    int nt = mc.notify && (now - last_notify >= mc.gap);
                    if (nt) last_notify = now;
                    mo_hook(nt);
                    chunk_end = now + MO_CHUNK;
                }
            }
            ev_last = now;
        }
        if (ev_start) {
            if (level > ev_peak) ev_peak = level;
            if (now - ev_last >= mc.post) {
                char p[64];
                mo_day_name(ev_start, p, sizeof p, ".ev");
                FILE *f = fopen(p, "a");
                if (f) { fprintf(f, "%ld %ld %d\n", (long)ev_start, (long)(ev_last + mc.post), ev_peak); fclose(f); }
                ev_start = 0;
                chunk_end = 0;
            } else if (chunk_end && now >= chunk_end - 3 && mc.on && !g_cam_sleep) {
                mo_hook(0);                       /* still moving: record the next minute */
                chunk_end += MO_CHUNK;
            }
        }

        /* files for motion.cgi */
        uint8_t ordered[MO_LIVE];
        memcpy(ordered, live + live_pos, MO_LIVE - live_pos);
        memcpy(ordered + MO_LIVE - live_pos, live, live_pos);
        mo_write("/tmp/motion_live", ordered, MO_LIVE);
        FILE *sf = fopen("/tmp/motion_state.tmp", "w");
        if (sf) {
            fprintf(sf, "level=%d\nbase=%d\nthr=%d\nactive=%d\nsince=%ld\non=%d\n", level, (int)base, mc.thr,
                    ev_start ? 1 : 0, (long)ev_start, mc.on);
            fclose(sf);
            rename("/tmp/motion_state.tmp", "/tmp/motion_state");
        }
        if (tm.tm_sec % 10 == 9) mo_write("/tmp/act_today", bins, MO_BINS);
        if (dirty && now - last_flush >= 900) {
            char p[64];
            mo_day_name(now, p, sizeof p, "");
            mo_write(p, bins, MO_BINS);
            dirty = 0;
            last_flush = now;
        }
    }
    return NULL;
}

static void motion_start(void)
{
    pthread_t th;
    pthread_attr_t at;
    pthread_attr_init(&at);
    pthread_attr_setdetachstate(&at, PTHREAD_CREATE_DETACHED);
    pthread_attr_setstacksize(&at, 128 * 1024);
    if (pthread_create(&th, &at, motion_thread, NULL) != 0) LOG("motion: thread failed");
    pthread_attr_destroy(&at);
}
