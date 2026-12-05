// simrelayd's stepped route against a model of MediaTek's older audio driver (GPL-3.0-or-later). The daemon's own
// source is compiled in (its mixer ioctls pointed at the model, as in controls_test.c) and so is the audio pump
// (stepped_audio.c: its PCM functions are the model's); built and run by ../test.sh on a phone or an emulator.
//
// The model is what the kernel source says ("common_int", android_kernel_xiaomi_mt6765 10-alps: mtk-soc-pcm-voice-md1.c,
// mtk-soc-pcm-voice-usb.c, mtk-soc-afe-control.c, the MT6357 codec):
//   - the phone's own call stream, as it starts, links microphone -> modem and modem -> DAC, takes one user of the
//     microphone path and sets the modem's interface to its rate; its close undoes each, and switches the interface off
//   - the USB-call stream's capture, as it is prepared, links the modem to its memory, sets the modem's interface up
//     from ITS rate, and puts on the uplink what the selector names: the microphone (one more user of its path) or
//     the stream's playback memory; its close takes off what the selector names then, and switches the interface off
//   - the selector, written from "primary" to "usb" while that capture is prepared, takes the microphone off the
//     uplink (one user less) and puts the playback memory there; any other write only stores the value
//   - the microphone path's user count never goes below zero (the driver says "user count < 0" and carries on)
//   - an amplifier's switch does what it is told and tells nobody: no put handler reports a change
//   - the codec keeps the rate of the last stream prepared, playback and recording apart, and shows both as controls
// A kernel up to 4.14 tells of each stream in proc files; a newer one does not, and is asked through the stream itself.
#include <android/log.h>
#include <errno.h>
#include <poll.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <sound/asound.h>

#define TEST_DIR "/data/local/tmp/tosbisim-steptest"
#define CALL_ORIG TEST_DIR "/call-originals"

static int fake_ioctl(int fd, unsigned long req, void *arg);
#define ioctl(fd, req, arg) fake_ioctl((fd), (unsigned long)(req), (arg))
#define main simrelayd_main
#include "../simrelayd.c"
#undef main
#undef ioctl

void test_audio_setup(const char *proc);
void test_audio_attach(int (*f)(int, int, long long *));

// ------------------------------------------------------------------ the model
#define VOICE_PCM 2
#define USB_PCM 26
enum { PRIMARY, USB };
static pthread_mutex_t k_lock = PTHREAD_MUTEX_INITIALIZER;
static struct {
    int mic_to_modem, dl2_to_modem, modem_to_awb, modem_to_dac, modem_on;
    unsigned modem_rate;
    int mic_users, below_zero;              // the microphone path's users; times the count was asked below zero
    int select, modem_select;
    int usb_open[2], usb_prepared[2];       // [0] playback, [1] capture
    unsigned usb_rate[2], usb_ch[2];
    int voice_open;
    int opened_early;                       // the USB-call stream was opened while the phone's own stream was down
    unsigned long cap_frames, play_frames;
    int play_peak;
    int capture_closed_before_playback;     // a capture close found the playback side still open
    int read_fails;                         // reads of our capture that are to fail
    int proc_files;                         // the kernel has the per-stream proc files
    int looks;                              // times the stream was asked through itself
} K;

typedef struct { const char *name; int items; long val; int writes; } kctl_t;     // items 0: a number
static kctl_t kc[] = {
    { "USB_Modem_Select", 2, 0, 0 }, { "USB_Voice_UL_Select", 2, 0, 0 },
    { "Voice_Amp_Switch", 2, 0, 0 }, { "Speaker_Amp_Switch", 2, 0, 0 }, { "Audio_Amp_L_Switch", 2, 0, 0 },
    { "Codec_DAC_SampleRate", 0, 48000, 0 }, { "Codec_ADC_SampleRate", 0, 48000, 0 },
};
#define NKC ((int)(sizeof(kc) / sizeof(kc[0])))
#define FAKE_FD 1000
static kctl_t *kctl(const char *name) { for (int i = 0; i < NKC; i++) if (strcmp(kc[i].name, name) == 0) return &kc[i]; return NULL; }

static void mic_user(int more) {
    if (more) { K.mic_users++; return; }
    if (--K.mic_users < 0) { K.mic_users = 0; K.below_zero++; }
}

