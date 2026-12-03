// MetalMC native bridge: the shared Metal/OpenGL frame (IOSurface) and the terrain draw.
// Copyright 2026 Tz4i. Licensed under the Apache License, Version 2.0.
//
// Per frame, two IOSurfaces are shared between Metal and OpenGL, each attached to a GL_TEXTURE_RECTANGLE
// (the only target macOS allows for IOSurfaces in GL):
//   color: BGRA8, the terrain image (premultiplied; alpha 0 where there is no terrain)
//   depth: R32Float, the terrain depth (1.0 where there is no terrain). Because the projection is
//          remapped with z' = 0.5z + 0.5w, these values equal OpenGL window depth, so the GL composite
//          pass writes them straight into Minecraft's depth buffer.
//
// Orientation: Metal writes row 0 at the TOP of the image; GL treats row 0 as the BOTTOM.
// The GL composite shader flips Y when sampling.
//
// Double buffering: there are two MMCTargets (color + depth IOSurfaces + lightmap). Frame N draws into
// target N % 2, so Metal never overwrites the images OpenGL may still be reading from the previous frame.
//
// Sync modes (chosen per frame by the Java side):
//   0 = waitUntilCompleted: safe; the CPU waits for the whole GPU draw before OpenGL samples the images.
//   1 = waitUntilScheduled: the CPU only waits until the GPU has accepted the work, relying on the
//       driver to order IOSurface accesses between Metal and OpenGL. Faster; being tested.

#import <Metal/Metal.h>
#import <IOSurface/IOSurface.h>
#import <OpenGL/OpenGL.h>
#import <OpenGL/CGLIOSurface.h>
#import <OpenGL/gl3.h>
#include <string.h>
#include <time.h>
#import "metalmc.h"

// Must match MetalTerrain.DRAW_STRIDE and the layout written in MetalTerrain.buildDrawList.
typedef struct {
    uint64_t buffer;     // retained id<MTLBuffer> (owned by the Java chunk store)
    float offset[3];     // section origin minus camera position
    uint32_t quadCount;
    uint32_t firstVertex;  // start of this draw inside the section's vertex buffer
    uint32_t pass;         // 0 = solid (no alpha test), 1 = cutout (alpha test). Draws are sorted by pass.
} MMCDraw;
_Static_assert(sizeof(MMCDraw) == 32, "MMCDraw must be 32 bytes");

static const NSUInteger kVertexStride = 20;

// One set of per-frame shared images (see "Double buffering" above).
@interface MMCTarget : NSObject
@property(nonatomic) IOSurfaceRef surface;                // BGRA8 color
@property(nonatomic) IOSurfaceRef depthSurface;           // R32Float depth values
@property(nonatomic, strong) id<MTLTexture> color;        // on surface
@property(nonatomic, strong) id<MTLTexture> depthOut;     // on depthSurface
@property(nonatomic, strong) id<MTLTexture> lightmap;     // RGBA8 16x16 copy of Minecraft's lightmap
@end

@implementation MMCTarget
- (void)dealloc {
    if (_surface != NULL) {
        CFRelease(_surface);
    }
    if (_depthSurface != NULL) {
        CFRelease(_depthSurface);
    }
}
@end

static const int kTargetCount = 2;

@interface MMCFrame : NSObject
@property(nonatomic, strong) id<MTLDevice> device;
@property(nonatomic, strong) id<MTLCommandQueue> queue;
@property(nonatomic, strong) id<MTLRenderPipelineState> solidPipeline;   // fragment shader without discard
@property(nonatomic, strong) id<MTLRenderPipelineState> cutoutPipeline;  // fragment shader with alpha test
@property(nonatomic, strong) id<MTLDepthStencilState> depthLessEqualWrite;
@property(nonatomic, strong) id<MTLTexture> depth;        // Depth32Float, private; shared by both targets (same queue)
@property(nonatomic, strong) id<MTLTexture> blockAtlas;   // RGBA8, mipmapped copy of Minecraft's block atlas
@property(nonatomic, strong) id<MTLBuffer> quadIndices;   // 0,1,2, 2,3,0 per quad (uint32)
@property(nonatomic) NSUInteger quadIndexCapacity;        // in quads
@property(nonatomic, strong) NSArray<MMCTarget *> *targets;
@property(nonatomic) NSUInteger width;
@property(nonatomic) NSUInteger height;
// Written by command buffer completion handlers (another thread), read on the render thread.
@property(atomic) float lastGpuMillis;
@property(atomic, copy) NSString *lastAsyncError;
@end

