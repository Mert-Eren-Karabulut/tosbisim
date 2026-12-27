// simrelayd audio pump (M5). Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
//
// While a call is up, two directions run on the sound card's own clock (no sleeps):
//   caller -> client : capture PCM (VOC_REC_DL, 16 kHz mono, 10 ms) -> Opus encode -> audio client
//   client -> caller : audio client -> jitter buffer -> Opus decode (FEC/PLC) -> injection PCM
// The "audio client" is the host app, which bridges these packets to the BLE L2CAP channel; the iPhone
// runs the mirror-image Opus codec. One datagram on the socket = one Opus packet:
//     [u16 seq little-endian][u8 flags][opus payload]
// Opus is sample-rate agnostic at its boundary: we encode 16 kHz (the call-record rate) and decode to
// 48 kHz mono directly (the injection PCM rate), so no handwritten resampler — just duplicate to stereo.
//
// PCM I/O uses the phone's own libtinyalsa via dlopen (see ta_load for why).
// Threads: one always-on I/O thread owns the client socket (accept + read into the jitter buffer); the
// capture and playback threads exist only during a call and block on the PCM, which paces them.
#include "audio.h"

#include <android/log.h>
#include <errno.h>
#include <poll.h>
#include <opus.h>
#include <pthread.h>
#include <sched.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <time.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <sound/asound.h>
#include <sys/ioctl.h>
#include <unistd.h>

#define TAG "simrelayd"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

// ---- PCM I/O through the phone's own libtinyalsa (dlopen) ----
// Upstream tinyalsa 2.0.0, compiled in, misbehaved on SM8250 (15 Oct 2026): in-call capture faulted with
// EFAULT or free-ran at 30x real time, and Incall_Music playback consumed ~20 kHz instead of 48 kHz with
// correct negotiated params. The system's own libtinyalsa.so (what stock tinycap/tinyplay use) runs
// both in real time with 10 ms periods and 0 errors. Its pcm_config layout matches; I/O is byte-based.
struct pcm;
struct pcm_config {
    unsigned channels, rate, period_size, period_count;
    int format;
    unsigned start_threshold, stop_threshold, silence_threshold, silence_size;
    int avail_min;
};
#define PCM_OUT 0x00000000u
#define PCM_IN 0x10000000u
#define PCM_FORMAT_S16_LE 0
static struct {
    struct pcm *(*open)(unsigned, unsigned, unsigned, struct pcm_config *);
    int (*is_ready)(struct pcm *);
    const char *(*get_error)(struct pcm *);
    int (*read)(struct pcm *, void *, unsigned);
    int (*write)(struct pcm *, const void *, unsigned);
    int (*close)(struct pcm *);
    int (*prepare)(struct pcm *);
    int (*stop)(struct pcm *);       // optional: wakes a reader/writer blocked in the kernel (SNDRV_PCM_IOCTL_DROP)
} ta;

static int opus_rate_ok(int r) { return r == 8000 || r == 12000 || r == 16000 || r == 24000 || r == 48000; }

// What a PCM accepts right now (kernel HW_REFINE on the device node): profiles can be wrong or firmware-specific
// (Redmi Note 8 Pro: the profile said 16 kHz inject, but during a call the DSP pins Playback_2 to 48 kHz and every
// other rate fails with EINVAL; 19 Oct). Keeps the wanted rate/channels when accepted, else the nearest Opus rate
// and a channel count in range. Returns 0 when it could ask (device free), -1 otherwise (then: as wanted).
static int pcm_negotiate(int card, int device, int playback, int want_rate, int want_ch, int *rate, int *ch) {
    *rate = want_rate; *ch = want_ch;
    char path[64];
    snprintf(path, sizeof(path), "/dev/snd/pcmC%dD%d%c", card, device, playback ? 'p' : 'c');
    int fd = open(path, O_RDWR | O_NONBLOCK | O_CLOEXEC);
    if (fd < 0) return -1;
    struct snd_pcm_hw_params p;
    memset(&p, 0, sizeof(p));
    for (int i = 0; i <= SNDRV_PCM_HW_PARAM_LAST_MASK - SNDRV_PCM_HW_PARAM_FIRST_MASK; i++) memset(p.masks[i].bits, 0xff, sizeof(p.masks[i].bits));
    for (int i = 0; i <= SNDRV_PCM_HW_PARAM_LAST_INTERVAL - SNDRV_PCM_HW_PARAM_FIRST_INTERVAL; i++) { p.intervals[i].min = 0; p.intervals[i].max = ~0u; }
    p.rmask = ~0u;
    int ok = ioctl(fd, SNDRV_PCM_IOCTL_HW_REFINE, &p) == 0;
    close(fd);
    if (!ok) return -1;
    const struct snd_interval *r = &p.intervals[SNDRV_PCM_HW_PARAM_RATE - SNDRV_PCM_HW_PARAM_FIRST_INTERVAL];
    const struct snd_interval *c = &p.intervals[SNDRV_PCM_HW_PARAM_CHANNELS - SNDRV_PCM_HW_PARAM_FIRST_INTERVAL];
    if ((unsigned)want_rate < r->min || (unsigned)want_rate > r->max) {
        static const int opus[] = { 48000, 16000, 24000, 12000, 8000 };
        int best = 0;
        for (size_t i = 0; i < sizeof(opus) / sizeof(opus[0]); i++) {
            if ((unsigned)opus[i] < r->min || (unsigned)opus[i] > r->max) continue;
            if (!best || abs(opus[i] - want_rate) < abs(best - want_rate)) best = opus[i];
        }
        if (best) {
            LOGW("pcm %d %s: profile rate %d not accepted now (%u..%u Hz): using %d", device, playback ? "out" : "in",
                 want_rate, r->min, r->max, best);
            *rate = best;
        }
    }
    if ((unsigned)want_ch < c->min) *ch = (int)c->min;
    else if ((unsigned)want_ch > c->max) *ch = (int)c->max;
    if (*ch != want_ch) LOGW("pcm %d %s: %d channel(s) not accepted: using %d", device, playback ? "out" : "in", want_ch, *ch);
    if (*ch > 2) *ch = 2;
    return 0;
}

static int ta_load(void) {
    if (ta.open) return 0;
    // The system's own tinyalsa (what stock tinycap/tinyplay use); vendors keep it in different partitions. Our own
    // word size: lib64 for the 64-bit build, lib for the 32-bit one (32-bit Android has no lib64).
#ifdef __LP64__
#define LIBDIR "lib64"
#else
#define LIBDIR "lib"
#endif
    static const char *paths[] = { "/system/" LIBDIR "/libtinyalsa.so", "/vendor/" LIBDIR "/libtinyalsa.so",
                                   "/system_ext/" LIBDIR "/libtinyalsa.so", "/odm/" LIBDIR "/libtinyalsa.so" };
    void *h = NULL;
    for (size_t i = 0; i < sizeof(paths) / sizeof(paths[0]) && !h; i++) h = dlopen(paths[i], RTLD_NOW);
    if (!h) { __android_log_print(ANDROID_LOG_ERROR, "simrelayd", "dlopen libtinyalsa: %s", dlerror()); return -1; }
    ta.open = dlsym(h, "pcm_open"); ta.is_ready = dlsym(h, "pcm_is_ready"); ta.get_error = dlsym(h, "pcm_get_error");
    ta.read = dlsym(h, "pcm_read"); ta.write = dlsym(h, "pcm_write"); ta.close = dlsym(h, "pcm_close");
    ta.prepare = dlsym(h, "pcm_prepare");
    ta.stop = dlsym(h, "pcm_stop");
    if (!ta.open || !ta.is_ready || !ta.get_error || !ta.read || !ta.write || !ta.close || !ta.prepare) {
        __android_log_print(ANDROID_LOG_ERROR, "simrelayd", "libtinyalsa: missing symbols");
        ta.open = NULL; return -1;
    }
    return 0;
}

#define SOCK_NAME "simrelayd-audio"
#define CAP_RATE 16000
#define CAP_FRAME 160          // 10 ms at 16 kHz (one Opus frame)
#define CAP_PERIOD CAP_FRAME   // 10 ms periods, one per read (one Opus frame)
#define CAP_PERIODS 4
#define CAP_READ CAP_PERIOD
#define CAP_FRAMES_PER_READ (CAP_READ / CAP_FRAME)
#define CAP_MAX_ERRORS 600      // consecutive read errors (~60 s at 100 ms backoff) before giving up for this call
#define CAP_SLOW_AFTER 5        // after this many consecutive errors, retry only every 100 ms (protects the DSP)
#define DEC_RATE 48000
#define DEC_FRAME 480          // 10 ms at 48 kHz
#define MAX_PACKET 400
#define HDR 3                  // [u16 seq][u8 flags]
#define BITRATE 24000
#define LOSS_PERC 10
#define FRAME_MAX_LEAST 10     // 8 kbit/s: under that a 10 ms frame of wideband speech has nothing left to say