static void put_file(const char *name, const char *text) {
    char path[160];
    snprintf(path, sizeof(path), TEST_DIR "/card0/pcm%dp/sub0/%s", VOICE_PCM, name);
    if (!K.proc_files) { unlink(path); return; }
    FILE *f = fopen(path, "we");
    if (!f) { printf("cannot write %s: %s\n", path, strerror(errno)); exit(2); }
    fputs(text, f);
    fclose(f);
}

static long g_trigger = 100;
// The phone's own audio software starts the call's stream / closes it
static void phone_call_stream(int on, unsigned rate) {
    pthread_mutex_lock(&k_lock);
    if (on) {
        K.voice_open = 1;
        K.mic_to_modem = 1; K.modem_to_dac = 1;
        mic_user(1);
        K.modem_rate = rate; K.modem_on = 1;
        kctl("Codec_DAC_SampleRate")->val = kctl("Codec_ADC_SampleRate")->val = (long)rate;
    } else {
        K.voice_open = 0;
        K.mic_to_modem = 0; K.modem_to_dac = 0;
        K.modem_on = 0;
        mic_user(0);
    }
    pthread_mutex_unlock(&k_lock);
    char text[200];
    if (on) {
        snprintf(text, sizeof(text), "access: RW_INTERLEAVED\nformat: S16_LE\nsubformat: STD\nchannels: 2\nrate: %u (%u/1)\nperiod_size: 1024\nbuffer_size: 4096\n", rate, rate);
        put_file("hw_params", text);
        snprintf(text, sizeof(text), "state: RUNNING\nowner_pid   : 612\ntrigger_time: %ld.000123456\ntstamp      : 0.000000000\ndelay       : 0\navail       : 0\navail_max   : 0\n-----\nhw_ptr      : 0\nappl_ptr    : 0\n", ++g_trigger);
        put_file("status", text);
    } else {
        put_file("hw_params", "closed\n");
        put_file("status", "closed\n");
    }
}

int model_pcm_open(int dev, int in, unsigned rate, unsigned ch) {
    if (dev != USB_PCM) return -1;
    pthread_mutex_lock(&k_lock);
    if (!K.voice_open) K.opened_early++;
    K.usb_open[in] = 1; K.usb_rate[in] = rate; K.usb_ch[in] = ch;
    pthread_mutex_unlock(&k_lock);
    return 0;
}

void model_pcm_prepare(int dev, int in, unsigned rate) {
    if (dev != USB_PCM) return;
    pthread_mutex_lock(&k_lock);
    if (!K.usb_prepared[in]) {
        if (in) {
            if (K.select == PRIMARY) { mic_user(1); K.mic_to_modem = 1; } else K.dl2_to_modem = 1;
            K.modem_to_awb = 1;
            K.modem_rate = rate; K.modem_on = 1;
        }
        kctl(in ? "Codec_ADC_SampleRate" : "Codec_DAC_SampleRate")->val = (long)rate;
        K.usb_prepared[in] = 1;
    }
    pthread_mutex_unlock(&k_lock);
}

void model_pcm_close(int dev, int in) {
    if (dev != USB_PCM) return;
    pthread_mutex_lock(&k_lock);
    if (in && K.usb_open[0]) K.capture_closed_before_playback++;
    if (K.usb_prepared[in]) {
        K.usb_prepared[in] = 0;
        if (in) {
            if (K.select == PRIMARY) { mic_user(0); K.mic_to_modem = 0; } else K.dl2_to_modem = 0;
            K.modem_to_awb = 0;
            K.modem_on = 0;
        }
    }
    K.usb_open[in] = 0;
    pthread_mutex_unlock(&k_lock);
}

void model_pcm_moved(int dev, int in, const int16_t *data, unsigned frames, unsigned ch) {
    if (dev != USB_PCM) return;
    pthread_mutex_lock(&k_lock);
    if (in) K.cap_frames += frames;
    else {
        K.play_frames += frames;
        for (unsigned i = 0; i < frames * ch; i++) { int a = data[i] < 0 ? -data[i] : data[i]; if (a > K.play_peak) K.play_peak = a; }
    }
    pthread_mutex_unlock(&k_lock);
}

