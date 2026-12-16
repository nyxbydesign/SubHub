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
