#include <jni.h>
#include <stdint.h>
#include <string.h>

// The synchronous caller owns both the ARGB snapshot and the native-order NCHW tensor.
JNIEXPORT jboolean JNICALL Java_com_subhub_app_detection_DetectionEngine_writeRgbPlanes(
        JNIEnv *env, jclass type, jintArray pixels, jobject output) {
    (void)type;
    if (!pixels || !output) return JNI_FALSE;
    jsize n = (*env)->GetArrayLength(env, pixels);
    if (n <= 0 || n > 512 * 512 || (*env)->GetDirectBufferCapacity(env, output) != (jlong)n * 3)
        return JNI_FALSE;
    jfloat *rgb = (*env)->GetDirectBufferAddress(env, output);
    if (!rgb || (uintptr_t)rgb % _Alignof(jfloat)) return JNI_FALSE;
    // Bound the temporary copy without pinning a Java array across the conversion.
    jint block[512];
    const float scale = 1.0f / 255.0f;
    for (jsize start = 0; start < n; start += 512) {
        jsize count = n - start < 512 ? n - start : 512;
        (*env)->GetIntArrayRegion(env, pixels, start, count, block);
        if ((*env)->ExceptionCheck(env)) return JNI_FALSE;
        for (jsize i = 0; i < count; ++i) {
            uint32_t p = (uint32_t)block[i];
            rgb[start + i] = ((p >> 16) & 255) * scale;
            rgb[start + i + n] = ((p >> 8) & 255) * scale;
            rgb[start + i + 2 * n] = (p & 255) * scale;
        }
    }
    return JNI_TRUE;
}

// Compare every ARGB bit without pinning either frame across a GC or allocating a full copy.
JNIEXPORT jboolean JNICALL Java_com_subhub_app_detection_DetectionEngine_equalArgb(
        JNIEnv *env, jclass type, jintArray previous, jintArray current) {
    (void)type;
    if (!previous || !current) return JNI_FALSE;
    jsize n = (*env)->GetArrayLength(env, current);
    if (n <= 0 || n > 512 * 512 || (*env)->GetArrayLength(env, previous) != n) return JNI_FALSE;
    jint a[1024], b[1024];
    for (jsize start = 0; start < n; start += 1024) {
        jsize count = n - start < 1024 ? n - start : 1024;
        (*env)->GetIntArrayRegion(env, previous, start, count, a);
        if ((*env)->ExceptionCheck(env)) return JNI_FALSE;
        (*env)->GetIntArrayRegion(env, current, start, count, b);
        if ((*env)->ExceptionCheck(env)) return JNI_FALSE;
        if (memcmp(a, b, (size_t)count * sizeof(jint)) != 0) return JNI_FALSE;
    }
    return JNI_TRUE;
}
