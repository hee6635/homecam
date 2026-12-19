/*
 * hamqtt: shows the camera in Home Assistant as a device, over MQTT (HA's Mosquitto broker).
 *
 * Uses HA's MQTT discovery, so the entities show up by themselves under one device "홈캠":
 *   움직임 (motion), 움직임 세기, 녹화 중, 보는 사람, 움직임 녹화 (switch), 움직임 알림 (switch),
 *   움직임 민감도 (select), 잠자기 (switch), 상태 LED (select), 위치 (select of the presets),
 *   기본 위치로 / 왼쪽 / 오른쪽 / 위 / 아래 (buttons).
 * Commands go through the same CGIs the app uses (http://127.0.0.1:8081/cgi-bin/...), so the
 * camera behaves exactly the same whichever side asks.
 *
 * Config /mnt/data/etc/mqtt.conf (written by cgi-bin/mqtt.cgi from the app, mode 600):
 *   host=192.168.x.y  port=1883  user=HEX  pass=HEX     (user and password as hex of the text)
 * Reread when it changes. State for the app in /tmp/mqtt_state: ok | auth | down | noconf.
 * The password is never logged or written anywhere else.
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <errno.h>
#include <fcntl.h>
#include <time.h>
#include <signal.h>
#include <pthread.h>
#include <dirent.h>
#include <sys/stat.h>
#include <sys/socket.h>
#include <sys/select.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <arpa/inet.h>

#define CONF   "/mnt/data/etc/mqtt.conf"
#define STATEF "/tmp/mqtt_state"
#define PRESETS "/mnt/data/etc/presets"
#define BASE   "homecam"
#define AVAIL  BASE "/avail"

static int sock = -1;
static pthread_mutex_t wlock = PTHREAD_MUTEX_INITIALIZER;
static volatile int poll_now = 0;

static void set_state(const char *s)
{
    FILE *f = fopen(STATEF ".tmp", "w");
    if (!f) return;
    fprintf(f, "%s\n", s);
    fclose(f);
    rename(STATEF ".tmp", STATEF);
}

/* ---------- small file helpers ---------- */
static int read_file(const char *path, char *buf, int max)
{
    int fd = open(path, O_RDONLY), n;
    if (fd < 0) { buf[0] = 0; return -1; }
    n = read(fd, buf, max - 1);
    close(fd);
    if (n < 0) n = 0;
    buf[n] = 0;
    return n;
}

static void conf_str(const char *path, const char *key, char *out, int max);

/* number after "key=" in a key=value file, or def */
static int conf_int(const char *path, const char *key, int def)
{
    char v[32];
    conf_str(path, key, v, sizeof v);
    if (!((v[0] >= '0' && v[0] <= '9') || (v[0] == '-' && v[1] >= '0' && v[1] <= '9'))) return def;
    return atoi(v);
}

static void conf_str(const char *path, const char *key, char *out, int max)
{
    char buf[1024], pat[40];
    out[0] = 0;
    if (read_file(path, buf, sizeof buf) <= 0) return;
    snprintf(pat, sizeof pat, "\n%s=", key);
    char *p;
    if (!strncmp(buf, pat + 1, strlen(pat + 1))) p = buf + strlen(pat + 1);
    else if ((p = strstr(buf, pat))) p += strlen(pat);
    else return;
    int i = 0;
    while (p[i] && p[i] != '\n' && p[i] != '\r' && i < max - 1) { out[i] = p[i]; i++; }
    out[i] = 0;
}

static int hexval(int c)
{
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
}

static int unhex(const char *in, char *out, int max)
{
    int n = 0;
    while (in[0] && in[1] && n < max - 1) {
        int a = hexval(in[0]), b = hexval(in[1]);
        if (a < 0 || b < 0) break;
        out[n++] = (char)(a * 16 + b);
        in += 2;
    }
    out[n] = 0;
    return n;
}

static int exists(const char *p) { struct stat st; return stat(p, &st) == 0; }

