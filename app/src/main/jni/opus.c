/*
 * 系统 libopus 的转接层：运行时打开库、找到函数，编码和解码各一个入口。
 * 不带 Opus 的源码。
 */
#include <stdio.h>
#include <stdlib.h>
#include <dlfcn.h>
#include <jni.h>
#include <stdint.h>

#define APPLICATION_VOIP 2048
#define SET_BITRATE 4002
#define SET_COMPLEXITY 4010
#define SET_INBAND_FEC 4012
#define SET_PACKET_LOSS_PERC 4014
#define SET_SIGNAL 4024
#define SIGNAL_VOICE 3001

static void *(*f_enc_create)(int32_t rate, int channels, int application, int *error);
static int32_t (*f_encode)(void *enc, const int16_t *pcm, int frame, unsigned char *out, int32_t max);
static int (*f_enc_ctl)(void *enc, int request, ...);
static void (*f_enc_destroy)(void *enc);
static void *(*f_dec_create)(int32_t rate, int channels, int *error);
static int (*f_decode)(void *dec, const unsigned char *data, int32_t len, int16_t *pcm, int frame, int fec);
static void (*f_dec_destroy)(void *dec);

/* 打开库，找齐要用的函数。成功返回 null；打不开返回 "!" 加原因，否则返回缺的那个名字。 */
JNIEXPORT jstring JNICALL Java_com_camry_play_carplay_Opus_open0(JNIEnv *env, jclass c, jstring jpath) {
    (void)c;
    const char *path = (*env)->GetStringUTFChars(env, jpath, NULL);
    if (!path) return NULL;
    void *lib = dlopen(path, RTLD_NOW | RTLD_LOCAL);
    (*env)->ReleaseStringUTFChars(env, jpath, path);
    if (!lib) {
        char why[256];
        const char *e = dlerror();
        snprintf(why, sizeof why, "!%s", e ? e : "");
        return (*env)->NewStringUTF(env, why);
    }
    const char *missing = NULL;
#define NEED(var, name) \
    if (!missing && !(*(void **)&var = dlsym(lib, name))) missing = name
    NEED(f_enc_create, "opus_encoder_create");
    NEED(f_encode, "opus_encode");
    NEED(f_enc_ctl, "opus_encoder_ctl");
    NEED(f_enc_destroy, "opus_encoder_destroy");
    NEED(f_dec_create, "opus_decoder_create");
    NEED(f_decode, "opus_decode");
    NEED(f_dec_destroy, "opus_decoder_destroy");
#undef NEED
    if (missing) {
        f_enc_create = NULL;
        f_encode = NULL;
        f_enc_ctl = NULL;
        f_enc_destroy = NULL;
        f_dec_create = NULL;
        f_decode = NULL;
        f_dec_destroy = NULL;
    }
    return missing ? (*env)->NewStringUTF(env, missing) : NULL;
}

/* 单声道、语音用途的编码器。返回 0 是失败。 */
JNIEXPORT jlong JNICALL Java_com_camry_play_carplay_Opus_encoderNew(JNIEnv *env, jclass c, jint rate, jint bitrate) {
    (void)env, (void)c;
    if (!f_enc_create) return 0;
    int error = 0;
    void *enc = f_enc_create(rate, 1, APPLICATION_VOIP, &error);
    if (!enc || error) {
        if (enc && f_enc_destroy) f_enc_destroy(enc);
        return 0;
    }
    f_enc_ctl(enc, SET_BITRATE, (int32_t)bitrate);
    /* i.MX6 ARMv7 降复杂度（默认 9~10 改 4）显著减少每包编码耗时，同时开启语音信号优化与抗无线丢包 FEC */
    f_enc_ctl(enc, SET_COMPLEXITY, (int32_t)4);
    f_enc_ctl(enc, SET_SIGNAL, (int32_t)SIGNAL_VOICE);
    f_enc_ctl(enc, SET_INBAND_FEC, (int32_t)1);
    f_enc_ctl(enc, SET_PACKET_LOSS_PERC, (int32_t)5);
    return (jlong)(intptr_t)enc;
}

