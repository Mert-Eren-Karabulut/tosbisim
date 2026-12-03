// simrelayd's control handling against a made-up kernel (GPL-3.0-or-later). The daemon's own source is compiled in
// with its mixer ioctls pointed at a small model of ALSA controls, so what is tested is the code a phone runs.
// Built and run by ../test.sh on a phone or an emulator (it needs Android's headers and libc, not root or a sound
// card). The model's "SX" volume is Qualcomm's bolero RX_RXn Digital Volume as the kernel source has it
// (SOC_SINGLE_SX_TLV, min -84, max 40, an 8-bit register): a read answers register + 84 without wrapping at 8 bits,
// so everything below 0 dB reads 256 too high; the "checked" kind also refuses a written value above 40, as a kernel
// with the bounds check for SX controls does.
#include <android/log.h>
#include <errno.h>
#include <stdio.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sound/asound.h>

static int fake_ioctl(int fd, unsigned long req, void *arg);
#define ioctl(fd, req, arg) fake_ioctl((fd), (unsigned long)(req), (arg))
#define main simrelayd_main
#include "../simrelayd.c"
#undef main
#undef ioctl

enum { PLAIN, SX_CHECKED, SX_LOOSE, CLAMPED, SWITCH, NUMBER };
typedef struct { const char *name; int kind; long reg; int taken, refused_n; } fake_t;
static fake_t k[] = {
    { "Plain Volume", PLAIN, 60, 0, 0 },
    { "Checked A Volume", SX_CHECKED, 0x00, 0, 0 },     // at 0 dB, as after a boot: reads 84
    { "Checked B Volume", SX_CHECKED, 0xAC, 0, 0 },     // left at -84 dB by an older host: reads 256
    { "Loose Volume", SX_LOOSE, 0x00, 0, 0 },
    { "Clamped Volume", CLAMPED, 7, 0, 0 },             // never below 1
    { "Some Switch", SWITCH, 1, 0, 0 },
    { "Quiet Volume", PLAIN, 0, 0, 0 },                 // already at the value a call wants
    { "Some Config", NUMBER, 2, 0, 0 },                 // a number that is no gain
    { "Scaled Gain", PLAIN, 30, 0, 0 },                 // a gain by its dB scale, not by its name
};
#define NK ((int)(sizeof(k) / sizeof(k[0])))
#define FAKE_FD 1000

static long fake_get(const fake_t *c) {
    if (c->kind == SX_CHECKED || c->kind == SX_LOOSE) return (c->reg & 0xff) + 84;
    return c->reg;
}

static int fake_ioctl(int fd, unsigned long req, void *arg) {
    if (fd != FAKE_FD) { errno = EBADF; return -1; }
    if (req == (unsigned long)SNDRV_CTL_IOCTL_ELEM_INFO) {
        struct snd_ctl_elem_info *in = arg;
        for (int i = 0; i < NK; i++) {
            if (in->id.numid != (unsigned)(i + 1) && strcmp((const char *)in->id.name, k[i].name) != 0) continue;
            in->id.numid = (unsigned)(i + 1);
            in->count = 1;
            in->access = SNDRV_CTL_ELEM_ACCESS_READWRITE | (strstr(k[i].name, "Gain") ? SNDRV_CTL_ELEM_ACCESS_TLV_READ : 0);
            in->type = k[i].kind == SWITCH ? SNDRV_CTL_ELEM_TYPE_BOOLEAN : SNDRV_CTL_ELEM_TYPE_INTEGER;
            in->value.integer.min = 0;
            in->value.integer.max = k[i].kind == SWITCH ? 1 : k[i].kind == CLAMPED ? 10 : 124;
            return 0;
        }
        errno = ENOENT;
        return -1;
    }
    if (req == (unsigned long)SNDRV_CTL_IOCTL_ELEM_READ || req == (unsigned long)SNDRV_CTL_IOCTL_ELEM_WRITE) {
        struct snd_ctl_elem_value *v = arg;
        if (v->id.numid < 1 || v->id.numid > (unsigned)NK) { errno = ENOENT; return -1; }
        fake_t *c = &k[v->id.numid - 1];
        if (req == (unsigned long)SNDRV_CTL_IOCTL_ELEM_READ) { v->value.integer.value[0] = fake_get(c); return 0; }
        long val = v->value.integer.value[0];
        if (val < 0 || (c->kind == SX_CHECKED && val > 40)) { c->refused_n++; errno = EINVAL; return -1; }
        c->taken++;
        if (c->kind == SX_CHECKED || c->kind == SX_LOOSE) c->reg = (val - 84) & 0xff;
        else if (c->kind == CLAMPED) c->reg = val < 1 ? 1 : val;
        else c->reg = val;
        return 0;
    }
    errno = ENOTTY;
    return -1;
}

