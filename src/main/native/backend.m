// MetalMC native bridge: the Metal graphics backend for Minecraft 26.3 (renderpearl).
// Copyright 2026 Tz4i. Licensed under the Apache License, Version 2.0.
//
// 26.1: command queue and the window surface (SDL's CAMetalLayer).
// 26.2: buffers, textures, views, samplers; a command encoder that records copies, clears and render passes
//       into one command buffer per submit; fences; the main target blitted to the window.
//
// Conventions (same as renderpearl's other backends): textures have their origin at the top left, depth is 0..1.
// Every JNI entry point runs on Minecraft's render thread and has its own autorelease pool.

#import <Foundation/Foundation.h>
#import <Metal/Metal.h>
#include <stdatomic.h>

// Development: one frame's sequence of render passes and blits (armed by nativeTraceTake, finished at submit).
static BOOL mmcTraceArmed;
static NSMutableString *mmcTrace;
static NSString *mmcTraceDone;
static void mmcTraceAdd(NSString *event) {
    if (mmcTraceArmed) {
        [mmcTrace appendString:event];
        [mmcTrace appendString:@"\n"];
    }
}
#import <QuartzCore/CAMetalLayer.h>
#include <jni.h>
#include <math.h>
#include <unistd.h>

static inline jlong retainToJava(id obj) {
    return obj ? (jlong)(intptr_t)CFBridgingRetain(obj) : 0;
}

#define FROM_JAVA(type, ptr) ((__bridge type)(void *)(intptr_t)(ptr))

// Keeps the last few committed command buffers; submit waits on the one from FRAMES_IN_FLIGHT - 1 submits ago.
#define FRAMES_IN_FLIGHT 3