@implementation MMCFrame

- (BOOL)ensureQuadIndices:(NSUInteger)quads {
    if (quads <= self.quadIndexCapacity) {
        return YES;
    }
    NSUInteger capacity = MAX((NSUInteger)16384, self.quadIndexCapacity);
    while (capacity < quads) {
        capacity *= 2;
    }
    id<MTLBuffer> buffer = [self.device newBufferWithLength:capacity * 6 * sizeof(uint32_t)
                                                    options:MTLResourceStorageModeShared];
    if (buffer == nil) {
        return NO;
    }
    uint32_t *indices = buffer.contents;
    for (uint32_t q = 0; q < capacity; q++) {
        uint32_t v = q * 4;
        uint32_t *i = indices + q * 6;
        i[0] = v; i[1] = v + 1; i[2] = v + 2;
        i[3] = v + 2; i[4] = v + 3; i[5] = v;
    }
    buffer.label = @"metalmc quad indices";
    self.quadIndices = buffer;
    self.quadIndexCapacity = capacity;
    return YES;
}
@end

static MTLVertexDescriptor *terrainVertexDescriptor(void) {
    MTLVertexDescriptor *vd = [MTLVertexDescriptor vertexDescriptor];
    vd.attributes[0].format = MTLVertexFormatUInt2;             // position
    vd.attributes[0].offset = 0;
    vd.attributes[1].format = MTLVertexFormatUChar4Normalized;  // color
    vd.attributes[1].offset = 8;
    vd.attributes[2].format = MTLVertexFormatUShort2;           // texcoord
    vd.attributes[2].offset = 12;
    vd.attributes[3].format = MTLVertexFormatUChar4;            // light + material + section index
    vd.attributes[3].offset = 16;
    for (int i = 0; i < 4; i++) {
        vd.attributes[i].bufferIndex = 0;
    }
    vd.layouts[0].stride = kVertexStride;
    vd.layouts[0].stepFunction = MTLVertexStepFunctionPerVertex;
    return vd;
}

