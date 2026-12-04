// MetalMC native bridge: shared helpers.
// Copyright 2026 Tz4i. Licensed under the Apache License, Version 2.0.
#pragma once

#import <Foundation/Foundation.h>
#include <jni.h>

// Bump this together with MetalNative.ABI_VERSION whenever a native signature changes,
// so a stale .dylib is detected instead of crashing.
#define METALMC_ABI_VERSION 16

#define JNI_FN(name) Java_dev_tz4i_metalmc_MetalNative_##name

static inline jstring mmc_jstring(JNIEnv *env, NSString *s) {
    return (*env)->NewStringUTF(env, s ? s.UTF8String : "");
}

static inline void mmc_throw(JNIEnv *env, NSString *message) {
    jclass cls = (*env)->FindClass(env, "java/lang/IllegalStateException");
    if (cls != NULL) {
        (*env)->ThrowNew(env, cls, message.UTF8String);
    }
}

// Borrow (don't retain) an Objective-C object passed from Java as a jlong.
#define MMC_OBJ(type, ptr) ((__bridge type)(void *)(intptr_t)(ptr))