JNIEXPORT void JNICALL Java_com_camry_play_carplay_Opus_encoderFree(JNIEnv *env, jclass c, jlong h) {
    (void)env, (void)c;
    if (h && f_enc_destroy) f_enc_destroy((void *)(intptr_t)h);
}

/* 把 pcm 里前 samples 个采样编成一个包，写到 out[off, off+max)。返回包的长度，失败返回负数。
 * 不在耗时编码期间持有 GetPrimitiveArrayCritical，避免在低配车机上阻塞 ART GC 导致界面掉帧。 */
JNIEXPORT jint JNICALL Java_com_camry_play_carplay_Opus_encode(JNIEnv *env, jclass c, jlong h, jshortArray pcm, jint samples,
                                                               jbyteArray out, jint off, jint max) {
    (void)c;
    if (!h || !f_encode || !pcm || !out || samples <= 0 || off < 0 || max <= 0) return -1;
    if ((*env)->GetArrayLength(env, pcm) < samples || (jlong)off + max > (*env)->GetArrayLength(env, out)) return -1;
    int16_t in_stack[2880];
    unsigned char out_stack[2048];
    int16_t *in = samples <= 2880 ? in_stack : (int16_t *)malloc((size_t)samples * sizeof(int16_t));
    unsigned char *o = max <= 2048 ? out_stack : (unsigned char *)malloc((size_t)max);
    if (!in || !o) {
        if (in && in != in_stack) free(in);
        if (o && o != out_stack) free(o);
        return -1;
    }
    (*env)->GetShortArrayRegion(env, pcm, 0, samples, in);
    jint n = f_encode((void *)(intptr_t)h, in, samples, o, max);
    if (n > 0) (*env)->SetByteArrayRegion(env, out, off, n, (const jbyte *)o);
    if (in != in_stack) free(in);
    if (o != out_stack) free(o);
    return n;
}

/* 单声道的解码器。返回 0 是失败。 */
JNIEXPORT jlong JNICALL Java_com_camry_play_carplay_Opus_decoderNew(JNIEnv *env, jclass c, jint rate) {
    (void)env, (void)c;
    if (!f_dec_create) return 0;
    int error = 0;
    void *dec = f_dec_create(rate, 1, &error);
    if (!dec || error) {
        if (dec && f_dec_destroy) f_dec_destroy(dec);
        return 0;
    }
    return (jlong)(intptr_t)dec;
}

JNIEXPORT void JNICALL Java_com_camry_play_carplay_Opus_decoderFree(JNIEnv *env, jclass c, jlong h) {
    (void)env, (void)c;
    if (h && f_dec_destroy) f_dec_destroy((void *)(intptr_t)h);
}

/* 把 data[off, off+len) 这一个包解到 pcm 里（最多解 pcm 的长度那么多采样）。返回采样数，失败返回负数。 */
JNIEXPORT jint JNICALL Java_com_camry_play_carplay_Opus_decode(JNIEnv *env, jclass c, jlong h, jbyteArray data, jint off, jint len,
                                                               jshortArray pcm) {
    (void)c;
    if (!h || !f_decode || !data || !pcm || off < 0 || len <= 0 || (jlong)off + len > (*env)->GetArrayLength(env, data)) return -1;
    jint room = (*env)->GetArrayLength(env, pcm);
    if (room <= 0) return -1;
    unsigned char in_stack[2048];
    int16_t out_stack[5760];
    unsigned char *in = len <= 2048 ? in_stack : (unsigned char *)malloc((size_t)len);
    int16_t *o = room <= 5760 ? out_stack : (int16_t *)malloc((size_t)room * sizeof(int16_t));
    if (!in || !o) {
        if (in && in != in_stack) free(in);
        if (o && o != out_stack) free(o);
        return -1;
    }
    (*env)->GetByteArrayRegion(env, data, off, len, (jbyte *)in);
    jint n = f_decode((void *)(intptr_t)h, in, len, o, room, 0);
    if (n > 0) (*env)->SetShortArrayRegion(env, pcm, 0, n, o);
    if (in != in_stack) free(in);
    if (o != out_stack) free(o);
    return n;
}