// Creates the frame object and compiles the terrain shader from source.
// Returns a retained pointer; throws IllegalStateException on failure.
JNIEXPORT jlong JNICALL JNI_FN(nativeFrameCreate)(JNIEnv *env, jclass cls, jlong devicePtr, jstring shaderSource) {
    @autoreleasepool {
        id<MTLDevice> device = MMC_OBJ(id<MTLDevice>, devicePtr);

        const char *src = (*env)->GetStringUTFChars(env, shaderSource, NULL);
        NSString *source = [NSString stringWithUTF8String:src];
        (*env)->ReleaseStringUTFChars(env, shaderSource, src);

        NSError *error = nil;
        id<MTLLibrary> library = [device newLibraryWithSource:source options:[MTLCompileOptions new] error:&error];
        if (library == nil) {
            mmc_throw(env, [NSString stringWithFormat:@"Metal shader compile failed: %@", error.localizedDescription]);
            return 0;
        }

        id<MTLRenderPipelineState> pipelines[2] = { nil, nil };
        for (int alphaTest = 0; alphaTest < 2; alphaTest++) {
            MTLFunctionConstantValues *constants = [MTLFunctionConstantValues new];
            bool value = alphaTest != 0;
            [constants setConstantValue:&value type:MTLDataTypeBool atIndex:0];

            MTLRenderPipelineDescriptor *desc = [MTLRenderPipelineDescriptor new];
            desc.label = alphaTest ? @"metalmc terrain cutout" : @"metalmc terrain solid";
            desc.vertexFunction = [library newFunctionWithName:@"terrain_vertex"];
            desc.fragmentFunction = [library newFunctionWithName:@"terrain_fragment" constantValues:constants error:&error];
            if (desc.vertexFunction == nil || desc.fragmentFunction == nil) {
                mmc_throw(env, [NSString stringWithFormat:@"Metal shader functions missing or failed: %@",
                                error ? error.localizedDescription : @"terrain_vertex not found"]);
                return 0;
            }
            desc.vertexDescriptor = terrainVertexDescriptor();
            desc.colorAttachments[0].pixelFormat = MTLPixelFormatBGRA8Unorm;
            desc.colorAttachments[1].pixelFormat = MTLPixelFormatR32Float;
            desc.depthAttachmentPixelFormat = MTLPixelFormatDepth32Float;
            pipelines[alphaTest] = [device newRenderPipelineStateWithDescriptor:desc error:&error];
            if (pipelines[alphaTest] == nil) {
                mmc_throw(env, [NSString stringWithFormat:@"Metal pipeline creation failed: %@", error.localizedDescription]);
                return 0;
            }
        }

        MTLDepthStencilDescriptor *dd = [MTLDepthStencilDescriptor new];
        // LessEqual like Minecraft's GL_LEQUAL: coplanar quads in the same mesh (e.g. the grass side overlay
        // drawn over the dirt side) must let the later quad win, or they z-fight.
        dd.depthCompareFunction = MTLCompareFunctionLessEqual;
        dd.depthWriteEnabled = YES;

        MMCFrame *frame = [MMCFrame new];
        frame.device = device;
        frame.queue = [device newCommandQueue];
        frame.queue.label = @"metalmc";
        frame.solidPipeline = pipelines[0];
        frame.cutoutPipeline = pipelines[1];
        frame.depthLessEqualWrite = [device newDepthStencilStateWithDescriptor:dd];

        NSMutableArray<MMCTarget *> *targets = [NSMutableArray array];
        for (int i = 0; i < kTargetCount; i++) {
            MMCTarget *target = [MMCTarget new];
            MTLTextureDescriptor *ld = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatRGBA8Unorm
                                                                                          width:16
                                                                                         height:16
                                                                                      mipmapped:NO];
            ld.usage = MTLTextureUsageShaderRead;
            ld.storageMode = MTLStorageModeShared;
            target.lightmap = [device newTextureWithDescriptor:ld];
            target.lightmap.label = [NSString stringWithFormat:@"metalmc lightmap %d", i];
            [targets addObject:target];
        }
        frame.targets = targets;
        return (jlong)(intptr_t)CFBridgingRetain(frame);
    }
}

static IOSurfaceRef createSurface(jint width, jint height, uint32_t pixelFormat) {
    NSDictionary *props = @{
        (id)kIOSurfaceWidth: @(width),
        (id)kIOSurfaceHeight: @(height),
        (id)kIOSurfaceBytesPerElement: @4,
        (id)kIOSurfacePixelFormat: @(pixelFormat),
    };
    return IOSurfaceCreate((__bridge CFDictionaryRef)props);
}

static id<MTLTexture> surfaceTexture(id<MTLDevice> device, IOSurfaceRef surface, MTLPixelFormat format,
                                     jint width, jint height) {
    MTLTextureDescriptor *td = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:format
                                                                                   width:(NSUInteger)width
                                                                                  height:(NSUInteger)height
                                                                               mipmapped:NO];
    td.usage = MTLTextureUsageRenderTarget | MTLTextureUsageShaderRead;
    return [device newTextureWithDescriptor:td iosurface:surface plane:0];
}

