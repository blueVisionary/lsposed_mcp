#include <errno.h>
#include <jni.h>
#include <sys/syscall.h>
#include <unistd.h>

#include "control_protocol.h"

namespace {

jint control(JNIEnv *env, jint command, jstring policy) {
    const char *payload = nullptr;
    if (policy != nullptr) {
        payload = env->GetStringUTFChars(policy, nullptr);
        if (payload == nullptr) return -ENOMEM;
    }

    errno = 0;
    long result = syscall(SYS_prctl, VECTOR_MAPS_PRCTL, VECTOR_MAPS_MAGIC, command, payload,
                          VECTOR_MAPS_TAIL);
    int error = errno;
    if (payload != nullptr) env->ReleaseStringUTFChars(policy, payload);
    return result < 0 ? -error : static_cast<jint>(result);
}

}  // namespace

extern "C" JNIEXPORT jint JNICALL
Java_org_matrix_vector_daemon_data_ModuleMapsController_control(JNIEnv *env, jobject,
                                                                 jint command, jstring policy) {
    return control(env, command, policy);
}
