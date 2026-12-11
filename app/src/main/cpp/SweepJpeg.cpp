#include <jni.h>

#include <cstdint>
#include <cstdio>
#include <limits>
#include <memory>
#include <mutex>
#include <new>

#include "sjpeg.h"

namespace {

std::mutex encoder_mutex;

bool Encode(JNIEnv* env, jobject pixels, int width, int height, jstring output) {
    constexpr int kMaxJpegDimension = 65535;
    if (width <= 0 || height <= 0 || width > kMaxJpegDimension || height > kMaxJpegDimension) {
        return false;
    }
    const auto count = static_cast<uint64_t>(width) * height;
    const auto* argb = static_cast<const uint32_t*>(env->GetDirectBufferAddress(pixels));
    if (!argb || count * sizeof(uint32_t) != static_cast<uint64_t>(env->GetDirectBufferCapacity(pixels))
            || count > std::numeric_limits<int>::max() / 3) {
        return false;
    }

    // This Sjpeg revision initializes shared lookup tables on its first call.
    std::lock_guard<std::mutex> lock(encoder_mutex);
    const int stride = 3 * width;
    std::unique_ptr<uint8_t[]> rgb(new uint8_t[count * 3]);
    uint8_t* target = rgb.get();
    for (uint64_t i = 0; i < count; ++i) {
        const uint32_t pixel = argb[i];
        *target++ = pixel >> 16;
        *target++ = pixel >> 8;
        *target++ = pixel;
    }

    constexpr int kQuality = 90;
    constexpr int kAdaptiveQuantizationAndOptimizedHuffman = 5;
    // The stock Cyclops caller passed use_444=false to its encoder.
    constexpr int kYuv420 = 1;
    uint8_t* data = nullptr;
    size_t length = SjpegEncode(rgb.get(), width, height, stride, &data, kQuality,
                                kAdaptiveQuantizationAndOptimizedHuffman, kYuv420);
    rgb.reset();
    const std::unique_ptr<const uint8_t, decltype(&SjpegFreeBuffer)> jpeg(data, SjpegFreeBuffer);
    if (length == 0 || data == nullptr) {
        return false;
    }
    const char* path = env->GetStringUTFChars(output, nullptr);
    if (path == nullptr) {
        return false;
    }
    FILE* file = std::fopen(path, "wb");
    env->ReleaseStringUTFChars(output, path);
    if (file == nullptr) {
        return false;
    }
    const bool written = std::fwrite(jpeg.get(), 1, length, file) == length;
    return std::fclose(file) == 0 && written;
}

}  // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_org_ixxyxr_sweepcamera_LegacyJpeg_encode(JNIEnv* env, jclass, jobject pixels,
                                           jint width, jint height, jstring output) {
    try {
        return Encode(env, pixels, width, height, output) ? JNI_TRUE : JNI_FALSE;
    } catch (const std::bad_alloc&) {
        return JNI_FALSE;
    }
}