// (Re)creates both targets' IOSurfaces (color BGRA8 + depth R32Float) and the shared depth texture
// at the given pixel size. The GL textures must be re-attached afterwards with nativeFrameAttachGL.
JNIEXPORT void JNICALL JNI_FN(nativeFrameResize)(JNIEnv *env, jclass cls, jlong framePtr, jint width, jint height) {
    @autoreleasepool {
        MMCFrame *frame = MMC_OBJ(MMCFrame *, framePtr);
        if (width <= 0 || height <= 0) {
            mmc_throw(env, [NSString stringWithFormat:@"Invalid frame size %dx%d", width, height]);
            return;
        }

        MTLTextureDescriptor *dd = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatDepth32Float
                                                                                       width:(NSUInteger)width
                                                                                      height:(NSUInteger)height
                                                                                   mipmapped:NO];
        dd.usage = MTLTextureUsageRenderTarget;
        dd.storageMode = MTLStorageModePrivate;
        id<MTLTexture> depth = [frame.device newTextureWithDescriptor:dd];
        if (depth == nil) {
            mmc_throw(env, @"depth texture creation failed");
            return;
        }
        depth.label = @"metalmc frame depth";

        for (int i = 0; i < kTargetCount; i++) {
            MMCTarget *target = frame.targets[i];
            IOSurfaceRef surface = createSurface(width, height, 'BGRA');
            IOSurfaceRef depthSurface = createSurface(width, height, 'L00f');  // one 32-bit float component
            id<MTLTexture> color = surface ? surfaceTexture(frame.device, surface, MTLPixelFormatBGRA8Unorm, width, height) : nil;
            id<MTLTexture> depthOut = depthSurface ? surfaceTexture(frame.device, depthSurface, MTLPixelFormatR32Float, width, height) : nil;
            if (color == nil || depthOut == nil) {
                if (surface) CFRelease(surface);
                if (depthSurface) CFRelease(depthSurface);
                mmc_throw(env, [NSString stringWithFormat:@"IOSurface/texture creation failed for %dx%d", width, height]);
                return;
            }
            color.label = [NSString stringWithFormat:@"metalmc frame color %d", i];
            depthOut.label = [NSString stringWithFormat:@"metalmc frame depth out %d", i];

            if (target.surface != NULL) {
                CFRelease(target.surface);
            }
            if (target.depthSurface != NULL) {
                CFRelease(target.depthSurface);
            }
            target.surface = surface;            // keeps the +1 from IOSurfaceCreate
            target.depthSurface = depthSurface;  // same
            target.color = color;
            target.depthOut = depthOut;
        }
        frame.depth = depth;
        frame.width = (NSUInteger)width;
        frame.height = (NSUInteger)height;
    }
}

