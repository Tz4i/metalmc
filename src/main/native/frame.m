// MetalMC native bridge: the shared Metal/OpenGL frame (IOSurface) and the terrain draw.
// Copyright 2026 Tz4i. Licensed under the Apache License, Version 2.0.
//
// Two IOSurfaces are shared between Metal and OpenGL, each attached to a GL_TEXTURE_RECTANGLE
// (the only target macOS allows for IOSurfaces in GL):
//   color: BGRA8, the terrain image (premultiplied; alpha 0 where there is no terrain)
//   depth: R32Float, the terrain depth (1.0 where there is no terrain). Because the projection is
//          remapped with z' = 0.5z + 0.5w, these values equal OpenGL window depth, so the GL composite
//          pass writes them straight into Minecraft's depth buffer.
//
// Orientation: Metal writes row 0 at the TOP of the image; GL treats row 0 as the BOTTOM.
// The GL composite shader flips Y when sampling.

#import <Metal/Metal.h>
#import <IOSurface/IOSurface.h>
#import <OpenGL/OpenGL.h>
#import <OpenGL/CGLIOSurface.h>
#import <OpenGL/gl3.h>
#include <string.h>
#import "metalmc.h"

// Must match MetalTerrain.DRAW_STRIDE and the layout written in MetalTerrain.buildDrawList.
typedef struct {
    uint64_t buffer;     // retained id<MTLBuffer> (owned by the Java chunk store)
    float offset[3];     // section origin minus camera position
    uint32_t quadCount;
    uint32_t reserved[2];
} MMCDraw;
_Static_assert(sizeof(MMCDraw) == 32, "MMCDraw must be 32 bytes");

static const NSUInteger kVertexStride = 20;

@interface MMCFrame : NSObject
@property(nonatomic, strong) id<MTLDevice> device;
@property(nonatomic, strong) id<MTLCommandQueue> queue;
@property(nonatomic, strong) id<MTLRenderPipelineState> terrainPipeline;
@property(nonatomic, strong) id<MTLDepthStencilState> depthLessEqualWrite;
@property(nonatomic, strong) id<MTLTexture> color;
@property(nonatomic, strong) id<MTLTexture> depth;
@property(nonatomic, strong) id<MTLTexture> blockAtlas;   // RGBA8, mipmapped copy of Minecraft's block atlas
@property(nonatomic, strong) id<MTLTexture> lightmap;     // RGBA8 16x16 copy of Minecraft's lightmap
@property(nonatomic, strong) id<MTLBuffer> quadIndices;  // 0,1,2, 2,3,0 per quad (uint32)
@property(nonatomic) NSUInteger quadIndexCapacity;        // in quads
@property(nonatomic) IOSurfaceRef surface;
@property(nonatomic) IOSurfaceRef depthSurface;
@property(nonatomic, strong) id<MTLTexture> depthOut;     // R32Float on depthSurface
@property(nonatomic) NSUInteger width;
@property(nonatomic) NSUInteger height;
@end

@implementation MMCFrame
- (void)dealloc {
    if (_surface != NULL) {
        CFRelease(_surface);
    }
    if (_depthSurface != NULL) {
        CFRelease(_depthSurface);
    }
}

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

        MTLRenderPipelineDescriptor *desc = [MTLRenderPipelineDescriptor new];
        desc.label = @"metalmc terrain";
        desc.vertexFunction = [library newFunctionWithName:@"terrain_vertex"];
        desc.fragmentFunction = [library newFunctionWithName:@"terrain_fragment"];
        if (desc.vertexFunction == nil || desc.fragmentFunction == nil) {
            mmc_throw(env, @"Metal shader is missing terrain_vertex or terrain_fragment");
            return 0;
        }
        desc.vertexDescriptor = terrainVertexDescriptor();
        desc.colorAttachments[0].pixelFormat = MTLPixelFormatBGRA8Unorm;
        desc.colorAttachments[1].pixelFormat = MTLPixelFormatR32Float;
        desc.depthAttachmentPixelFormat = MTLPixelFormatDepth32Float;
        id<MTLRenderPipelineState> pipeline = [device newRenderPipelineStateWithDescriptor:desc error:&error];
        if (pipeline == nil) {
            mmc_throw(env, [NSString stringWithFormat:@"Metal pipeline creation failed: %@", error.localizedDescription]);
            return 0;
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
        frame.terrainPipeline = pipeline;
        frame.depthLessEqualWrite = [device newDepthStencilStateWithDescriptor:dd];
        return (jlong)(intptr_t)CFBridgingRetain(frame);
    }
}