/* ---------- MQTT 3.1.1 (QoS 0 only) ---------- */
static int send_all(const unsigned char *b, int n)
{
    pthread_mutex_lock(&wlock);
    int off = 0;
    while (off < n && sock >= 0) {
        int r = send(sock, b + off, n - off, MSG_NOSIGNAL);
        if (r <= 0) { if (r < 0 && errno == EINTR) continue; break; }
        off += r;
    }
    pthread_mutex_unlock(&wlock);
    return off == n ? 0 : -1;
}

static int put_len(unsigned char *p, int len)
{
    int n = 0;
    do {
        unsigned char d = len % 128;
        len /= 128;
        if (len) d |= 0x80;
        p[n++] = d;
    } while (len);
    return n;
}

static int put_str(unsigned char *p, const char *s, int n)
{
    p[0] = n >> 8; p[1] = n & 0xff;
    memcpy(p + 2, s, n);
    return n + 2;
}

static unsigned char pkt[8192];

static int publish(const char *topic, const char *payload, int retain)
{
    int tl = strlen(topic), pl = strlen(payload);
    int rem = 2 + tl + pl;
    if (rem + 5 > (int)sizeof pkt) return -1;
    int n = 0;
    pkt[n++] = 0x30 | (retain ? 1 : 0);
    n += put_len(pkt + n, rem);
    n += put_str(pkt + n, topic, tl);
    memcpy(pkt + n, payload, pl);
    n += pl;
    return send_all(pkt, n);
}

static int subscribe(const char *topic, int id)
{
    unsigned char b[300];
    int tl = strlen(topic), n = 0;
    b[n++] = 0x82;
    n += put_len(b + n, 2 + 2 + tl + 1);
    b[n++] = id >> 8; b[n++] = id & 0xff;
    n += put_str(b + n, topic, tl);
    b[n++] = 0;
    return send_all(b, n);
}

/* read exactly n bytes, waiting at most ms in total */
static int read_n(unsigned char *b, int n, int ms)
{
    int got = 0;
    while (got < n) {
        fd_set rs; FD_ZERO(&rs); FD_SET(sock, &rs);
        struct timeval tv = { ms / 1000, (ms % 1000) * 1000 };
        int r = select(sock + 1, &rs, 0, 0, &tv);
        if (r <= 0) return -1;
        r = recv(sock, b + got, n - got, 0);
        if (r <= 0) return -1;
        got += r;
    }
    return 0;
}

/* one packet: returns type byte, body in buf (len in *len); -1 on error */
static int read_packet(unsigned char *buf, int max, int *len)
{
    unsigned char h;
    if (read_n(&h, 1, 5000)) return -1;
    int mult = 1, rem = 0, i;
    for (i = 0; i < 4; i++) {
        unsigned char d;
        if (read_n(&d, 1, 5000)) return -1;
        rem += (d & 127) * mult;
        mult *= 128;
        if (!(d & 128)) break;
    }
    if (rem > max) {                     /* too big for us: drop it */
        while (rem > 0) {
            int k = rem > max ? max : rem;
            if (read_n(buf, k, 5000)) return -1;
            rem -= k;
        }
        *len = 0;
        return 0;
    }
    if (rem && read_n(buf, rem, 5000)) return -1;
    *len = rem;
    return h;
}

/* ---------- local HTTP to our CGIs (in a thread, the move CGIs wait for the motors) ---------- */
static void *http_thread(void *arg)
{
    char *path = arg;
    int s = socket(AF_INET, SOCK_STREAM, 0);
    if (s >= 0) {
        struct sockaddr_in a = { 0 };
        a.sin_family = AF_INET;
        a.sin_port = htons(8081);
        a.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        struct timeval tv = { 60, 0 };
        setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv);
        if (connect(s, (struct sockaddr *)&a, sizeof a) == 0) {
            char req[400], junk[512];
            int n = snprintf(req, sizeof req, "GET %s HTTP/1.0\r\nHost: 127.0.0.1\r\n\r\n", path);
            if (send(s, req, n, MSG_NOSIGNAL) == n)
                while (recv(s, junk, sizeof junk, 0) > 0) ;
        }
        close(s);
    }
    free(path);
    poll_now = 1;
    return 0;
}