#define JB_SLOTS 64            // ring size (power of two)
#define JB_MASK (JB_SLOTS - 1)
#define JB_WINDOW 200         // pulls (2 s) per adaptive-latency window
#define JB_MAX 8             // above this (80 ms), drop one frame per pull to keep latency low
// Tunable live (TUNE command) so latency trade-offs can be compared within one call (17 Oct 2026):
static volatile int g_jb_prime = 2;      // frames buffered before playback starts
static volatile int g_jb_keep = 1;       // frames of slack kept at the window's minimum depth
static volatile int g_play_period = 480; // inject PCM period in frames at 48 kHz (480 = 10 ms, 240 = 5 ms); 2 periods
#define JB_PRIME g_jb_prime
#define JB_KEEP g_jb_keep

typedef struct { int len; uint16_t seq; uint8_t data[MAX_PACKET]; } slot_t;   // seq: which packet the slot holds

static audio_cfg_t g_cfg;
static int g_allowed_uid = -1;

// Audio client fd, written by the I/O thread, read+written by the capture thread.
static int g_client = -1;
static pthread_mutex_t g_client_lock = PTHREAD_MUTEX_INITIALIZER;

// Jitter buffer (client -> caller), guarded by g_jb_lock.
static pthread_mutex_t g_jb_lock = PTHREAD_MUTEX_INITIALIZER;
static slot_t g_jb[JB_SLOTS];
static int g_jb_valid[JB_SLOTS];
static uint16_t g_jb_next;      // next seq to play
static uint16_t g_jb_highest;
static int g_jb_started;        // seen first packet
static int g_jb_playing;        // past the prime threshold
static int g_jb_win_min = 1000, g_jb_win_n, g_jb_trim;   // adaptive latency: min depth per window, frames to drop
// What the buffer keeps at its lowest point follows the link's own pauses (the phone apps' JbFloor, where the numbers
// are): the longest pause between two arrivals of the last 30 s, in frames. The two-second trim used to cut away,
// before the next pause, the frames the last one had left in hand: phones' audio arrived whole but in bursts and
// 54 to 152 frames of every 500 were thrown away to "catch up" (Galaxy J7 hosts, 7 Dec 2026), the far end hearing
// the gaps ("from_phone" is the most common word in the hosts' poor-call reports).
#define JBF_WINDOW_MS 10000
#define JBF_QUIET 3             // up to 30 ms between arrivals is a link's ordinary step
#define JBF_LONGEST 100         // longer than a second is not a pause of the link (a hold, a path that went away)
#define JBF_MOST 30             // never more than 300 ms held for this
#define JBF_HEADROOM 6          // frames over the floor before the hard cap drops
#define JBF_TRIM_EVERY 10       // one trimmed frame per this many pulls: the buffer shrinks over a second, not in a jump
static int g_jbf_gap[3];        // this window and the two before it
static int64_t g_jbf_window_at, g_jbf_last_at;

// Call lifecycle.
static volatile int g_call_running = 0;
static pthread_t g_io_t, g_cap_t, g_play_t;
static int g_cap_started, g_play_started;     // joined only if created
static int g_io_started = 0;

// Stats (reset each 5 s log line).
static unsigned g_st_sent, g_st_recv, g_st_plc, g_st_fec, g_st_late, g_st_catchup, g_st_caperr;
// Packets the audio client's socket had no room for (EAGAIN): its reader fell behind, they were dropped (capture thread).
static unsigned g_st_txdrop;
static int g_st_peak;
// Totals since the call began, for the call test (AUDIO?): did the caller's voice reach us, did we play into the call.
static volatile unsigned g_tot_cap, g_tot_voiced, g_tot_sent, g_tot_played;
// Call quality, per call (the app's end-of-call check, call_audio_poor): caller audio the client's socket had no room
// for, or captured with no client connected; client audio received, concealed (PLC), and pulls that found nothing to
// play, counted only while a client is connected (a hang-up's tail isn't a loss).
static volatile unsigned g_tot_txdrop, g_tot_noclient, g_tot_recv, g_tot_plc, g_tot_starved, g_tot_live;
// The capture against the clock: the time its reads took while the stream worked (ms, read to read with no error
// between) and its read errors. A voice path that hands over less than real time loses caller audio before anything
// here can drop it, so no other total shows it (a Galaxy A13's phone got 85 of 100 frames a second and the end-of-call
// check saw nothing wrong, 10 Nov 2026).
static volatile unsigned g_tot_capms, g_tot_caperr;
static volatile int g_client_up;
static volatile int g_tot_peak;
#define VOICED_PEAK 1000          // |sample| above this in a read = someone is talking (silence/comfort noise stays far below)
static unsigned g_st_played, g_st_depth_max;
// Measured time audio spends in our buffers (sums over the 5 s window): jitter-buffer depth at each pull, frames
// queued in the inject PCM after each write, frames waiting in the capture PCM before each read.
static double g_st_jb_sum;
static int g_st_floor;          // what the jitter buffer keeps now, in frames (jbf_keep)
static unsigned g_st_jb_n, g_st_reopen;
// The most bytes one frame of the caller's audio may take (FRAME_MAX), 0 = no cap. For a Bluetooth link that carries
// two 27-byte radio packets per connection slot and no more: two capped frames then fit one slot (a Galaxy A13 host,
// 13 Nov 2026). Belongs to the audio client that asked, whose link it is for: a new client starts without it. A
// call's start leaves it alone (the host asks at the client's first frame: a second line's call on the same client
// would have lost it).
static volatile int g_frame_max;
static volatile int g_stall_ms;          // debug: one playback stall (STALL command)   // playback frames written; max jitter depth   // max |sample| captured in the window: 0 = the caller path is silent

static void set_realtime(const char *who) {
    struct sched_param sp = { .sched_priority = 2 };
    if (pthread_setschedparam(pthread_self(), SCHED_FIFO, &sp) != 0) LOGW("%s: SCHED_FIFO refused (ok)", who);
}

static int log_throttle(struct timespec *last, int secs) {
    struct timespec now; clock_gettime(CLOCK_MONOTONIC, &now);
    if (now.tv_sec - last->tv_sec < secs) return 0;
    *last = now; return 1;
}

// ------------------------------------------------------------------ client socket

static void client_set(int fd) {
    pthread_mutex_lock(&g_client_lock);
    int old = g_client;
    g_client = fd;
    g_client_up = fd >= 0;
    pthread_mutex_unlock(&g_client_lock);
    if (old >= 0 && old != fd) close(old);
}

static void client_send(const uint8_t *buf, int len) {
    pthread_mutex_lock(&g_client_lock);
    int fd = g_client;
    if (fd < 0) g_tot_noclient++;
    else if (send(fd, buf, len, MSG_DONTWAIT | MSG_NOSIGNAL) < 0) {
        if (errno == EAGAIN || errno == EWOULDBLOCK) { g_st_txdrop++; g_tot_txdrop++; }
        else LOGW("audio send: %s", strerror(errno));
    }
    pthread_mutex_unlock(&g_client_lock);
}

// ------------------------------------------------------------------ jitter buffer

static int64_t jbf_now_ms(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return (int64_t)t.tv_sec * 1000 + t.tv_nsec / 1000000; }
static void jbf_reset(void) { g_jbf_gap[0] = g_jbf_gap[1] = g_jbf_gap[2] = 0; g_jbf_window_at = g_jbf_last_at = 0; }   // lock held
static void jbf_arrived(int64_t now) {                                                                            // lock held
    if (!g_jbf_window_at) g_jbf_window_at = now;
    for (int i = 0; i < 3 && now - g_jbf_window_at >= JBF_WINDOW_MS; i++) {
        g_jbf_gap[2] = g_jbf_gap[1]; g_jbf_gap[1] = g_jbf_gap[0]; g_jbf_gap[0] = 0; g_jbf_window_at += JBF_WINDOW_MS;
    }
    if (now - g_jbf_window_at >= JBF_WINDOW_MS) g_jbf_window_at = now;
    if (g_jbf_last_at) {
        int g = (int)((now - g_jbf_last_at + 5) / 10);
        if (g >= 1 && g <= JBF_LONGEST && g > g_jbf_gap[0]) g_jbf_gap[0] = g;
    }
    g_jbf_last_at = now;
}
static int jbf_keep(void) {                                                                                       // lock held
    int p = g_jbf_gap[0] > g_jbf_gap[1] ? g_jbf_gap[0] : g_jbf_gap[1];
    if (g_jbf_gap[2] > p) p = g_jbf_gap[2];
    if (p <= JBF_QUIET) return JB_KEEP;
    return p < JBF_MOST ? p : JBF_MOST;
}

static void jb_reset(void) {
    pthread_mutex_lock(&g_jb_lock);
    memset(g_jb_valid, 0, sizeof(g_jb_valid));
    g_jb_started = g_jb_playing = 0;
    g_jb_win_min = 1000; g_jb_win_n = 0; g_jb_trim = 0;
    g_jb_next = g_jb_highest = 0;
    jbf_reset();
    pthread_mutex_unlock(&g_jb_lock);
}


// All sequence arithmetic is signed 16-bit (wraparound-safe): "empty" must never look like "65535 queued".
static int jb_has(uint16_t seq) { return g_jb_valid[seq & JB_MASK] && g_jb[seq & JB_MASK].seq == seq; }   // lock held
static int16_t jb_depth(void) { return (int16_t)(g_jb_highest - g_jb_next); }   // < 0 = empty