static int failed = 0;
#define CHECK(what, cond) do { if (cond) printf("  ok    %s\n", what); else { printf("  FAIL  %s (line %d)\n", what, __LINE__); failed++; } } while (0)
static fake_t *ctl(const char *name) { for (int i = 0; i < NK; i++) if (strcmp(k[i].name, name) == 0) return &k[i]; return NULL; }
static unsigned id(const char *name) { return (unsigned)(ctl(name) - k) + 1; }
static void event(const char *name, int times) { for (int i = 0; i < times; i++) on_ctl_event(id(name)); }

int main(void) {
    g_ctl = FAKE_FD;
    long long zero = 0;

    printf("an ordinary volume\n");
    fake_t *c = ctl("Plain Volume");
    CHECK("is taken and set", manage("Plain Volume", &zero, 1, 0) != NULL && c->reg == 0);
    int before = c->taken;
    event("Plain Volume", 20);
    CHECK("is not written again while it holds our value", c->taken == before);
    c->reg = 50;                                         // the phone's own audio software sets it anew
    event("Plain Volume", 1);
    CHECK("is put back when someone else changes it", c->reg == 0);

    printf("a codec volume whose kernel refuses its own value (the Mi 10T Pro's)\n");
    c = ctl("Checked A Volume");
    CHECK("is not taken", manage("Checked A Volume", &zero, 1, 0) == NULL);
    CHECK("stays where the phone had it", c->reg == 0x00 && c->taken == 0);
    CHECK("was asked once", c->refused_n == 1);
    CHECK("is not asked again at the next call", manage("Checked A Volume", &zero, 1, 0) == NULL && c->refused_n == 1 && c->taken == 0);
    c = ctl("Checked B Volume");
    CHECK("one an older host left at the bottom is not taken either", manage("Checked B Volume", &zero, 1, 0) == NULL && c->reg == 0xAC && c->taken == 0);

    printf("the same volume on a kernel that takes every value\n");
    c = ctl("Loose Volume");
    managed_t *m = manage("Loose Volume", &zero, 1, 0);
    CHECK("is taken and at the bottom", m != NULL && c->reg == 0xAC);
    CHECK("is known to read 256 while it holds our 0", m != NULL && m->held[0] == 256 && m->want[0] == 0);
    before = c->taken;
    event("Loose Volume", 20);
    CHECK("is not written again at every route change", c->taken == before);
    c->reg = 0x00;                                       // 0 dB again, by someone else
    event("Loose Volume", 1);
    CHECK("is put back when someone else changes it", c->reg == 0xAC);

    printf("a volume the driver clamps\n");
    c = ctl("Clamped Volume");
    m = manage("Clamped Volume", &zero, 1, 0);
    CHECK("is taken, and known to read 1 for our 0", m != NULL && c->reg == 1 && m->held[0] == 1);
    before = c->taken;
    event("Clamped Volume", 20);
    CHECK("is not written again and again", c->taken == before);

    printf("controls with nothing to ask\n");
    c = ctl("Some Switch");
    long long off = 0;
    CHECK("a switch is set with one write", manage("Some Switch", &off, 1, 0) != NULL && c->reg == 0 && c->taken == 1);
    c = ctl("Quiet Volume");
    CHECK("a volume already at our value is set with one write", manage("Quiet Volume", &zero, 1, 0) != NULL && c->taken == 1);
    c = ctl("Some Config");
    long long one = 1;
    CHECK("a number that is no gain is set with one write", manage("Some Config", &one, 1, 0) != NULL && c->reg == 1 && c->taken == 1);
    c = ctl("Scaled Gain");
    CHECK("a gain known by its dB scale is asked first", manage("Scaled Gain", &zero, 1, 0) != NULL && c->reg == 0 && c->taken == 2);

    printf("the call's end\n");
    CHECK("seven controls were held", g_nm == 7);
    restore_all("test");
    CHECK("the ordinary volume has its own value back", ctl("Plain Volume")->reg == 60);
    CHECK("the codec volume is at 0 dB again", ctl("Loose Volume")->reg == 0x00);
    CHECK("the clamped volume has its own value back", ctl("Clamped Volume")->reg == 7);
    CHECK("the switch is on again", ctl("Some Switch")->reg == 1);
    CHECK("the number and the gain have their own values back", ctl("Some Config")->reg == 2 && ctl("Scaled Gain")->reg == 30);
    CHECK("the refused volumes were never written", ctl("Checked A Volume")->taken == 0 && ctl("Checked B Volume")->taken == 0);
    CHECK("nothing is held", g_nm == 0);

    printf(failed ? "\n%d check(s) FAILED\n" : "\nall checks passed\n", failed);
    return failed ? 1 : 0;
}