static void http_get(const char *path)
{
    pthread_t t;
    pthread_attr_t at;
    char *p = strdup(path);
    if (!p) return;
    pthread_attr_init(&at);
    pthread_attr_setdetachstate(&at, PTHREAD_CREATE_DETACHED);
    pthread_attr_setstacksize(&at, 64 * 1024);
    if (pthread_create(&t, &at, http_thread, p)) free(p);
    pthread_attr_destroy(&at);
}

/* nudge the camera a bit: ptzd runs while "run DIR" keeps coming, stops at "stop" */
static void *nudge_thread(void *arg)
{
    const char *dir = arg;
    if (exists("/tmp/motor/ready") && !exists("/tmp/motor/calibrating")) {
        unlink("/tmp/cam_parked");
        FILE *f = fopen("/tmp/motor/event", "w");
        if (f) { fprintf(f, "run %s\n", dir); fclose(f); }
        usleep(450 * 1000);
        f = fopen("/tmp/motor/event", "w");
        if (f) { fprintf(f, "stop\n"); fclose(f); }
    }
    poll_now = 1;
    return 0;
}

static void nudge(const char *dir)
{
    pthread_t t;
    pthread_attr_t at;
    pthread_attr_init(&at);
    pthread_attr_setdetachstate(&at, PTHREAD_CREATE_DETACHED);
    pthread_attr_setstacksize(&at, 32 * 1024);
    pthread_create(&t, &at, nudge_thread, (void *)dir);
    pthread_attr_destroy(&at);
}

/* ---------- presets ---------- */
#define MAXP 16
static struct { char id[24]; int h, v; char name[96]; } pre[MAXP];
static int npre = 0;
static time_t pre_mtime = 0;

static void json_esc(const char *in, char *out, int max)
{
    int n = 0;
    for (; *in && n < max - 7; in++) {
        unsigned char c = *in;
        if (c == '"' || c == '\\') { out[n++] = '\\'; out[n++] = c; }
        else if (c < 0x20) n += snprintf(out + n, max - n, "\\u%04x", c);
        else out[n++] = c;
    }
    out[n] = 0;
}

static int load_presets(void)
{
    struct stat st;
    if (stat(PRESETS, &st) == 0 && st.st_mtime == pre_mtime) return 0;
    pre_mtime = stat(PRESETS, &st) == 0 ? st.st_mtime : 0;
    npre = 0;
    FILE *f = fopen(PRESETS, "r");
    if (!f) return 1;
    char line[300], id[24], hex[200];
    int h, v;
    while (npre < MAXP && fgets(line, sizeof line, f)) {
        if (sscanf(line, "%23s %d %d %199s", id, &h, &v, hex) != 4) continue;
        char raw[96], esc[96];
        unhex(hex, raw, sizeof raw);
        if (!raw[0]) snprintf(raw, sizeof raw, "%s", id);
        json_esc(raw, esc, sizeof esc);
        /* same name twice: keep them apart */
        for (int i = 0; i < npre; i++)
            if (!strcmp(pre[i].name, esc)) { snprintf(esc + strlen(esc), sizeof esc - strlen(esc), " %d", npre + 1); break; }
        snprintf(pre[npre].id, sizeof pre[npre].id, "%s", id);
        snprintf(pre[npre].name, sizeof pre[npre].name, "%s", esc);
        pre[npre].h = h; pre[npre].v = v;
        npre++;
    }
    fclose(f);
    return 1;
}

/* ---------- discovery ---------- */
static const char *DEV =
    "\"dev\":{\"ids\":[\"homecam_cam\"],\"name\":\"홈캠\",\"mf\":\"Xiaomi\",\"mdl\":\"MJSXJ02CM\",\"sw\":\"homecam\"},"
    "\"o\":{\"name\":\"homecam\"},\"avty_t\":\"" AVAIL "\"";