static CGLError attachSurface(CGLContextObj ctx, GLuint texture, IOSurfaceRef surface, GLsizei w, GLsizei h,
                              GLenum internalFormat, GLenum format, GLenum type) {
    glBindTexture(GL_TEXTURE_RECTANGLE, texture);
    CGLError err = CGLTexImageIOSurface2D(ctx, GL_TEXTURE_RECTANGLE, internalFormat, w, h, format, type, surface, 0);
    glTexParameteri(GL_TEXTURE_RECTANGLE, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_RECTANGLE, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_RECTANGLE, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_RECTANGLE, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    return err;
}

// Attaches one target's color and depth IOSurfaces to the given GL texture names (GL_TEXTURE_RECTANGLE).
// Must be called on the render thread with Minecraft's GL context current.
// Returns 0 on success, otherwise the CGLError code (or -1 if no GL context is current / bad index).
// Leaves the GL_TEXTURE_RECTANGLE binding of the active unit as it was.
JNIEXPORT jint JNICALL JNI_FN(nativeFrameAttachGL)(JNIEnv *env, jclass cls, jlong framePtr, jint index,
                                                   jint colorTexture, jint depthTexture) {
    @autoreleasepool {
        MMCFrame *frame = MMC_OBJ(MMCFrame *, framePtr);
        CGLContextObj ctx = CGLGetCurrentContext();
        if (ctx == NULL || index < 0 || index >= kTargetCount) {
            return -1;
        }
        MMCTarget *target = frame.targets[index];
        if (target.surface == NULL || target.depthSurface == NULL) {
            return -1;
        }
        GLint previous = 0;
        glGetIntegerv(GL_TEXTURE_BINDING_RECTANGLE, &previous);
        GLsizei w = (GLsizei)frame.width, h = (GLsizei)frame.height;
        CGLError err = attachSurface(ctx, (GLuint)colorTexture, target.surface, w, h,
                                     GL_RGBA8, GL_BGRA, GL_UNSIGNED_INT_8_8_8_8_REV);
        if (err == kCGLNoError) {
            err = attachSurface(ctx, (GLuint)depthTexture, target.depthSurface, w, h, GL_R32F, GL_RED, GL_FLOAT);
        }
        glBindTexture(GL_TEXTURE_RECTANGLE, (GLuint)previous);
        return (jint)err;
    }
}

// (Re)creates the block atlas texture with the given size and mip level count.
JNIEXPORT void JNICALL JNI_FN(nativeFrameCreateAtlas)(JNIEnv *env, jclass cls, jlong framePtr, jint width, jint height, jint levels) {
    @autoreleasepool {
        MMCFrame *frame = MMC_OBJ(MMCFrame *, framePtr);
        if (width <= 0 || height <= 0 || levels <= 0) {
            mmc_throw(env, [NSString stringWithFormat:@"bad atlas size %dx%d, %d levels", width, height, levels]);
            return;
        }
        MTLTextureDescriptor *td = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatRGBA8Unorm
                                                                                       width:(NSUInteger)width
                                                                                      height:(NSUInteger)height
                                                                                   mipmapped:NO];
        td.mipmapLevelCount = (NSUInteger)levels;
        td.usage = MTLTextureUsageShaderRead;
        td.storageMode = MTLStorageModeShared;
        id<MTLTexture> atlas = [frame.device newTextureWithDescriptor:td];
        if (atlas == nil) {
            mmc_throw(env, @"block atlas texture creation failed");
            return;
        }
        atlas.label = @"metalmc block atlas";
        frame.blockAtlas = atlas;
    }
}

// Copies one mip level of RGBA8 pixels (tightly packed rows) into the block atlas.
JNIEXPORT void JNICALL JNI_FN(nativeFrameUploadAtlasLevel)(JNIEnv *env, jclass cls, jlong framePtr, jint level,
                                                          jint width, jint height, jobject pixels) {
    @autoreleasepool {
        MMCFrame *frame = MMC_OBJ(MMCFrame *, framePtr);
        const void *data = (*env)->GetDirectBufferAddress(env, pixels);
        jlong capacity = (*env)->GetDirectBufferCapacity(env, pixels);
        if (frame.blockAtlas == nil || data == NULL || capacity < (jlong)width * height * 4
                || level < 0 || (NSUInteger)level >= frame.blockAtlas.mipmapLevelCount) {
            mmc_throw(env, [NSString stringWithFormat:@"bad atlas upload (level %d, %dx%d)", level, width, height]);
            return;
        }
        [frame.blockAtlas replaceRegion:MTLRegionMake2D(0, 0, (NSUInteger)width, (NSUInteger)height)
                            mipmapLevel:(NSUInteger)level
                              withBytes:data
                            bytesPerRow:(NSUInteger)width * 4];
    }
}

