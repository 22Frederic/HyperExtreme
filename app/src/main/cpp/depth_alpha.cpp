#include <cstdint>
#include <cstddef>

// 原生 gpmd：短段直接写，0x80 需转义。长段允许跨行，不能跨帧。
static uint8_t* emitRun(uint8_t* out, uint8_t value, uint32_t count) {
    if (!count) return out;
    unsigned extra = count < 64 ? 0 : count < 16384 ? 1 : count < 4194304 ? 2 : 3;
    if (count * (value == 128 ? 2u : 1u) <= 3 + extra) {
        while (count--) {
            *out++ = value;
            if (value == 128) *out++ = 0;
        }
    } else {
        *out++ = 128;
        *out++ = static_cast<uint8_t>((extra << 6) | (count >> (8 * extra)));
        while (extra) *out++ = static_cast<uint8_t>(count >> (8 * --extra));
        *out++ = value;
    }
    return out;
}

static int encodeAlpha(const uint8_t* y, int row, int pixel, int w, int h, bool limited, uint8_t* dst) {
    uint8_t table[256];
    for (int i = 0; i < 256; ++i) {
        int a = limited ? ((i - 16) * 255 + 109) / 219 : i;
        table[i] = a <= 1 ? 0 : a >= 254 ? 255 : a;
    }
    uint8_t* out = dst;
    uint8_t last = 0;
    uint32_t count = 0;
    for (int r = 0; r < h; ++r) {
        const auto* line = y + static_cast<size_t>(r) * row;
        for (int x = 0; x < w; ++x) {
            uint8_t a = table[line[static_cast<size_t>(x) * pixel]];
            if (a != last) {
                out = emitRun(out, last, count);
                count = 0;
                last = a;
            }
            ++count;
        }
    }
    return static_cast<int>(emitRun(out, last, count) - dst);
}

#ifdef __ANDROID__
#include <jni.h>
extern "C" JNIEXPORT jint JNICALL
Java_com_frederic22_hyperextreme_data_DepthComposer_encode(
    JNIEnv* env, jobject, jobject input, jint row, jint pixel, jint w, jint h, jboolean limited, jobject output) {
    auto* src = static_cast<uint8_t*>(env->GetDirectBufferAddress(input));
    auto* dst = static_cast<uint8_t*>(env->GetDirectBufferAddress(output));
    if (!src || !dst || row <= 0 || pixel <= 0 || w <= 0 || h <= 0 ||
        static_cast<int64_t>(w) * h > INT32_MAX / 2 ||
        static_cast<int64_t>(h-1)*row + static_cast<int64_t>(w-1)*pixel >= env->GetDirectBufferCapacity(input) ||
        static_cast<int64_t>(w)*h*2 > env->GetDirectBufferCapacity(output)) return -1;
    return encodeAlpha(src, row, pixel, w, h, limited, dst);
}
#endif
