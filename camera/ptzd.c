/*
 * ptzd: pan/tilt daemon for the Xiaomi MJSXJ02CM, a replacement for motord.
 *
 * motord can only do "move N steps" and cannot cut a move short, so a joystick has to be faked
 * with short moves that stop and start. libdevice_kit.so also has a run mode:
 *   motor_X_start(dir)   switch the driver on, direction 1 = position up / 0 = down
 *   motor_X_move()       one step (a pulse, then 50 ms), the library counts the position
 *   motor_X_stop()       switch the driver off
 * ptzd uses that, so a held joystick runs without breaks and a release stops within one step.
 *
 * Commands: one line written to /tmp/motor/event (same file as motord, read on close-after-write):
 *   pan|tilt forward|reverse N   counted move (camctl.sh goto/home); writes /tmp/motor/status
 *                                ("0") when done or when a newer command replaced it
 *   run left|right|up|down|upleft|upright|downleft|downright   joystick: run until "stop", until no "run" has come for RUN_KEEP_MS
 *                                (lost release), or until the end of the range. At least
 *                                TAP_STEPS steps, so a short tap still moves a little.
 *   stop                         end a run
 * Unknown words are ignored (motord crashed on them).
 *
 * Position: H/V steps from the calibrated 0 0 (H+ = view turns left, V+ = up), written to
 * /tmp/motor/pos after every step. Same 0 0 as motord: --calibrate runs motord's exact sequence.
 * Range is kept to H -54..73, V -15..20 (past that the motor hits its end stops and loses steps).
 *
 * Build: arm-linux-gnueabihf-gcc -O2 -o ptzd ptzd.c -ldl -lpthread
 */
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/inotify.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#define DIR_MOTOR   "/tmp/motor"
#define EV_FILE     DIR_MOTOR "/event"
#define ST_FILE     DIR_MOTOR "/status"
#define POS_FILE    DIR_MOTOR "/pos"
#define READY_FILE  DIR_MOTOR "/ready"

#define HMIN (-54)
#define HMAX 73
#define VMIN (-15)
#define VMAX 20
#define TAP_STEPS   3
#define RUN_KEEP_MS 800

typedef int (*fn0_t)(void);
typedef int (*fn1_t)(int);

static fn0_t m_init, m_exit;
static fn1_t h_dir, h_dist, h_start, v_dir, v_dist, v_start;
static fn0_t h_pos, h_move, h_stop, v_pos, v_move, v_stop;
static fn1_t v_setpos;
static int (*spi_rd)(int reg, uint16_t *val);
static int (*spi_wr)(int reg, int val);

/* the newest command; the worker compares seq to notice a new one */
enum { C_NONE, C_COUNT, C_RUN, C_STOP };
static pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t cv = PTHREAD_COND_INITIALIZER;
static unsigned long seq;
static int c_kind, c_dh, c_dv, c_n;             /* dh/dv: -1 0 1 (H+ = left, V+ = up) */
static long long c_time;                         /* when the newest command came (ms) */

static int H, V;

static long long now_ms(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long long)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

static void write_file(const char *path, const char *text)
{
    char tmp[64];
    snprintf(tmp, sizeof tmp, "%s.tmp", path);
    FILE *f = fopen(tmp, "w");
    if (!f) return;
    fputs(text, f);
    fclose(f);
    rename(tmp, path);
}

static void write_pos(void)
{
    char b[32];
    snprintf(b, sizeof b, "%d %d\n", H, V);
    write_file(POS_FILE, b);
}

static void write_status(int st)
{
    write_file(ST_FILE, st ? "1\n" : "0\n");
}

static void *sym(void *lib, const char *name)
{
    void *p = dlsym(lib, name);
    if (!p) { fprintf(stderr, "ptzd: %s missing\n", name); exit(1); }
    return p;
}

/* motord's move, kept exactly (calibration must land on the same 0 0 as before) */
static void old_move(int axis, int dir, int n)
{
    if (axis == 0) { h_dir(dir); h_pos(); h_dist(n); h_move(); h_stop(); }
    else           { v_dir(dir); v_pos(); v_dist(n); v_move(); v_stop(); }
}

static void calibrate(void)
{
    old_move(0, 1, 156);
    old_move(0, 0, 86);
    old_move(1, 1, 44);
    old_move(1, 0, 20);
    H = 0; V = 0;
    write_pos();
}