static void disc(const char *comp, const char *obj, const char *name, const char *extra)
{
    char topic[128], body[2048];
    snprintf(topic, sizeof topic, "homeassistant/%s/homecam/%s/config", comp, obj);
    snprintf(body, sizeof body,
             "{\"name\":\"%s\",\"uniq_id\":\"homecam_%s\",\"default_entity_id\":\"%s.homecam_%s\",%s,%s}",
             name, obj, comp, obj, DEV, extra);
    publish(topic, body, 1);
}

static void disc_presets(void)
{
    char ex[1800];
    int n = snprintf(ex, sizeof ex,
                     "\"stat_t\":\"" BASE "/preset\",\"cmd_t\":\"" BASE "/preset/set\",\"ic\":\"mdi:crosshairs-gps\",\"options\":[");
    for (int i = 0; i < npre && n < (int)sizeof ex - 120; i++)
        n += snprintf(ex + n, sizeof ex - n, "%s\"%s\"", i ? "," : "", pre[i].name);
    snprintf(ex + n, sizeof ex - n, "]");
    disc("select", "preset", "위치", ex);
}

static void discovery(void)
{
    disc("binary_sensor", "motion", "움직임",
         "\"stat_t\":\"" BASE "/motion\",\"dev_cla\":\"motion\"");
    disc("sensor", "level", "움직임 세기",
         "\"stat_t\":\"" BASE "/level\",\"stat_cla\":\"measurement\",\"ic\":\"mdi:pulse\"");
    disc("binary_sensor", "rec", "녹화 중",
         "\"stat_t\":\"" BASE "/rec\",\"ic\":\"mdi:record-rec\"");
    disc("sensor", "viewers", "보는 사람",
         "\"stat_t\":\"" BASE "/viewers\",\"unit_of_meas\":\"명\",\"ic\":\"mdi:eye\"");
    disc("switch", "motion_rec", "움직임 녹화",
         "\"stat_t\":\"" BASE "/motion_rec\",\"cmd_t\":\"" BASE "/motion_rec/set\",\"ic\":\"mdi:motion-play\"");
    disc("switch", "notify", "움직임 알림",
         "\"stat_t\":\"" BASE "/notify\",\"cmd_t\":\"" BASE "/notify/set\",\"ic\":\"mdi:bell-ring\"");
    disc("select", "sens", "움직임 민감도",
         "\"stat_t\":\"" BASE "/sens\",\"cmd_t\":\"" BASE "/sens/set\",\"ic\":\"mdi:tune\",\"options\":[\"낮음\",\"보통\",\"높음\"]");
    disc("switch", "sleep", "잠자기",
         "\"stat_t\":\"" BASE "/sleep\",\"cmd_t\":\"" BASE "/sleep/set\",\"ic\":\"mdi:sleep\"");
    disc("select", "led", "상태 LED",
         "\"stat_t\":\"" BASE "/led\",\"cmd_t\":\"" BASE "/led/set\",\"ic\":\"mdi:led-on\",\"options\":[\"끄기\",\"주황\",\"파랑\"]");
    disc("button", "home", "기본 위치로", "\"cmd_t\":\"" BASE "/home/set\",\"ic\":\"mdi:home-import-outline\"");
    disc("button", "left", "왼쪽으로", "\"cmd_t\":\"" BASE "/left/set\",\"ic\":\"mdi:arrow-left-bold\"");
    disc("button", "right", "오른쪽으로", "\"cmd_t\":\"" BASE "/right/set\",\"ic\":\"mdi:arrow-right-bold\"");
    disc("button", "up", "위로", "\"cmd_t\":\"" BASE "/up/set\",\"ic\":\"mdi:arrow-up-bold\"");
    disc("button", "down", "아래로", "\"cmd_t\":\"" BASE "/down/set\",\"ic\":\"mdi:arrow-down-bold\"");
    disc_presets();
}