int model_read_fails(void) {
    pthread_mutex_lock(&k_lock);
    int fail = K.read_fails > 0;
    if (fail) K.read_fails--;
    pthread_mutex_unlock(&k_lock);
    return fail;
}

// A stream that is open, asked through itself (a second opener): its state and the time of its start
static int model_attach(int card, int dev, long long *started) {
    (void)card;
    *started = 0;
    if (dev != VOICE_PCM) return -1;
    K.looks++;
    if (!K.voice_open) return 0;
    *started = g_trigger * 1000000000LL + 123456;
    return 1;
}
static int no_attach(int card, int dev, long long *started) { (void)card; (void)dev; *started = 0; return -1; }

static int fake_ioctl(int fd, unsigned long req, void *arg) {
    if (fd != FAKE_FD) { errno = EBADF; return -1; }
    if (req == (unsigned long)SNDRV_CTL_IOCTL_ELEM_INFO) {
        struct snd_ctl_elem_info *in = arg;
        for (int i = 0; i < NKC; i++) {
            if (in->id.numid != (unsigned)(i + 1) && strcmp((const char *)in->id.name, kc[i].name) != 0) continue;
            in->id.numid = (unsigned)(i + 1);
            in->count = 1;
            in->access = SNDRV_CTL_ELEM_ACCESS_READWRITE;
            if (kc[i].items == 0) {
                in->type = SNDRV_CTL_ELEM_TYPE_INTEGER;
                in->value.integer.min = 0; in->value.integer.max = 192000;
                return 0;
            }
            in->type = SNDRV_CTL_ELEM_TYPE_ENUMERATED;
            in->value.enumerated.items = (unsigned)kc[i].items;
            return 0;
        }
        errno = ENOENT;
        return -1;
    }
    if (req == (unsigned long)SNDRV_CTL_IOCTL_ELEM_READ || req == (unsigned long)SNDRV_CTL_IOCTL_ELEM_WRITE) {
        struct snd_ctl_elem_value *v = arg;
        if (v->id.numid < 1 || v->id.numid > (unsigned)NKC) { errno = ENOENT; return -1; }
        kctl_t *c = &kc[v->id.numid - 1];
        if (req == (unsigned long)SNDRV_CTL_IOCTL_ELEM_READ) {
            if (c->items == 0) v->value.integer.value[0] = c->val; else v->value.enumerated.item[0] = (unsigned)c->val;
            return 0;
        }
        if (c->items == 0) { c->val = v->value.integer.value[0]; return 0; }
        long val = (long)v->value.enumerated.item[0];
        if (val < 0 || val >= c->items) { errno = EINVAL; return -1; }
        pthread_mutex_lock(&k_lock);
        c->writes++;
        if (strcmp(c->name, "USB_Voice_UL_Select") == 0) {
            if (K.usb_prepared[1] && K.select != val && K.select == PRIMARY) {
                K.mic_to_modem = 0;
                mic_user(0);
                K.dl2_to_modem = 1;
            }
            K.select = (int)val;
        }
        c->val = val;
        pthread_mutex_unlock(&k_lock);
        return 0;                                       // "nothing changed", whatever changed: no control event
    }
    if (req == (unsigned long)SNDRV_CTL_IOCTL_PCM_INFO) {
        struct snd_pcm_info *info = arg;
        if (info->device != VOICE_PCM) { errno = ENXIO; return -1; }
        info->subdevices_count = 1;
        info->subdevices_avail = K.voice_open ? 0 : 1;
        return 0;
    }
    errno = ENOTTY;
    return -1;
}

// ------------------------------------------------------------------ the test
static int failed = 0;
#define CHECK(what, cond) do { if (cond) printf("  ok    %s\n", what); else { printf("  FAIL  %s (line %d)\n", what, __LINE__); failed++; } } while (0)