/* ---- worker: drives the motors ----------------------------------------------------------- */
/*
 * Diagonal: both motors run at once, without stopping. They sit on one MS41909 driver chip and
 * step on the same VDFZ pulse while their channel is switched on, and each moves by the time it
 * is on: pan 1 step per 50 ms, tilt 1 step per 120 ms (motor_v_move waits that long). So with
 * 50 ms pulses pan counts 1 step a pulse and tilt 5/12 of a step; the tilt is kept in twelfths
 * (Vq) and V is that rounded. (Tried 2026-12-12: pulsing at the tilt pace made pan move 2.4
 * steps a pulse; pan and tilt one step in turn kept count but shook the camera.)
 * motor_X_start switches the other channel off, so the tilt channel is switched on here first
 * (the register bits motor_v_start writes), then motor_h_start; the library's tilt count is set
 * afterwards.
 */
static int Vq;                   /* tilt in 1/12 steps (V = Vq / 12 rounded) */
static int diag_libv, diag_v0;

static int axis_ok(int d, int pos, int lo, int hi)
{
    return d > 0 ? pos < hi : d < 0 ? pos > lo : 0;
}

static int round12(int q)
{
    return q >= 0 ? (q + 6) / 12 : -((-q + 6) / 12);
}

static int motors_start(int mh, int mv)
{
    if (mh && mv) {
        uint16_t r = 0;
        diag_libv = v_pos();
        diag_v0 = V;
        v_dir(mv > 0);
        if (spi_rd(0x24, &r) != 0) return -1;
        r = (r & 0xfd00) | 0x4ff;
        spi_wr(0x24, r);
        return h_start(mh > 0);
    }
    if (mh) return h_start(mh > 0);
    Vq = V * 12;                         /* whole steps from here on */
    return v_start(mv > 0);
}

static void motors_step(int mh, int mv)
{
    if (mh && mv) {
        h_move();                        /* one pulse: pan 1 step, tilt 5/12 */
        H += mh;
        Vq += 5 * mv;
        V = round12(Vq);
    } else if (mh) {
        h_move(); H += mh;
    } else {
        v_move(); V += mv; Vq = V * 12;
    }
    write_pos();
}

static void motors_stop(int mh, int mv, int steps)
{
    (void)steps;
    if (mh && mv) {
        h_stop();
        v_stop();
        int lv = diag_libv + (V - diag_v0);
        if (lv < 0) lv = 0;
        if (lv > 36) lv = 36;
        v_setpos(lv);
    } else if (mh) {
        h_stop();
    } else {
        v_stop();
    }
}
static void *worker(void *arg)
{
    (void)arg;
    unsigned long done_seq = 0;
    for (;;) {
        pthread_mutex_lock(&mu);
        while (seq == done_seq) pthread_cond_wait(&cv, &mu);
        unsigned long my = seq;
        int kind = c_kind, dh = c_dh, dv = c_dv, n = c_n;
        pthread_mutex_unlock(&mu);
        done_seq = my;

        if (kind == C_STOP || kind == C_NONE) continue;

        int counted = kind == C_COUNT;
        int mh = 0, mv = 0;               /* what the motors run right now (0 0 = stopped) */
        int steps = 0, run_steps = 0;
        for (;;) {
            /* a newer command? */
            pthread_mutex_lock(&mu);
            int changed = seq != my;
            int nk = c_kind, ndh = c_dh, ndv = c_dv;
            long long last = c_time;
            if (changed) {
                if (kind == C_RUN && nk == C_RUN && ndh == dh && ndv == dv) {
                    my = seq;              /* same direction again: keep running, no break */
                    changed = 0;
                } else if (kind == C_RUN && nk == C_STOP && steps < TAP_STEPS) {
                    changed = 0;           /* a tap: finish the minimum first, then stop */
                    n = TAP_STEPS;
                    kind = C_COUNT;
                    my = seq;
                }
            }
            pthread_mutex_unlock(&mu);
            if (changed) break;
            if (kind == C_RUN && steps >= TAP_STEPS && now_ms() - last > RUN_KEEP_MS) break;
            if (kind == C_COUNT && steps >= n) break;
            /* at the end of one axis a diagonal goes on along the other */
            int eh = axis_ok(dh, H, HMIN, HMAX) ? dh : 0;
            int ev = axis_ok(dv, V, VMIN, VMAX) ? dv : 0;
            if (!eh && !ev) break;
            if (eh != mh || ev != mv) {
                if (mh || mv) motors_stop(mh, mv, run_steps);
                mh = mv = 0;
                if (motors_start(eh, ev) != 0) break;
                mh = eh; mv = ev; run_steps = 0;
            }
            motors_step(mh, mv);
            steps++;
            run_steps++;
        }
        if (mh || mv) motors_stop(mh, mv, run_steps);
        done_seq = my;
        /* a counted move is over (done or replaced): release camctl.sh waiting on status */
        if (counted) write_status(0);
    }
    return NULL;
}