static void jb_put(uint16_t seq, const uint8_t *data, int len) {
    static unsigned consecutive_late;
    if (len <= 0 || len > MAX_PACKET) return;
    pthread_mutex_lock(&g_jb_lock);
    jbf_arrived(jbf_now_ms());
    if (!g_jb_started) { g_jb_started = 1; g_jb_next = seq; g_jb_highest = seq - 1; }
    if ((int16_t)(seq - g_jb_next) < 0) {          // older than the next frame to play
        g_st_late++;
        if (++consecutive_late >= 50) {             // sender restarted its numbering: resync
            memset(g_jb_valid, 0, sizeof(g_jb_valid));
            g_jb_next = seq; g_jb_highest = seq - 1; g_jb_playing = 0; consecutive_late = 0;
            LOGW("audio jitter buffer resync at seq %u", seq);
        } else {
            pthread_mutex_unlock(&g_jb_lock);
            return;
        }
    }
    consecutive_late = 0;
    if ((int16_t)(seq - g_jb_next) >= JB_SLOTS - 1) {
        // Far ahead of playback (nobody pulled: the inject PCM wasn't open yet): the ring would wrap over unplayed
        // slots. Play from just before this packet instead of hours-old aliases.
        g_jb_next = (uint16_t)(seq - (JB_PRIME > 1 ? JB_PRIME - 1 : 0));
        g_jb_playing = 0;
    }
    slot_t *s = &g_jb[seq & JB_MASK];
    s->len = len;
    s->seq = seq;
    memcpy(s->data, data, (size_t)len);
    g_jb_valid[seq & JB_MASK] = 1;
    if ((int16_t)(seq - g_jb_highest) > 0) g_jb_highest = seq;
    if (!g_jb_playing && jb_depth() + 1 >= JB_PRIME) g_jb_playing = 1;
    g_st_recv++; g_tot_recv++;
    pthread_mutex_unlock(&g_jb_lock);
}

// What to play for g_jb_next: 0 = nothing (emit silence, don't advance); else mode 0 present,
// 1 FEC (recover from the next packet), 2 PLC (gap with later audio present).
static int jb_take(uint8_t *out, int *outlen, int *mode) {
    pthread_mutex_lock(&g_jb_lock);
    if (!g_jb_playing) { pthread_mutex_unlock(&g_jb_lock); return 0; }
    if (jb_depth() < 0) {                            // drained: underrun -> re-prime before playing again
        g_jb_playing = 0;
        pthread_mutex_unlock(&g_jb_lock);
        return 0;
    }
    uint16_t next = g_jb_next;
    if (jb_has(next)) {
        slot_t *s = &g_jb[next & JB_MASK];
        memcpy(out, s->data, (size_t)s->len);
        *outlen = s->len;
        *mode = 0;
        g_jb_valid[next & JB_MASK] = 0;
    } else if (jb_has((uint16_t)(next + 1))) {
        slot_t *s = &g_jb[(uint16_t)(next + 1) & JB_MASK];
        memcpy(out, s->data, (size_t)s->len);
        *outlen = s->len;
        *mode = 1;
        g_st_fec++;
    } else {
        *mode = 2;                                   // depth >= 0 here, so later audio exists
        g_st_plc++; g_tot_plc++;
    }
    g_jb_next = next + 1;
    // Adaptive latency: if even the window's minimum depth exceeded what is kept, that much buffering was never
    // needed -> trim it, a frame every JBF_TRIM_EVERY pulls. What is kept: JB_KEEP on a link without pauses, else
    // the link's longest pause of the last 30 s (jbf_keep).
    int keep = jbf_keep();
    int most = JB_MAX > keep + JBF_HEADROOM ? JB_MAX : keep + JBF_HEADROOM;
    g_st_floor = keep;
    int d = jb_depth();
    g_st_jb_sum += d < 0 ? 0 : d; g_st_jb_n++;
    if (d < g_jb_win_min) g_jb_win_min = d;
    if (++g_jb_win_n >= JB_WINDOW) {
        if (g_jb_win_min > keep) g_jb_trim = g_jb_win_min - keep;
        g_jb_win_min = 1000; g_jb_win_n = 0;
    }
    if (g_jb_trim > 0 && g_jb_win_n % JBF_TRIM_EVERY == 0 && jb_depth() > keep) { g_jb_valid[g_jb_next & JB_MASK] = 0; g_jb_next++; g_jb_trim--; g_st_catchup++; }
    // Hard cap: above JB_MAX buffered (or the floor and its headroom), drop one frame per pull (gentle; never a jump).
    if (jb_depth() > most) {
        g_jb_valid[g_jb_next & JB_MASK] = 0;
        g_jb_next++;
        g_st_catchup++;
    }
    pthread_mutex_unlock(&g_jb_lock);
    return 1;
}

static void *io_main(void *arg) {
    (void)arg;
    struct sockaddr_un a;
    memset(&a, 0, sizeof(a));
    a.sun_family = AF_UNIX;
    memcpy(a.sun_path + 1, SOCK_NAME, strlen(SOCK_NAME));
    socklen_t alen = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + strlen(SOCK_NAME));

    int ls = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
    if (ls < 0 || bind(ls, (struct sockaddr *)&a, alen) < 0 || listen(ls, 1) < 0) {
        LOGE("audio socket @%s: %s", SOCK_NAME, strerror(errno));
        return NULL;
    }
    LOGI("audio socket @%s listening", SOCK_NAME);

    // One audio client at a time, but a NEW client replaces the current one: a client that went stale (a remote
    // session whose call ended, an L2CAP bridge whose link died) must never keep the next call's audio out.
    uint8_t buf[HDR + MAX_PACKET];
    int fd = -1;
    for (;;) {
        struct pollfd pf[2] = { { .fd = ls, .events = POLLIN }, { .fd = fd, .events = POLLIN } };
        int n = poll(pf, fd >= 0 ? 2 : 1, -1);
        if (n < 0) { if (errno == EINTR) continue; break; }
        if (pf[0].revents & POLLIN) {
            int nfd = accept4(ls, NULL, NULL, SOCK_CLOEXEC);
            if (nfd >= 0) {
                struct ucred cr;
                socklen_t cl = sizeof(cr);
                if (getsockopt(nfd, SOL_SOCKET, SO_PEERCRED, &cr, &cl) < 0 ||
                    (cr.uid != 0 && (int)cr.uid != g_allowed_uid)) {
                    LOGW("audio client uid=%d REJECTED", cl ? (int)cr.uid : -1);
                    close(nfd);
                } else {
                    LOGI("audio client connected (uid=%d)%s", (int)cr.uid, fd >= 0 ? ", replacing the previous one" : "");
                    client_set(nfd);                     // closes the previous client's fd
                    g_frame_max = 0;                     // the cap was the previous client's link's
                    fd = nfd;
                    jb_reset();
                    continue;
                }
            }
        }
        if (fd >= 0 && (pf[1].revents & (POLLIN | POLLHUP | POLLERR))) {
            ssize_t got = recv(fd, buf, sizeof(buf), 0);
            if (got <= 0) {
                LOGI("audio client gone");
                pthread_mutex_lock(&g_client_lock);
                int mine = g_client == fd;
                if (mine) { g_client = -1; g_client_up = 0; }
                pthread_mutex_unlock(&g_client_lock);
                if (mine) close(fd);
                fd = -1;
            } else if (got >= HDR) {
                uint16_t seq = (uint16_t)(buf[0] | (buf[1] << 8));
                jb_put(seq, buf + HDR, (int)got - HDR);
            }
        }
    }
    close(ls);
    return NULL;
}

// ------------------------------------------------------------------ capture (caller -> client)

static struct pcm *open_pcm_n(int device, unsigned flags, unsigned rate, unsigned channels, unsigned frame, unsigned periods);
static struct pcm *open_pcm(int device, unsigned flags, unsigned rate, unsigned channels, unsigned frame) {
    return open_pcm_n(device, flags, rate, channels, frame, flags == PCM_IN ? CAP_PERIODS : 2);
}

// What the card's open streams run with, into the log, at most once in 30 s. A Redmi 12 (MediaTek mt6768, Android 13)
// refused the set-up of both call streams for a whole call ("cannot set hw params: Invalid argument" every half
// second for 20 s, 23 Dec 2026) though its answer to the rate and channel question had allowed what was asked, and
// took the same set-up the moment the call ended: something that ran during the call ruled it out, and the log
// held nothing that said what ran. The phone's own streams of that moment (the call's among them) say it.
static void log_running_streams(void) {
    static time_t last;
    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    if (last && now.tv_sec - last < 30) return;
    last = now.tv_sec ? now.tv_sec : 1;
    int found = 0;
    for (int dev = 0; dev < 64; dev++) {
        for (int play = 0; play < 2; play++) {
            char path[80], text[256];
            snprintf(path, sizeof(path), "/proc/asound/card%d/pcm%d%c/sub0/hw_params", g_cfg.card, dev, play ? 'p' : 'c');
            int fd = open(path, O_RDONLY | O_CLOEXEC);
            if (fd < 0) continue;
            ssize_t n = read(fd, text, sizeof(text) - 1);
            close(fd);
            if (n <= 0) continue;
            text[n] = 0;
            if (!strncmp(text, "closed", 6) || !strncmp(text, "no setup", 8)) continue;
            for (char *s = text; *s; s++) if (*s == '\n') *s = ' ';
            LOGI("running stream: pcm %d %s: %s", dev, play ? "out" : "in", text);
            found++;
        }
    }
    if (!found) LOGI("running streams: none set up (or none to read)");
}

