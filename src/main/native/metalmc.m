// MetalMC native bridge (JNI <-> Metal).
// Copyright 2026 Tz4i. Licensed under the Apache License, Version 2.0.
//
// Native object pointers cross into Java as jlong (retained with CFBridgingRetain,
// freed with nativeRelease). Every entry point wraps its work in @autoreleasepool
// because JVM threads have no Cocoa autorelease pool of their own.

#import <Foundation/Foundation.h>
#import <Metal/Metal.h>
#include <jni.h>

// Bump this together with MetalNative.ABI_VERSION whenever a native signature changes,
// so a stale .dylib is detected instead of crashing.
#define METALMC_ABI_VERSION 1

#define JNI_FN(name) Java_dev_tz4i_metalmc_MetalNative_##name

static jstring toJString(JNIEnv *env, NSString *s) {
    return (*env)->NewStringUTF(env, s ? s.UTF8String : "");
}

JNIEXPORT jint JNICALL JNI_FN(nativeAbiVersion)(JNIEnv *env, jclass cls) {
    return METALMC_ABI_VERSION;
}

// Returns a retained id<MTLDevice> as a pointer, or 0 if this Mac has no Metal device.
JNIEXPORT jlong JNICALL JNI_FN(nativeCreateDevice)(JNIEnv *env, jclass cls) {
    @autoreleasepool {
        id<MTLDevice> device = MTLCreateSystemDefaultDevice();
        if (device == nil) {
            return 0;
        }
        return (jlong)(intptr_t)CFBridgingRetain(device);
    }
}

JNIEXPORT void JNICALL JNI_FN(nativeRelease)(JNIEnv *env, jclass cls, jlong ptr) {
    if (ptr != 0) {
        CFRelease((CFTypeRef)(intptr_t)ptr);
    }
}

static NSString *highestAppleFamily(id<MTLDevice> device) {
    // Checked newest first. Apple7 = M1, Apple8 = M2, Apple9 = M3/M4.
    if ([device supportsFamily:MTLGPUFamilyApple9]) return @"Apple9";
    if ([device supportsFamily:MTLGPUFamilyApple8]) return @"Apple8";
    if ([device supportsFamily:MTLGPUFamilyApple7]) return @"Apple7";
    if ([device supportsFamily:MTLGPUFamilyApple6]) return @"Apple6";
    return @"none (not Apple Silicon?)";
}

// Human-readable one-line summary of the device, for the game log.
JNIEXPORT jstring JNICALL JNI_FN(nativeDeviceInfo)(JNIEnv *env, jclass cls, jlong ptr) {
    @autoreleasepool {
        if (ptr == 0) {
            return toJString(env, @"<no device>");
        }
        id<MTLDevice> device = (__bridge id<MTLDevice>)(void *)(intptr_t)ptr;
        NSOperatingSystemVersion os = NSProcessInfo.processInfo.operatingSystemVersion;
        BOOL metal3 = NO;
        if (@available(macOS 13.0, *)) {
            metal3 = [device supportsFamily:MTLGPUFamilyMetal3];
        }
        NSString *info = [NSString stringWithFormat:
            @"name=\"%@\", family=%@, metal3=%@, unifiedMemory=%@, "
            @"recommendedWorkingSet=%llu MiB, maxBuffer=%llu MiB, macOS=%ld.%ld.%ld",
            device.name,
            highestAppleFamily(device),
            metal3 ? @"yes" : @"no",
            device.hasUnifiedMemory ? @"yes" : @"no",
            (unsigned long long)(device.recommendedMaxWorkingSetSize / (1024 * 1024)),
            (unsigned long long)(device.maxBufferLength / (1024 * 1024)),
            (long)os.majorVersion, (long)os.minorVersion, (long)os.patchVersion];
        return toJString(env, info);
    }
}