/* ---------- state ---------- */
#define NST 10
static char last[NST][100];
static time_t last_level = 0;

static void pub_state(int i, const char *topic, const char *val, int force)
{
    if (!force && !strcmp(last[i], val)) return;
    snprintf(last[i], sizeof last[i], "%s", val);
    publish(topic, val, 1);
}

static void poll_state(int force)
{
    const char *MC = "/mnt/data/etc/motion.conf", *MS = "/tmp/motion_state", *CC = "/mnt/data/etc/cam.conf";
    char v[100];
    time_t now = time(0);

    pub_state(0, BASE "/motion", conf_int(MS, "active", 0) ? "ON" : "OFF", force);

    int lv = conf_int(MS, "level", 0);
    if (force || now - last_level >= 10) {
        snprintf(v, sizeof v, "%d", lv);
        pub_state(1, BASE "/level", v, force);
        last_level = now;
    }
    pub_state(2, BASE "/rec", exists("/tmp/rec_on") ? "ON" : "OFF", force);
    {   /* /tmp/viewers is just a number */
        char b[32];
        read_file("/tmp/viewers", b, sizeof b);
        snprintf(v, sizeof v, "%d", atoi(b));
    }
    pub_state(3, BASE "/viewers", v, force);
    pub_state(4, BASE "/motion_rec", conf_int(MC, "on", 0) ? "ON" : "OFF", force);
    pub_state(5, BASE "/notify", conf_int(MC, "notify", 0) ? "ON" : "OFF", force);
    int thr = conf_int(MC, "thr", 100);
    pub_state(6, BASE "/sens", thr >= 125 ? "낮음" : thr <= 87 ? "높음" : "보통", force);
    pub_state(7, BASE "/sleep", exists("/tmp/cam_sleep") ? "ON" : "OFF", force);
    char led[16];
    conf_str(CC, "led", led, sizeof led);
    pub_state(8, BASE "/led", !strcmp(led, "off") ? "끄기" : !strcmp(led, "blue") ? "파랑" : "주황", force);

    if (load_presets()) { disc_presets(); force = 1; }
    char pos[40];
    int h = 9999, vv = 9999;
    if (read_file("/tmp/motor/pos", pos, sizeof pos) > 0) sscanf(pos, "%d %d", &h, &vv);
    const char *cur = "None";
    for (int i = 0; i < npre; i++) if (pre[i].h == h && pre[i].v == vv) { cur = pre[i].name; break; }
    pub_state(9, BASE "/preset", cur, force);

    {   /* assistd: a voice timer finished; HA (automation) says it on the camera speaker */
        char tn[200];
        if (read_file("/tmp/assist_timer", tn, sizeof tn) >= 0) {
            unlink("/tmp/assist_timer");
            char *e = strchr(tn, '\n'); if (e) *e = 0;
            publish(BASE "/timer_finished", tn[0] ? tn : "타이머", 0);
        }
    }
}

/* ---------- commands ---------- */
static void command(const char *obj, const char *val)
{
    char path[200];
    int on = !strcmp(val, "ON");
    if (!strcmp(obj, "motion_rec")) {
        snprintf(path, sizeof path, "/cgi-bin/motion.cgi?set=1&on=%d", on);
        http_get(path);
    } else if (!strcmp(obj, "notify")) {
        snprintf(path, sizeof path, "/cgi-bin/motion.cgi?set=1&notify=%d", on);
        http_get(path);
    } else if (!strcmp(obj, "sens")) {
        int thr = !strcmp(val, "낮음") ? 150 : !strcmp(val, "높음") ? 75 : 100;
        snprintf(path, sizeof path, "/cgi-bin/motion.cgi?set=1&thr=%d", thr);
        http_get(path);
    } else if (!strcmp(obj, "sleep")) {
        http_get(on ? "/cgi-bin/cam.cgi?sleep" : "/cgi-bin/cam.cgi?wake");
    } else if (!strcmp(obj, "led")) {
        const char *c = !strcmp(val, "끄기") ? "off" : !strcmp(val, "파랑") ? "blue" : "orange";
        snprintf(path, sizeof path, "/cgi-bin/cam.cgi?led=%s", c);
        http_get(path);
    } else if (!strcmp(obj, "home")) {
        http_get("/cgi-bin/cam.cgi?home");
    } else if (!strcmp(obj, "preset")) {
        for (int i = 0; i < npre; i++)
            if (!strcmp(pre[i].name, val)) {
                snprintf(path, sizeof path, "/cgi-bin/cam.cgi?pgo=%s", pre[i].id);
                http_get(path);
                break;
            }
    } else if (!strcmp(obj, "left")) nudge("left");
    else if (!strcmp(obj, "right")) nudge("right");
    else if (!strcmp(obj, "up")) nudge("up");
    else if (!strcmp(obj, "down")) nudge("down");
}