static struct pcm *open_pcm_n(int device, unsigned flags, unsigned rate, unsigned channels, unsigned frame, unsigned periods) {
    struct pcm_config c = {
        .channels = channels, .rate = rate, .period_size = frame, .period_count = periods,
        .format = PCM_FORMAT_S16_LE,
        // Capture: library defaults. Playback: start after one period (low latency), and never let ALSA stop the
        // stream on its own: the DSP pre-fetches, so the ALSA ring can look empty while audio is still playing.
        // A stop_threshold of one buffer turned that into an underrun on every write: 2/3-speed, robotic uplink
        // for whole calls (17 Oct 2026). INT_MAX is what Qualcomm's own audio HAL uses for its outputs.
        .start_threshold = (flags == PCM_IN) ? 0 : frame,
        .stop_threshold = (flags == PCM_IN) ? 0 : 0x7fffffffu, .silence_threshold = 0,
    };
    if (ta_load() < 0) return NULL;
    struct pcm *pcm = ta.open((unsigned)g_cfg.card, (unsigned)device, flags, &c);
    if (!pcm || !ta.is_ready(pcm)) {
        LOGE("pcm_open card %d dev %d (%s): %s", g_cfg.card, device, flags == PCM_IN ? "in" : "out",
             pcm ? ta.get_error(pcm) : "null");
        if (pcm && strstr(ta.get_error(pcm), "hw params")) {
            LOGI("asked of pcm %d %s: S16_LE, %u ch, %u Hz, period %u x %u", device, flags == PCM_IN ? "in" : "out",
                 channels, rate, frame, periods);
            log_running_streams();
        }
        if (pcm) ta.close(pcm);
        return NULL;
    }
    return pcm;
}

// The PCMs the pump threads hold right now, so CALL_END can wake a thread blocked in pcm_read/pcm_write (once the
// voice path stops, a read only returns on ALSA's ~10 s timeout, and the daemon's loop would wait in the join).
enum { LIVE_CAP, LIVE_PLAY };
static pthread_mutex_t g_live_lock = PTHREAD_MUTEX_INITIALIZER;
static struct pcm *g_live[2];

static struct pcm *pcm_hold(int slot, struct pcm *pcm) {
    pthread_mutex_lock(&g_live_lock); g_live[slot] = pcm; pthread_mutex_unlock(&g_live_lock);
    return pcm;
}

static void pcm_release(int slot, struct pcm *pcm) {
    if (!pcm) return;
    pthread_mutex_lock(&g_live_lock); if (g_live[slot] == pcm) g_live[slot] = NULL; pthread_mutex_unlock(&g_live_lock);
    ta.close(pcm);
}

static void pcm_wake_all(void) {
    pthread_mutex_lock(&g_live_lock);
    for (int i = 0; i < 2; i++) if (g_live[i] && ta.stop) ta.stop(g_live[i]);
    pthread_mutex_unlock(&g_live_lock);
}

// ------------------------------------------------------------------ a stepped route (MediaTek's older audio driver)
//
// MediaTek's older driver ("common_int": MT6765, 6761, 6762, 6771, 6739, 6763) has no mixer control for a single link
// of the call's path: the phone's own call stream ("Voice_MD1") wires microphone -> modem and modem -> DAC inside the
// kernel as it starts. The same kernels carry MediaTek's "USB phone call" stream, one PCM with both directions: its
// capture side reads the modem's downlink, its playback side is put on the modem's uplink, and the control
// "USB_Voice_UL_Select", set from "primary" to "usb" while that capture side is prepared, takes the phone's own
// microphone off the uplink (mtk-soc-pcm-voice-usb.c). So this route is steps in an order, not a set of held controls:
//   1. wait until the phone's own call stream is up and take its rate: the kernel sets the modem's interface up anew
//      from the rate of OUR capture, so another rate than the call's would break the call (voice_up: how it is told)
//   2. selector at "primary", open our capture and prepare it (the kernel links it to the modem's downlink there)
//   3. selector to "usb": the microphone leaves the uplink, our playback memory takes its place
//   4. open the playback side
// and all of it again when the phone's own stream was closed and started anew (its start links the microphone again).
// The selector is the control thread's to write (it owns the mixer and its crash breadcrumb): the capture thread asks
// for a step through an eventfd and waits for the answer. Built 5 Dec 2026 from the kernel's source and a Doov R70's
// inventory (MT6765, Android 14), with no such phone at hand: the call test decides.

static const char *g_proc_asound = "/proc/asound";    // a test points this at files of its own
static int g_step_fd = -1;
static pthread_mutex_t g_step_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_step_cond;                    // on the monotonic clock (step_init)
static int g_step_want = -1, g_step_answered, g_step_ok;
// What the capture thread has set up, for the playback thread: the route is up, at which rate, and a number that grows
// with every new set-up; and the playback thread's word that its stream is open (the capture closes after it).
static volatile int g_step_ready, g_step_rate, g_step_gen, g_play_open;
static volatile unsigned g_tot_steps;                 // set-ups this call

static void step_init(void) {
    pthread_condattr_t a;
    pthread_condattr_init(&a);
    pthread_condattr_setclock(&a, CLOCK_MONOTONIC);
    pthread_cond_init(&g_step_cond, &a);
    pthread_condattr_destroy(&a);
    if (g_step_fd < 0) g_step_fd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    if (g_step_fd < 0) LOGE("eventfd: %s (no stepped routes)", strerror(errno));
}

int audio_step_fd(void) { return g_step_fd; }

int audio_step_take(void) {
    uint64_t n;
    if (g_step_fd >= 0) (void)!read(g_step_fd, &n, sizeof(n));
    pthread_mutex_lock(&g_step_lock);
    int want = g_call_running && !g_step_answered ? g_step_want : -1;
    pthread_mutex_unlock(&g_step_lock);
    return want;
}

void audio_step_done(int ok) {
    pthread_mutex_lock(&g_step_lock);
    g_step_ok = ok;
    g_step_answered = 1;
    pthread_cond_broadcast(&g_step_cond);
    pthread_mutex_unlock(&g_step_lock);
}

static void deadline_in(struct timespec *t, int ms) {
    clock_gettime(CLOCK_MONOTONIC, t);
    t->tv_nsec += (long)(ms % 1000) * 1000000L;
    t->tv_sec += ms / 1000 + t->tv_nsec / 1000000000L;
    t->tv_nsec %= 1000000000L;
}

// Capture thread: ask the control thread for a step and wait for its answer, a second at the longest; a call that
// ends lets go at once (audio_call_end wakes this).
static int step_ask(int step) {
    if (g_step_fd < 0) return 0;
    struct timespec until;
    deadline_in(&until, 1000);
    uint64_t one = 1;
    pthread_mutex_lock(&g_step_lock);
    g_step_want = step; g_step_answered = 0; g_step_ok = 0;
    (void)!write(g_step_fd, &one, sizeof(one));
    while (!g_step_answered && g_call_running)
        if (pthread_cond_timedwait(&g_step_cond, &g_step_lock, &until) == ETIMEDOUT) break;
    int ok = g_step_answered && g_step_ok;
    g_step_want = -1;
    pthread_mutex_unlock(&g_step_lock);
    return ok;
}

// Playback thread: until the route is up, the call ends, or [ms] have passed.
static void step_wait_ready(int ms) {
    struct timespec until;
    deadline_in(&until, ms);
    pthread_mutex_lock(&g_step_lock);
    while (!g_step_ready && g_call_running)
        if (pthread_cond_timedwait(&g_step_cond, &g_step_lock, &until) == ETIMEDOUT) break;
    pthread_mutex_unlock(&g_step_lock);
}

static int read_small(const char *path, char *buf, size_t n) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    ssize_t r = read(fd, buf, n - 1);
    close(fd);
    if (r < 0) return -1;
    buf[r] = 0;
    return (int)r;
}

// The phone's own call stream (its playback side), as the kernel's proc files tell it. 1: set up or running, with its
// rate and, while it runs, the time of its start in ns (else 0); 0: closed, or opened and not set up yet; -1: the
// kernel has no such files.
static int voice_proc(int card, int dev, int *rate, long long *started) {
    char path[128], buf[512];
    *rate = 0; *started = 0;
    snprintf(path, sizeof(path), "%s/card%d/pcm%dp/sub0/status", g_proc_asound, card, dev);
    if (read_small(path, buf, sizeof(buf)) < 0) return -1;
    const char *st = strstr(buf, "state:");
    if (!st) return 0;                                  // "closed"
    for (st += 6; *st == ' '; st++) ;
    if (!strncmp(st, "OPEN", 4) || !strncmp(st, "SETUP", 5) || !strncmp(st, "DISCONNECTED", 12)) return 0;
    if (!strncmp(st, "RUNNING", 7)) {
        const char *t = strstr(buf, "trigger_time:");
        long sec = 0, ns = 0;
        if (t && sscanf(t + 13, " %ld.%ld", &sec, &ns) >= 1) *started = sec * 1000000000LL + ns;
    }
    snprintf(path, sizeof(path), "%s/card%d/pcm%dp/sub0/hw_params", g_proc_asound, card, dev);
    if (read_small(path, buf, sizeof(buf)) < 0) return -1;
    const char *r = strstr(buf, "rate:");
    if (!r) return 0;
    *rate = atoi(r + 5);
    return *rate > 0;
}

