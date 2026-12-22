#pragma once
#import <Foundation/Foundation.h>
#include <jni.h>
#include <exception>
#include <type_traits>

namespace metal {
template<class Fn>
auto call(JNIEnv* env, Fn&& work) -> decltype(work()) {
    @autoreleasepool {
        try {
            return work();
        } catch (const std::exception& error) {
            if (!env->ExceptionCheck())
                env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), error.what());
            if constexpr (!std::is_void_v<decltype(work())>) return {};
        }
    }
}

template<class T = id>
T get(jlong handle) { return (__bridge T)reinterpret_cast<void*>(handle); }

inline NSData *contents(JNIEnv *env, jbyteArray bytes) {
    auto length = env->GetArrayLength(bytes);
    auto data = [NSMutableData dataWithLength:length];
    env->GetByteArrayRegion(bytes, 0, length, static_cast<jbyte *>(data.mutableBytes));
    return data;
}

// Contents of a direct buffer that must hold at least the given number of values.
template<class T>
const T *values(JNIEnv *env, jobject buffer, jlong count, const char *problem) {
    auto data = buffer ? static_cast<const T *>(env->GetDirectBufferAddress(buffer)) : nullptr;
    if (count < 0 || (count && (!data || env->GetDirectBufferCapacity(buffer) < count * jlong(sizeof(T)))))
        throw std::runtime_error(problem);
    return data;
}
}