// What the daemon's main loop does between commands, for [ms]: the pump's steps as they are asked, and the look at
// the held controls every p.watch_ms.
static void spin(int ms) {
    struct timespec t0, now;
    clock_gettime(CLOCK_MONOTONIC, &t0);
    long long looked = 0;
    for (;;) {
        clock_gettime(CLOCK_MONOTONIC, &now);
        long long el = (now.tv_sec - t0.tv_sec) * 1000LL + (now.tv_nsec - t0.tv_nsec) / 1000000;
        if (el >= ms) return;
        struct pollfd pf = { .fd = audio_step_fd(), .events = POLLIN };
        if (poll(&pf, 1, 5) > 0) on_step();
        if ((g_call || g_quiet) && p.watch_ms > 0 && el - looked >= p.watch_ms) { look_at_held(); looked = el; }
    }
}

static void profile(void) {
    char line[][64] = { "voice.pcm.1 2", "voice.pcm.2 -1", "capture.pcm 26", "inject.pcm 26", "capture -", "rec_config -",
                        "inject.1 -", "inject.2 -", "mute.tx -", "mute.rx -", "uplink.select USB_Voice_UL_Select", "watch 100",
                        "voice.rate.play Codec_DAC_SampleRate", "voice.rate.rec Codec_ADC_SampleRate",
                        "call.clear 1", "call USB_Modem_Select=0", "call Voice_Amp_Switch=0", "call Speaker_Amp_Switch=0",
                        "call Audio_Amp_L_Switch=0", "call.quiet Voice_Amp_Switch", "call.quiet Speaker_Amp_Switch",
                        "call.quiet Audio_Amp_L_Switch", "call.rest Voice_Amp_Switch", "call.rest Speaker_Amp_Switch",
                        "call.rest Audio_Amp_L_Switch" };
    for (size_t i = 0; i < sizeof(line) / sizeof(line[0]); i++) {
        char *sp = strchr(line[i], ' ');
        *sp = 0;
        if (set_key(line[i], sp + 1) < 0) { printf("SET %s refused\n", line[i]); exit(2); }
    }
}

// One of the pump's totals ("cap=", "voiced=" ...), as the app reads them
static long total(const char *key) {
    char t[320], k[32];
    audio_totals(t, sizeof(t));
    snprintf(k, sizeof(k), " %s=", key);
    const char *at = strncmp(t, k + 1, strlen(k) - 1) == 0 ? t - 1 : strstr(t, k);
    return at ? atol(at + strlen(k)) : -1;
}

static int links_as_wanted(void) { return !K.mic_to_modem && K.dl2_to_modem && K.modem_to_awb && K.modem_on; }