static void logOnce(NSString *key, NSString *message) {
    static NSMutableSet *seen;
    if (!seen) {
        seen = [NSMutableSet set];
    }
    if (![seen containsObject:key]) {
        [seen addObject:key];
        NSLog(@"[MetalMC] %@", message);
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Backend (device + queue + internal pipelines)
// ---------------------------------------------------------------------------------------------------------------

@interface MMCBackend : NSObject
@property(nonatomic, strong) id<MTLDevice> device;
@property(nonatomic, strong) id<MTLCommandQueue> queue;
@property(nonatomic, strong) id<MTLRenderPipelineState> presentPipeline;   // texture -> BGRA8 drawable
@property(nonatomic, strong) id<MTLSamplerState> presentSampler;
@property(nonatomic, strong) id<MTLBuffer> fanIndices;   // 0,1,2, 0,2,3, ... (uint32), grown as needed
@property(nonatomic, strong) id<MTLLibrary> library;     // backend.metal
@property(nonatomic, strong) NSMutableDictionary<NSString *, id<MTLRenderPipelineState>> *clearPipelines;
@property(nonatomic, strong) id<MTLDepthStencilState> clearDepthState;   // always pass, write
@property(nonatomic, strong) id<MTLDepthStencilState> noDepthState;      // always pass, no write (Metal rejects nil)
// Sampler states by settings, never freed: a sampler table (see nativePassSetTableTexture) holds only raw IDs, so
// the state must outlive every command buffer that might use it. There are only a few distinct settings.
@property(nonatomic, strong) NSMutableDictionary<NSString *, id<MTLSamplerState>> *samplerCache;
@end

@implementation MMCBackend
@end

// Creates the command queue and compiles MetalMC's own shaders (backend.metal). Returns 0 and fills `error`
// (a String[1]) on failure.
JNIEXPORT jlong JNICALL Java_dev_tz4i_metalmc_MetalNative_nativeBackendCreate(JNIEnv *env, jclass cls, jlong devicePtr,
                                                                             jstring shaderSource, jobjectArray error) {
    @autoreleasepool {
        id<MTLDevice> device = FROM_JAVA(id<MTLDevice>, devicePtr);
        id<MTLCommandQueue> queue = [device newCommandQueueWithMaxCommandBufferCount:64];
        NSString *failure = nil;
        MMCBackend *backend = [MMCBackend new];
        if (!queue) {
            failure = @"newCommandQueue failed";
        } else {
            queue.label = @"MetalMC";
            backend.device = device;
            backend.queue = queue;

            const char *src = (*env)->GetStringUTFChars(env, shaderSource, NULL);
            NSString *source = [NSString stringWithUTF8String:src];
            (*env)->ReleaseStringUTFChars(env, shaderSource, src);
            NSError *err = nil;
            id<MTLLibrary> library = [device newLibraryWithSource:source options:nil error:&err];
            if (!library) {
                failure = [NSString stringWithFormat:@"backend.metal: %@", err.localizedDescription];
            } else {
                backend.library = library;
                backend.clearPipelines = [NSMutableDictionary dictionary];
                MTLDepthStencilDescriptor *dsd = [MTLDepthStencilDescriptor new];
                dsd.depthCompareFunction = MTLCompareFunctionAlways;
                dsd.depthWriteEnabled = YES;
                backend.clearDepthState = [device newDepthStencilStateWithDescriptor:dsd];
                dsd.depthWriteEnabled = NO;
                backend.noDepthState = [device newDepthStencilStateWithDescriptor:dsd];
                MTLRenderPipelineDescriptor *desc = [MTLRenderPipelineDescriptor new];
                desc.label = @"MetalMC present";
                desc.vertexFunction = [library newFunctionWithName:@"present_vertex"];
                desc.fragmentFunction = [library newFunctionWithName:@"present_fragment"];
                desc.colorAttachments[0].pixelFormat = MTLPixelFormatBGRA8Unorm;
                backend.presentPipeline = [device newRenderPipelineStateWithDescriptor:desc error:&err];
                if (!backend.presentPipeline) {
                    failure = [NSString stringWithFormat:@"present pipeline: %@", err.localizedDescription];
                }
                MTLSamplerDescriptor *sd = [MTLSamplerDescriptor new];
                sd.minFilter = MTLSamplerMinMagFilterNearest;
                sd.magFilter = MTLSamplerMinMagFilterNearest;
                backend.presentSampler = [device newSamplerStateWithDescriptor:sd];
            }
        }
        if (failure) {
            (*env)->SetObjectArrayElement(env, error, 0, (*env)->NewStringUTF(env, failure.UTF8String));
            return 0;
        }
        return retainToJava(backend);
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Buffers, textures, samplers
// ---------------------------------------------------------------------------------------------------------------

// Shared storage: Apple Silicon has unified memory, so the CPU writes straight into it (map). 0 on failure.
JNIEXPORT jlong JNICALL Java_dev_tz4i_metalmc_MetalNative_nativeBufferNew(JNIEnv *env, jclass cls, jlong backendPtr, jlong size) {
    @autoreleasepool {
        MMCBackend *backend = FROM_JAVA(MMCBackend *, backendPtr);
        id<MTLBuffer> buffer = [backend.device newBufferWithLength:(NSUInteger)MAX(size, 16) options:MTLResourceStorageModeShared];
        return retainToJava(buffer);
    }
}

JNIEXPORT jlong JNICALL Java_dev_tz4i_metalmc_MetalNative_nativeBufferContents(JNIEnv *env, jclass cls, jlong bufferPtr) {
    id<MTLBuffer> buffer = FROM_JAVA(id<MTLBuffer>, bufferPtr);
    return (jlong)(intptr_t)buffer.contents;
}

static MTLPixelFormat pixelFormatFor(NSString *name) {
    static NSDictionary<NSString *, NSNumber *> *formats;
    if (!formats) {
        formats = @{
            @"R8_UNORM" : @(MTLPixelFormatR8Unorm), @"R8_SNORM" : @(MTLPixelFormatR8Snorm),
            @"RG8_UNORM" : @(MTLPixelFormatRG8Unorm), @"RG8_SNORM" : @(MTLPixelFormatRG8Snorm),
            @"RGBA8_UNORM" : @(MTLPixelFormatRGBA8Unorm), @"RGBA8_SNORM" : @(MTLPixelFormatRGBA8Snorm),
            @"R16_UNORM" : @(MTLPixelFormatR16Unorm), @"R16_SNORM" : @(MTLPixelFormatR16Snorm),
            @"RG16_UNORM" : @(MTLPixelFormatRG16Unorm), @"RG16_SNORM" : @(MTLPixelFormatRG16Snorm),
            @"RGBA16_UNORM" : @(MTLPixelFormatRGBA16Unorm), @"RGBA16_SNORM" : @(MTLPixelFormatRGBA16Snorm),
            @"R8_UINT" : @(MTLPixelFormatR8Uint), @"R8_SINT" : @(MTLPixelFormatR8Sint),
            @"RG8_UINT" : @(MTLPixelFormatRG8Uint), @"RG8_SINT" : @(MTLPixelFormatRG8Sint),
            @"RGBA8_UINT" : @(MTLPixelFormatRGBA8Uint), @"RGBA8_SINT" : @(MTLPixelFormatRGBA8Sint),
            @"R16_UINT" : @(MTLPixelFormatR16Uint), @"R16_SINT" : @(MTLPixelFormatR16Sint),
            @"RG16_UINT" : @(MTLPixelFormatRG16Uint), @"RG16_SINT" : @(MTLPixelFormatRG16Sint),
            @"RGBA16_UINT" : @(MTLPixelFormatRGBA16Uint), @"RGBA16_SINT" : @(MTLPixelFormatRGBA16Sint),
            @"R32_UINT" : @(MTLPixelFormatR32Uint), @"R32_SINT" : @(MTLPixelFormatR32Sint),
            @"RG32_UINT" : @(MTLPixelFormatRG32Uint), @"RG32_SINT" : @(MTLPixelFormatRG32Sint),
            @"RGBA32_UINT" : @(MTLPixelFormatRGBA32Uint), @"RGBA32_SINT" : @(MTLPixelFormatRGBA32Sint),
            @"R16_FLOAT" : @(MTLPixelFormatR16Float), @"RG16_FLOAT" : @(MTLPixelFormatRG16Float),
            @"RGBA16_FLOAT" : @(MTLPixelFormatRGBA16Float),
            @"R32_FLOAT" : @(MTLPixelFormatR32Float), @"RG32_FLOAT" : @(MTLPixelFormatRG32Float),
            @"RGBA32_FLOAT" : @(MTLPixelFormatRGBA32Float),
            @"RGB10A2_UNORM" : @(MTLPixelFormatRGB10A2Unorm), @"RGB10A2_UINT" : @(MTLPixelFormatRGB10A2Uint),
            @"RG11B10_FLOAT" : @(MTLPixelFormatRG11B10Float),
            @"D32_FLOAT" : @(MTLPixelFormatDepth32Float),
            @"D32_FLOAT_S8_UINT" : @(MTLPixelFormatDepth32Float_Stencil8),
            // Apple GPUs have no 24-bit depth: use 32-bit float depth + stencil instead.
            @"D24_UNORM_S8_UINT" : @(MTLPixelFormatDepth32Float_Stencil8),
            @"D16_UNORM" : @(MTLPixelFormatDepth16Unorm),
            @"S8_UINT" : @(MTLPixelFormatStencil8),
        };
    }
    NSNumber *format = formats[name];
    return format ? (MTLPixelFormat)format.unsignedIntegerValue : MTLPixelFormatInvalid;
}

// Formats Metal doesn't have (3-component) are stored as their 4-component version; alpha is kept at 1 (pipelines
// don't write it, clears and uploads set it). Only for textures and render pipelines: a texel buffer over packed RGB
// data must stay refused (an RGBA view would read it with the wrong stride).
static MTLPixelFormat storageFormatFor(NSString *name) {
    MTLPixelFormat format = pixelFormatFor(name);
    if (format != MTLPixelFormatInvalid) {
        return format;
    }
    static NSDictionary<NSString *, NSNumber *> *padded;
    static dispatch_once_t once;
    dispatch_once(&once, ^{
        padded = @{
            @"RGB8_UNORM" : @(MTLPixelFormatRGBA8Unorm), @"RGB8_SNORM" : @(MTLPixelFormatRGBA8Snorm),
            @"RGB8_UINT" : @(MTLPixelFormatRGBA8Uint), @"RGB8_SINT" : @(MTLPixelFormatRGBA8Sint),
            @"RGB16_UNORM" : @(MTLPixelFormatRGBA16Unorm), @"RGB16_SNORM" : @(MTLPixelFormatRGBA16Snorm),
            @"RGB16_UINT" : @(MTLPixelFormatRGBA16Uint), @"RGB16_SINT" : @(MTLPixelFormatRGBA16Sint),
            @"RGB16_FLOAT" : @(MTLPixelFormatRGBA16Float),
            @"RGB32_UINT" : @(MTLPixelFormatRGBA32Uint), @"RGB32_SINT" : @(MTLPixelFormatRGBA32Sint),
            @"RGB32_FLOAT" : @(MTLPixelFormatRGBA32Float),
        };
    });
    NSNumber *n = padded[name];
    return n ? (MTLPixelFormat)n.unsignedIntegerValue : MTLPixelFormatInvalid;
}

static BOOL hasStencil(MTLPixelFormat format) {
    return format == MTLPixelFormatDepth32Float_Stencil8 || format == MTLPixelFormatStencil8;
}

static BOOL hasDepth(MTLPixelFormat format) {
    return format == MTLPixelFormatDepth32Float || format == MTLPixelFormatDepth32Float_Stencil8 || format == MTLPixelFormatDepth16Unorm;
}

// Usage bits follow GpuTexture.USAGE_*: 4 = TEXTURE_BINDING, 8 = RENDER_ATTACHMENT, 16 = CUBEMAP_COMPATIBLE.
// Returns 0 if the format is unsupported or creation failed. 3-component formats are stored padded (storageFormatFor).
JNIEXPORT jlong JNICALL Java_dev_tz4i_metalmc_MetalNative_nativeTextureNew(JNIEnv *env, jclass cls, jlong backendPtr, jstring label,
                                                                          jstring formatName, jint usage, jint width, jint height,
                                                                          jint depthOrLayers, jint mipLevels) {
    @autoreleasepool {
        MMCBackend *backend = FROM_JAVA(MMCBackend *, backendPtr);
        const char *fmt = (*env)->GetStringUTFChars(env, formatName, NULL);
        NSString *name = [NSString stringWithUTF8String:fmt];
        (*env)->ReleaseStringUTFChars(env, formatName, fmt);
        MTLPixelFormat format = storageFormatFor(name);
        if (format == MTLPixelFormatInvalid) {
            logOnce(name, [NSString stringWithFormat:@"texture format %@ is not supported by Metal", name]);
            return 0;
        }
        MTLTextureDescriptor *desc = [MTLTextureDescriptor new];
        desc.pixelFormat = format;
        desc.width = (NSUInteger)MAX(width, 1);
        desc.height = (NSUInteger)MAX(height, 1);
        desc.mipmapLevelCount = (NSUInteger)MAX(mipLevels, 1);
        BOOL cube = (usage & 16) != 0 && depthOrLayers == 6;
        if (cube) {
            desc.textureType = MTLTextureTypeCube;
        } else if (depthOrLayers > 1) {
            desc.textureType = MTLTextureType2DArray;
            desc.arrayLength = (NSUInteger)depthOrLayers;
        } else {
            desc.textureType = MTLTextureType2D;
        }
        desc.storageMode = MTLStorageModePrivate;
        MTLTextureUsage mtlUsage = MTLTextureUsageShaderRead | MTLTextureUsagePixelFormatView;
        if ((usage & 8) != 0) {
            mtlUsage |= MTLTextureUsageRenderTarget;
        }
        desc.usage = mtlUsage;
        id<MTLTexture> texture = [backend.device newTextureWithDescriptor:desc];
        if (texture && label) {
            const char *l = (*env)->GetStringUTFChars(env, label, NULL);
            texture.label = [NSString stringWithUTF8String:l];
            (*env)->ReleaseStringUTFChars(env, label, l);
        }
        return retainToJava(texture);
    }
}

// A view of mip levels [base, base + count) of all slices.
JNIEXPORT jlong JNICALL Java_dev_tz4i_metalmc_MetalNative_nativeTextureViewNew(JNIEnv *env, jclass cls, jlong texturePtr, jint base,
                                                                              jint count) {
    @autoreleasepool {
        id<MTLTexture> texture = FROM_JAVA(id<MTLTexture>, texturePtr);
        if (base == 0 && (NSUInteger)count == texture.mipmapLevelCount) {
            return retainToJava(texture);
        }
        NSUInteger slices = texture.textureType == MTLTextureTypeCube ? 6 : texture.arrayLength;
        id<MTLTexture> view = [texture newTextureViewWithPixelFormat:texture.pixelFormat
                                                         textureType:texture.textureType
                                                              levels:NSMakeRange((NSUInteger)base, (NSUInteger)count)
                                                              slices:NSMakeRange(0, slices)];
        return retainToJava(view);
    }
}

// addressU/V: 0 = REPEAT, 1 = CLAMP_TO_EDGE. min/mag: 0 = NEAREST, 1 = LINEAR. Mip levels are always blended
// (like the OpenGL backend's *_MIPMAP_LINEAR). maxLod < 0 = no limit.
static MTLCompareFunction compareFor(int op);   // CompareOp ordinal -> Metal, defined with the pipeline tables

// compareOp: -1 = an ordinary sampler; otherwise a comparison sampler (shadow maps) with that CompareOp ordinal.
JNIEXPORT jlong JNICALL Java_dev_tz4i_metalmc_MetalNative_nativeSamplerNew(JNIEnv *env, jclass cls, jlong backendPtr, jint addressU,
                                                                          jint addressV, jint minFilter, jint magFilter, jint anisotropy,
                                                                          jfloat maxLod, jint compareOp) {
    @autoreleasepool {
        MMCBackend *backend = FROM_JAVA(MMCBackend *, backendPtr);
        NSString *key = [NSString stringWithFormat:@"%d %d %d %d %d %a %d", addressU, addressV, minFilter, magFilter, anisotropy, maxLod, compareOp];
        @synchronized(backend) {
            if (!backend.samplerCache) {
                backend.samplerCache = [NSMutableDictionary dictionary];
            }
            id<MTLSamplerState> cached = backend.samplerCache[key];
            if (cached) {
                return retainToJava(cached);
            }
        }
        MTLSamplerDescriptor *desc = [MTLSamplerDescriptor new];
        desc.supportArgumentBuffers = YES;   // its gpuResourceID can go into a sampler table
        desc.sAddressMode = addressU == 0 ? MTLSamplerAddressModeRepeat : MTLSamplerAddressModeClampToEdge;
        desc.tAddressMode = addressV == 0 ? MTLSamplerAddressModeRepeat : MTLSamplerAddressModeClampToEdge;
        desc.rAddressMode = MTLSamplerAddressModeClampToEdge;
        desc.minFilter = minFilter == 0 ? MTLSamplerMinMagFilterNearest : MTLSamplerMinMagFilterLinear;
        desc.magFilter = magFilter == 0 ? MTLSamplerMinMagFilterNearest : MTLSamplerMinMagFilterLinear;
        desc.mipFilter = MTLSamplerMipFilterLinear;
        desc.maxAnisotropy = (NSUInteger)MAX(1, MIN(16, anisotropy));
        if (maxLod >= 0) {
            desc.lodMaxClamp = maxLod;
        }
        if (compareOp >= 0) {
            desc.compareFunction = compareFor(compareOp);   // the default (Never) would make sample_compare always 0
        }
        id<MTLSamplerState> state = [backend.device newSamplerStateWithDescriptor:desc];
        if (!state) {
            return 0;
        }
        @synchronized(backend) {
            backend.samplerCache[key] = state;
        }
        return retainToJava(state);
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Command encoder: one command buffer per submit; at most one blit or render encoder open at a time
// ---------------------------------------------------------------------------------------------------------------

#define MMC_SAMPLER_TABLE_INDEX 15
#define MMC_MAX_TABLE_SAMPLERS 512   // 4 KiB: setBytes' limit

@interface MMCEncoder : NSObject {
@public
    // State of the open render pass (26.3).
    MTLPixelFormat passColorFormats[8];
    MTLPixelFormat passDepthFormat;
    MTLPixelFormat passStencilFormat;
    MTLScissorRect passArea;
    MTLPrimitiveType primitive;
    MTLIndexType indexType;
    NSUInteger indexSize;
    BOOL fan;   // TRIANGLE_FAN pipeline: Metal has no fans, draws go through MMCBackend.fanIndices
    uint64_t samplerTable[MMC_MAX_TABLE_SAMPLERS];   // gpuResourceIDs for pipelines with a sampler table
}
@property(nonatomic, strong) MMCBackend *backend;
@property(nonatomic, strong) id<MTLCommandBuffer> commandBuffer;
@property(nonatomic, strong) id<MTLBlitCommandEncoder> blit;
@property(nonatomic, strong) id<MTLRenderCommandEncoder> render;
@property(nonatomic, strong) NSMutableArray<id<MTLCommandBuffer>> *inFlight;
@property(nonatomic, strong) id<MTLBuffer> indexBuffer;
@property(nonatomic) BOOL pipelineReady;   // false: the bound pipeline failed, draws are skipped
// Pass merging: an ended pass keeps its render encoder open ("parked"); the next pass continues in it when it uses
// the same attachments and loads them all. Anything else (blits, other targets, submit) ends it first.
@property(nonatomic) BOOL renderParked;
@property(nonatomic, strong) MTLRenderPassDescriptor *renderDesc;
@end

@implementation MMCEncoder

- (id<MTLCommandBuffer>)cmd {
    if (!_commandBuffer) {
        _commandBuffer = [_backend.queue commandBuffer];
        _commandBuffer.label = @"MetalMC frame";
    }
    return _commandBuffer;
}

- (void)endEncoders {
    if (_blit) {
        [_blit endEncoding];
        _blit = nil;
    }
    if (_render) {
        [_render endEncoding];
        _render = nil;
    }
    _renderParked = NO;
    _renderDesc = nil;
}

// Ends a pass: the encoder stays open for a following pass on the same attachments.
- (void)parkRender {
    if (_render) {
        _renderParked = YES;
    }
}

- (id<MTLBlitCommandEncoder>)blitEncoder {
    if (!_blit) {
        mmcTraceAdd(@"  blit");
        [self endEncoders];
        _blit = [[self cmd] blitCommandEncoder];
    }
    return _blit;
}

// Commits the current command buffer (if any). Returns it.
- (id<MTLCommandBuffer>)flush {
    [self endEncoders];
    id<MTLCommandBuffer> cmd = _commandBuffer;
    if (cmd) {
        [cmd commit];
        _commandBuffer = nil;
    }
    return cmd;
}

@end

JNIEXPORT jlong JNICALL Java_dev_tz4i_metalmc_MetalNative_nativeEncoderCreate(JNIEnv *env, jclass cls, jlong backendPtr) {
    @autoreleasepool {
        MMCEncoder *encoder = [MMCEncoder new];
        encoder.backend = FROM_JAVA(MMCBackend *, backendPtr);
        encoder.inFlight = [NSMutableArray array];
        return retainToJava(encoder);
    }
}

// Development statistics: GPU time of completed submits (nanoseconds) and render encoders opened.
static _Atomic long long mmcGpuNanos;
static _Atomic int mmcRenderEncoders;

JNIEXPORT jstring JNICALL Java_dev_tz4i_metalmc_MetalNative_nativeTraceTake(JNIEnv *env, jclass cls) {
    @autoreleasepool {
        NSString *done = mmcTraceDone;
        mmcTraceDone = nil;
        mmcTrace = [NSMutableString string];
        mmcTraceArmed = YES;
        return done ? (*env)->NewStringUTF(env, done.UTF8String) : NULL;
    }
}

JNIEXPORT jlong JNICALL Java_dev_tz4i_metalmc_MetalNative_nativeStatsTake(JNIEnv *env, jclass cls, jboolean encoders) {
    if (encoders) {
        return (jlong)atomic_exchange(&mmcRenderEncoders, 0);
    }
    return (jlong)atomic_exchange(&mmcGpuNanos, 0);
}

// End of a frame's work: commit, then wait until the GPU is at most FRAMES_IN_FLIGHT - 1 submits behind.
JNIEXPORT void JNICALL Java_dev_tz4i_metalmc_MetalNative_nativeEncoderSubmit(JNIEnv *env, jclass cls, jlong encoderPtr) {
    @autoreleasepool {
        MMCEncoder *encoder = FROM_JAVA(MMCEncoder *, encoderPtr);
        if (encoder.commandBuffer && encoder.commandBuffer.status < MTLCommandBufferStatusCommitted) {
            [encoder.commandBuffer addCompletedHandler:^(id<MTLCommandBuffer> done) {
                atomic_fetch_add(&mmcGpuNanos, (long long)((done.GPUEndTime - done.GPUStartTime) * 1e9));
            }];
        }
        if (mmcTraceArmed) {
            mmcTraceArmed = NO;
            mmcTraceDone = [mmcTrace copy];
        }
        id<MTLCommandBuffer> cmd = [encoder flush];
        if (!cmd) {
            cmd = [encoder.backend.queue commandBuffer];   // keep one entry per submit, for the frame pacing below
            [cmd commit];
        }
        [encoder.inFlight addObject:cmd];
        while (encoder.inFlight.count >= FRAMES_IN_FLIGHT) {
            [encoder.inFlight.firstObject waitUntilCompleted];
            [encoder.inFlight removeObjectAtIndex:0];
        }
    }
}

JNIEXPORT void JNICALL Java_dev_tz4i_metalmc_MetalNative_nativeEncoderCopyBuffer(JNIEnv *env, jclass cls, jlong encoderPtr, jlong src,
                                                                                jlong srcOffset, jlong dst, jlong dstOffset, jlong length) {
    @autoreleasepool {
        MMCEncoder *encoder = FROM_JAVA(MMCEncoder *, encoderPtr);
        [[encoder blitEncoder] copyFromBuffer:FROM_JAVA(id<MTLBuffer>, src)
                                 sourceOffset:(NSUInteger)srcOffset
                                     toBuffer:FROM_JAVA(id<MTLBuffer>, dst)
                            destinationOffset:(NSUInteger)dstOffset
                                         size:(NSUInteger)length];
    }
}

JNIEXPORT void JNICALL Java_dev_tz4i_metalmc_MetalNative_nativeEncoderBufferToTexture(JNIEnv *env, jclass cls, jlong encoderPtr,
                                                                                     jlong buffer, jlong offset, jint bytesPerRow,
                                                                                     jlong texture, jint mip, jint slice, jint x, jint y,
                                                                                     jint width, jint height) {
    @autoreleasepool {
        MMCEncoder *encoder = FROM_JAVA(MMCEncoder *, encoderPtr);
        id<MTLTexture> tex = FROM_JAVA(id<MTLTexture>, texture);
        MTLBlitOption options = MTLBlitOptionNone;
        if (hasDepth(tex.pixelFormat) && hasStencil(tex.pixelFormat)) {
            options = MTLBlitOptionDepthFromDepthStencil;
        }
        [[encoder blitEncoder] copyFromBuffer:FROM_JAVA(id<MTLBuffer>, buffer)
                                 sourceOffset:(NSUInteger)offset
                            sourceBytesPerRow:(NSUInteger)bytesPerRow
                          sourceBytesPerImage:(NSUInteger)bytesPerRow * (NSUInteger)height
                                   sourceSize:MTLSizeMake((NSUInteger)width, (NSUInteger)height, 1)
                                    toTexture:tex
                             destinationSlice:(NSUInteger)slice
                             destinationLevel:(NSUInteger)mip
                            destinationOrigin:MTLOriginMake((NSUInteger)x, (NSUInteger)y, 0)
                                      options:options];
    }
}

JNIEXPORT void JNICALL Java_dev_tz4i_metalmc_MetalNative_nativeEncoderTextureToBuffer(JNIEnv *env, jclass cls, jlong encoderPtr,
                                                                                     jlong texture, jint mip, jint x, jint y, jint width,
                                                                                     jint height, jlong buffer, jlong offset,
                                                                                     jint bytesPerRow) {
    @autoreleasepool {
        MMCEncoder *encoder = FROM_JAVA(MMCEncoder *, encoderPtr);
        id<MTLTexture> tex = FROM_JAVA(id<MTLTexture>, texture);
        MTLBlitOption options = MTLBlitOptionNone;
        if (hasDepth(tex.pixelFormat) && hasStencil(tex.pixelFormat)) {
            options = MTLBlitOptionDepthFromDepthStencil;
        }
        [[encoder blitEncoder] copyFromTexture:tex
                                   sourceSlice:0
                                   sourceLevel:(NSUInteger)mip
                                  sourceOrigin:MTLOriginMake((NSUInteger)x, (NSUInteger)y, 0)
                                    sourceSize:MTLSizeMake((NSUInteger)width, (NSUInteger)height, 1)
                                      toBuffer:FROM_JAVA(id<MTLBuffer>, buffer)
                             destinationOffset:(NSUInteger)offset
                        destinationBytesPerRow:(NSUInteger)bytesPerRow
                      destinationBytesPerImage:(NSUInteger)bytesPerRow * (NSUInteger)height
                                       options:options];
    }
}

JNIEXPORT void JNICALL Java_dev_tz4i_metalmc_MetalNative_nativeEncoderTextureToTexture(JNIEnv *env, jclass cls, jlong encoderPtr,
                                                                                      jlong src, jlong dst, jint mip, jint dstX, jint dstY,
                                                                                      jint srcX, jint srcY, jint width, jint height) {
    @autoreleasepool {
        MMCEncoder *encoder = FROM_JAVA(MMCEncoder *, encoderPtr);
        [[encoder blitEncoder] copyFromTexture:FROM_JAVA(id<MTLTexture>, src)
                                   sourceSlice:0
                                   sourceLevel:(NSUInteger)mip
                                  sourceOrigin:MTLOriginMake((NSUInteger)srcX, (NSUInteger)srcY, 0)
                                    sourceSize:MTLSizeMake((NSUInteger)width, (NSUInteger)height, 1)
                                     toTexture:FROM_JAVA(id<MTLTexture>, dst)
                              destinationSlice:0
                              destinationLevel:(NSUInteger)mip
                             destinationOrigin:MTLOriginMake((NSUInteger)dstX, (NSUInteger)dstY, 0)];
    }
}

// A new pass can continue in the parked encoder when it has exactly the same attachments (texture + level) and
// loads all of them (a clear would need the load action of a new encoder).
static BOOL canContinue(MTLRenderPassDescriptor *parked, MTLRenderPassDescriptor *next) {
    for (int i = 0; i < 8; i++) {
        MTLRenderPassColorAttachmentDescriptor *a = parked.colorAttachments[i], *b = next.colorAttachments[i];
        if (a.texture != b.texture || (b.texture && (a.level != b.level || b.loadAction != MTLLoadActionLoad))) {
            return NO;
        }
    }
    if (parked.depthAttachment.texture != next.depthAttachment.texture || parked.stencilAttachment.texture != next.stencilAttachment.texture) {
        return NO;
    }
    if (next.depthAttachment.texture &&
        (parked.depthAttachment.level != next.depthAttachment.level || next.depthAttachment.loadAction != MTLLoadActionLoad)) {
        return NO;
    }
    if (next.stencilAttachment.texture && next.stencilAttachment.loadAction != MTLLoadActionLoad) {
        return NO;
    }
    return YES;
}

// Opens a render encoder. colorViews: 0 = unused slot. clearColors: 4 floats per slot, NaN in the first = load.
// depthView 0 = none; clearDepth NaN = load. Returns JNI_FALSE if Metal refused the pass.
static BOOL beginPass(MMCEncoder *encoder, NSString *label, const jlong *colors, int colorCount, const jfloat *clears, jlong depthView,
                      jdouble clearDepth, jint mip) {
    if (encoder.blit) {
        [encoder endEncoders];
    }
    MTLRenderPassDescriptor *pass = [MTLRenderPassDescriptor renderPassDescriptor];
    MTLPixelFormat colorFormats[8];
    MTLPixelFormat depthFormat = MTLPixelFormatInvalid, stencilFormat = MTLPixelFormatInvalid;
    for (int i = 0; i < 8; i++) {
        colorFormats[i] = MTLPixelFormatInvalid;
    }
    encoder.pipelineReady = NO;
    for (int i = 0; i < colorCount; i++) {
        if (!colors[i]) {
            continue;
        }
        MTLRenderPassColorAttachmentDescriptor *att = pass.colorAttachments[i];
        att.texture = FROM_JAVA(id<MTLTexture>, colors[i]);
        colorFormats[i] = att.texture.pixelFormat;
        att.level = (NSUInteger)mip;
        att.storeAction = MTLStoreActionStore;
        if (clears && !isnan(clears[i * 4])) {
            att.loadAction = MTLLoadActionClear;
            att.clearColor = MTLClearColorMake(clears[i * 4], clears[i * 4 + 1], clears[i * 4 + 2], clears[i * 4 + 3]);
        } else {
            att.loadAction = MTLLoadActionLoad;
        }
    }
    if (depthView) {
        id<MTLTexture> depth = FROM_JAVA(id<MTLTexture>, depthView);
        BOOL clear = !isnan(clearDepth);
        if (hasDepth(depth.pixelFormat)) {
            depthFormat = depth.pixelFormat;
            pass.depthAttachment.texture = depth;
            pass.depthAttachment.level = (NSUInteger)mip;
            pass.depthAttachment.storeAction = MTLStoreActionStore;
            pass.depthAttachment.loadAction = clear ? MTLLoadActionClear : MTLLoadActionLoad;
            pass.depthAttachment.clearDepth = clear ? clearDepth : 1.0;
        }
        if (hasStencil(depth.pixelFormat)) {
            stencilFormat = depth.pixelFormat;
            pass.stencilAttachment.texture = depth;
            pass.stencilAttachment.level = (NSUInteger)mip;
            pass.stencilAttachment.storeAction = MTLStoreActionStore;
            pass.stencilAttachment.loadAction = clear ? MTLLoadActionClear : MTLLoadActionLoad;
            pass.stencilAttachment.clearStencil = 0;
        }
    }
    if (encoder.render && encoder.renderParked && canContinue(encoder.renderDesc, pass)) {
        encoder.renderParked = NO;
        [encoder.render insertDebugSignpost:label];
        mmcTraceAdd([NSString stringWithFormat:@"  + merged: %@", label]);
        return YES;   // same attachments, so the recorded formats stay valid
    }
    [encoder endEncoders];
    atomic_fetch_add(&mmcRenderEncoders, 1);
    for (int i = 0; i < 8; i++) {
        encoder->passColorFormats[i] = colorFormats[i];
    }
    encoder->passDepthFormat = depthFormat;
    encoder->passStencilFormat = stencilFormat;
    if (mmcTraceArmed) {
        NSMutableString *e = [NSMutableString stringWithFormat:@"PASS %@:", label];
        for (int i = 0; i < 8; i++) {
            id<MTLTexture> t = pass.colorAttachments[i].texture;
            if (t) {
                [e appendFormat:@" c%d=%p(%lux%lu f%lu mip%lu %@)", i, (__bridge void *)t, (unsigned long)t.width, (unsigned long)t.height,
                                (unsigned long)t.pixelFormat, (unsigned long)pass.colorAttachments[i].level,
                                pass.colorAttachments[i].loadAction == MTLLoadActionClear ? @"clear" : @"load"];
            }
        }
        id<MTLTexture> d = pass.depthAttachment.texture ?: pass.stencilAttachment.texture;
        if (d) {
            [e appendFormat:@" d=%p(%lux%lu f%lu %@)", (__bridge void *)d, (unsigned long)d.width, (unsigned long)d.height,
                            (unsigned long)d.pixelFormat, pass.depthAttachment.loadAction == MTLLoadActionClear ? @"clear" : @"load"];
        }
        mmcTraceAdd(e);
    }
    encoder.render = [[encoder cmd] renderCommandEncoderWithDescriptor:pass];
    encoder.render.label = label;
    encoder.renderDesc = pass;
    encoder.renderParked = NO;
    return encoder.render != nil;
}

JNIEXPORT jboolean JNICALL Java_dev_tz4i_metalmc_MetalNative_nativeEncoderBeginPass(JNIEnv *env, jclass cls, jlong encoderPtr, jstring label,
                                                                                   jlongArray colorViews, jfloatArray clearColors,
                                                                                   jlong depthView, jdouble clearDepth, jint areaX,
                                                                                   jint areaY, jint areaWidth, jint areaHeight) {
    @autoreleasepool {
        MMCEncoder *encoder = FROM_JAVA(MMCEncoder *, encoderPtr);
        int count = (int)(*env)->GetArrayLength(env, colorViews);
        jlong colors[8] = {0};
        jfloat clears[32];
        (*env)->GetLongArrayRegion(env, colorViews, 0, MIN(count, 8), colors);
        (*env)->GetFloatArrayRegion(env, clearColors, 0, MIN(count, 8) * 4, clears);
        NSString *name = @"pass";
        if (label) {
            const char *l = (*env)->GetStringUTFChars(env, label, NULL);
            name = [NSString stringWithUTF8String:l];
            (*env)->ReleaseStringUTFChars(env, label, l);
        }
        if (!beginPass(encoder, name, colors, MIN(count, 8), clears, depthView, clearDepth, 0)) {
            return JNI_FALSE;
        }
        // The render area is the viewport and the default scissor.
        encoder->passArea = (MTLScissorRect){(NSUInteger)areaX, (NSUInteger)areaY, (NSUInteger)areaWidth, (NSUInteger)areaHeight};
        [encoder.render setViewport:(MTLViewport){areaX, areaY, areaWidth, areaHeight, 0.0, 1.0}];
        [encoder.render setScissorRect:encoder->passArea];
        return JNI_TRUE;
    }
}

JNIEXPORT void JNICALL Java_dev_tz4i_metalmc_MetalNative_nativeEncoderEndPass(JNIEnv *env, jclass cls, jlong encoderPtr) {
    @autoreleasepool {
        MMCEncoder *encoder = FROM_JAVA(MMCEncoder *, encoderPtr);
        [encoder parkRender];
    }
}

// Whole-texture clear of a color and/or depth texture (0 = skip) at one mip level, as an empty render pass.
JNIEXPORT void JNICALL Java_dev_tz4i_metalmc_MetalNative_nativeEncoderClear(JNIEnv *env, jclass cls, jlong encoderPtr, jlong color,
                                                                           jfloat r, jfloat g, jfloat b, jfloat a, jlong depth,
                                                                           jdouble clearDepth, jint mip) {
    @autoreleasepool {
        MMCEncoder *encoder = FROM_JAVA(MMCEncoder *, encoderPtr);
        jfloat clears[4] = {r, g, b, a};
        if (beginPass(encoder, @"clear", &color, color ? 1 : 0, clears, depth, depth ? clearDepth : NAN, mip)) {
            [encoder parkRender];   // the clear happens as this encoder's load action; the next pass may continue in it
        }
    }
}

static id<MTLRenderPipelineState> clearPipelineFor(MMCBackend *backend, MTLPixelFormat color, MTLPixelFormat depth) {
    NSString *key = [NSString stringWithFormat:@"%lu,%lu", (unsigned long)color, (unsigned long)depth];
    id<MTLRenderPipelineState> state = backend.clearPipelines[key];
    if (state) {
        return state;
    }
    MTLRenderPipelineDescriptor *desc = [MTLRenderPipelineDescriptor new];
    desc.label = @"MetalMC partial clear";
    desc.vertexFunction = [backend.library newFunctionWithName:@"clear_vertex"];
    if (color != MTLPixelFormatInvalid) {
        desc.fragmentFunction = [backend.library newFunctionWithName:@"clear_fragment"];
        desc.colorAttachments[0].pixelFormat = color;
    }
    if (hasDepth(depth)) {
        desc.depthAttachmentPixelFormat = depth;
    }
    if (hasStencil(depth)) {
        desc.stencilAttachmentPixelFormat = depth;
    }
    NSError *err = nil;
    state = [backend.device newRenderPipelineStateWithDescriptor:desc error:&err];
    if (!state) {
        logOnce(key, [NSString stringWithFormat:@"partial clear pipeline (%@): %@", key, err.localizedDescription]);
        return nil;
    }
    backend.clearPipelines[key] = state;
    return state;
}

// Clears a region of a color and/or depth texture (0 = skip) at one mip level.
JNIEXPORT void JNICALL Java_dev_tz4i_metalmc_MetalNative_nativeEncoderClearRegion(JNIEnv *env, jclass cls, jlong encoderPtr, jlong color,
                                                                                 jfloat r, jfloat g, jfloat b, jfloat a, jlong depth,
                                                                                 jdouble clearDepth, jint x, jint y, jint width,
                                                                                 jint height, jint mip) {
    @autoreleasepool {
        MMCEncoder *encoder = FROM_JAVA(MMCEncoder *, encoderPtr);
        id<MTLTexture> colorTex = color ? FROM_JAVA(id<MTLTexture>, color) : nil;
        id<MTLTexture> depthTex = depth ? FROM_JAVA(id<MTLTexture>, depth) : nil;
        id<MTLRenderPipelineState> state = clearPipelineFor(encoder.backend, colorTex ? colorTex.pixelFormat : MTLPixelFormatInvalid,
                                                            depthTex ? depthTex.pixelFormat : MTLPixelFormatInvalid);
        if (!state || width <= 0 || height <= 0) {
            return;
        }
        jfloat load[4] = {NAN, 0, 0, 0};
        if (!beginPass(encoder, @"partial clear", &color, color ? 1 : 0, load, depth, NAN, mip)) {
            return;
        }
        id<MTLRenderCommandEncoder> enc = encoder.render;
        [enc setRenderPipelineState:state];
        if (depthTex) {
            [enc setDepthStencilState:encoder.backend.clearDepthState];
        }
        // The encoder may be a merged one that still has the last pipeline's raster state: with back-face culling
        // the clear triangle (counter-clockwise) was culled, so the region kept its old contents (GUI item atlas).
        [enc setCullMode:MTLCullModeNone];
        [enc setTriangleFillMode:MTLTriangleFillModeFill];
        [enc setDepthBias:0.0f slopeScale:0.0f clamp:0.0f];
        [enc setViewport:(MTLViewport){x, y, width, height, 0.0, 1.0}];
        [enc setScissorRect:(MTLScissorRect){(NSUInteger)x, (NSUInteger)y, (NSUInteger)width, (NSUInteger)height}];
        struct {
            float color[4];
            float depth;
            float pad[3];
        } params = {{r, g, b, a}, (float)clearDepth, {0, 0, 0}};
        [enc setVertexBytes:&params length:sizeof(params) atIndex:0];
        [enc setFragmentBytes:&params length:sizeof(params) atIndex:0];
        [enc drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
        [encoder parkRender];
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Fences: complete when the command buffer that was current at creation has finished on the GPU
// ---------------------------------------------------------------------------------------------------------------

@interface MMCFence : NSObject
@property(nonatomic, weak) MMCEncoder *encoder;
@property(nonatomic, strong) id<MTLCommandBuffer> commandBuffer;
@end

@implementation MMCFence
@end

JNIEXPORT jlong JNICALL Java_dev_tz4i_metalmc_MetalNative_nativeFenceCreate(JNIEnv *env, jclass cls, jlong encoderPtr) {
    @autoreleasepool {
        MMCEncoder *encoder = FROM_JAVA(MMCEncoder *, encoderPtr);
        MMCFence *fence = [MMCFence new];
        fence.encoder = encoder;
        fence.commandBuffer = [encoder cmd];
        return retainToJava(fence);
    }
}

// timeoutNanos < 0 = wait forever. Waiting with a timeout first commits the work the fence belongs to, if that
// has not happened yet (like a GL fence wait with the flush bit); a zero timeout only polls.
JNIEXPORT jboolean JNICALL Java_dev_tz4i_metalmc_MetalNative_nativeFenceWait(JNIEnv *env, jclass cls, jlong fencePtr, jlong timeoutNanos) {
    @autoreleasepool {
        MMCFence *fence = FROM_JAVA(MMCFence *, fencePtr);
        id<MTLCommandBuffer> cmd = fence.commandBuffer;
        if (cmd.status >= MTLCommandBufferStatusCompleted) {
            return JNI_TRUE;
        }
        if (timeoutNanos == 0) {
            return JNI_FALSE;
        }
        if (cmd.status < MTLCommandBufferStatusCommitted) {
            MMCEncoder *encoder = fence.encoder;
            if (encoder && encoder.commandBuffer == cmd && (!encoder.render || encoder.renderParked)) {
                [encoder flush];
            } else {
                return JNI_FALSE;   // still being recorded inside a render pass; can't commit it now
            }
        }
        if (timeoutNanos < 0) {
            [cmd waitUntilCompleted];
            return JNI_TRUE;
        }
        uint64_t deadline = clock_gettime_nsec_np(CLOCK_UPTIME_RAW) + (uint64_t)timeoutNanos;
        while (cmd.status < MTLCommandBufferStatusCompleted) {
            if (clock_gettime_nsec_np(CLOCK_UPTIME_RAW) >= deadline) {
                return JNI_FALSE;
            }
            usleep(50);
        }
        return JNI_TRUE;
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Window surface (SDL's CAMetalLayer)
// ---------------------------------------------------------------------------------------------------------------

@interface MMCSurface : NSObject
@property(nonatomic, strong) MMCBackend *backend;
@property(nonatomic, strong) CAMetalLayer *layer;
@property(nonatomic, strong) id<CAMetalDrawable> drawable;
@end

@implementation MMCSurface
@end

// Wraps the CAMetalLayer of an SDL Metal view (SDL_Metal_GetLayer). 0 on failure.
JNIEXPORT jlong JNICALL Java_dev_tz4i_metalmc_MetalNative_nativeSurfaceCreate(JNIEnv *env, jclass cls, jlong backendPtr, jlong layerPtr) {
    @autoreleasepool {
        MMCBackend *backend = FROM_JAVA(MMCBackend *, backendPtr);
        CAMetalLayer *layer = FROM_JAVA(CAMetalLayer *, layerPtr);
        if (!backend || !layer || ![layer isKindOfClass:[CAMetalLayer class]]) {
            return 0;
        }
        layer.device = backend.device;
        layer.pixelFormat = MTLPixelFormatBGRA8Unorm;
        layer.framebufferOnly = YES;
        layer.maximumDrawableCount = 3;
        MMCSurface *surface = [MMCSurface new];
        surface.backend = backend;
        surface.layer = layer;
        return retainToJava(surface);
    }
}

JNIEXPORT void JNICALL Java_dev_tz4i_metalmc_MetalNative_nativeSurfaceConfigure(JNIEnv *env, jclass cls, jlong surfacePtr,
                                                                                jint width, jint height, jboolean vsync) {
    @autoreleasepool {
        MMCSurface *surface = FROM_JAVA(MMCSurface *, surfacePtr);
        surface.layer.drawableSize = CGSizeMake(width, height);
        surface.layer.displaySyncEnabled = vsync ? YES : NO;
    }
}

// Start of a frame. The drawable itself is taken late, in nativeSurfaceBlit (Metal best practice): waiting for one
// here would stall the frame's CPU work until the GPU/compositor frees a drawable. JNI_FALSE for a zero-sized layer.
JNIEXPORT jboolean JNICALL Java_dev_tz4i_metalmc_MetalNative_nativeSurfaceAcquire(JNIEnv *env, jclass cls, jlong surfacePtr) {
    MMCSurface *surface = FROM_JAVA(MMCSurface *, surfacePtr);
    CGSize size = surface.layer.drawableSize;
    return size.width > 0 && size.height > 0 ? JNI_TRUE : JNI_FALSE;
}

// Draws `textureView` over the whole drawable, in the encoder's current command buffer (committed at submit).
JNIEXPORT void JNICALL Java_dev_tz4i_metalmc_MetalNative_nativeSurfaceBlit(JNIEnv *env, jclass cls, jlong surfacePtr, jlong encoderPtr,
                                                                          jlong texturePtr) {
    @autoreleasepool {
        MMCSurface *surface = FROM_JAVA(MMCSurface *, surfacePtr);
        MMCEncoder *encoder = FROM_JAVA(MMCEncoder *, encoderPtr);
        [encoder endEncoders];
        surface.drawable = [surface.layer nextDrawable];   // late acquire; may wait for the GPU/compositor
        if (!surface.drawable) {
            return;
        }
        MTLRenderPassDescriptor *pass = [MTLRenderPassDescriptor renderPassDescriptor];
        pass.colorAttachments[0].texture = surface.drawable.texture;
        pass.colorAttachments[0].loadAction = MTLLoadActionDontCare;
        pass.colorAttachments[0].storeAction = MTLStoreActionStore;
        id<MTLRenderCommandEncoder> enc = [[encoder cmd] renderCommandEncoderWithDescriptor:pass];
        enc.label = @"MetalMC present blit";
        [enc setRenderPipelineState:surface.backend.presentPipeline];
        [enc setFragmentTexture:FROM_JAVA(id<MTLTexture>, texturePtr) atIndex:0];
        [enc setFragmentSamplerState:surface.backend.presentSampler atIndex:0];
        [enc drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
        [enc endEncoding];
        [[encoder cmd] presentDrawable:surface.drawable];   // presented when the frame's command buffer completes
    }
}

// After submit: the present was already scheduled on the frame's command buffer; just let go of the drawable.
JNIEXPORT void JNICALL Java_dev_tz4i_metalmc_MetalNative_nativeSurfacePresent(JNIEnv *env, jclass cls, jlong surfacePtr) {
    MMCSurface *surface = FROM_JAVA(MMCSurface *, surfacePtr);
    surface.drawable = nil;
}

// ---------------------------------------------------------------------------------------------------------------
// Pipelines (26.3): MSL from SPIRV-Cross, compiled here; a pipeline state per attachment-format combination
// ---------------------------------------------------------------------------------------------------------------

// Buffer slots, matching MslTranslator.
#define MMC_PUSH_CONSTANTS_INDEX 14
#define MMC_VERTEX_BUFFER_BASE 16

static MTLVertexFormat vertexFormatFor(NSString *name) {
    static NSDictionary<NSString *, NSNumber *> *formats;
    if (!formats) {
        formats = @{
            @"R8_UNORM" : @(MTLVertexFormatUCharNormalized), @"R8_SNORM" : @(MTLVertexFormatCharNormalized),
            @"RG8_UNORM" : @(MTLVertexFormatUChar2Normalized), @"RG8_SNORM" : @(MTLVertexFormatChar2Normalized),
            @"RGB8_UNORM" : @(MTLVertexFormatUChar3Normalized), @"RGB8_SNORM" : @(MTLVertexFormatChar3Normalized),
            @"RGBA8_UNORM" : @(MTLVertexFormatUChar4Normalized), @"RGBA8_SNORM" : @(MTLVertexFormatChar4Normalized),
            @"R16_UNORM" : @(MTLVertexFormatUShortNormalized), @"R16_SNORM" : @(MTLVertexFormatShortNormalized),
            @"RG16_UNORM" : @(MTLVertexFormatUShort2Normalized), @"RG16_SNORM" : @(MTLVertexFormatShort2Normalized),
            @"RGB16_UNORM" : @(MTLVertexFormatUShort3Normalized), @"RGB16_SNORM" : @(MTLVertexFormatShort3Normalized),
            @"RGBA16_UNORM" : @(MTLVertexFormatUShort4Normalized), @"RGBA16_SNORM" : @(MTLVertexFormatShort4Normalized),
            @"R8_UINT" : @(MTLVertexFormatUChar), @"R8_SINT" : @(MTLVertexFormatChar),
            @"RG8_UINT" : @(MTLVertexFormatUChar2), @"RG8_SINT" : @(MTLVertexFormatChar2),
            @"RGB8_UINT" : @(MTLVertexFormatUChar3), @"RGB8_SINT" : @(MTLVertexFormatChar3),
            @"RGBA8_UINT" : @(MTLVertexFormatUChar4), @"RGBA8_SINT" : @(MTLVertexFormatChar4),
            @"R16_UINT" : @(MTLVertexFormatUShort), @"R16_SINT" : @(MTLVertexFormatShort),
            @"RG16_UINT" : @(MTLVertexFormatUShort2), @"RG16_SINT" : @(MTLVertexFormatShort2),
            @"RGB16_UINT" : @(MTLVertexFormatUShort3), @"RGB16_SINT" : @(MTLVertexFormatShort3),
            @"RGBA16_UINT" : @(MTLVertexFormatUShort4), @"RGBA16_SINT" : @(MTLVertexFormatShort4),
            @"R32_UINT" : @(MTLVertexFormatUInt), @"R32_SINT" : @(MTLVertexFormatInt),
            @"RG32_UINT" : @(MTLVertexFormatUInt2), @"RG32_SINT" : @(MTLVertexFormatInt2),
            @"RGB32_UINT" : @(MTLVertexFormatUInt3), @"RGB32_SINT" : @(MTLVertexFormatInt3),
            @"RGBA32_UINT" : @(MTLVertexFormatUInt4), @"RGBA32_SINT" : @(MTLVertexFormatInt4),
            @"R16_FLOAT" : @(MTLVertexFormatHalf), @"RG16_FLOAT" : @(MTLVertexFormatHalf2),
            @"RGB16_FLOAT" : @(MTLVertexFormatHalf3), @"RGBA16_FLOAT" : @(MTLVertexFormatHalf4),
            @"R32_FLOAT" : @(MTLVertexFormatFloat), @"RG32_FLOAT" : @(MTLVertexFormatFloat2),
            @"RGB32_FLOAT" : @(MTLVertexFormatFloat3), @"RGBA32_FLOAT" : @(MTLVertexFormatFloat4),
            @"RGB10A2_UNORM" : @(MTLVertexFormatUInt1010102Normalized),
            @"RG11B10_FLOAT" : @(MTLVertexFormatFloatRG11B10),
        };
    }
    NSNumber *format = formats[name];
    return format ? (MTLVertexFormat)format.unsignedIntegerValue : MTLVertexFormatInvalid;
}

// BlendFactor ordinal -> Metal.
static MTLBlendFactor blendFactorFor(int factor) {
    static const MTLBlendFactor table[] = {
        MTLBlendFactorBlendAlpha,              // CONSTANT_ALPHA
        MTLBlendFactorBlendColor,              // CONSTANT_COLOR
        MTLBlendFactorDestinationAlpha,        // DST_ALPHA
        MTLBlendFactorDestinationColor,        // DST_COLOR
        MTLBlendFactorOne,                     // ONE
        MTLBlendFactorOneMinusBlendAlpha,      // ONE_MINUS_CONSTANT_ALPHA
        MTLBlendFactorOneMinusBlendColor,      // ONE_MINUS_CONSTANT_COLOR
        MTLBlendFactorOneMinusDestinationAlpha,// ONE_MINUS_DST_ALPHA
        MTLBlendFactorOneMinusDestinationColor,// ONE_MINUS_DST_COLOR
        MTLBlendFactorOneMinusSourceAlpha,     // ONE_MINUS_SRC_ALPHA
        MTLBlendFactorOneMinusSourceColor,     // ONE_MINUS_SRC_COLOR
        MTLBlendFactorSourceAlpha,             // SRC_ALPHA
        MTLBlendFactorSourceAlphaSaturated,    // SRC_ALPHA_SATURATE
        MTLBlendFactorSourceColor,             // SRC_COLOR
        MTLBlendFactorZero,                    // ZERO
    };
    return factor >= 0 && factor < 15 ? table[factor] : MTLBlendFactorOne;
}

// BlendOp ordinal -> Metal.
static MTLBlendOperation blendOpFor(int op) {
    static const MTLBlendOperation table[] = {MTLBlendOperationAdd, MTLBlendOperationSubtract, MTLBlendOperationReverseSubtract,
                                              MTLBlendOperationMin, MTLBlendOperationMax};
    return op >= 0 && op < 5 ? table[op] : MTLBlendOperationAdd;
}

// CompareOp ordinal -> Metal.
static MTLCompareFunction compareFor(int op) {
    static const MTLCompareFunction table[] = {MTLCompareFunctionAlways, MTLCompareFunctionLess, MTLCompareFunctionLessEqual,
                                               MTLCompareFunctionEqual, MTLCompareFunctionNotEqual, MTLCompareFunctionGreaterEqual,
                                               MTLCompareFunctionGreater, MTLCompareFunctionNever};
    return op >= 0 && op < 8 ? table[op] : MTLCompareFunctionAlways;
}

// PrimitiveTopology ordinal -> Metal. QUADS and LINES arrive as indexed triangles (6 indices per 4 vertices).
static MTLPrimitiveType primitiveFor(int topology) {
    switch (topology) {
        case 1: return MTLPrimitiveTypeLine;          // DEBUG_LINES
        case 2: return MTLPrimitiveTypeLineStrip;     // DEBUG_LINE_STRIP
        case 3: return MTLPrimitiveTypePoint;         // POINTS
        case 5: return MTLPrimitiveTypeTriangleStrip; // TRIANGLE_STRIP
        default: return MTLPrimitiveTypeTriangle;     // LINES, TRIANGLES, QUADS; TRIANGLE_FAN via fan indices
    }
}

@interface MMCPipeline : NSObject
@property(nonatomic, strong) MTLRenderPipelineDescriptor *descriptor;   // color formats from the create info
@property(nonatomic, strong) NSMutableDictionary<NSString *, id<MTLRenderPipelineState>> *variants;
@property(nonatomic, strong) id<MTLDepthStencilState> depthState;        // nil: no depth test, no depth write
@property(nonatomic) MTLPrimitiveType primitive;
@property(nonatomic) BOOL fan;
@property(nonatomic) MTLCullMode cull;
@property(nonatomic) MTLTriangleFillMode fill;
@property(nonatomic) float biasScale;
@property(nonatomic) float biasConstant;
@property(nonatomic, copy) NSString *label;
@property(nonatomic) BOOL reportedFailure;
@end

@implementation MMCPipeline
@end

static NSString *stringFrom(JNIEnv *env, jstring s) {
    if (!s) {
        return nil;
    }
    const char *chars = (*env)->GetStringUTFChars(env, s, NULL);
    NSString *result = [NSString stringWithUTF8String:chars];
    (*env)->ReleaseStringUTFChars(env, s, chars);
    return result;
}

static id<MTLFunction> compileFunction(id<MTLDevice> device, NSString *source, NSString *entry, NSString **failure) {
    NSError *err = nil;
    MTLCompileOptions *options = [MTLCompileOptions new];
    options.languageVersion = MTLLanguageVersion3_0;
    id<MTLLibrary> library = [device newLibraryWithSource:source options:options error:&err];
    if (!library) {
        *failure = err.localizedDescription ?: @"unknown MSL compile error";
        return nil;
    }
    id<MTLFunction> function = [library newFunctionWithName:entry];
    if (!function) {
        *failure = [NSString stringWithFormat:@"entry point %@ not found", entry];
    }
    return function;
}

// attribs: (location, bufferSlot, offset) per attribute with attribFormats[i]; buffers: (slot, stride, stepRate);
// colorFormats[i] null = unused target; blend: 8 ints per target (enabled, srcRGB, dstRGB, opRGB, srcA, dstA, opA,
// writeMask); depthCompare -1 = no depth state. Returns 0 and error[0] on failure.
JNIEXPORT jlong JNICALL Java_dev_tz4i_metalmc_MetalNative_nativePipelineCreate(
        JNIEnv *env, jclass cls, jlong backendPtr, jstring label, jstring vertexSource, jstring vertexEntry, jstring fragmentSource,
        jstring fragmentEntry, jintArray attribs, jobjectArray attribFormats, jintArray buffers, jobjectArray colorFormats,
        jintArray blend, jint depthCompare, jboolean depthWrite, jfloat biasScale, jfloat biasConstant, jboolean cull,
        jboolean wireframe, jint topology, jobjectArray error) {
    @autoreleasepool {
        MMCBackend *backend = FROM_JAVA(MMCBackend *, backendPtr);
        NSString *name = stringFrom(env, label);
        NSString *failure = nil;
        id<MTLFunction> vertex = compileFunction(backend.device, stringFrom(env, vertexSource), stringFrom(env, vertexEntry), &failure);
        id<MTLFunction> fragment = nil;
        if (vertex && fragmentSource) {
            fragment = compileFunction(backend.device, stringFrom(env, fragmentSource), stringFrom(env, fragmentEntry), &failure);
            if (!fragment) {
                failure = [@"fragment shader: " stringByAppendingString:failure];
            }
        } else if (!vertex) {
            failure = [@"vertex shader: " stringByAppendingString:failure];
        }
        if (failure) {
            (*env)->SetObjectArrayElement(env, error, 0, (*env)->NewStringUTF(env, failure.UTF8String));
            return 0;
        }

        MTLRenderPipelineDescriptor *desc = [MTLRenderPipelineDescriptor new];
        desc.label = name;
        desc.vertexFunction = vertex;
        desc.fragmentFunction = fragment;

        MTLVertexDescriptor *vd = [MTLVertexDescriptor vertexDescriptor];
        jsize attribCount = (*env)->GetArrayLength(env, attribFormats);
        jint *a = (*env)->GetIntArrayElements(env, attribs, NULL);
        for (jsize i = 0; i < attribCount; i++) {
            NSString *fmt = stringFrom(env, (jstring)(*env)->GetObjectArrayElement(env, attribFormats, i));
            MTLVertexAttributeDescriptor *attr = vd.attributes[(NSUInteger)a[i * 3]];
            attr.format = vertexFormatFor(fmt);
            attr.bufferIndex = (NSUInteger)(MMC_VERTEX_BUFFER_BASE + a[i * 3 + 1]);
            attr.offset = (NSUInteger)a[i * 3 + 2];
            if (attr.format == MTLVertexFormatInvalid) {
                logOnce(fmt, [NSString stringWithFormat:@"vertex format %@ is not supported", fmt]);
            }
        }
        (*env)->ReleaseIntArrayElements(env, attribs, a, JNI_ABORT);
        jsize bufferCount = (*env)->GetArrayLength(env, buffers) / 3;
        jint *b = (*env)->GetIntArrayElements(env, buffers, NULL);
        for (jsize i = 0; i < bufferCount; i++) {
            MTLVertexBufferLayoutDescriptor *layout = vd.layouts[(NSUInteger)(MMC_VERTEX_BUFFER_BASE + b[i * 3])];
            layout.stride = (NSUInteger)b[i * 3 + 1];
            if (b[i * 3 + 2] > 0) {
                layout.stepFunction = MTLVertexStepFunctionPerInstance;
                layout.stepRate = (NSUInteger)b[i * 3 + 2];
            } else {
                layout.stepFunction = MTLVertexStepFunctionPerVertex;
            }
        }
        (*env)->ReleaseIntArrayElements(env, buffers, b, JNI_ABORT);
        if (attribCount > 0) {
            desc.vertexDescriptor = vd;
        }

        jsize targets = MIN((*env)->GetArrayLength(env, colorFormats), 8);
        jint *bl = (*env)->GetIntArrayElements(env, blend, NULL);
        for (jsize i = 0; i < targets; i++) {
            NSString *fmt = stringFrom(env, (jstring)(*env)->GetObjectArrayElement(env, colorFormats, i));
            if (!fmt) {
                continue;
            }
            MTLRenderPipelineColorAttachmentDescriptor *att = desc.colorAttachments[(NSUInteger)i];
            att.pixelFormat = storageFormatFor(fmt);
            BOOL paddedRgb = pixelFormatFor(fmt) == MTLPixelFormatInvalid;   // stored as RGBA: keep its alpha at 1
            const jint *t = bl + i * 8;
            att.blendingEnabled = t[0] != 0;
            att.sourceRGBBlendFactor = blendFactorFor(t[1]);
            att.destinationRGBBlendFactor = blendFactorFor(t[2]);
            att.rgbBlendOperation = blendOpFor(t[3]);
            att.sourceAlphaBlendFactor = blendFactorFor(t[4]);
            att.destinationAlphaBlendFactor = blendFactorFor(t[5]);
            att.alphaBlendOperation = blendOpFor(t[6]);
            MTLColorWriteMask mask = MTLColorWriteMaskNone;
            if (t[7] & 1) mask |= MTLColorWriteMaskRed;
            if (t[7] & 2) mask |= MTLColorWriteMaskGreen;
            if (t[7] & 4) mask |= MTLColorWriteMaskBlue;
            if ((t[7] & 8) && !paddedRgb) mask |= MTLColorWriteMaskAlpha;
            att.writeMask = mask;
        }
        (*env)->ReleaseIntArrayElements(env, blend, bl, JNI_ABORT);

        MMCPipeline *pipeline = [MMCPipeline new];
        pipeline.label = name;
        pipeline.descriptor = desc;
        pipeline.variants = [NSMutableDictionary dictionary];
        if (depthCompare >= 0) {
            MTLDepthStencilDescriptor *dsd = [MTLDepthStencilDescriptor new];
            dsd.depthCompareFunction = compareFor(depthCompare);
            dsd.depthWriteEnabled = depthWrite ? YES : NO;
            pipeline.depthState = [backend.device newDepthStencilStateWithDescriptor:dsd];
        }
        pipeline.primitive = primitiveFor(topology);
        pipeline.fan = topology == 6;   // PrimitiveTopology.TRIANGLE_FAN
        pipeline.cull = cull ? MTLCullModeBack : MTLCullModeNone;
        pipeline.fill = wireframe ? MTLTriangleFillModeLines : MTLTriangleFillModeFill;
        pipeline.biasScale = biasScale;
        pipeline.biasConstant = biasConstant;
        return retainToJava(pipeline);
    }
}

// The pipeline state for the open pass's attachment formats (built on first use).
static id<MTLRenderPipelineState> variantFor(MMCEncoder *encoder, MMCPipeline *pipeline) {
    NSMutableString *key = [NSMutableString string];
    for (int i = 0; i < 8; i++) {
        [key appendFormat:@"%lu,", (unsigned long)encoder->passColorFormats[i]];
    }
    [key appendFormat:@"%lu,%lu", (unsigned long)encoder->passDepthFormat, (unsigned long)encoder->passStencilFormat];
    id<MTLRenderPipelineState> state = pipeline.variants[key];
    if (state) {
        return state;
    }
    MTLRenderPipelineDescriptor *desc = [pipeline.descriptor copy];
    for (int i = 0; i < 8; i++) {
        MTLPixelFormat passFormat = encoder->passColorFormats[i];
        if (passFormat == MTLPixelFormatInvalid) {
            desc.colorAttachments[(NSUInteger)i].pixelFormat = MTLPixelFormatInvalid;
        } else {
            desc.colorAttachments[(NSUInteger)i].pixelFormat = passFormat;   // the real target wins
        }
    }
    desc.depthAttachmentPixelFormat = encoder->passDepthFormat;
    desc.stencilAttachmentPixelFormat = encoder->passStencilFormat;
    NSError *err = nil;
    state = [encoder.backend.device newRenderPipelineStateWithDescriptor:desc error:&err];
    if (!state) {
        if (!pipeline.reportedFailure) {
            pipeline.reportedFailure = YES;
            NSLog(@"[MetalMC] pipeline %@: %@", pipeline.label, err.localizedDescription);
        }
        return nil;
    }
    pipeline.variants[key] = state;
    return state;
}

JNIEXPORT jboolean JNICALL Java_dev_tz4i_metalmc_MetalNative_nativePassSetPipeline(JNIEnv *env, jclass cls, jlong encoderPtr,
                                                                                  jlong pipelinePtr) {
    @autoreleasepool {
        MMCEncoder *encoder = FROM_JAVA(MMCEncoder *, encoderPtr);
        MMCPipeline *pipeline = FROM_JAVA(MMCPipeline *, pipelinePtr);
        id<MTLRenderCommandEncoder> enc = encoder.render;
        id<MTLRenderPipelineState> state = enc ? variantFor(encoder, pipeline) : nil;
        encoder.pipelineReady = state != nil;
        if (!state) {
            return JNI_FALSE;
        }
        [enc setRenderPipelineState:state];
        if (encoder->passDepthFormat != MTLPixelFormatInvalid && pipeline.depthState) {
            [enc setDepthStencilState:pipeline.depthState];
        } else {
            [enc setDepthStencilState:encoder.backend.noDepthState];   // no depth test, no write
        }
        [enc setCullMode:pipeline.cull];
        [enc setFrontFacingWinding:MTLWindingClockwise];   // like renderpearl's Vulkan backend
        [enc setTriangleFillMode:pipeline.fill];
        [enc setDepthBias:pipeline.biasConstant slopeScale:pipeline.biasScale clamp:0.0f];
        encoder->primitive = pipeline.primitive;
        encoder->fan = pipeline.fan;
        return JNI_TRUE;
    }
}

// Uniform buffer (or any buffer) at slot `index` for both stages.
JNIEXPORT void JNICALL Java_dev_tz4i_metalmc_MetalNative_nativePassSetBuffer(JNIEnv *env, jclass cls, jlong encoderPtr, jint index,
                                                                            jlong bufferPtr, jlong offset) {
    MMCEncoder *encoder = FROM_JAVA(MMCEncoder *, encoderPtr);
    id<MTLBuffer> buffer = FROM_JAVA(id<MTLBuffer>, bufferPtr);
    [encoder.render setVertexBuffer:buffer offset:(NSUInteger)offset atIndex:(NSUInteger)index];
    [encoder.render setFragmentBuffer:buffer offset:(NSUInteger)offset atIndex:(NSUInteger)index];
}

// Texture and its sampler; their slots come from separate counters (MslTranslator.Slots).
JNIEXPORT void JNICALL Java_dev_tz4i_metalmc_MetalNative_nativePassSetTexture(JNIEnv *env, jclass cls, jlong encoderPtr, jint textureIndex,
                                                                             jint samplerIndex, jlong texturePtr, jlong samplerPtr) {
    MMCEncoder *encoder = FROM_JAVA(MMCEncoder *, encoderPtr);
    id<MTLTexture> texture = FROM_JAVA(id<MTLTexture>, texturePtr);
    id<MTLSamplerState> sampler = FROM_JAVA(id<MTLSamplerState>, samplerPtr);
    [encoder.render setVertexTexture:texture atIndex:(NSUInteger)textureIndex];
    [encoder.render setFragmentTexture:texture atIndex:(NSUInteger)textureIndex];
    [encoder.render setVertexSamplerState:sampler atIndex:(NSUInteger)samplerIndex];
    [encoder.render setFragmentSamplerState:sampler atIndex:(NSUInteger)samplerIndex];
}

// Pipelines with more than 16 samplers (MslTranslator.Slots.samplerTable): the texture is bound directly, the
// sampler goes into a table of gpuResourceIDs at buffer MMC_SAMPLER_TABLE_INDEX, which the shader indexes. The whole
// table is sent again each time (setBytes copies it); the frontend rebinds every uniform after setPipeline.
JNIEXPORT void JNICALL Java_dev_tz4i_metalmc_MetalNative_nativePassSetTableTexture(JNIEnv *env, jclass cls, jlong encoderPtr,
                                                                                  jint textureIndex, jint tableIndex, jint tableSize,
                                                                                  jlong texturePtr, jlong samplerPtr) {
    MMCEncoder *encoder = FROM_JAVA(MMCEncoder *, encoderPtr);
    if (tableIndex < 0 || tableIndex >= tableSize || tableSize > MMC_MAX_TABLE_SAMPLERS) {
        return;
    }
    id<MTLTexture> texture = FROM_JAVA(id<MTLTexture>, texturePtr);
    id<MTLSamplerState> sampler = FROM_JAVA(id<MTLSamplerState>, samplerPtr);
    [encoder.render setVertexTexture:texture atIndex:(NSUInteger)textureIndex];
    [encoder.render setFragmentTexture:texture atIndex:(NSUInteger)textureIndex];
    encoder->samplerTable[tableIndex] = sampler.gpuResourceID._impl;
    NSUInteger length = (NSUInteger)tableSize * sizeof(uint64_t);
    [encoder.render setVertexBytes:encoder->samplerTable length:length atIndex:MMC_SAMPLER_TABLE_INDEX];
    [encoder.render setFragmentBytes:encoder->samplerTable length:length atIndex:MMC_SAMPLER_TABLE_INDEX];
}

// Texel buffer (e.g. the clouds' CloudFaces): a texture over the buffer's bytes. Made per bind; cheap, and Metal
// keeps it alive as long as the command buffer uses it.
JNIEXPORT jboolean JNICALL Java_dev_tz4i_metalmc_MetalNative_nativePassSetTexelBuffer(JNIEnv *env, jclass cls, jlong encoderPtr, jint index,
                                                                                     jlong bufferPtr, jlong offset, jlong length,
                                                                                     jstring formatName, jint blockSize) {
    @autoreleasepool {
        MMCEncoder *encoder = FROM_JAVA(MMCEncoder *, encoderPtr);
        id<MTLBuffer> buffer = FROM_JAVA(id<MTLBuffer>, bufferPtr);
        MTLPixelFormat format = pixelFormatFor(stringFrom(env, formatName));
        if (format == MTLPixelFormatInvalid || blockSize <= 0) {
            return JNI_FALSE;
        }
        NSUInteger alignment = [encoder.backend.device minimumTextureBufferAlignmentForPixelFormat:format];
        if (alignment > 0 && (NSUInteger)offset % alignment != 0) {
            return JNI_FALSE;
        }
        NSUInteger width = (NSUInteger)(length / blockSize);
        if (width == 0) {
            return JNI_FALSE;
        }
        MTLTextureDescriptor *desc = [MTLTextureDescriptor textureBufferDescriptorWithPixelFormat:format
                                                                                            width:width
                                                                                  resourceOptions:buffer.resourceOptions
                                                                                            usage:MTLTextureUsageShaderRead];
        id<MTLTexture> texture = [buffer newTextureWithDescriptor:desc offset:(NSUInteger)offset bytesPerRow:width * (NSUInteger)blockSize];
        if (!texture) {
            return JNI_FALSE;
        }
        [encoder.render setVertexTexture:texture atIndex:(NSUInteger)index];
        [encoder.render setFragmentTexture:texture atIndex:(NSUInteger)index];
        return JNI_TRUE;
    }
}

JNIEXPORT void JNICALL Java_dev_tz4i_metalmc_MetalNative_nativePassSetPushConstants(JNIEnv *env, jclass cls, jlong encoderPtr,
                                                                                   jlong address, jint length) {
    MMCEncoder *encoder = FROM_JAVA(MMCEncoder *, encoderPtr);
    const void *bytes = (const void *)(intptr_t)address;
    [encoder.render setVertexBytes:bytes length:(NSUInteger)length atIndex:MMC_PUSH_CONSTANTS_INDEX];
    [encoder.render setFragmentBytes:bytes length:(NSUInteger)length atIndex:MMC_PUSH_CONSTANTS_INDEX];
}

JNIEXPORT void JNICALL Java_dev_tz4i_metalmc_MetalNative_nativePassSetVertexBuffer(JNIEnv *env, jclass cls, jlong encoderPtr, jint slot,
                                                                                  jlong bufferPtr, jlong offset) {
    MMCEncoder *encoder = FROM_JAVA(MMCEncoder *, encoderPtr);
    [encoder.render setVertexBuffer:FROM_JAVA(id<MTLBuffer>, bufferPtr) offset:(NSUInteger)offset
                            atIndex:(NSUInteger)(MMC_VERTEX_BUFFER_BASE + slot)];
}

JNIEXPORT void JNICALL Java_dev_tz4i_metalmc_MetalNative_nativePassSetIndexBuffer(JNIEnv *env, jclass cls, jlong encoderPtr,
                                                                                 jlong bufferPtr, jint indexBytes) {
    MMCEncoder *encoder = FROM_JAVA(MMCEncoder *, encoderPtr);
    encoder.indexBuffer = FROM_JAVA(id<MTLBuffer>, bufferPtr);
    encoder->indexType = indexBytes == 2 ? MTLIndexTypeUInt16 : MTLIndexTypeUInt32;
    encoder->indexSize = (NSUInteger)indexBytes;
}

// Scissor in render target pixels, clipped to the pass's render area; disabled = the whole render area.
JNIEXPORT void JNICALL Java_dev_tz4i_metalmc_MetalNative_nativePassScissor(JNIEnv *env, jclass cls, jlong encoderPtr, jboolean enabled,
                                                                          jint x, jint y, jint width, jint height) {
    MMCEncoder *encoder = FROM_JAVA(MMCEncoder *, encoderPtr);
    MTLScissorRect area = encoder->passArea;
    if (!enabled) {
        [encoder.render setScissorRect:area];
        return;
    }
    NSInteger x0 = MAX((NSInteger)x, (NSInteger)area.x), y0 = MAX((NSInteger)y, (NSInteger)area.y);
    NSInteger x1 = MIN((NSInteger)x + width, (NSInteger)(area.x + area.width));
    NSInteger y1 = MIN((NSInteger)y + height, (NSInteger)(area.y + area.height));
    MTLScissorRect rect = {(NSUInteger)x0, (NSUInteger)y0, (NSUInteger)MAX(0, x1 - x0), (NSUInteger)MAX(0, y1 - y0)};
    [encoder.render setScissorRect:rect];
}

JNIEXPORT void JNICALL Java_dev_tz4i_metalmc_MetalNative_nativePassDrawIndexed(JNIEnv *env, jclass cls, jlong encoderPtr, jint indexCount,
                                                                              jint instanceCount, jlong firstIndexByteOffset,
                                                                              jint baseVertex, jint firstInstance) {
    MMCEncoder *encoder = FROM_JAVA(MMCEncoder *, encoderPtr);
    if (!encoder.pipelineReady || !encoder.indexBuffer || indexCount <= 0) {
        return;
    }
    if (encoder->fan) {
        logOnce(@"indexed-fan", @"indexed TRIANGLE_FAN draws are not supported yet (skipped)");
        return;
    }
    [encoder.render drawIndexedPrimitives:encoder->primitive
                               indexCount:(NSUInteger)indexCount
                                indexType:encoder->indexType
                              indexBuffer:encoder.indexBuffer
                        indexBufferOffset:(NSUInteger)firstIndexByteOffset
                            instanceCount:(NSUInteger)MAX(instanceCount, 1)
                               baseVertex:baseVertex
                             baseInstance:(NSUInteger)firstInstance];
}

// One non-indexed draw (TRIANGLE_FAN through the shared fan index buffer).
static void drawNonIndexed(MMCEncoder *encoder, jint vertexCount, jint instanceCount, jint firstVertex, jint firstInstance) {
    if (!encoder.pipelineReady || vertexCount <= 0) {
        return;
    }
    if (encoder->fan) {
        if (vertexCount < 3) {
            return;
        }
        NSUInteger triangles = (NSUInteger)vertexCount - 2;
        MMCBackend *backend = encoder.backend;
        if (!backend.fanIndices || backend.fanIndices.length < triangles * 3 * sizeof(uint32_t)) {
            NSUInteger capacity = MAX(triangles, (NSUInteger)1024);
            id<MTLBuffer> buffer = [backend.device newBufferWithLength:capacity * 3 * sizeof(uint32_t) options:MTLResourceStorageModeShared];
            uint32_t *idx = (uint32_t *)buffer.contents;
            for (NSUInteger t = 0; t < capacity; t++) {
                idx[t * 3] = 0;
                idx[t * 3 + 1] = (uint32_t)(t + 1);
                idx[t * 3 + 2] = (uint32_t)(t + 2);
            }
            backend.fanIndices = buffer;   // the old buffer stays alive while command buffers reference it
        }
        [encoder.render drawIndexedPrimitives:MTLPrimitiveTypeTriangle
                                   indexCount:triangles * 3
                                    indexType:MTLIndexTypeUInt32
                                  indexBuffer:backend.fanIndices
                            indexBufferOffset:0
                                instanceCount:(NSUInteger)MAX(instanceCount, 1)
                                   baseVertex:firstVertex
                                 baseInstance:(NSUInteger)firstInstance];
        return;
    }
    [encoder.render drawPrimitives:encoder->primitive
                       vertexStart:(NSUInteger)firstVertex
                       vertexCount:(NSUInteger)vertexCount
                     instanceCount:(NSUInteger)MAX(instanceCount, 1)
                      baseInstance:(NSUInteger)firstInstance];
}


JNIEXPORT void JNICALL Java_dev_tz4i_metalmc_MetalNative_nativePassDraw(JNIEnv *env, jclass cls, jlong encoderPtr, jint vertexCount,
                                                                       jint instanceCount, jint firstVertex, jint firstInstance) {
    drawNonIndexed(FROM_JAVA(MMCEncoder *, encoderPtr), vertexCount, instanceCount, firstVertex, firstInstance);
}

// GL-style multi-draw in one JNI call: drawCount entries read straight from Java's direct buffers.
// firstIndexByteOffsets: pointer-sized (8-byte) byte offsets into the index buffer; indexCounts, baseVertices: int32.
JNIEXPORT void JNICALL Java_dev_tz4i_metalmc_MetalNative_nativePassMultiDrawIndexed(JNIEnv *env, jclass cls, jlong encoderPtr,
                                                                                   jlong firstIndexByteOffsets, jlong indexCounts,
                                                                                   jlong baseVertices, jint drawCount) {
    MMCEncoder *encoder = FROM_JAVA(MMCEncoder *, encoderPtr);
    if (!encoder.pipelineReady || !encoder.indexBuffer || drawCount <= 0) {
        return;
    }
    if (encoder->fan) {
        logOnce(@"indexed-fan", @"indexed TRIANGLE_FAN draws are not supported yet (skipped)");
        return;
    }
    id<MTLRenderCommandEncoder> render = encoder.render;
    id<MTLBuffer> indexBuffer = encoder.indexBuffer;
    MTLPrimitiveType primitive = encoder->primitive;
    MTLIndexType indexType = encoder->indexType;
    const int64_t *offsets = (const int64_t *)(intptr_t)firstIndexByteOffsets;
    const int32_t *counts = (const int32_t *)(intptr_t)indexCounts;
    const int32_t *bases = (const int32_t *)(intptr_t)baseVertices;
    for (jint i = 0; i < drawCount; i++) {
        if (counts[i] <= 0) {
            continue;
        }
        [render drawIndexedPrimitives:primitive
                           indexCount:(NSUInteger)counts[i]
                            indexType:indexType
                          indexBuffer:indexBuffer
                    indexBufferOffset:(NSUInteger)offsets[i]
                        instanceCount:1
                           baseVertex:bases[i]
                         baseInstance:0];
    }
}

// Non-indexed multi-draw in one JNI call (int32 first vertices and vertex counts).
JNIEXPORT void JNICALL Java_dev_tz4i_metalmc_MetalNative_nativePassMultiDraw(JNIEnv *env, jclass cls, jlong encoderPtr, jlong firstVertices,
                                                                            jlong vertexCounts, jint drawCount) {
    MMCEncoder *encoder = FROM_JAVA(MMCEncoder *, encoderPtr);
    const int32_t *firsts = (const int32_t *)(intptr_t)firstVertices;
    const int32_t *counts = (const int32_t *)(intptr_t)vertexCounts;
    for (jint i = 0; i < drawCount; i++) {
        drawNonIndexed(encoder, counts[i], 1, firsts[i], 0);
    }
}

// drawCount indirect draws, 20-byte records (Metal's argument layout equals renderpearl's).
JNIEXPORT void JNICALL Java_dev_tz4i_metalmc_MetalNative_nativePassDrawIndirect(JNIEnv *env, jclass cls, jlong encoderPtr, jboolean indexed,
                                                                               jlong bufferPtr, jlong offset, jint drawCount) {
    MMCEncoder *encoder = FROM_JAVA(MMCEncoder *, encoderPtr);
    if (!encoder.pipelineReady) {
        return;
    }
    id<MTLBuffer> buffer = FROM_JAVA(id<MTLBuffer>, bufferPtr);
    for (jint i = 0; i < drawCount; i++) {
        if (indexed) {
            if (!encoder.indexBuffer) {
                return;
            }
            [encoder.render drawIndexedPrimitives:encoder->primitive indexType:encoder->indexType indexBuffer:encoder.indexBuffer
                                indexBufferOffset:0 indirectBuffer:buffer indirectBufferOffset:(NSUInteger)(offset + i * 20)];
        } else {
            [encoder.render drawPrimitives:encoder->primitive indirectBuffer:buffer indirectBufferOffset:(NSUInteger)(offset + i * 16)];
        }
    }
}
