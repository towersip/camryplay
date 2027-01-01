/*
 * 车机自带的 AAC 解码库的转接层：飞思卡尔的 lib_aacd_wrap_arm12_elinux_android.so（核心在
 * lib_aac_dec_v2_arm12_elinux.so 里），运行时打开、按名字找函数。不带解码的源码。
 * 库的接口见 NXP 公开的 fsl_unia.h；这里只抄了用得到的几个类型和编号。
 *
 * 音乐每包是一帧（1024 个采样，约 23 毫秒），一包调一次，不分配内存：
 * 库每帧向我们要一块输出缓冲，我们用完还回来的那一块留着，下一帧再给它。
 */
#include <dlfcn.h>
#include <jni.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef struct {
    void *(*zeroed)(uint32_t count, uint32_t size);
    void *(*get)(size_t size);
    void (*give_back)(void *p);
    void *(*resize)(void *p, uint32_t size);
} mem_ops;

/* 库解出来的格式。 */
typedef struct {
    uint32_t rate, width, depth, channels, endian;
    int interleaved;
    uint32_t layout[12];
    int layout_set;
} pcm_format;

/* 设参数、读参数用的联合体：只列用到的成员，大小留足。 */
typedef union {
    uint32_t value;
    struct {
        uint32_t size;
        char *buf;
    } data;
    pcm_format out;
    uint32_t room[32];
} param;

enum { P_RATE = 0, P_CHANNELS = 1, P_FRAMED = 2, P_DEPTH = 3, P_CODEC_DATA = 4, P_STREAM_TYPE = 7, P_OUT_FORMAT = 0x201 };
#define STREAM_RAW 3           /* 一包就是一帧，没有 ADTS 之类的头 */
#define FORMAT_CHANGED 0x200   /* 不是错：输出格式定下来了（第一帧），这一次可能没有声音 */

#define IN_MAX 4096            /* 一帧立体声最多 1536 字节 */
#define OUT_MAX 8192           /* 一帧立体声解出来 4096 字节 */
#define HEAD 16                /* 给库的每块内存前面留这么多，记它的大小 */

static void *(*f_create)(mem_ops *ops);
static int (*f_set)(void *h, int what, param *p);
static int (*f_get)(void *h, int what, param *p);
static int (*f_decode)(void *h, uint8_t *in, uint32_t len, uint32_t *used, uint8_t **out, uint32_t *size);
static int (*f_delete)(void *h);

typedef struct {
    void *h;
    void *spare; /* 库上次还回来的那一块，留给它下次要 */
    int checked; /* 输出格式核对过了 */
    uint32_t rate, channels;
    char config[2];
    uint8_t in[IN_MAX];
    uint8_t out[OUT_MAX];
} decoder;

/* 库的内存回调不带是谁在要，所以一次只让一个解码器进库，进去之前记下是谁。 */
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static decoder *cur;

static size_t *block(void *p) { return (size_t *)((uint8_t *)p - HEAD); }

static void *m_malloc(size_t n) {
    if (n > SIZE_MAX - HEAD) return NULL;
    decoder *d = cur;
    if (d && d->spare && block(d->spare)[0] == n) {
        void *p = d->spare;
        d->spare = NULL;
        return p;
    }
    size_t *b = malloc(n + HEAD);
    if (!b) return NULL;
    b[0] = n;
    return (uint8_t *)b + HEAD;
}

/* 还回来的留一块，留最近的那一块：每帧一要一还的输出缓冲从第二帧起就不再向系统要了。 */
static void m_free(void *p) {
    if (!p) return;
    decoder *d = cur;
    if (d) {
        void *old = d->spare;
        d->spare = p;
        p = old;
        if (!p) return;
    }
    free(block(p));
}

static void *m_calloc(uint32_t count, uint32_t size) {
    if (size && count > SIZE_MAX / size) return NULL;
    size_t n = (size_t)count * size;
    void *p = m_malloc(n);
    if (p) memset(p, 0, n);
    return p;
}

static void *m_realloc(void *p, uint32_t size) {
    if (!p) return m_malloc(size);
    void *q = m_malloc(size);
    if (!q) return NULL;
    size_t had = block(p)[0];
    memcpy(q, p, had < size ? had : size);
    m_free(p);
    return q;
}

static mem_ops ops = {m_calloc, m_malloc, m_free, m_realloc};

/*
 * 这个库有的帧会改掉 d12–d15。按规矩这几个寄存器被调的一方要原样留着，调我们的 Java 代码可能正把浮点数放在里面。
 * 在进库的函数里声明它们会被改，编译器就在这个函数的进出口保存、恢复（2026-12-29 台架实测：1295 帧里有 93 帧改了）。
 */
#if defined(__arm__)
#define KEEP_VFP __asm__ volatile("" : : : "d8", "d9", "d10", "d11", "d12", "d13", "d14", "d15")
#else
#define KEEP_VFP (void)0
#endif

static int set(decoder *d, int what, uint32_t value) {
    param p;
    memset(&p, 0, sizeof p);
    p.value = value;
    return f_set(d->h, what, &p);
}

/* 关掉解码器，释放它的内存。 */
__attribute__((noinline)) static void aac_free(decoder *d) {
    if (!d) return;
    pthread_mutex_lock(&lock);
    cur = d;
    if (d->h && f_delete) f_delete(d->h);
    cur = NULL;
    pthread_mutex_unlock(&lock);
    KEEP_VFP;
    if (d->spare) free(block(d->spare));
    free(d);
}