// (Re)creates the IOSurface, its Metal color texture, and the depth texture at the given pixel size.
// The GL texture must be re-attached afterwards with nativeFrameAttachGL.
JNIEXPORT void JNICALL JNI_FN(nativeFrameResize)(JNIEnv *env, jclass cls, jlong framePtr, jint width, jint height) {
    @autoreleasepool {
        MMCFrame *frame = MMC_OBJ(MMCFrame *, framePtr);
        if (width <= 0 || height <= 0) {
            mmc_throw(env, [NSString stringWithFormat:@"Invalid frame size %dx%d", width, height]);
            return;
        }

        NSDictionary *props = @{
            (id)kIOSurfaceWidth: @(width),
            (id)kIOSurfaceHeight: @(height),
            (id)kIOSurfaceBytesPerElement: @4,
            (id)kIOSurfacePixelFormat: @((uint32_t)'BGRA'),
        };
        IOSurfaceRef surface = IOSurfaceCreate((__bridge CFDictionaryRef)props);
        if (surface == NULL) {
            mmc_throw(env, [NSString stringWithFormat:@"IOSurfaceCreate failed for %dx%d", width, height]);
            return;
        }

        MTLTextureDescriptor *td = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatBGRA8Unorm
                                                                                       width:(NSUInteger)width
                                                                                      height:(NSUInteger)height
                                                                                   mipmapped:NO];
        td.usage = MTLTextureUsageRenderTarget | MTLTextureUsageShaderRead;
        id<MTLTexture> color = [frame.device newTextureWithDescriptor:td iosurface:surface plane:0];
        if (color == nil) {
            CFRelease(surface);
            mmc_throw(env, @"newTextureWithDescriptor:iosurface: failed");
            return;
        }
        color.label = @"metalmc frame color";

        MTLTextureDescriptor *dd = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatDepth32Float
                                                                                       width:(NSUInteger)width
                                                                                      height:(NSUInteger)height
                                                                                   mipmapped:NO];
        dd.usage = MTLTextureUsageRenderTarget;
        dd.storageMode = MTLStorageModePrivate;
        id<MTLTexture> depth = [frame.device newTextureWithDescriptor:dd];
        if (depth == nil) {
            CFRelease(surface);
            mmc_throw(env, @"depth texture creation failed");
            return;
        }
        depth.label = @"metalmc frame depth";

        NSDictionary *depthProps = @{
            (id)kIOSurfaceWidth: @(width),
            (id)kIOSurfaceHeight: @(height),
            (id)kIOSurfaceBytesPerElement: @4,
            (id)kIOSurfacePixelFormat: @((uint32_t)'L00f'),  // one 32-bit float component
        };
        IOSurfaceRef depthSurface = IOSurfaceCreate((__bridge CFDictionaryRef)depthProps);
        if (depthSurface == NULL) {
            CFRelease(surface);
            mmc_throw(env, [NSString stringWithFormat:@"IOSurfaceCreate (depth) failed for %dx%d", width, height]);
            return;
        }
        MTLTextureDescriptor *od = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatR32Float
                                                                                       width:(NSUInteger)width
                                                                                      height:(NSUInteger)height
                                                                                   mipmapped:NO];
        od.usage = MTLTextureUsageRenderTarget | MTLTextureUsageShaderRead;
        id<MTLTexture> depthOut = [frame.device newTextureWithDescriptor:od iosurface:depthSurface plane:0];
        if (depthOut == nil) {
            CFRelease(surface);
            CFRelease(depthSurface);
            mmc_throw(env, @"newTextureWithDescriptor:iosurface: failed for the depth output");
            return;
        }
        depthOut.label = @"metalmc frame depth out";

        if (frame.surface != NULL) {
            CFRelease(frame.surface);
        }
        if (frame.depthSurface != NULL) {
            CFRelease(frame.depthSurface);
        }
        frame.surface = surface;            // keeps the +1 from IOSurfaceCreate
        frame.depthSurface = depthSurface;  // same
        frame.depthOut = depthOut;
        frame.color = color;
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