// The same without those files: ALSA lets a second opener join a stream that is open (O_APPEND: no driver call is made
// for it, at the open or at the close) and ask for its status. 1 / 0 as above; -1: it can't be asked this way.
static int voice_attach(int card, int dev, long long *started) {
    char path[64];
    *started = 0;
    snprintf(path, sizeof(path), "/dev/snd/pcmC%dD%dp", card, dev);
    int fd = open(path, O_RDWR | O_APPEND | O_NONBLOCK | O_CLOEXEC);
    if (fd < 0) return errno == EBADFD ? 0 : -1;        // EBADFD: nobody has it open
    struct snd_pcm_status st;
    memset(&st, 0, sizeof(st));
    int r = ioctl(fd, SNDRV_PCM_IOCTL_STATUS, &st);
    close(fd);
    if (r < 0) return -1;
    if (st.state == SNDRV_PCM_STATE_RUNNING) *started = (long long)st.trigger_tstamp.tv_sec * 1000000000LL + st.trigger_tstamp.tv_nsec;
    return st.state == SNDRV_PCM_STATE_PREPARED || st.state == SNDRV_PCM_STATE_RUNNING || st.state == SNDRV_PCM_STATE_XRUN ||
           st.state == SNDRV_PCM_STATE_DRAINING || st.state == SNDRV_PCM_STATE_PAUSED;
}
static int (*g_voice_attach)(int, int, long long *) = voice_attach;     // a test has its own

// Is the phone's own call stream up, at which rate, and which of its starts is this? Asked by the capture thread only.
//   - kernels up to 4.14 have a status and a hw_params file per stream: both answers, and the start's time
//   - newer ones (Android 11 on: 4.19 without CONFIG_SND_VERBOSE_PROCFS; a Redmi 9A's and a Galaxy A12's have no
//     such code) are asked through the stream itself (voice_attach); where even that fails, a stream found open at
//     two looks in a row counts as up: the phone's audio software opens and starts it in one go. The rate then is
//     what the codec was last set up for (the profile names its two rate controls): right at the stream's start,
//     and whatever is set up after it changes it, so a set-up for a start we set up before keeps that one's rate.
// 1: up, with its rate (0: not known) and its start (0: not running yet, or not told); 0: not up; -1: no way to tell.
static int g_voice_by_proc;                 // the rate is the stream's own (from proc), not the codec's last
static int g_voice_held_before;
static long long g_voice_at;                // the start our last set-up was for, and its rate
static int g_voice_rate;
static int voice_up(int card, int dev, int *rate, long long *started) {
    int up = voice_proc(card, dev, rate, started);
    g_voice_by_proc = up >= 0;
    if (up >= 0) return up;
    int held = -1, codec = 0;
    *rate = 0; *started = 0;
    if (g_cfg.voice_look) g_cfg.voice_look(&held, &codec);
    up = g_voice_attach(card, dev, started);
    if (up < 0) {
        if (held < 0) return -1;
        up = held == 1 && g_voice_held_before;
        g_voice_held_before = held == 1;
    }
    if (up != 1) return up;
    *rate = *started && *started == g_voice_at && g_voice_rate ? g_voice_rate : codec;
    return 1;
}

// The Opus rate for a stream of this rate: its own, or half of it for 32 kHz (which Opus has not: two samples become
// one on the way in, one becomes two on the way out); 0 = a rate we can't run.
static int opus_rate_for(int pcm_rate) { return opus_rate_ok(pcm_rate) ? pcm_rate : pcm_rate == 32000 ? 16000 : 0; }

// Capture side of a stepped route: waits for the phone's own call stream, then steps 1 to 3 above. The opened and
// prepared capture, with the stream's rate and the call stream's start it was set up on; NULL when the call ended
// while waiting, or after STEP_TRIES set-ups that failed (an open/close storm on a phone's audio hardware is worse
// than a call without our audio).
#define STEP_TRIES 20
static struct pcm *stepped_open(int *prate, long long *started) {
    static const struct timespec look = { .tv_nsec = 50 * 1000 * 1000 }, again = { .tv_nsec = 500 * 1000 * 1000 };
    struct timespec said = { 0 };
    for (int tries = 0; g_call_running; ) {
        int rate = 0;
        long long at = 0;
        int up = voice_up(g_cfg.card, g_cfg.voice_pcm, &rate, &at);
        if (up != 1 || !opus_rate_for(rate)) {
            if (log_throttle(&said, 10)) {
                if (up < 0) LOGW("stepped route: the kernel doesn't tell of the phone's call stream (pcm %d): waiting", g_cfg.voice_pcm);
                else if (up == 0) LOGI("stepped route: waiting for the phone's own call stream (pcm %d)", g_cfg.voice_pcm);
                else if (rate == 0) LOGW("stepped route: the phone's call stream is up, its rate is not known: waiting");
                else LOGW("stepped route: the phone's call stream runs at %d Hz, a rate we can't run: waiting", rate);
            }
            nanosleep(&look, NULL);
            continue;
        }
        if (++tries > STEP_TRIES) { LOGE("stepped route: %d set-ups failed, giving up for this call", STEP_TRIES); return NULL; }
        struct pcm *pcm = NULL;
        const char *failed = NULL;
        if (!step_ask(0)) failed = "the uplink selector was not put at the phone's microphone";
        else if (!(pcm = open_pcm(g_cfg.capture_pcm, PCM_IN, (unsigned)rate, 2, (unsigned)rate / 100))) failed = "the capture side did not open";
        else if (ta.prepare(pcm) != 0) failed = "the capture side did not prepare";
        else if (!step_ask(1)) failed = "the uplink selector was not put at our stream";
        if (!failed) {
            *prate = rate; *started = at;
            g_voice_at = at; g_voice_rate = rate;
            pcm_hold(LIVE_CAP, pcm);
            g_tot_steps++;
            pthread_mutex_lock(&g_step_lock);
            g_step_rate = rate; g_step_gen++; g_step_ready = 1;
            pthread_cond_broadcast(&g_step_cond);
            pthread_mutex_unlock(&g_step_lock);
            LOGI("stepped route up (set-up %u of this call): pcm %d at the call stream's %d Hz (%s), microphone off the uplink",
                 g_tot_steps, g_cfg.capture_pcm, rate, g_voice_by_proc ? "its own word" : "the codec's");
            return pcm;
        }
        LOGW("stepped route: %s (try %d of %d)", failed, tries, STEP_TRIES);
        if (pcm) ta.close(pcm);
        if (g_call_running) nanosleep(&again, NULL);
    }
    return NULL;
}

// Capture thread, before it closes its capture: the playback side goes first (its memory is what the kernel has on
// the modem's uplink), a quarter of a second at the longest (the playback loop looks every 10 ms).
static void stepped_down(void) {
    static const struct timespec tick = { .tv_nsec = 5 * 1000 * 1000 };
    g_step_ready = 0;
    for (int i = 0; i < 50 && g_play_open; i++) nanosleep(&tick, NULL);
}

// Playback side of a stepped route: once the capture thread has the route up, at its rate (step 4). NULL: the call ended.
static struct pcm *stepped_play_open(int *prate, int *gen, int period48, unsigned periods) {
    static const struct timespec again = { .tv_nsec = 500 * 1000 * 1000 };
    while (g_call_running) {
        if (!g_step_ready) { step_wait_ready(100); continue; }
        int rate = g_step_rate, g = g_step_gen;
        g_play_open = 1;
        struct pcm *pcm = open_pcm_n(g_cfg.inject_pcm, PCM_OUT, (unsigned)rate, 2, (unsigned)(period48 * rate / 48000), periods);
        if (pcm && g_step_ready && g == g_step_gen) { *prate = rate; *gen = g; return pcm_hold(LIVE_PLAY, pcm); }
        if (pcm) ta.close(pcm);
        g_play_open = 0;
        if (!pcm && g_call_running) nanosleep(&again, NULL);
    }
    return NULL;
}

static OpusEncoder *encoder_new(int rate) {
    int err = 0;
    OpusEncoder *enc = opus_encoder_create(rate, 1, OPUS_APPLICATION_VOIP, &err);
    if (!enc) { LOGE("opus encoder: %d", err); return NULL; }
    opus_encoder_ctl(enc, OPUS_SET_BITRATE(BITRATE));
    opus_encoder_ctl(enc, OPUS_SET_INBAND_FEC(1));
    opus_encoder_ctl(enc, OPUS_SET_PACKET_LOSS_PERC(LOSS_PERC));
    opus_encoder_ctl(enc, OPUS_SET_SIGNAL(OPUS_SIGNAL_VOICE));
    return enc;
}