/* 建一个解 AAC-LC 裸帧的解码器。建不起来返回 NULL。 */
__attribute__((noinline)) static decoder *aac_new(uint32_t rate, uint32_t channels) {
    static const uint32_t rates[] = {96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000};
    uint32_t index = 0;
    while (index < sizeof rates / sizeof rates[0] && rates[index] != rate) index++;
    if (!f_create || index == sizeof rates / sizeof rates[0] || channels < 1 || channels > 2) return NULL;
    decoder *d = calloc(1, sizeof *d);
    if (!d) return NULL;
    d->rate = rate;
    d->channels = channels;
    /* 解码参数两个字节：AAC-LC、采样率的序号、声道数 */
    d->config[0] = (char)(0x10 | index >> 1);
    d->config[1] = (char)((index & 1) << 7 | channels << 3);
    pthread_mutex_lock(&lock);
    cur = d;
    d->h = f_create(&ops);
    int ok = d->h != NULL;
    ok = ok && set(d, P_RATE, rate) == 0 && set(d, P_CHANNELS, channels) == 0 && set(d, P_DEPTH, 16) == 0;
    ok = ok && set(d, P_FRAMED, 1) == 0 && set(d, P_STREAM_TYPE, STREAM_RAW) == 0;
    if (ok) {
        param p;
        memset(&p, 0, sizeof p);
        p.data.size = sizeof d->config;
        p.data.buf = d->config;
        ok = f_set(d->h, P_CODEC_DATA, &p) == 0;
    }
    cur = NULL;
    pthread_mutex_unlock(&lock);
    KEEP_VFP;
    if (!ok) {
        aac_free(d);
        return NULL;
    }
    return d;
}

/*
 * 解 d->in 里的一帧，声音（16 位、低位在前、左右交替）放到 d->out。
 * 返回字节数；0 是这一帧没有声音（第一帧）；-1 是这一帧解不了；-2 是解出来的格式不是我们要的。
 */
__attribute__((noinline)) static int aac_decode(decoder *d, uint32_t len) {
    uint32_t used = 0, size = 0;
    uint8_t *pcm = NULL;
    int n;
    pthread_mutex_lock(&lock);
    cur = d;
    int r = f_decode(d->h, d->in, len, &used, &pcm, &size);
    if (r == FORMAT_CHANGED) d->checked = 0;
    if (r != 0 && r != FORMAT_CHANGED) n = -1;
    else if (!pcm || size == 0) n = 0;
    else if (size > OUT_MAX) n = -1;
    else if (size % (2 * d->channels) != 0) n = -2;
    else n = (int)size;
    if (n > 0 && !d->checked) {
        param p;
        memset(&p, 0, sizeof p);
        if (f_get(d->h, P_OUT_FORMAT, &p) != 0 || p.out.rate != d->rate || p.out.channels != d->channels || p.out.depth != 16 || !p.out.interleaved) n = -2;
        else d->checked = 1;
    }
    if (n > 0) memcpy(d->out, pcm, size);
    m_free(pcm);
    cur = NULL;
    pthread_mutex_unlock(&lock);
    KEEP_VFP;
    return n;
}

/* 打开库，找齐要用的函数。成功返回 NULL；打不开返回 "!" 加原因，否则返回缺的那个名字。why 至少 256 字节。 */
static const char *aac_open(const char *path, char *why) {
    void *lib = dlopen(path, RTLD_NOW | RTLD_LOCAL);
    if (!lib) {
        const char *e = dlerror();
        snprintf(why, 256, "!%s", e ? e : "");
        return why;
    }
    const char *missing = NULL;
#define NEED(var, name) \
    if (!missing && !(*(void **)&var = dlsym(lib, name))) missing = name
    NEED(f_create, "AACDecCreate");
    NEED(f_set, "AACDecSetPara");
    NEED(f_get, "AACDecGetPara");
    NEED(f_decode, "AACDecFrameDecode");
    NEED(f_delete, "AACDecDelete");
#undef NEED
    if (missing) f_create = NULL;
    return missing;
}

#ifndef AAC_NO_JNI

JNIEXPORT jstring JNICALL Java_com_camry_play_carplay_Aac_open0(JNIEnv *env, jclass c, jstring jpath) {
    (void)c;
    const char *path = (*env)->GetStringUTFChars(env, jpath, NULL);
    if (!path) return NULL;
    char why[256];
    const char *r = aac_open(path, why);
    (*env)->ReleaseStringUTFChars(env, jpath, path);
    return r ? (*env)->NewStringUTF(env, r) : NULL;
}

JNIEXPORT jlong JNICALL Java_com_camry_play_carplay_Aac_decoderNew(JNIEnv *env, jclass c, jint rate, jint channels) {
    (void)env, (void)c;
    return (jlong)(intptr_t)aac_new((uint32_t)rate, (uint32_t)channels);
}

JNIEXPORT void JNICALL Java_com_camry_play_carplay_Aac_decoderFree(JNIEnv *env, jclass c, jlong h) {
    (void)env, (void)c;
    aac_free((decoder *)(intptr_t)h);
}

/* 把 data[off, off+len) 这一帧解到 out 里。返回值同 aac_decode。 */
JNIEXPORT jint JNICALL Java_com_camry_play_carplay_Aac_decode(JNIEnv *env, jclass c, jlong h, jbyteArray data, jint off, jint len,
                                                              jbyteArray out) {
    (void)c;
    decoder *d = (decoder *)(intptr_t)h;
    if (!d || !data || !out || off < 0 || len <= 0 || len > IN_MAX || (jlong)off + len > (*env)->GetArrayLength(env, data)) return -1;
    (*env)->GetByteArrayRegion(env, data, off, len, (jbyte *)d->in);
    jint n = aac_decode(d, (uint32_t)len);
    if (n <= 0) return n;
    if (n > (*env)->GetArrayLength(env, out)) return -1;
    (*env)->SetByteArrayRegion(env, out, 0, n, (const jbyte *)d->out);
    return n;
}

#endif