/* ---------- connection ---------- */
static int tcp_connect(const char *host, int port)
{
    int s = socket(AF_INET, SOCK_STREAM, 0);
    if (s < 0) return -1;
    struct sockaddr_in a = { 0 };
    a.sin_family = AF_INET;
    a.sin_port = htons(port);
    if (inet_aton(host, &a.sin_addr) == 0) { close(s); return -1; }
    int fl = fcntl(s, F_GETFL);
    fcntl(s, F_SETFL, fl | O_NONBLOCK);
    int r = connect(s, (struct sockaddr *)&a, sizeof a);
    if (r < 0 && errno == EINPROGRESS) {
        fd_set ws; FD_ZERO(&ws); FD_SET(s, &ws);
        struct timeval tv = { 5, 0 };
        if (select(s + 1, 0, &ws, 0, &tv) == 1) {
            int err = 0; socklen_t el = sizeof err;
            getsockopt(s, SOL_SOCKET, SO_ERROR, &err, &el);
            r = err ? -1 : 0;
        } else r = -1;
    }
    if (r < 0) { close(s); return -1; }
    fcntl(s, F_SETFL, fl);
    int one = 1;
    setsockopt(s, IPPROTO_TCP, TCP_NODELAY, &one, sizeof one);
    return s;
}

/* returns 0 ok, 1 refused login, -1 network */
static int mqtt_connect(const char *host, int port, const char *user, const char *pass)
{
    sock = tcp_connect(host, port);
    if (sock < 0) return -1;
    unsigned char b[600];
    int ul = strlen(user), pl = strlen(pass);
    const char *cid = "homecam_cam", *wt = AVAIL, *wm = "offline";
    int rem = 10 + 2 + strlen(cid) + 2 + strlen(wt) + 2 + strlen(wm) + (ul ? 2 + ul : 0) + (pl ? 2 + pl : 0);
    int n = 0;
    b[n++] = 0x10;
    n += put_len(b + n, rem);
    n += put_str(b + n, "MQTT", 4);
    b[n++] = 4;                                          /* 3.1.1 */
    b[n++] = (ul ? 0x80 : 0) | (pl ? 0x40 : 0) | 0x20 | 0x04 | 0x02;   /* will retained, clean */
    b[n++] = 0; b[n++] = 60;                             /* keepalive 60 s */
    n += put_str(b + n, cid, strlen(cid));
    n += put_str(b + n, wt, strlen(wt));
    n += put_str(b + n, wm, strlen(wm));
    if (ul) n += put_str(b + n, user, ul);
    if (pl) n += put_str(b + n, pass, pl);
    int bad = send_all(b, n);
    memset(b, 0, sizeof b);                              /* no password left in memory we keep */
    if (bad) return -1;
    unsigned char ack[8];
    int len, t = read_packet(ack, sizeof ack, &len);
    if (t != 0x20 || len < 2) return -1;
    if (ack[1] == 4 || ack[1] == 5) return 1;
    return ack[1] == 0 ? 0 : -1;
}

