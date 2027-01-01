/* 用 NDK clang 编译：clang --target=x86_64-linux-android25 aac_test.c -ldl -o aac_test
 * 在模拟器上用替身验证转接层，车机专用的解码库不随程序分发。 */
#include "aac.c"
#include <assert.h>

static int result;
static uint32_t bytes, rate;

static int decode_frame(void *h, uint8_t *in, uint32_t len, uint32_t *used, uint8_t **out, uint32_t *size) {
    (void)h;
    (void)in;
    *used = len;
    *size = bytes;
    *out = bytes ? m_calloc(1, bytes) : NULL;
    return result;
}

static int get_format(void *h, int what, param *p) {
    (void)h;
    assert(what == P_OUT_FORMAT);
    p->out = (pcm_format){.rate = rate, .depth = 16, .channels = 2, .interleaved = 1};
    return 0;
}

int main(void) {
    f_decode = decode_frame;
    f_get = get_format;
    decoder *d = calloc(1, sizeof *d);
    assert(d);
    d->channels = 2;
    d->rate = rate = 48000;
    bytes = 4096;
    assert(aac_decode(d, 1) == 4096);
    bytes = 4094; /* 半个立体声帧 */
    assert(aac_decode(d, 1) == -2);

    /* 切换时先收到空帧通知，下一帧才有新格式的 PCM。 */
    result = FORMAT_CHANGED;
    bytes = 0;
    assert(aac_decode(d, 1) == 0);
    result = 0;
    bytes = 4096;
    rate = 44100;
    assert(aac_decode(d, 1) == -2);

    rate = 48000;
    assert(aac_decode(d, 1) == 4096);
    rate = 44100;
    result = FORMAT_CHANGED;
    assert(aac_decode(d, 1) == -2);
    aac_free(d);
    puts("AAC format checks passed");
    return 0;
}
