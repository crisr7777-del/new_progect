#ifndef VOICECLEAN_H
#define VOICECLEAN_H

#ifdef __cplusplus
extern "C" {
#endif

#define VC_RATE 48000

typedef struct {
    float denoise;   /* 0..1  how much of the neural noise removal to apply   */
    float dereverb;  /* 0..1  depth of the room-echo / tail expander          */
    float eq;        /* 0..1  "close mic" voice EQ amount                      */
    float compress;  /* 0..1  how strongly to even out the voice level         */
} VcParams;

typedef struct VcEngine VcEngine;

/* Stage 1: mono float input at in_rate (-1..1) -> cleaned mono float at 48 kHz.
   Output is time-aligned with the input (all internal latency is removed). */
VcEngine *vc_create(int in_rate, const VcParams *p);
int       vc_max_out(const VcEngine *e, int n_in);           /* buffer size needed for vc_process */
int       vc_process(VcEngine *e, const float *in, int n, float *out);
int       vc_flush_max(const VcEngine *e);                    /* buffer size needed for vc_flush  */
int       vc_flush(VcEngine *e, float *out);
double    vc_loudness(const VcEngine *e);                     /* integrated loudness of output, LUFS */
void      vc_destroy(VcEngine *e);

/* Stage 2: gain + look-ahead peak limiter (48 kHz mono). Output is time-aligned. */
typedef struct VcLimiter VcLimiter;
VcLimiter *vcl_create(float gain_db, float ceiling_db);
int        vcl_process(VcLimiter *l, const float *in, int n, float *out); /* out >= n */
int        vcl_flush(VcLimiter *l, float *out);                           /* out >= 512 */
double     vcl_loudness(const VcLimiter *l);                              /* LUFS of what was output */
void       vcl_destroy(VcLimiter *l);

#ifdef __cplusplus
}
#endif
#endif
