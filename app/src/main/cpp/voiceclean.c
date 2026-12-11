/*
 * VoiceClean DSP engine.
 *
 * Stage 1 (VcEngine), 48 kHz mono:
 *   resample -> high-pass (rumble/handling) -> RNNoise neural denoiser (crossfaded with dry)
 *   -> downward expander with 1-frame look-ahead (shortens room echo tails between words)
 *   -> "close mic" voice EQ -> adaptive RMS compressor -> BS.1770 loudness meter
 * Stage 2 (VcLimiter): make-up gain to target loudness -> look-ahead peak limiter.
 *
 * All internal latency is compensated, so output sample i lines up with input sample i
 * (lip-sync is preserved when the audio is muxed back into the video).
 */
#include "voiceclean.h"
#include "rnnoise.h"

#include <math.h>
#include <stdlib.h>
#include <string.h>

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

#define FRAME 480             /* RNNoise frame: 10 ms at 48 kHz */
#define LATENCY (2 * FRAME)   /* RNNoise (1 frame) + expander look-ahead (1 frame) */

static inline float db2lin(float db) { return powf(10.f, db * 0.05f); }
static inline float clampf(float x, float lo, float hi) { return x < lo ? lo : (x > hi ? hi : x); }

/* ------------------------------------------------------------------ biquad */
typedef struct { float b0, b1, b2, a1, a2, z1, z2; } Biquad;

