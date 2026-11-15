#include <jni.h>

extern "C" __attribute__((visibility("default"), noinline)) int fixture_one(int value) {
    return value < 0 ? -value : value;
}

extern "C" __attribute__((visibility("default"), noinline)) int fixture_two(int first, int second) {
    return first + second;
}

static jint call_one(JNIEnv *, jclass, jint value) { return fixture_one(value); }
static jint call_two(JNIEnv *, jclass, jint first, jint second) { return fixture_two(first, second); }

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *) {
    JNIEnv *env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass clazz = env->FindClass("io/github/dynascope/module/AcceptanceEntry$Fixture");
    if (!clazz) return JNI_ERR;
    JNINativeMethod methods[] = {
        {const_cast<char *>("nativeOne"), const_cast<char *>("(I)I"), reinterpret_cast<void *>(call_one)},
        {const_cast<char *>("nativeTwo"), const_cast<char *>("(II)I"), reinterpret_cast<void *>(call_two)},
    };
    jint status = env->RegisterNatives(clazz, methods, 2);
    env->DeleteLocalRef(clazz);
    return status == JNI_OK ? JNI_VERSION_1_6 : JNI_ERR;
}