static void *capture_main(void *arg) {
    (void)arg;
    set_realtime("capture");
    // Rate and channels from the profile (Opus: 8/12/16/24/48 kHz); a stereo capture is mixed down to mono.
    int crate = opus_rate_ok(g_cfg.capture_rate) ? g_cfg.capture_rate : CAP_RATE;
    int cch = g_cfg.capture_channels == 2 ? 2 : 1;
    int prate = 0;                                   // the PCM's own rate: the encoder's, or twice it (opus_rate_for)
    long long vstart = 0;                            // stepped: the start of the phone's call stream ours was set up on
    struct pcm *pcm = NULL;
    if (g_cfg.stepped) {
        cch = 2;
        pcm = stepped_open(&prate, &vstart);
        if (!pcm) return NULL;
        crate = opus_rate_for(prate);
    } else {
        pcm_negotiate(g_cfg.card, g_cfg.capture_pcm, 0, crate, cch, &crate, &cch);
        prate = crate;
    }
    int cframe = crate / 100;                        // 10 ms
    OpusEncoder *enc = encoder_new(crate);
    if (!enc) { if (pcm) { stepped_down(); pcm_release(LIVE_CAP, pcm); } return NULL; }
    if (!pcm) pcm = pcm_hold(LIVE_CAP, open_pcm(g_cfg.capture_pcm, PCM_IN, (unsigned)prate, (unsigned)cch, (unsigned)prate / 100));
    // The voice path may not be up yet, as for the playback below: retry, don't give up. One refusal 2 ms after the
    // call's controls were written ("cannot set hw params: Invalid argument", a Redmi Note 9, 8 Dec 2026) ended this
    // thread, and the phone heard nothing of the caller for the whole call (51 s, cap=0) while the other direction
    // played. The same pace as the playback's tries; the rate and channels are asked again each time.
    for (int tries = 1; !pcm && g_call_running && !g_cfg.stepped; tries++) {
        struct timespec wait = { .tv_sec = tries > 85 ? 1 : 0,
                                 .tv_nsec = tries > 85 ? 0 : tries > 25 ? 500 * 1000 * 1000 : 200 * 1000 * 1000 };
        nanosleep(&wait, NULL);
        int r2 = crate, c2 = cch;
        if (pcm_negotiate(g_cfg.card, g_cfg.capture_pcm, 0, crate, cch, &r2, &c2) == 0 && (r2 != crate || c2 != cch)) {
            OpusEncoder *e2 = encoder_new(r2);
            if (e2) { opus_encoder_destroy(enc); enc = e2; crate = r2; cch = c2; prate = crate; cframe = crate / 100; }
        }
        pcm = pcm_hold(LIVE_CAP, open_pcm(g_cfg.capture_pcm, PCM_IN, (unsigned)prate, (unsigned)cch, (unsigned)prate / 100));
        if (pcm) LOGI("capture PCM opened after %d tries", tries + 1);
    }
    if (!pcm) { opus_encoder_destroy(enc); return NULL; }

    int16_t pcmbuf[480 * 2];
    uint8_t pkt[HDR + MAX_PACKET];
    uint16_t seq = 0;
    struct timespec t0;
    clock_gettime(CLOCK_MONOTONIC, &t0);
    unsigned frames = 0;

    struct timespec err_log = { 0 };
    struct timespec prev_read = { 0 };                            // the last good read, {0} after an error
    unsigned long long cap_ns = 0;
    struct timespec backoff = { .tv_nsec = 10 * 1000 * 1000 };    // 10 ms: don't spin when the backend isn't streaming
    // One 10 ms period per read, paced by the DSP. Errors are rare with the system tinyalsa; the cap below
    // still stops a failing stream from storming the audio DSP (a storm rebooted the phone once).
    unsigned consecutive_err = 0;
    int capped = 0;                                               // the frame cap the encoder is set for
    int half_last = 0;                                            // 32 kHz: the sample before this read's first
    unsigned vlook = 0;                                           // stepped: reads since the last look at the call stream
    while (g_call_running) {
        int want = g_frame_max;
        if (want != capped) {
            // A cap is a bit rate too (bytes x 8 x 100 frames a second); what it leaves has no room for a second copy
            // of the frame before (in-band FEC), and the link it is for loses nothing, it only delays
            capped = want;
            opus_encoder_ctl(enc, OPUS_SET_BITRATE(want ? want * 800 : BITRATE));
            opus_encoder_ctl(enc, OPUS_SET_INBAND_FEC(want ? 0 : 1));
            opus_encoder_ctl(enc, OPUS_SET_PACKET_LOSS_PERC(want ? 0 : LOSS_PERC));
            if (want) LOGI("audio: caller frames capped at %d bytes", want); else LOGI("audio: caller frames uncapped");
        }
        if (!pcm && g_cfg.stepped) {
            // The whole set-up again, once the phone's own stream is up (again); at another rate, another encoder
            pcm = stepped_open(&prate, &vstart);
            if (!pcm) break;
            if (opus_rate_for(prate) != crate) {
                OpusEncoder *e2 = encoder_new(opus_rate_for(prate));
                if (!e2) break;
                opus_encoder_destroy(enc);
                enc = e2; crate = opus_rate_for(prate); cframe = crate / 100; capped = 0;
            }
            consecutive_err = 0; vlook = 0; half_last = 0;
            prev_read.tv_sec = 0; prev_read.tv_nsec = 0;
        }
        if (!pcm) {
            struct timespec slow = { .tv_nsec = 100 * 1000 * 1000 };
            pcm = pcm_hold(LIVE_CAP, open_pcm(g_cfg.capture_pcm, PCM_IN, (unsigned)prate, (unsigned)cch, (unsigned)prate / 100));
            if (!pcm) {
                if (++consecutive_err >= CAP_MAX_ERRORS) { LOGE("capture: cannot reopen, giving up for this call"); break; }
                nanosleep(&slow, NULL);
                continue;
            }
        }
        const int pframe = prate / 100;       // 10 ms of the PCM: cframe, or twice it
        int got = ta.read(pcm, pcmbuf, (unsigned)(pframe * cch) * sizeof(int16_t)) == 0 ? cframe : -1;
        if (got != cframe) {                  // error: don't encode a partial/garbage frame
            if (log_throttle(&err_log, 2)) LOGW("capture read failed: %s", ta.get_error(pcm));
            if (++consecutive_err >= CAP_MAX_ERRORS) {
                LOGE("capture: %u consecutive errors, giving up for this call (protecting the audio DSP)", consecutive_err);
                break;
            }
            g_st_caperr++;
            g_tot_caperr++;
            prev_read.tv_sec = 0; prev_read.tv_nsec = 0;         // the stream isn't running: this gap isn't a slow capture
            if (consecutive_err >= CAP_SLOW_AFTER) {     // e.g. outgoing call still dialing: voice path not up yet
                struct timespec slow = { .tv_nsec = 100 * 1000 * 1000 };
                nanosleep(&slow, NULL);
            }
            // Isolated fault: that 10 ms is lost; advance seq so the receiver conceals it.
            seq += CAP_FRAMES_PER_READ;
            if (consecutive_err == 1) continue;
            // Repeated faults: reopen the stream (fresh hw params).
            if (g_cfg.stepped) stepped_down();          // a stepped route: all its steps again, at the top of the loop
            pcm_release(LIVE_CAP, pcm);
            nanosleep(&backoff, NULL);
            pcm = g_cfg.stepped ? NULL
                : pcm_hold(LIVE_CAP, open_pcm(g_cfg.capture_pcm, PCM_IN, (unsigned)prate, (unsigned)cch, (unsigned)prate / 100));
            continue;                                   // NULL pcm is retried at the top of the loop
        }
        consecutive_err = 0;
        struct timespec read_at; clock_gettime(CLOCK_MONOTONIC, &read_at);
        if (prev_read.tv_sec || prev_read.tv_nsec) {
            cap_ns += (unsigned long long)(read_at.tv_sec - prev_read.tv_sec) * 1000000000ull + (unsigned long long)read_at.tv_nsec - (unsigned long long)prev_read.tv_nsec;
            g_tot_capms = (unsigned)(cap_ns / 1000000ull);
        }
        prev_read = read_at;
        if (g_cfg.stepped) {
            // Both channels carry the modem's one downlink channel: the left one
            for (int i = 0; i < pframe; i++) pcmbuf[i] = pcmbuf[2 * i];
            // The phone's own call stream, twice a second: gone, at another rate, or started anew (the kernel has put
            // the microphone back on the uplink then) means our streams close and the steps are taken again
            if (++vlook >= 50) {
                vlook = 0;
                int r2 = 0;
                long long at2 = 0;
                int up = voice_up(g_cfg.card, g_cfg.voice_pcm, &r2, &at2);
                if (up == 1 && !vstart) vstart = at2;
                // Its rate only where the stream itself tells it: the codec's last one is any stream's by now
                const int rate_changed = up == 1 && g_voice_by_proc && r2 != prate;
                if (up == 0 || rate_changed || (up == 1 && at2 && at2 != vstart)) {
                    LOGW("stepped route: the phone's call stream %s: our streams close", up == 0 ? "is gone" : rate_changed ? "changed its rate" : "was started anew");
                    stepped_down();
                    pcm_release(LIVE_CAP, pcm);
                    pcm = NULL;
                    continue;
                }
            }
        } else if (cch == 2) for (int i = 0; i < cframe; i++) pcmbuf[i] = (int16_t)(((int)pcmbuf[2 * i] + pcmbuf[2 * i + 1]) / 2);
        if (pframe == 2 * cframe) {
            // 32 kHz to the encoder's 16: each sample kept with half of its two neighbours (in place: what is written
            // lies behind what is still read)
            const int last = pcmbuf[pframe - 1];
            for (int i = 0; i < cframe; i++) {
                const int before = i ? pcmbuf[2 * i - 1] : half_last;
                pcmbuf[i] = (int16_t)((before + 2 * (int)pcmbuf[2 * i] + pcmbuf[2 * i + 1]) / 4);
            }
            half_last = last;
        }
        int rpeak = 0;
        for (int i = 0; i < cframe; i++) { int a = pcmbuf[i] < 0 ? -pcmbuf[i] : pcmbuf[i]; if (a > rpeak) rpeak = a; }
        if (rpeak > g_st_peak) g_st_peak = rpeak;
        if (rpeak > g_tot_peak) g_tot_peak = rpeak;
        g_tot_cap += CAP_FRAMES_PER_READ;
        if (rpeak > VOICED_PEAK) g_tot_voiced += CAP_FRAMES_PER_READ;
        for (int f = 0; f < CAP_FRAMES_PER_READ; f++) {
        int len = opus_encode(enc, pcmbuf + f * cframe, cframe, pkt + HDR, capped ? capped : MAX_PACKET);
        if (len < 0) { LOGW("opus encode: %d", len); continue; }
        if (len <= 2) { seq++; continue; }    // DTX: nothing to send, but keep seq = time
        pkt[0] = (uint8_t)(seq & 0xff);
        pkt[1] = (uint8_t)(seq >> 8);
        pkt[2] = 0;
        client_send(pkt, HDR + len);
        if (g_cfg.loopback) jb_put(seq, pkt + HDR, len);
        seq++;
        g_st_sent++;
        g_tot_sent++;
        }
        frames += CAP_FRAMES_PER_READ;
        if (frames >= 500) {     // ~5 s
            struct timespec now; clock_gettime(CLOCK_MONOTONIC, &now);
            double s = (now.tv_sec - t0.tv_sec) + (now.tv_nsec - t0.tv_nsec) / 1e9;
            LOGI("audio 5s: sent=%u txdrop=%u recv=%u fec=%u plc=%u late=%u catchup=%u caperr=%u peak=%d played=%u depthmax=%u (%.1f fps) "
                 "| held: jb=%.1fms floor=%dms reopen=%u (tune prime=%d keep=%d period=%d)",
                 g_st_sent, g_st_txdrop, g_st_recv, g_st_fec, g_st_plc, g_st_late, g_st_catchup, g_st_caperr, g_st_peak,
                 g_st_played, g_st_depth_max, frames / s,
                 g_st_jb_n ? g_st_jb_sum / g_st_jb_n * 10.0 : -1.0, g_st_floor * 10, g_st_reopen,
                 g_jb_prime, g_jb_keep, g_play_period);
            g_st_jb_sum = 0; g_st_jb_n = 0; g_st_reopen = 0;
            g_st_sent = g_st_txdrop = g_st_recv = g_st_fec = g_st_plc = g_st_late = g_st_catchup = g_st_caperr = 0;
            g_st_peak = 0; g_st_played = 0; g_st_depth_max = 0;
            frames = 0; t0 = now;
        }
    }
    if (g_cfg.stepped) stepped_down();
    if (pcm) pcm_release(LIVE_CAP, pcm);
    opus_encoder_destroy(enc);
    return NULL;
}