static void drop(void)
{
    pthread_mutex_lock(&wlock);
    if (sock >= 0) close(sock);
    sock = -1;
    pthread_mutex_unlock(&wlock);
}

static time_t conf_mtime(void)
{
    struct stat st;
    return stat(CONF, &st) == 0 ? st.st_mtime : 0;
}

int main(void)
{
    signal(SIGPIPE, SIG_IGN);
    int wait = 5;
    for (;;) {
        time_t cm = conf_mtime();
        char host[64], hu[200], hp[300], user[100], pass[150];
        conf_str(CONF, "host", host, sizeof host);
        conf_str(CONF, "user", hu, sizeof hu);
        conf_str(CONF, "pass", hp, sizeof hp);
        int port = conf_int(CONF, "port", 1883);
        if (!host[0]) { set_state("noconf"); sleep(5); continue; }
        unhex(hu, user, sizeof user);
        unhex(hp, pass, sizeof pass);
        memset(hp, 0, sizeof hp);

        int r = mqtt_connect(host, port, user, pass);
        memset(pass, 0, sizeof pass);
        if (r != 0) {
            drop();
            set_state(r == 1 ? "auth" : "down");
            /* wrong login: wait for a new config instead of hammering the broker */
            for (int i = 0; i < (r == 1 ? 600 : wait) && conf_mtime() == cm; i++) sleep(1);
            if (wait < 60) wait *= 2;
            continue;
        }
        wait = 5;
        set_state("ok");
        npre = 0; pre_mtime = 0;
        load_presets();
        discovery();
        publish(AVAIL, "online", 1);
        subscribe(BASE "/+/set", 1);
        subscribe("homeassistant/status", 2);
        poll_state(1);

        time_t last_rx = time(0), last_ping = time(0), last_poll = 0;
        static unsigned char in[2048];
        while (sock >= 0) {
            fd_set rs; FD_ZERO(&rs); FD_SET(sock, &rs);
            struct timeval tv = { 0, 500 * 1000 };
            int sr = select(sock + 1, &rs, 0, 0, &tv);
            time_t now = time(0);
            if (sr > 0) {
                int len, t = read_packet(in, sizeof in - 1, &len);
                if (t < 0) break;
                last_rx = now;
                if ((t & 0xf0) == 0x30 && len >= 2) {
                    int tl = in[0] << 8 | in[1];
                    int off = 2 + tl + ((t & 0x06) ? 2 : 0);
                    if (2 + tl <= len && off <= len) {
                        char topic[128], val[256];
                        snprintf(topic, sizeof topic, "%.*s", tl < 127 ? tl : 127, in + 2);
                        snprintf(val, sizeof val, "%.*s", len - off < 255 ? len - off : 255, in + off);
                        if (!strcmp(topic, "homeassistant/status")) {
                            if (!strcmp(val, "online")) {   /* HA restarted: tell it again */
                                discovery();
                                publish(AVAIL, "online", 1);
                                poll_state(1);
                            }
                        } else if (!strncmp(topic, BASE "/", strlen(BASE) + 1)) {
                            char obj[40];
                            const char *o = topic + strlen(BASE) + 1, *e = strchr(o, '/');
                            if (e && !strcmp(e, "/set") && e - o < (int)sizeof obj) {
                                snprintf(obj, sizeof obj, "%.*s", (int)(e - o), o);
                                command(obj, val);
                            }
                        }
                    }
                }
            }
            if (now - last_ping >= 30) {
                unsigned char p[2] = { 0xc0, 0 };
                if (send_all(p, 2)) break;
                last_ping = now;
            }
            if (now - last_rx > 100) break;                 /* broker gone */
            if (poll_now || now - last_poll >= 2) {
                poll_now = 0;
                last_poll = now;
                poll_state(0);
            }
            if (conf_mtime() != cm) {                        /* new login from the app */
                publish(AVAIL, "offline", 1);
                break;
            }
        }
        drop();
        set_state("down");
        sleep(2);
    }
}