int main(void) {
    mkdir(TEST_DIR, 0700);
    mkdir(TEST_DIR "/card0", 0700);
    char d[160];
    snprintf(d, sizeof(d), TEST_DIR "/card0/pcm%dp", VOICE_PCM);
    mkdir(d, 0700);
    strcat(d, "/sub0");
    mkdir(d, 0700);
    memset(&K, 0, sizeof(K));
    K.proc_files = 1;
    phone_call_stream(0, 0);
    K.mic_users = 0; K.below_zero = 0;
    test_audio_setup(TEST_DIR);
    g_ctl = FAKE_FD;
    profile();

    printf("a call whose audio the phone starts after CALL_START (an incoming call, answered)\n");
    call_start(1);
    spin(300);
    CHECK("nothing of ours is opened before the phone's own call stream is up", !K.usb_open[0] && !K.usb_open[1] && K.opened_early == 0);
    kctl("Voice_Amp_Switch")->val = 1;                  // the phone's audio software: earpiece on, then the call stream
    phone_call_stream(1, 16000);
    spin(400);
    CHECK("both sides of the stream are open, at the call's 16 kHz, two channels",
          K.usb_open[0] && K.usb_open[1] && K.usb_rate[0] == 16000 && K.usb_rate[1] == 16000 && K.usb_ch[0] == 2 && K.usb_ch[1] == 2);
    CHECK("the microphone is off the uplink, our playback is on it, the downlink comes to us", links_as_wanted());
    CHECK("the modem's interface runs at the call's rate", K.modem_rate == 16000);
    CHECK("the microphone path has the phone's one user, and was never counted below zero", K.mic_users == 1 && K.below_zero == 0);
    CHECK("the earpiece amplifier is off again", kctl("Voice_Amp_Switch")->val == 0);
    spin(400);
    char tot[320];
    audio_totals(tot, sizeof(tot));
    printf("        %s\n", tot);
    CHECK("the caller's audio is read and heard as voice", total("cap") > 20 && total("voiced") > 20);
    CHECK("our side is written into the call", K.play_frames > 20 * 160);
    CHECK("one set-up was needed", strstr(tot, "steps=1 vrate=16000") != NULL);

    printf("the phone switches an amplifier on in mid-call, and says nothing\n");
    kctl("Speaker_Amp_Switch")->val = 1;
    spin(250);
    CHECK("it is off again within a quarter of a second", kctl("Speaker_Amp_Switch")->val == 0);

    printf("the phone closes its call stream and starts it anew (a change of its route)\n");
    phone_call_stream(0, 0);
    phone_call_stream(1, 16000);
    CHECK("the kernel has the microphone on the uplink again", K.mic_to_modem == 1);
    spin(1500);
    CHECK("our streams were closed and set up again: the microphone is off the uplink", links_as_wanted() && K.usb_open[0] && K.usb_open[1]);
    CHECK("the playback side closed before the capture side", K.capture_closed_before_playback == 0);
    CHECK("the microphone path's count is right", K.mic_users == 1 && K.below_zero == 0);
    audio_totals(tot, sizeof(tot));
    CHECK("that was the second set-up", strstr(tot, "steps=2") != NULL);

    printf("the call ends: the phone closes its stream, then CALL_END (outputs kept silent)\n");
    phone_call_stream(0, 0);
    restore_calls("test", 1);
    CHECK("our streams are closed", !K.usb_open[0] && !K.usb_open[1] && !K.usb_prepared[0] && !K.usb_prepared[1]);
    CHECK("no link is left, the modem's interface is off", !K.mic_to_modem && !K.dl2_to_modem && !K.modem_to_awb && !K.modem_on);
    CHECK("the microphone path has no user, and was never counted below zero", K.mic_users == 0 && K.below_zero == 0);
    CHECK("the selector is at the phone's microphone again", K.select == PRIMARY);
    CHECK("the three amplifier switches stay held", g_quiet && g_nm == 3);
    kctl("Voice_Amp_Switch")->val = 1;                  // Android's own tone after the call
    spin(250);
    CHECK("an amplifier switched on for a tone after the call is off again", kctl("Voice_Amp_Switch")->val == 0);
    restore_all("QUIET_END");
    CHECK("after the call the amplifiers stay off, though one was on when the call took it",
          kctl("Voice_Amp_Switch")->val == 0 && kctl("Speaker_Amp_Switch")->val == 0 && g_nm == 0);

    printf("a call at 32 kHz, its audio up before CALL_START (a call we dial)\n");
    memset(&K.cap_frames, 0, sizeof(K.cap_frames));
    K.play_frames = 0;
    kctl("Voice_Amp_Switch")->val = 1;
    phone_call_stream(1, 32000);
    call_start(1);
    spin(600);
    CHECK("both sides run at 32 kHz", K.usb_open[0] && K.usb_open[1] && K.usb_rate[0] == 32000 && K.usb_rate[1] == 32000);
    CHECK("the modem's interface keeps the call's rate", K.modem_rate == 32000 && links_as_wanted());
    CHECK("the earpiece amplifier is off", kctl("Voice_Amp_Switch")->val == 0);
    CHECK("audio moves at that rate both ways", K.cap_frames > 20 * 320 && K.play_frames > 20 * 320 && total("voiced") > 20);

    printf("the app goes away in mid-call: everything is given back to the call that still runs\n");
    restore_all("client disconnected mid-call");
    CHECK("our streams are closed, the selector is at the phone's microphone", !K.usb_open[0] && !K.usb_open[1] && K.select == PRIMARY);
    CHECK("the earpiece amplifier is on again, as the phone's audio software has it", kctl("Voice_Amp_Switch")->val == 1);
    CHECK("the microphone path keeps the phone's one user", K.mic_users == 1 && K.below_zero == 0);
    phone_call_stream(0, 0);
    CHECK("and none after the phone's own close", K.mic_users == 0 && K.below_zero == 0);

    printf("a call whose stream never comes up (it only rings out)\n");
    kctl("Voice_Amp_Switch")->val = 0;
    K.opened_early = 0;
    call_start(1);
    spin(300);
    restore_all("CALL_END");
    CHECK("nothing was opened", K.opened_early == 0 && !K.usb_open[0] && !K.usb_open[1]);
    audio_totals(tot, sizeof(tot));
    CHECK("and the totals say so", strstr(tot, "steps=0") != NULL);

    printf("a newer kernel, without the per-stream proc files: the stream is asked through itself, the rate is the codec's\n");
    K.proc_files = 0;
    phone_call_stream(0, 0);                            // the files are gone
    K.mic_users = 0; K.below_zero = 0;
    test_audio_attach(model_attach);
    kctl("Codec_DAC_SampleRate")->val = kctl("Codec_ADC_SampleRate")->val = 48000;      // music, before the call
    call_start(1);
    spin(300);
    CHECK("nothing of ours is opened before the phone's own call stream is up", !K.usb_open[0] && !K.usb_open[1] && K.looks > 0);
    phone_call_stream(1, 16000);
    spin(400);
    CHECK("both sides run at the codec's 16 kHz, the microphone is off the uplink",
          K.usb_rate[0] == 16000 && K.usb_rate[1] == 16000 && links_as_wanted() && K.modem_rate == 16000);
    kctl("Codec_DAC_SampleRate")->val = kctl("Codec_ADC_SampleRate")->val = 48000;      // another stream is set up in mid-call
    spin(1200);
    audio_totals(tot, sizeof(tot));
    CHECK("another stream's rate in the codec changes nothing", strstr(tot, "steps=1 vrate=16000") != NULL && K.modem_rate == 16000);
    K.read_fails = 3;                                   // our own capture stumbles: the set-up is done again
    spin(1500);
    audio_totals(tot, sizeof(tot));
    CHECK("a set-up for the same start of the call stream keeps its rate", strstr(tot, "steps=2 vrate=16000") != NULL
          && K.usb_rate[1] == 16000 && K.modem_rate == 16000 && links_as_wanted());
    CHECK("the microphone path's count is right", K.mic_users == 1 && K.below_zero == 0);
    phone_call_stream(0, 0);
    phone_call_stream(1, 8000);                         // the phone starts its stream anew, at another rate
    spin(1500);
    audio_totals(tot, sizeof(tot));
    CHECK("a new start of the call stream is seen, and its rate taken", strstr(tot, "steps=3 vrate=8000") != NULL
          && K.usb_rate[0] == 8000 && K.modem_rate == 8000 && links_as_wanted());
    phone_call_stream(0, 0);
    restore_all("CALL_END");
    CHECK("after the call: no link, no user of the microphone path, nothing below zero",
          !K.mic_to_modem && !K.dl2_to_modem && !K.modem_to_awb && K.mic_users == 0 && K.below_zero == 0);

    printf("a kernel where the stream can't be asked either: open at two looks in a row counts as up\n");
    test_audio_attach(no_attach);
    call_start(1);
    spin(200);
    phone_call_stream(1, 16000);
    spin(500);
    CHECK("both sides run at the codec's 16 kHz, the microphone is off the uplink",
          K.usb_open[0] && K.usb_open[1] && K.usb_rate[1] == 16000 && links_as_wanted());
    phone_call_stream(0, 0);
    spin(800);
    CHECK("our streams close when the phone's stream is gone", !K.usb_open[0] && !K.usb_open[1]);
    restore_all("CALL_END");
    CHECK("after the call: nothing is left, nothing was counted below zero", !K.dl2_to_modem && K.mic_users == 0 && K.below_zero == 0);
    kctl("Codec_DAC_SampleRate")->val = kctl("Codec_ADC_SampleRate")->val = 44100;
    call_start(1);
    phone_call_stream(1, 16000);
    kctl("Codec_DAC_SampleRate")->val = kctl("Codec_ADC_SampleRate")->val = 44100;      // no telephone rate to be had
    K.opened_early = 0;
    spin(500);
    CHECK("without a rate it can run, nothing is opened", !K.usb_open[0] && !K.usb_open[1]);
    phone_call_stream(0, 0);
    restore_all("CALL_END");
    test_audio_attach(NULL);

    unlink(CALL_ORIG);
    printf(failed ? "\n%d check(s) FAILED\n" : "\nall checks passed\n", failed);
    return failed ? 1 : 0;
}