// Copies Minecraft's 16x16 RGBA8 lightmap into one target's lightmap. The target was last used two
// frames ago: guaranteed finished in sync mode 0; in sync mode 1 this assumes the GPU is less than two
// frames behind (OpenGL's buffer swap normally throttles that).
JNIEXPORT void JNICALL JNI_FN(nativeFrameUploadLightmap)(JNIEnv *env, jclass cls, jlong framePtr, jint index, jobject pixels) {
    @autoreleasepool {
        MMCFrame *frame = MMC_OBJ(MMCFrame *, framePtr);
        const void *data = (*env)->GetDirectBufferAddress(env, pixels);
        jlong capacity = (*env)->GetDirectBufferCapacity(env, pixels);
        if (data == NULL || capacity < 16 * 16 * 4 || index < 0 || index >= kTargetCount) {
            mmc_throw(env, @"bad lightmap upload");
            return;
        }
        [frame.targets[index].lightmap replaceRegion:MTLRegionMake2D(0, 0, 16, 16) mipmapLevel:0
                                           withBytes:data bytesPerRow:16 * 4];
    }
}

// Draws the given chunk meshes into target `index` and waits according to `syncMode` (see top of file).
//   uniforms: 28 floats = FrameUniforms in terrain.metal (view-projection column-major with
//             Metal's 0..1 depth range, texCoordShrink, fog parameters; see the shader)
//   drawList: direct ByteBuffer of drawCount MMCDraw entries
//   timings:  out, 3 floats in milliseconds: CPU encode+commit, CPU wait, GPU execution (most recent known)
// Returns null on success or an error message.
JNIEXPORT jstring JNICALL JNI_FN(nativeFrameDrawTerrain)(JNIEnv *env, jclass cls, jlong framePtr, jint index,
                                                         jint syncMode, jfloatArray uniforms, jobject drawList,
                                                         jint drawCount, jfloatArray timings) {
    @autoreleasepool {
        uint64_t tStart = clock_gettime_nsec_np(CLOCK_UPTIME_RAW);
        MMCFrame *frame = MMC_OBJ(MMCFrame *, framePtr);
        NSString *asyncError = frame.lastAsyncError;
        if (asyncError != nil) {
            return mmc_jstring(env, asyncError);
        }
        if (index < 0 || index >= kTargetCount) {
            return mmc_jstring(env, @"bad target index");
        }
        MMCTarget *target = frame.targets[index];
        if (target.color == nil || target.depthOut == nil || frame.depth == nil) {
            return mmc_jstring(env, @"frame has no textures (resize not called)");
        }
        if (frame.blockAtlas == nil) {
            return mmc_jstring(env, @"block atlas not uploaded");
        }

        float frameUniforms[28];
        (*env)->GetFloatArrayRegion(env, uniforms, 0, 28, frameUniforms);

        const MMCDraw *draws = (*env)->GetDirectBufferAddress(env, drawList);
        jlong capacity = (*env)->GetDirectBufferCapacity(env, drawList);
        if (drawCount > 0 && (draws == NULL || capacity < (jlong)drawCount * (jlong)sizeof(MMCDraw))) {
            return mmc_jstring(env, @"draw list buffer too small or not direct");
        }

        NSUInteger maxQuads = 0;
        for (jint i = 0; i < drawCount; i++) {
            maxQuads = MAX(maxQuads, (NSUInteger)draws[i].quadCount);
        }
        if (![frame ensureQuadIndices:maxQuads]) {
            return mmc_jstring(env, [NSString stringWithFormat:@"could not allocate quad indices for %lu quads", (unsigned long)maxQuads]);
        }

        MTLRenderPassDescriptor *pass = [MTLRenderPassDescriptor renderPassDescriptor];
        pass.colorAttachments[0].texture = target.color;
        pass.colorAttachments[0].loadAction = MTLLoadActionClear;
        pass.colorAttachments[0].clearColor = MTLClearColorMake(0, 0, 0, 0);
        pass.colorAttachments[0].storeAction = MTLStoreActionStore;
        pass.colorAttachments[1].texture = target.depthOut;
        pass.colorAttachments[1].loadAction = MTLLoadActionClear;
        pass.colorAttachments[1].clearColor = MTLClearColorMake(1.0, 0, 0, 0);  // "no terrain" = far plane
        pass.colorAttachments[1].storeAction = MTLStoreActionStore;
        pass.depthAttachment.texture = frame.depth;
        pass.depthAttachment.loadAction = MTLLoadActionClear;
        pass.depthAttachment.clearDepth = 1.0;
        pass.depthAttachment.storeAction = MTLStoreActionDontCare;

        id<MTLCommandBuffer> cb = [frame.queue commandBuffer];
        cb.label = @"metalmc terrain";
        id<MTLRenderCommandEncoder> enc = [cb renderCommandEncoderWithDescriptor:pass];
        uint32_t currentPass = 0;
        [enc setRenderPipelineState:frame.solidPipeline];
        [enc setDepthStencilState:frame.depthLessEqualWrite];
        // Back-face culling like Minecraft's terrain render types. Required, not just an optimisation:
        // plants (cross models) are made of coplanar front/back quad pairs that z-fight without it.
        // Metal's NDC matches OpenGL's (y up), so OpenGL's counter-clockwise front faces carry over.
        [enc setFrontFacingWinding:MTLWindingCounterClockwise];
        [enc setCullMode:MTLCullModeBack];
        [enc setVertexBytes:frameUniforms length:sizeof(frameUniforms) atIndex:1];
        [enc setFragmentBytes:frameUniforms length:sizeof(frameUniforms) atIndex:1];
        [enc setVertexTexture:target.lightmap atIndex:0];
        [enc setFragmentTexture:frame.blockAtlas atIndex:0];

        for (jint i = 0; i < drawCount; i++) {
            const MMCDraw *d = &draws[i];
            if (d->quadCount == 0 || d->buffer == 0) {
                continue;
            }
            if (d->pass != currentPass) {
                currentPass = d->pass;
                [enc setRenderPipelineState:currentPass == 0 ? frame.solidPipeline : frame.cutoutPipeline];
            }
            id<MTLBuffer> vertices = (__bridge id<MTLBuffer>)(void *)(uintptr_t)d->buffer;
            [enc setVertexBuffer:vertices offset:(NSUInteger)d->firstVertex * kVertexStride atIndex:0];
            [enc setVertexBytes:d->offset length:sizeof(d->offset) atIndex:2];
            [enc drawIndexedPrimitives:MTLPrimitiveTypeTriangle
                            indexCount:(NSUInteger)d->quadCount * 6
                             indexType:MTLIndexTypeUInt32
                           indexBuffer:frame.quadIndices
                     indexBufferOffset:0];
        }

        [enc endEncoding];

        // GPU time and errors are recorded when the GPU finishes (on a Metal thread), and read later.
        __weak MMCFrame *weakFrame = frame;
        [cb addCompletedHandler:^(id<MTLCommandBuffer> done) {
            MMCFrame *f = weakFrame;
            if (f == nil) {
                return;
            }
            if (done.status == MTLCommandBufferStatusCompleted) {
                f.lastGpuMillis = (float)((done.GPUEndTime - done.GPUStartTime) * 1000.0);
            } else {
                f.lastAsyncError = [NSString stringWithFormat:@"command buffer failed: %@", done.error.localizedDescription];
            }
        }];
        [cb commit];
        uint64_t tCommitted = clock_gettime_nsec_np(CLOCK_UPTIME_RAW);
        if (syncMode == 1) {
            [cb waitUntilScheduled];
        } else {
            [cb waitUntilCompleted];
        }
        uint64_t tDone = clock_gettime_nsec_np(CLOCK_UPTIME_RAW);

        float t[3] = {
            (float)(tCommitted - tStart) / 1.0e6f,
            (float)(tDone - tCommitted) / 1.0e6f,
            frame.lastGpuMillis,
        };
        (*env)->SetFloatArrayRegion(env, timings, 0, 3, t);

        if (syncMode != 1 && cb.status != MTLCommandBufferStatusCompleted) {
            return mmc_jstring(env, [NSString stringWithFormat:@"command buffer failed: %@", cb.error.localizedDescription]);
        }
        return NULL;
    }
}