static void bq_norm(Biquad *q, double b0, double b1, double b2, double a0, double a1, double a2) {
    q->b0 = (float)(b0 / a0); q->b1 = (float)(b1 / a0); q->b2 = (float)(b2 / a0);
    q->a1 = (float)(a1 / a0); q->a2 = (float)(a2 / a0);
    q->z1 = q->z2 = 0.f;
}
static void bq_highpass(Biquad *q, double fs, double f, double Q) {
    double w = 2 * M_PI * f / fs, c = cos(w), al = sin(w) / (2 * Q);
    bq_norm(q, (1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + al, -2 * c, 1 - al);
}
static void bq_peak(Biquad *q, double fs, double f, double Q, double gdb) {
    double A = pow(10, gdb / 40), w = 2 * M_PI * f / fs, c = cos(w), al = sin(w) / (2 * Q);
    bq_norm(q, 1 + al * A, -2 * c, 1 - al * A, 1 + al / A, -2 * c, 1 - al / A);
}
static void bq_shelf(Biquad *q, double fs, double f, double gdb, int high) {
    double A = pow(10, gdb / 40), w = 2 * M_PI * f / fs, c = cos(w), s = sin(w);
    double al = s / 2 * sqrt(2.0), sA = 2 * sqrt(A) * al;
    if (!high)
        bq_norm(q, A * ((A + 1) - (A - 1) * c + sA), 2 * A * ((A - 1) - (A + 1) * c), A * ((A + 1) - (A - 1) * c - sA),
                (A + 1) + (A - 1) * c + sA, -2 * ((A - 1) + (A + 1) * c), (A + 1) + (A - 1) * c - sA);
    else
        bq_norm(q, A * ((A + 1) + (A - 1) * c + sA), -2 * A * ((A - 1) + (A + 1) * c), A * ((A + 1) + (A - 1) * c - sA),
                (A + 1) - (A - 1) * c + sA, 2 * ((A - 1) - (A + 1) * c), (A + 1) - (A - 1) * c - sA);
}
static inline float bq_run(Biquad *q, float x) {
    float y = q->b0 * x + q->z1;
    q->z1 = q->b1 * x - q->a1 * y + q->z2;
    q->z2 = q->b2 * x - q->a2 * y;
    return y;
}

/* --------------------------------------------------------------- resampler */
/* Streaming windowed-sinc resampler (Blackman window, 64 taps, 256 interpolated phases). */
#define RS_HALF 32
#define RS_TAPS (2 * RS_HALF)
#define RS_PHASES 256

typedef struct {
    int bypass;
    double step, pos;
    float *buf; int len, cap;
    float *table;                 /* (RS_PHASES + 1) * RS_TAPS */
    long long in_total, out_total;
    int in_rate;
} Resampler;

static int rs_init(Resampler *r, int in_rate) {
    memset(r, 0, sizeof(*r));
    r->in_rate = in_rate;
    if (in_rate == VC_RATE) { r->bypass = 1; return 0; }
    r->step = (double)in_rate / VC_RATE;
    double fc = (in_rate > VC_RATE ? (double)VC_RATE / in_rate : 1.0) * 0.96;
    r->table = (float *)malloc(sizeof(float) * (RS_PHASES + 1) * RS_TAPS);
    if (!r->table) return -1;
    for (int p = 0; p <= RS_PHASES; p++) {
        double frac = (double)p / RS_PHASES, sum = 0;
        float *row = r->table + p * RS_TAPS;
        for (int k = 0; k < RS_TAPS; k++) {
            double x = (k - RS_HALF + 1) - frac;
            double sx = fc * x;
            double sinc = fabs(sx) < 1e-9 ? 1.0 : sin(M_PI * sx) / (M_PI * sx);
            double wx = x / RS_HALF;
            double win = fabs(wx) >= 1 ? 0 : 0.42 + 0.5 * cos(M_PI * wx) + 0.08 * cos(2 * M_PI * wx);
            row[k] = (float)(fc * sinc * win);
            sum += row[k];
        }
        for (int k = 0; k < RS_TAPS; k++) row[k] = (float)(row[k] / sum);
    }
    r->cap = 8192;
    r->buf = (float *)calloc(r->cap, sizeof(float));
    if (!r->buf) return -1;
    r->len = RS_HALF;             /* leading zeros so the first output is centred on input 0 */
    r->pos = RS_HALF;
    return 0;
}

static void rs_free(Resampler *r) { free(r->table); free(r->buf); }

static int rs_append(Resampler *r, const float *in, int n) {
    if (r->len + n > r->cap) {
        int nc = r->cap;
        while (r->len + n > nc) nc *= 2;
        float *nb = (float *)realloc(r->buf, sizeof(float) * nc);
        if (!nb) return -1;
        r->buf = nb; r->cap = nc;
    }
    memcpy(r->buf + r->len, in, sizeof(float) * n);
    r->len += n;
    return 0;
}

/* Produces as many output samples as the buffered input allows (at most `limit`). */
static int rs_run(Resampler *r, float *out, long long limit) {
    int produced = 0;
    while (produced < limit) {
        long i0 = (long)floor(r->pos);
        if (i0 + RS_HALF > r->len - 1) break;
        double fp = (r->pos - i0) * RS_PHASES;
        int p = (int)fp; float t = (float)(fp - p);
        const float *ra = r->table + p * RS_TAPS, *rb = ra + RS_TAPS;
        const float *x = r->buf + i0 - RS_HALF + 1;
        float acc = 0.f;
        for (int k = 0; k < RS_TAPS; k++) acc += x[k] * (ra[k] + t * (rb[k] - ra[k]));
        out[produced++] = acc;
        r->pos += r->step;
    }
    long keep = (long)floor(r->pos) - RS_HALF + 1;
    if (keep > 0) {
        if (keep > r->len) keep = r->len;
        memmove(r->buf, r->buf + keep, sizeof(float) * (r->len - keep));
        r->len -= (int)keep;
        r->pos -= keep;
    }
    r->out_total += produced;
    return produced;
}

static long long rs_expected(const Resampler *r) {
    return (long long)llround((double)r->in_total * VC_RATE / r->in_rate);
}

static int rs_process(Resampler *r, const float *in, int n, float *out) {
    r->in_total += n;
    if (r->bypass) { memcpy(out, in, sizeof(float) * n); r->out_total += n; return n; }
    if (rs_append(r, in, n)) return -1;
    return rs_run(r, out, rs_expected(r) - r->out_total);
}

static int rs_flush(Resampler *r, float *out) {
    if (r->bypass) return 0;
    float z[RS_HALF + 2];
    memset(z, 0, sizeof(z));
    if (rs_append(r, z, RS_HALF + 2)) return -1;
    return rs_run(r, out, rs_expected(r) - r->out_total);
}

/* ------------------------------------------------------------ loudness meter */
typedef struct {
    Biquad k1, k2;
    double seg_sum; int seg_n;
    float *segs; int nseg, cap;
} Meter;

static void meter_init(Meter *m) {
    memset(m, 0, sizeof(*m));
    /* ITU-R BS.1770 K-weighting at 48 kHz */
    m->k1.b0 = 1.53512485958697f; m->k1.b1 = -2.69169618940638f; m->k1.b2 = 1.19839281085285f;
    m->k1.a1 = -1.69065929318241f; m->k1.a2 = 0.73248077421585f;
    m->k2.b0 = 1.f; m->k2.b1 = -2.f; m->k2.b2 = 1.f;
    m->k2.a1 = -1.99004745483398f; m->k2.a2 = 0.99007225036621f;
}

static void meter_push(Meter *m, float x) {
    float y = bq_run(&m->k2, bq_run(&m->k1, x));
    m->seg_sum += (double)y * y;
    if (++m->seg_n == VC_RATE / 10) {           /* 100 ms segments */
        if (m->nseg == m->cap) {
            int nc = m->cap ? m->cap * 2 : 1024;
            float *ns = (float *)realloc(m->segs, sizeof(float) * nc);
            if (!ns) { m->seg_sum = 0; m->seg_n = 0; return; }
            m->segs = ns; m->cap = nc;
        }
        m->segs[m->nseg++] = (float)(m->seg_sum / m->seg_n);
        m->seg_sum = 0; m->seg_n = 0;
    }
}

static double meter_lufs(const Meter *m) {
    int nb = m->nseg - 3;                       /* 400 ms blocks, 75 % overlap */
    if (nb <= 0) return -70.0;
    double sum = 0; int cnt = 0;
    for (int j = 0; j < nb; j++) {
        double ms = (m->segs[j] + m->segs[j + 1] + m->segs[j + 2] + m->segs[j + 3]) / 4;
        if (-0.691 + 10 * log10(ms + 1e-20) > -70) { sum += ms; cnt++; }
    }
    if (!cnt) return -70.0;
    double rel = -0.691 + 10 * log10(sum / cnt) - 10;
    sum = 0; cnt = 0;
    for (int j = 0; j < nb; j++) {
        double ms = (m->segs[j] + m->segs[j + 1] + m->segs[j + 2] + m->segs[j + 3]) / 4;
        double l = -0.691 + 10 * log10(ms + 1e-20);
        if (l > -70 && l > rel) { sum += ms; cnt++; }
    }
    if (!cnt) return -70.0;
    return -0.691 + 10 * log10(sum / cnt);
}

/* ------------------------------------------------------------------ engine */
struct VcEngine {
    VcParams p;
    Resampler rs;
    float *rsbuf; int rscap;
    DenoiseState *dn;
    Biquad hp1, hp2, eq[4];
    int use_eq;

    float frame[FRAME]; int fill;
    float dry_prev[FRAME];          /* dry input of previous frame (aligns with RNNoise output) */
    float mix_prev[FRAME];          /* mixed frame waiting for the expander look-ahead */
    float vad_prev;
    float gr_prev_target;           /* expander target (dB) computed for mix_prev */
    float exp_gain_db;              /* expander gain applied at the end of last frame */
    float ref_db;                   /* running estimate of the loud-speech level */
    float comp_env, comp_gr;

    int drop;                       /* latency samples still to discard */
    long long out_total;
    Meter meter;
};

VcEngine *vc_create(int in_rate, const VcParams *p) {
    if (in_rate < 4000 || in_rate > 384000) return NULL;
    VcEngine *e = (VcEngine *)calloc(1, sizeof(VcEngine));
    if (!e) return NULL;
    e->p = *p;
    e->p.denoise = clampf(p->denoise, 0, 1);
    e->p.dereverb = clampf(p->dereverb, 0, 1);
    e->p.eq = clampf(p->eq, 0, 1);
    e->p.compress = clampf(p->compress, 0, 1);
    if (rs_init(&e->rs, in_rate)) { vc_destroy(e); return NULL; }
    e->dn = rnnoise_create(NULL);
    if (!e->dn) { vc_destroy(e); return NULL; }

    /* 4th-order Butterworth high-pass at 80 Hz: removes rumble, wind thumps, handling noise */
    bq_highpass(&e->hp1, VC_RATE, 80, 0.5412);
    bq_highpass(&e->hp2, VC_RATE, 80, 1.3066);

    /* "Close mic" EQ: phone mics at arm's length sound thin and boxy. */
    float a = e->p.eq;
    e->use_eq = a > 0.001f;
    bq_shelf(&e->eq[0], VC_RATE, 150, 3.0 * a, 0);       /* warmth (proximity effect) */
    bq_peak(&e->eq[1], VC_RATE, 380, 1.0, -3.0 * a);     /* less boxy room colour      */
    bq_peak(&e->eq[2], VC_RATE, 3200, 0.8, 3.0 * a);     /* presence / intelligibility */
    bq_shelf(&e->eq[3], VC_RATE, 10000, 1.5 * a, 1);     /* a little air               */

    e->ref_db = -30.f;
    e->exp_gain_db = 0.f;
    e->gr_prev_target = 0.f;
    e->comp_env = 0.f;
    e->comp_gr = 0.f;
    e->drop = LATENCY;
    meter_init(&e->meter);
    return e;
}

void vc_destroy(VcEngine *e) {
    if (!e) return;
    if (e->dn) rnnoise_destroy(e->dn);
    rs_free(&e->rs);
    free(e->rsbuf);
    free(e->meter.segs);
    free(e);
}

int vc_max_out(const VcEngine *e, int n_in) {
    return (int)((double)n_in * VC_RATE / e->rs.in_rate) + 2 * FRAME + 64;
}

int vc_flush_max(const VcEngine *e) { (void)e; return LATENCY + 3 * FRAME + RS_HALF * 4 + 64; }

double vc_loudness(const VcEngine *e) { return meter_lufs(&e->meter); }

static float frame_db(const float *x) {
    double s = 0;
    for (int i = 0; i < FRAME; i++) s += (double)x[i] * x[i];
    return 10.f * log10f((float)(s / FRAME) + 1e-12f);
}

/* processes one 480-sample frame (already in e->frame), writes FRAME samples to out (or fewer while dropping latency) */
static int process_frame(VcEngine *e, float *out, long long limit) {
    float x[FRAME], tmp[FRAME], wet[FRAME], mix[FRAME];

    for (int i = 0; i < FRAME; i++) {
        float v = e->frame[i];
        if (!isfinite(v)) v = 0.f;
        v = bq_run(&e->hp2, bq_run(&e->hp1, v));
        x[i] = v;
        tmp[i] = clampf(v, -1.5f, 1.5f) * 32768.f;
    }

    /* 1. neural noise suppression; output is one frame late, so mix with the previous dry frame */
    float vad = rnnoise_process_frame(e->dn, wet, tmp);
    float d = e->p.denoise;
    for (int i = 0; i < FRAME; i++) {
        mix[i] = d * (wet[i] / 32768.f) + (1.f - d) * e->dry_prev[i];
        e->dry_prev[i] = x[i];
    }

    /* 2. speech level tracking + expander target for this frame */
    float L = frame_db(mix);
    float v2 = vad > e->vad_prev ? vad : e->vad_prev;
    if (L > e->ref_db && (vad > 0.5f || L > e->ref_db + 6)) e->ref_db += (L - e->ref_db) * 0.2f;
    else e->ref_db -= 0.015f;                   /* ~1.5 dB/s decay */
    e->ref_db = clampf(e->ref_db, -60.f, 0.f);

    float depth = 16.f * e->p.dereverb;
    float thr = e->ref_db - 20.f;
    float target = 0.f;
    if (depth > 0.f && L < thr && vad < 0.6f) {
        target = -(thr - L) * 1.2f;
        if (target < -depth) target = -depth;
    }

    /* 3. output the PREVIOUS frame, opening early if speech starts in this one (look-ahead) */
    float tgt = e->gr_prev_target > target ? e->gr_prev_target : target;
    if (v2 > 0.6f) tgt = 0.f;
    float g0 = e->exp_gain_db;
    float g1 = tgt > g0 ? g0 + (tgt - g0) * 0.8f : g0 + (tgt - g0) * 0.15f;
    e->exp_gain_db = g1;
    e->gr_prev_target = target;
    e->vad_prev = vad;

    float y[FRAME];
    float lg0 = db2lin(g0), lg1 = db2lin(g1);
    for (int i = 0; i < FRAME; i++) {
        float g = lg0 + (lg1 - lg0) * (float)(i + 1) / FRAME;
        y[i] = e->mix_prev[i] * g;
        e->mix_prev[i] = mix[i];
    }

    /* 4. voice EQ */
    if (e->use_eq)
        for (int i = 0; i < FRAME; i++) {
            float v = y[i];
            for (int k = 0; k < 4; k++) v = bq_run(&e->eq[k], v);
            y[i] = v;
        }

    /* 5. compressor (soft knee, threshold follows the speech level) */
    float c = e->p.compress;
    if (c > 0.001f) {
        float ratio = 1.f + 3.f * c;
        float cthr = e->ref_db - 10.f;
        const float knee = 6.f;
        const float a_env = 1.f - expf(-1.f / (0.010f * VC_RATE));
        const float a_att = 1.f - expf(-1.f / (0.004f * VC_RATE));
        const float a_rel = 1.f - expf(-1.f / (0.150f * VC_RATE));
        for (int i = 0; i < FRAME; i++) {
            e->comp_env += a_env * (y[i] * y[i] - e->comp_env);
            float lv = 10.f * log10f(e->comp_env + 1e-12f);
            float over = lv - cthr, gr = 0.f;
            if (over > knee / 2) gr = over * (1.f - 1.f / ratio);
            else if (over > -knee / 2) { float t = over + knee / 2; gr = (1.f - 1.f / ratio) * t * t / (2 * knee); }
            e->comp_gr += (gr > e->comp_gr ? a_att : a_rel) * (gr - e->comp_gr);
            y[i] *= db2lin(-e->comp_gr);
        }
    }

    /* 6. emit, discarding the pipeline latency */
    int n = 0;
    for (int i = 0; i < FRAME; i++) {
        if (e->drop > 0) { e->drop--; continue; }
        if (n >= limit) break;
        meter_push(&e->meter, y[i]);
        out[n++] = y[i];
    }
    e->out_total += n;
    return n;
}

static int feed48(VcEngine *e, const float *in, int n, float *out, long long limit) {
    int written = 0;
    for (int i = 0; i < n; i++) {
        e->frame[e->fill++] = in[i];
        if (e->fill == FRAME) {
            written += process_frame(e, out + written, limit - written);
            e->fill = 0;
        }
    }
    return written;
}

int vc_process(VcEngine *e, const float *in, int n, float *out) {
    if (n <= 0) return 0;
    int need = vc_max_out(e, n);
    if (need > e->rscap) {
        float *nb = (float *)realloc(e->rsbuf, sizeof(float) * need);
        if (!nb) return -1;
        e->rsbuf = nb; e->rscap = need;
    }
    int m = rs_process(&e->rs, in, n, e->rsbuf);
    if (m < 0) return -1;
    return feed48(e, e->rsbuf, m, out, (long long)1 << 40);
}

int vc_flush(VcEngine *e, float *out) {
    float tail[RS_HALF * 4 + 64];
    long long expected = rs_expected(&e->rs);
    int written = 0;
    int m = rs_flush(&e->rs, tail);
    if (m < 0) return -1;
    written += feed48(e, tail, m, out, expected - e->out_total);
    float z[FRAME];
    memset(z, 0, sizeof(z));
    int guard = 0;
    while (e->out_total < expected && guard++ < 8)
        written += feed48(e, z, FRAME, out + written, expected - e->out_total);
    return written;
}

/* ----------------------------------------------------------------- limiter */
#define LIM_LA 240                  /* 5 ms look-ahead */

struct VcLimiter {
    float gain, ceil, relc, gf;
    float xd[LIM_LA];               /* delayed input */
    float tr[LIM_LA + 1];           /* box-filter history */
    double tsum;
    float dq_v[LIM_LA + 2]; long long dq_i[LIM_LA + 2];
    int dq_h, dq_n;                 /* monotonic deque (running minimum) */
    long long n;
    Meter meter;                    /* loudness of the limited output */
};

VcLimiter *vcl_create(float gain_db, float ceiling_db) {
    VcLimiter *l = (VcLimiter *)calloc(1, sizeof(VcLimiter));
    if (!l) return NULL;
    l->gain = db2lin(clampf(gain_db, -40.f, 36.f));
    l->ceil = db2lin(clampf(ceiling_db, -12.f, 0.f));
    l->relc = 1.f - expf(-1.f / (0.080f * VC_RATE));
    l->gf = 1.f;
    for (int i = 0; i <= LIM_LA; i++) l->tr[i] = 1.f;
    l->tsum = LIM_LA + 1;
    meter_init(&l->meter);
    return l;
}

void vcl_destroy(VcLimiter *l) { if (l) { free(l->meter.segs); free(l); } }

double vcl_loudness(const VcLimiter *l) { return meter_lufs(&l->meter); }

static inline int lim_step(VcLimiter *l, float in, float *out) {
    const int W = LIM_LA + 1, Q = LIM_LA + 2;
    float x = isfinite(in) ? in * l->gain : 0.f;
    float ax = fabsf(x);
    float g = ax > l->ceil ? l->ceil / ax : 1.f;

    /* running min of g over the last W samples */
    while (l->dq_n > 0) {
        int back = (l->dq_h + l->dq_n - 1) % Q;
        if (l->dq_v[back] >= g) l->dq_n--; else break;
    }
    int t = (l->dq_h + l->dq_n) % Q;
    l->dq_v[t] = g; l->dq_i[t] = l->n; l->dq_n++;
    while (l->dq_i[l->dq_h] <= l->n - W) { l->dq_h = (l->dq_h + 1) % Q; l->dq_n--; }
    float mn = l->dq_v[l->dq_h];

    /* smooth the gain curve so it ramps down before the peak arrives */
    int slot = (int)(l->n % W);
    l->tsum += mn - l->tr[slot];
    l->tr[slot] = mn;
    float avg = (float)(l->tsum / W);
    if (avg < l->gf) l->gf = avg; else l->gf += (avg - l->gf) * l->relc;

    int ds = (int)(l->n % LIM_LA);           /* x delayed by exactly LIM_LA samples */
    float delayed = l->xd[ds];
    l->xd[ds] = x;
    int emit = l->n >= LIM_LA;
    l->n++;
    if (emit) {
        float y = delayed * l->gf;
        *out = clampf(y, -l->ceil, l->ceil);
        meter_push(&l->meter, *out);
    }
    return emit;
}

int vcl_process(VcLimiter *l, const float *in, int n, float *out) {
    int w = 0;
    for (int i = 0; i < n; i++) w += lim_step(l, in[i], out + w);
    return w;
}

int vcl_flush(VcLimiter *l, float *out) {
    int w = 0;
    for (int i = 0; i < LIM_LA; i++) w += lim_step(l, 0.f, out + w);
    return w;
}