// ------------------------------------------------------------------ playback (client -> caller)

static void *playback_main(void *arg) {
    (void)arg;
    set_realtime("playback");
    int err = 0;
    // Decode straight at the inject PCM's rate (Opus: 8/12/16/24/48 kHz), 10 ms per write at any rate.
    const int want = opus_rate_ok(g_cfg.inject_rate) ? g_cfg.inject_rate : DEC_RATE;
    if (want != g_cfg.inject_rate) LOGW("inject rate %d isn't an Opus rate: playing at %d", g_cfg.inject_rate, want);
    int drate = want, ich = g_cfg.inject_channels == 2 ? 2 : 1;
    int base = g_play_period;                          // TUNE periods are given in 48 kHz frames
    int prate = 0, gen = 0;                            // the PCM's own rate (the decoder's, or twice it); stepped: the set-up
    struct pcm *pcm = NULL;
    if (g_cfg.stepped) {
        ich = 2;
        pcm = stepped_play_open(&prate, &gen, base, 2);
        if (!pcm) return NULL;
        drate = opus_rate_for(prate);
    } else {
        pcm_negotiate(g_cfg.card, g_cfg.inject_pcm, 1, want, ich, &drate, &ich);
    }
    int dframe = drate / 100;
    OpusDecoder *dec = opus_decoder_create(drate, 1, &err);
    if (!dec) { LOGE("opus decoder: %d", err); pcm_release(LIVE_PLAY, pcm); g_play_open = 0; return NULL; }

    int period = base * (g_cfg.stepped ? prate : drate) / 48000;
    if (!g_cfg.stepped) pcm = pcm_hold(LIVE_PLAY, open_pcm(g_cfg.inject_pcm, PCM_OUT, (unsigned)drate, (unsigned)ich, (unsigned)period));
    for (int tries = 1; !pcm && g_call_running; tries++) {     // the voice path may not be up yet: retry, don't give up
        // Quick at first (audio must start as the call connects), then easing off: a voice path that never opens
        // must not be hit 5 times a second for a whole call (an open/close storm on the audio DSP rebooted a phone).
        struct timespec wait = { .tv_sec = tries > 85 ? 1 : 0,
                                 .tv_nsec = tries > 85 ? 0 : tries > 25 ? 500 * 1000 * 1000 : 200 * 1000 * 1000 };
        nanosleep(&wait, NULL);
        // The voice path's constraints appear once the modem side runs: ask again, follow a changed rate.
        int r2 = drate, c2 = ich;
        if (pcm_negotiate(g_cfg.card, g_cfg.inject_pcm, 1, want, ich, &r2, &c2) == 0 && (r2 != drate || c2 != ich)) {
            OpusDecoder *d2 = opus_decoder_create(r2, 1, &err);
            if (d2) { opus_decoder_destroy(dec); dec = d2; drate = r2; ich = c2; dframe = drate / 100; period = base * drate / 48000; }
        }
        pcm = pcm_hold(LIVE_PLAY, open_pcm_n(g_cfg.inject_pcm, PCM_OUT, (unsigned)drate, (unsigned)ich, (unsigned)period, 2));
        if (pcm) LOGI("inject PCM opened after %d tries", tries + 1);
    }
    if (!pcm) { opus_decoder_destroy(dec); return NULL; }
    if (!g_cfg.stepped) prate = drate;
    jb_reset();                                         // packets queued while the voice path wasn't up are stale
    int up_prev = 0;                                    // 32 kHz: the sample before this frame's first

    int16_t mono[480];
    int16_t out[480 * 2];
    uint8_t pkt[MAX_PACKET];
    unsigned periods = 2, win_frames = 0, slow_windows = 0;
    struct timespec win_t0;
    clock_gettime(CLOCK_MONOTONIC, &win_t0);
    struct timespec werr_log = { 0 };
    struct timespec wbackoff = { .tv_nsec = 10 * 1000 * 1000 };

    while (g_call_running) {
        if (g_cfg.stepped && (!g_step_ready || g_step_gen != gen)) {
            // The capture thread is taking the route down (or has set it up anew): this side closes first and comes
            // back with the next set-up, at its rate
            pcm_release(LIVE_PLAY, pcm);
            g_play_open = 0;
            pcm = stepped_play_open(&prate, &gen, base, periods);
            if (!pcm) break;
            if (opus_rate_for(prate) != drate) {
                OpusDecoder *d2 = opus_decoder_create(opus_rate_for(prate), 1, &err);
                if (!d2) break;
                opus_decoder_destroy(dec);
                dec = d2; drate = opus_rate_for(prate); dframe = drate / 100;
            }
            period = base * prate / 48000;
            up_prev = 0;
            jb_reset();
        }
        if (base != g_play_period) {                    // TUNE changed the period: reopen with the new size
            pcm_release(LIVE_PLAY, pcm);
            base = g_play_period;
            period = base * prate / 48000;
            pcm = pcm_hold(LIVE_PLAY, open_pcm_n(g_cfg.inject_pcm, PCM_OUT, (unsigned)prate, (unsigned)ich, (unsigned)period, periods));
            LOGI("inject PCM reopened with %d-frame periods: %s", period, pcm ? "ok" : "FAILED");
            if (!pcm) {                                 // fall back to the proven 10 ms
                g_play_period = base = 480; period = prate / 100;
                pcm = pcm_hold(LIVE_PLAY, open_pcm(g_cfg.inject_pcm, PCM_OUT, (unsigned)prate, (unsigned)ich, (unsigned)period));
                if (!pcm) break;
            }
        }
        int len = 0, mode = 2;
        int have = jb_take(pkt, &len, &mode);
        if (g_client_up && g_jb_started) { g_tot_live++; if (!have) g_tot_starved++; }   // read unlocked: counters only
        int samples;
        if (!have) {
            // Nothing to play yet (priming / idle): emit one frame of silence to keep the clock.
            samples = dframe;
            memset(mono, 0, sizeof(mono));
        } else if (mode == 0) {
            samples = opus_decode(dec, pkt, len, mono, dframe, 0);
        } else if (mode == 1) {
            samples = opus_decode(dec, pkt, len, mono, dframe, 1);   // FEC from next packet
        } else {
            samples = opus_decode(dec, NULL, 0, mono, dframe, 0);    // PLC
        }
        if (samples < 0) { samples = dframe; memset(mono, 0, sizeof(mono)); }

        g_st_played++;
        g_tot_played++;
        { pthread_mutex_lock(&g_jb_lock); int d = jb_depth();
          if (g_jb_playing && d > (int)g_st_depth_max) g_st_depth_max = (unsigned)d; pthread_mutex_unlock(&g_jb_lock); }
        if (prate == 2 * drate) {
            // The decoder's 16 kHz to the stream's 32, both channels: each sample, and before it the one halfway
            // from the sample before
            for (int i = 0; i < samples; i++) {
                const int16_t half = (int16_t)((up_prev + mono[i]) / 2);
                out[4 * i] = out[4 * i + 1] = half;
                out[4 * i + 2] = out[4 * i + 3] = mono[i];
                up_prev = mono[i];
            }
            if (ta.write(pcm, out, (unsigned)samples * 4 * sizeof(int16_t)) != 0) { if (log_throttle(&werr_log, 2)) LOGW("inject write: %s", ta.get_error(pcm)); ta.prepare(pcm); nanosleep(&wbackoff, NULL); }
        } else if (ich == 2) {
            for (int i = 0; i < samples; i++) { out[2 * i] = mono[i]; out[2 * i + 1] = mono[i]; }
            if (ta.write(pcm, out, (unsigned)samples * 2 * sizeof(int16_t)) != 0) { if (log_throttle(&werr_log, 2)) LOGW("inject write: %s", ta.get_error(pcm)); ta.prepare(pcm); nanosleep(&wbackoff, NULL); }
        } else {
            if (ta.write(pcm, mono, (unsigned)samples * sizeof(int16_t)) != 0) { if (log_throttle(&werr_log, 2)) LOGW("inject write: %s", ta.get_error(pcm)); ta.prepare(pcm); nanosleep(&wbackoff, NULL); }
        }
        // Self-healing: the write loop is paced by the DSP, so a healthy stream runs at 100 frames/s. Below 90/s
        // for two seconds running means the stream is stuck in a bad state: reopen it, with one more period of
        // headroom each time it happens again in this call (2 -> 3 -> 4 periods).
        if (++win_frames >= 100) {
            struct timespec now; clock_gettime(CLOCK_MONOTONIC, &now);
            double secs = (now.tv_sec - win_t0.tv_sec) + (now.tv_nsec - win_t0.tv_nsec) / 1e9;
            slow_windows = (secs > 100 / 90.0) ? slow_windows + 1 : 0;
            if (slow_windows >= 2 && pcm) {
                if (periods < 4) periods++;
                LOGW("inject stream running at %.0f frames/s: reopening with %u periods", 100 / secs, periods);
                pcm_release(LIVE_PLAY, pcm);
                pcm = pcm_hold(LIVE_PLAY, open_pcm_n(g_cfg.inject_pcm, PCM_OUT, (unsigned)prate, (unsigned)ich,
                                 (unsigned)period, periods));
                g_st_reopen++;
                slow_windows = 0;
                if (!pcm) break;
            }
            win_frames = 0;
            clock_gettime(CLOCK_MONOTONIC, &win_t0);
        }
        if (g_stall_ms > 0) {                            // debug (STALL): reproduce a scheduling hiccup
            struct timespec st = { .tv_sec = g_stall_ms / 1000, .tv_nsec = (g_stall_ms % 1000) * 1000000L };
            LOGW("debug stall %d ms", g_stall_ms);
            g_stall_ms = 0;
            nanosleep(&st, NULL);
        }
    }
    pcm_release(LIVE_PLAY, pcm);
    g_play_open = 0;
    opus_decoder_destroy(dec);
    return NULL;
}