// Attaches the frame's color and depth IOSurfaces to the given GL texture names (GL_TEXTURE_RECTANGLE).
// Must be called on the render thread with Minecraft's GL context current.
// Returns 0 on success, otherwise the CGLError code (or -1 if no GL context is current).
// Leaves the GL_TEXTURE_RECTANGLE binding of the active unit as it was.
JNIEXPORT jint JNICALL JNI_FN(nativeFrameAttachGL)(JNIEnv *env, jclass cls, jlong framePtr, jint colorTexture, jint depthTexture) {
    @autoreleasepool {
        MMCFrame *frame = MMC_OBJ(MMCFrame *, framePtr);
        CGLContextObj ctx = CGLGetCurrentContext();
        if (ctx == NULL || frame.surface == NULL || frame.depthSurface == NULL) {
            return -1;
        }
        GLint previous = 0;
        glGetIntegerv(GL_TEXTURE_BINDING_RECTANGLE, &previous);
        GLsizei w = (GLsizei)frame.width, h = (GLsizei)frame.height;
        CGLError err = attachSurface(ctx, (GLuint)colorTexture, frame.surface, w, h,
                                     GL_RGBA8, GL_BGRA, GL_UNSIGNED_INT_8_8_8_8_REV);
        if (err == kCGLNoError) {
            err = attachSurface(ctx, (GLuint)depthTexture, frame.depthSurface, w, h, GL_R32F, GL_RED, GL_FLOAT);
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

// Copies Minecraft's 16x16 RGBA8 lightmap. Safe every frame: the previous frame's GPU work is complete.
JNIEXPORT void JNICALL JNI_FN(nativeFrameUploadLightmap)(JNIEnv *env, jclass cls, jlong framePtr, jobject pixels) {
    @autoreleasepool {
        MMCFrame *frame = MMC_OBJ(MMCFrame *, framePtr);
        const void *data = (*env)->GetDirectBufferAddress(env, pixels);
        jlong capacity = (*env)->GetDirectBufferCapacity(env, pixels);
        if (data == NULL || capacity < 16 * 16 * 4) {
            mmc_throw(env, @"bad lightmap upload");
            return;
        }
        if (frame.lightmap == nil) {
            MTLTextureDescriptor *td = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatRGBA8Unorm
                                                                                           width:16
                                                                                          height:16
                                                                                       mipmapped:NO];
            td.usage = MTLTextureUsageShaderRead;
            td.storageMode = MTLStorageModeShared;
            frame.lightmap = [frame.device newTextureWithDescriptor:td];
            frame.lightmap.label = @"metalmc lightmap";
        }
        [frame.lightmap replaceRegion:MTLRegionMake2D(0, 0, 16, 16) mipmapLevel:0 withBytes:data bytesPerRow:16 * 4];
    }
}

// Draws the given chunk meshes into the frame and waits for the GPU, so the IOSurface is
// complete before OpenGL samples it.
//   uniforms: 20 floats = FrameUniforms in terrain.metal (view-projection column-major with
//             Metal's 0..1 depth range, then texCoordShrink.xy and 2 floats of padding)
//   drawList: direct ByteBuffer of drawCount MMCDraw entries
// Returns null on success or an error message.
JNIEXPORT jstring JNICALL JNI_FN(nativeFrameDrawTerrain)(JNIEnv *env, jclass cls, jlong framePtr,
                                                         jfloatArray uniforms, jobject drawList, jint drawCount) {
    @autoreleasepool {
        MMCFrame *frame = MMC_OBJ(MMCFrame *, framePtr);
        if (frame.color == nil || frame.depth == nil || frame.depthOut == nil) {
            return mmc_jstring(env, @"frame has no textures (resize not called)");
        }
        if (frame.blockAtlas == nil || frame.lightmap == nil) {
            return mmc_jstring(env, @"block atlas or lightmap not uploaded");
        }

        float frameUniforms[20];
        (*env)->GetFloatArrayRegion(env, uniforms, 0, 20, frameUniforms);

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
        pass.colorAttachments[0].texture = frame.color;
        pass.colorAttachments[0].loadAction = MTLLoadActionClear;
        pass.colorAttachments[0].clearColor = MTLClearColorMake(0, 0, 0, 0);
        pass.colorAttachments[0].storeAction = MTLStoreActionStore;
        pass.colorAttachments[1].texture = frame.depthOut;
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
        [enc setRenderPipelineState:frame.terrainPipeline];
        [enc setDepthStencilState:frame.depthLessEqualWrite];
        // Back-face culling like Minecraft's terrain render types. Required, not just an optimisation:
        // plants (cross models) are made of coplanar front/back quad pairs that z-fight without it.
        // Metal's NDC matches OpenGL's (y up), so OpenGL's counter-clockwise front faces carry over.
        [enc setFrontFacingWinding:MTLWindingCounterClockwise];
        [enc setCullMode:MTLCullModeBack];
        [enc setVertexBytes:frameUniforms length:sizeof(frameUniforms) atIndex:1];
        [enc setVertexTexture:frame.lightmap atIndex:0];
        [enc setFragmentTexture:frame.blockAtlas atIndex:0];

        for (jint i = 0; i < drawCount; i++) {
            const MMCDraw *d = &draws[i];
            if (d->quadCount == 0 || d->buffer == 0) {
                continue;
            }
            id<MTLBuffer> vertices = (__bridge id<MTLBuffer>)(void *)(uintptr_t)d->buffer;
            [enc setVertexBuffer:vertices offset:0 atIndex:0];
            [enc setVertexBytes:d->offset length:sizeof(d->offset) atIndex:2];
            [enc drawIndexedPrimitives:MTLPrimitiveTypeTriangle
                            indexCount:(NSUInteger)d->quadCount * 6
                             indexType:MTLIndexTypeUInt32
                           indexBuffer:frame.quadIndices
                     indexBufferOffset:0];
        }

        [enc endEncoding];
        [cb commit];
        [cb waitUntilCompleted];

        if (cb.status != MTLCommandBufferStatusCompleted) {
            return mmc_jstring(env, [NSString stringWithFormat:@"command buffer failed: %@", cb.error.localizedDescription]);
        }
        return NULL;
    }
}
