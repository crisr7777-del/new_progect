#include <jni.h>
#include <stdlib.h>
#include <stdint.h>
#include "voiceclean.h"

#define FN(name) Java_com_voiceclean_app_NativeDsp_##name

JNIEXPORT jlong JNICALL FN(engineCreate)(JNIEnv *env, jobject thiz, jint inRate,
                                         jfloat denoise, jfloat dereverb, jfloat eq, jfloat compress) {
    (void)env; (void)thiz;
    VcParams p = { denoise, dereverb, eq, compress };
    return (jlong)(intptr_t)vc_create(inRate, &p);
}

JNIEXPORT jint JNICALL FN(engineMaxOut)(JNIEnv *env, jobject thiz, jlong h, jint n) {
    (void)env; (void)thiz;
    return vc_max_out((VcEngine *)(intptr_t)h, n);
}

JNIEXPORT jint JNICALL FN(engineFlushMax)(JNIEnv *env, jobject thiz, jlong h) {
    (void)env; (void)thiz;
    return vc_flush_max((VcEngine *)(intptr_t)h);
}

JNIEXPORT jint JNICALL FN(engineProcess)(JNIEnv *env, jobject thiz, jlong h,
                                         jfloatArray in, jint n, jfloatArray out) {
    (void)thiz;
    VcEngine *e = (VcEngine *)(intptr_t)h;
    if (!e || n <= 0) return 0;
    if ((*env)->GetArrayLength(env, out) < vc_max_out(e, n)) return -2;
    jfloat *pi = (*env)->GetFloatArrayElements(env, in, NULL);
    jfloat *po = (*env)->GetFloatArrayElements(env, out, NULL);
    int w = vc_process(e, pi, n, po);
    (*env)->ReleaseFloatArrayElements(env, in, pi, JNI_ABORT);
    (*env)->ReleaseFloatArrayElements(env, out, po, 0);
    return w;
}

JNIEXPORT jint JNICALL FN(engineFlush)(JNIEnv *env, jobject thiz, jlong h, jfloatArray out) {
    (void)thiz;
    VcEngine *e = (VcEngine *)(intptr_t)h;
    if (!e) return 0;
    if ((*env)->GetArrayLength(env, out) < vc_flush_max(e)) return -2;
    jfloat *po = (*env)->GetFloatArrayElements(env, out, NULL);
    int w = vc_flush(e, po);
    (*env)->ReleaseFloatArrayElements(env, out, po, 0);
    return w;
}

JNIEXPORT jdouble JNICALL FN(engineLoudness)(JNIEnv *env, jobject thiz, jlong h) {
    (void)env; (void)thiz;
    return h ? vc_loudness((VcEngine *)(intptr_t)h) : -70.0;
}

JNIEXPORT void JNICALL FN(engineDestroy)(JNIEnv *env, jobject thiz, jlong h) {
    (void)env; (void)thiz;
    vc_destroy((VcEngine *)(intptr_t)h);
}

JNIEXPORT jlong JNICALL FN(limiterCreate)(JNIEnv *env, jobject thiz, jfloat gainDb, jfloat ceilingDb) {
    (void)env; (void)thiz;
    return (jlong)(intptr_t)vcl_create(gainDb, ceilingDb);
}

JNIEXPORT jint JNICALL FN(limiterProcess)(JNIEnv *env, jobject thiz, jlong h,
                                          jfloatArray in, jint n, jfloatArray out) {
    (void)thiz;
    VcLimiter *l = (VcLimiter *)(intptr_t)h;
    if (!l || n <= 0) return 0;
    if ((*env)->GetArrayLength(env, out) < n) return -2;
    jfloat *pi = (*env)->GetFloatArrayElements(env, in, NULL);
    jfloat *po = (*env)->GetFloatArrayElements(env, out, NULL);
    int w = vcl_process(l, pi, n, po);
    (*env)->ReleaseFloatArrayElements(env, in, pi, JNI_ABORT);
    (*env)->ReleaseFloatArrayElements(env, out, po, 0);
    return w;
}

JNIEXPORT jint JNICALL FN(limiterFlush)(JNIEnv *env, jobject thiz, jlong h, jfloatArray out) {
    (void)thiz;
    VcLimiter *l = (VcLimiter *)(intptr_t)h;
    if (!l) return 0;
    if ((*env)->GetArrayLength(env, out) < 512) return -2;
    jfloat *po = (*env)->GetFloatArrayElements(env, out, NULL);
    int w = vcl_flush(l, po);
    (*env)->ReleaseFloatArrayElements(env, out, po, 0);
    return w;
}

JNIEXPORT jdouble JNICALL FN(limiterLoudness)(JNIEnv *env, jobject thiz, jlong h) {
    (void)env; (void)thiz;
    return h ? vcl_loudness((VcLimiter *)(intptr_t)h) : -70.0;
}

JNIEXPORT void JNICALL FN(limiterDestroy)(JNIEnv *env, jobject thiz, jlong h) {
    (void)env; (void)thiz;
    vcl_destroy((VcLimiter *)(intptr_t)h);
}