/* ---- main: reads commands ------------------------------------------------------------------ */

static void handle(char *line)
{
    char a[16] = "", b[16] = "";
    int n = 0;
    if (sscanf(line, "%15s %15s %d", a, b, &n) < 1) return;
    int kind = C_NONE, dh = 0, dv = 0;
    if (!strcmp(a, "pan") || !strcmp(a, "tilt")) {
        int d;
        if (!strcmp(b, "forward")) d = 1;
        else if (!strcmp(b, "reverse")) d = -1;
        else return;
        if (a[0] == 't') dv = d; else dh = d;
        if (n <= 0) { write_status(0); return; }
        if (n > 300) n = 300;
        kind = C_COUNT;
    } else if (!strcmp(a, "run")) {
        /* left right up down upleft upright downleft downright */
        if (strstr(b, "left")) dh = 1;           /* H+ = view turns left */
        if (strstr(b, "right")) dh = -1;
        if (!strncmp(b, "up", 2)) dv = 1;
        if (!strncmp(b, "down", 4)) dv = -1;
        if (!dh && !dv) return;
        kind = C_RUN;
    } else if (!strcmp(a, "stop")) {
        kind = C_STOP;
    } else {
        return;
    }
    pthread_mutex_lock(&mu);
    c_kind = kind; c_dh = dh; c_dv = dv; c_n = n; c_time = now_ms();
    seq++;
    pthread_cond_signal(&cv);
    pthread_mutex_unlock(&mu);
}
static void read_event(void)
{
    char buf[128];
    int fd = open(EV_FILE, O_RDONLY);
    if (fd < 0) return;
    ssize_t r = read(fd, buf, sizeof buf - 1);
    close(fd);
    if (r <= 0) return;
    buf[r] = 0;
    char *nl = strchr(buf, '\n');
    if (nl) *nl = 0;
    handle(buf);
}

int main(int argc, char **argv)
{
    void *lib = dlopen("libdevice_kit.so", RTLD_NOW);
    if (!lib) { fprintf(stderr, "ptzd: %s\n", dlerror()); return 1; }
    m_init = (fn0_t)sym(lib, "motor_init");
    m_exit = (fn0_t)sym(lib, "motor_exit");
    h_dir = (fn1_t)sym(lib, "motor_h_dir_set");
    h_dist = (fn1_t)sym(lib, "motor_h_dist_set");
    h_start = (fn1_t)sym(lib, "motor_h_start");
    h_pos = (fn0_t)sym(lib, "motor_h_position_get");
    h_move = (fn0_t)sym(lib, "motor_h_move");
    h_stop = (fn0_t)sym(lib, "motor_h_stop");
    v_dir = (fn1_t)sym(lib, "motor_v_dir_set");
    v_dist = (fn1_t)sym(lib, "motor_v_dist_set");
    v_start = (fn1_t)sym(lib, "motor_v_start");
    v_pos = (fn0_t)sym(lib, "motor_v_position_get");
    v_move = (fn0_t)sym(lib, "motor_v_move");
    v_stop = (fn0_t)sym(lib, "motor_v_stop");
    v_setpos = (fn1_t)sym(lib, "motor_v_position_set");
    spi_rd = (int (*)(int, uint16_t *))sym(lib, "spi_read");
    spi_wr = (int (*)(int, int))sym(lib, "spi_write");

    mkdir(DIR_MOTOR, 0755);
    unlink(READY_FILE);
    m_init();
    if (argc > 1 && !strcmp(argv[1], "--calibrate")) {
        calibrate();
    } else {
        FILE *f = fopen(POS_FILE, "r");      /* restarted without calibration: trust the file */
        if (f) { if (fscanf(f, "%d %d", &H, &V) != 2) H = V = 0; fclose(f); }
    }
    Vq = V * 12;
    write_file(READY_FILE, "1\n");

    int fd = open(EV_FILE, O_WRONLY | O_CREAT, 0644);
    if (fd >= 0) close(fd);
    int in = inotify_init();
    if (in < 0 || inotify_add_watch(in, EV_FILE, IN_CLOSE_WRITE) < 0) {
        fprintf(stderr, "ptzd: inotify failed\n");
        return 1;
    }

    pthread_t th;
    pthread_create(&th, NULL, worker, NULL);

    char evbuf[4096];
    for (;;) {
        ssize_t r = read(in, evbuf, sizeof evbuf);
        if (r < 0 && errno == EINTR) continue;
        if (r <= 0) break;
        read_event();
    }
    m_exit();
    return 0;
}
