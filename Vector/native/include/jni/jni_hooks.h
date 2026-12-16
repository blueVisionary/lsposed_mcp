#pragma once

#include <jni.h>

/**
 * @file jni_hooks.h
 * @brief Declares the registration functions for all JNI bridge modules.
 */

namespace frame::native::jni {

/// Registers the JNI methods for C.
void RegisterHookBridge(JNIEnv *env);

/// Registers the JNI methods for the NativeApiBridge.
void RegisterNativeApiBridge(JNIEnv *env);

}  // namespace frame::native::jni
