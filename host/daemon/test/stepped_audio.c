// The audio pump (../audio.c) with its PCM functions pointed at the test's model of a kernel (GPL-3.0-or-later):
// see stepped_test.c. The pump's own code is compiled in unchanged; only the library it would load and the proc
// folder it reads are the test's.
#include "../audio.c"

struct pcm { int dev, in, ok, prepared, stopped; unsigned rate, ch; };

// The model (stepped_test.c)
int model_pcm_open(int dev, int in, unsigned rate, unsigned ch);
void model_pcm_prepare(int dev, int in, unsigned rate);
void model_pcm_close(int dev, int in);
void model_pcm_moved(int dev, int in, const int16_t *data, unsigned frames, unsigned ch);
int model_read_fails(void);

static struct pcm *f_open(unsigned card, unsigned dev, unsigned flags, struct pcm_config *c) {
    (void)card;
    struct pcm *p = calloc(1, sizeof(*p));
    p->dev = (int)dev; p->in = flags == PCM_IN; p->rate = c->rate; p->ch = c->channels;
    p->ok = model_pcm_open(p->dev, p->in, p->rate, p->ch) == 0;
    return p;
}
static int f_ready(struct pcm *p) { return p->ok; }
static const char *f_error(struct pcm *p) { (void)p; return "the model refused"; }
static int f_prepare(struct pcm *p) { if (!p->prepared) model_pcm_prepare(p->dev, p->in, p->rate); p->prepared = 1; return 0; }
static void f_period(const struct pcm *p, unsigned frames) {
    struct timespec t = { .tv_nsec = (long)(1000000000ull * frames / p->rate) };
    nanosleep(&t, NULL);
}
static int f_read(struct pcm *p, void *data, unsigned bytes) {
    if (p->stopped) return -1;
    f_prepare(p);
    unsigned frames = bytes / (p->ch * 2);
    f_period(p, frames);
    if (model_read_fails()) return -1;
    int16_t *s = data;
    // A loud tone on the left channel only: the pump is to take the left one
    for (unsigned i = 0; i < frames; i++) { s[i * p->ch] = (int16_t)((i / 8) % 2 ? 6000 : -6000); if (p->ch > 1) s[i * p->ch + 1] = 0; }
    model_pcm_moved(p->dev, 1, s, frames, p->ch);
    return 0;
}
static int f_write(struct pcm *p, const void *data, unsigned bytes) {
    if (p->stopped) return -1;
    f_prepare(p);
    unsigned frames = bytes / (p->ch * 2);
    f_period(p, frames);
    model_pcm_moved(p->dev, 0, data, frames, p->ch);
    return 0;
}
static int f_close(struct pcm *p) { if (p->ok) model_pcm_close(p->dev, p->in); free(p); return 0; }
static int f_stop(struct pcm *p) { p->stopped = 1; return 0; }

// How a stream that is open is asked on a kernel without the proc files: the model's answer, or the real code's (NULL)
void test_audio_attach(int (*f)(int, int, long long *)) { g_voice_attach = f ? f : voice_attach; }

void test_audio_setup(const char *proc) {
    g_proc_asound = proc;
    step_init();
    ta.open = f_open; ta.is_ready = f_ready; ta.get_error = f_error; ta.read = f_read; ta.write = f_write;
    ta.close = f_close; ta.prepare = f_prepare; ta.stop = f_stop;
}
