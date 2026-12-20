#include <jni.h>
#include <android/bitmap.h>
#include <android/hardware_buffer_jni.h>
#include <string.h>

JNIEXPORT jint JNICALL Java_com_subhub_app_service_InferenceBitmapPreparer_copyWindow(
    JNIEnv *env, jclass type, jobject source, jobject bitmap) {
    (void)type;
    if (!source || !bitmap) return 1;
    // The screenshot lease owns the Java buffer until this synchronous copy returns.
    AHardwareBuffer *hw = AHardwareBuffer_fromHardwareBuffer(env, source);
    if (!hw) return 2;
    AHardwareBuffer_Desc d = {0};
    AHardwareBuffer_describe(hw, &d);
    uint64_t access = d.usage & AHARDWAREBUFFER_USAGE_CPU_READ_MASK;
    if ((access != AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN &&
         access != AHARDWAREBUFFER_USAGE_CPU_READ_RARELY) ||
        (d.usage & AHARDWAREBUFFER_USAGE_PROTECTED_CONTENT) ||
        d.format != AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM || d.layers != 1 ||
        !d.width || !d.height || (uint64_t)d.width * d.height > 4194304 ||
        d.stride < d.width || (uint64_t)d.stride * d.height > SIZE_MAX / 4) return 3;
    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        info.width != d.width || info.height != d.height || info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
        info.stride < d.width * 4 || (uint64_t)info.stride * info.height > SIZE_MAX) return 4;
    void *in = NULL, *out = NULL;
    if (AHardwareBuffer_lock(hw, access, -1, NULL, &in) != 0) return 5;
    int status = 6;
    if (in && AndroidBitmap_lockPixels(env, bitmap, &out) == ANDROID_BITMAP_RESULT_SUCCESS) {
        if (out) {
            for (size_t y = 0; y < d.height; ++y)
                memcpy((char *)out + y * info.stride, (char *)in + y * d.stride * 4, d.width * 4);
            status = 0;
        }
        if (AndroidBitmap_unlockPixels(env, bitmap) != ANDROID_BITMAP_RESULT_SUCCESS) status = 7;
    }
    if (AHardwareBuffer_unlock(hw, NULL) != 0) status = 8;
    return status;
}

// The Image remains open for the entire copy. No borrowed address survives this call.
JNIEXPORT jint JNICALL Java_com_subhub_app_capture_ProjectionRows_copyRows(
        JNIEnv *env, jclass type, jobject source, jint start, jint limit, jint stride, jobject bitmap) {
    (void)type;
    if (!source || !bitmap || start < 0 || limit < start || stride <= 0 ||
            (*env)->GetDirectBufferCapacity(env, source) < limit) return 1;
    const uint8_t *in = (*env)->GetDirectBufferAddress(env, source);
    AndroidBitmapInfo info;
    if (!in || AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
            info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || !info.width || !info.height) return 1;
    uint64_t row = (uint64_t)info.width * 4;
    if (row > (uint64_t)stride || row > info.stride ||
            (uint64_t)(info.height - 1) * stride + row > (uint64_t)(limit - start) ||
            (uint64_t)info.height * info.stride > SIZE_MAX) return 1;

    void *out = NULL;
    if (AndroidBitmap_lockPixels(env, bitmap, &out) != ANDROID_BITMAP_RESULT_SUCCESS) return 1;
    if (out) {
        for (size_t y = 0; y < info.height; ++y)
            memcpy((uint8_t *)out + y * info.stride, in + start + y * stride, (size_t)row);
    }
    if (AndroidBitmap_unlockPixels(env, bitmap) != ANDROID_BITMAP_RESULT_SUCCESS) return -1;
    return out ? 0 : 1;
}