// ------------------------------------------------------------------ lifecycle

void audio_init(int allowed_uid) {
    g_allowed_uid = allowed_uid;
    step_init();
    if (pthread_create(&g_io_t, NULL, io_main, NULL) == 0) g_io_started = 1;
    else LOGE("audio io thread: %s", strerror(errno));
}

int audio_tune(int prime, int keep, int period) {
    if (prime < 1 || prime > 8 || keep < 0 || keep > 6 || (period != 240 && period != 480 && period != 960)) return -1;
    g_jb_prime = prime; g_jb_keep = keep; g_play_period = period;
    LOGI("audio tune: prime=%d keep=%d period=%d", prime, keep, period);
    return 0;
}

void audio_stall(int ms) { if (ms > 0 && ms <= 500) g_stall_ms = ms; }

int audio_frame_max(int bytes) {
    if (bytes != 0 && (bytes < FRAME_MAX_LEAST || bytes > MAX_PACKET)) return -1;
    g_frame_max = bytes;
    return 0;
}

void audio_tune_get(char *buf, size_t n) {
    snprintf(buf, n, "prime=%d keep=%d period=%d", g_jb_prime, g_jb_keep, g_play_period);
}

void audio_totals(char *buf, size_t n) {
    int w = snprintf(buf, n, "cap=%u voiced=%u sent=%u played=%u peak=%d txdrop=%u noclient=%u recv=%u plc=%u starved=%u live=%u capms=%u caperr=%u",
             g_tot_cap, g_tot_voiced, g_tot_sent, g_tot_played, g_tot_peak,
             g_tot_txdrop, g_tot_noclient, g_tot_recv, g_tot_plc, g_tot_starved, g_tot_live, g_tot_capms, g_tot_caperr);
    // A stepped route: its set-ups this call (0: the phone's own call stream never came up, or no set-up worked) and the rate
    if (g_cfg.stepped && w > 0 && (size_t)w < n) snprintf(buf + w, n - (size_t)w, " steps=%u vrate=%d", g_tot_steps, g_step_rate);
}

void audio_call_begin(const audio_cfg_t *cfg) {
    g_tot_cap = g_tot_voiced = g_tot_sent = g_tot_played = 0;
    g_tot_txdrop = g_tot_noclient = g_tot_recv = g_tot_plc = g_tot_starved = g_tot_live = 0;
    g_tot_capms = g_tot_caperr = 0;
    g_tot_peak = 0;
    if (g_call_running) audio_call_end();
    g_cfg = *cfg;
    g_step_ready = 0; g_step_rate = 0; g_play_open = 0; g_tot_steps = 0;
    g_voice_held_before = 0; g_voice_at = 0; g_voice_rate = 0;
    jb_reset();
    // A call's first "audio 5s" line counts this call alone (the counters kept the last call's tail since its last line)
    g_st_jb_sum = 0; g_st_jb_n = 0; g_st_reopen = 0;
    g_st_sent = g_st_txdrop = g_st_recv = g_st_fec = g_st_plc = g_st_late = g_st_catchup = g_st_caperr = 0;
    g_st_peak = 0; g_st_played = 0; g_st_depth_max = 0;
    g_call_running = 1;
    g_cap_started = pthread_create(&g_cap_t, NULL, capture_main, NULL) == 0;
    if (!g_cap_started) LOGE("capture thread: %s", strerror(errno));
    g_play_started = pthread_create(&g_play_t, NULL, playback_main, NULL) == 0;
    if (!g_play_started) LOGE("playback thread: %s", strerror(errno));
    LOGI("audio call begin (loopback=%d)", g_cfg.loopback);
}

void audio_call_end(void) {
    if (!g_call_running) return;
    g_call_running = 0;
    pthread_mutex_lock(&g_step_lock);       // a thread waiting for a step, or for the route to come up, returns now
    pthread_cond_broadcast(&g_step_cond);
    pthread_mutex_unlock(&g_step_lock);
    pcm_wake_all();                         // a read/write blocked on a stopped voice path returns now
    if (g_cap_started) pthread_join(g_cap_t, NULL);
    if (g_play_started) pthread_join(g_play_t, NULL);
    g_cap_started = g_play_started = 0;
    g_step_ready = 0;
    char t[320];
    audio_totals(t, sizeof(t));            // what flowed each way, for every call (diagnosis without a client)
    LOGI("audio call end: %s", t);
}

void audio_shutdown(void) {
    audio_call_end();
}
