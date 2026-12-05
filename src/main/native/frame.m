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
// Translucent terrain (water, glass, ...) is drawn later in the frame, after OpenGL has drawn entities.
// It only touches the screen rectangle covered by visible translucent sections (computed by Java):
//   glDepthIn:  R32Float, OpenGL's depth buffer (terrain + entities) copied in by OpenGL inside the
//               rectangle, Y-flipped so that Metal reads it with plain pixel coordinates. Each translucent
//               fragment is discarded if OpenGL's depth there is nearer (an entity in front).
//   transColor: BGRA8, the blended translucent layer (premultiplied; transparent where nothing was drawn)
//   transDepth: R32Float, the depth of the nearest translucent surface (1.0 where none)
// The pass reuses the opaque pass's depth buffer and renders into private (compressed) textures. A compute
// pass then copies only the 16x16 tiles that really contain translucent pixels into transColor/transDepth
// and writes tileMask (one float per tile, 1 = copied this frame), which OpenGL's composite uses to skip
// everything else. Writing uncompressed IOSurfaces costs ~0.55 ms per full-screen pass at 2560x1440, so
// copying only covered tiles is what keeps the translucent pass cheap.
//   tileMask: R32Float, ceil(width/16) x ceil(height/16)
//
// Double buffering: there are two MMCTargets (all the images above + a lightmap). Frame N draws into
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
#import "world.h"

// Must match MetalTerrain.DRAW_STRIDE and the layout written in MetalTerrain.buildDrawList.
typedef struct {
    uint64_t buffer;     // retained id<MTLBuffer> (owned by the Java chunk store)
    float offset[3];     // section origin minus camera position
    uint32_t quadCount;
    uint32_t firstVertex;  // start of this draw inside the section's vertex buffer
    uint32_t pass;         // 0 = solid, 1 = cutout (alpha test), 2 = translucent (blended). Sorted by pass.
} MMCDraw;
_Static_assert(sizeof(MMCDraw) == 32, "MMCDraw must be 32 bytes");

static const NSUInteger kVertexStride = 20;

// One queued block-atlas update (an animated sprite's new frame at one mip level). Pixels are stored
// tightly packed (width * 4 bytes per row) at `offset` in MMCFrame.pendingAtlasBytes.
typedef struct {
    uint32_t level, x, y, width, height;
    uint64_t offset;
} MMCAtlasRegion;

// Above this many queued bytes the queue is dropped and Java re-copies the whole atlas instead.
static const NSUInteger kMaxPendingAtlasBytes = 64u * 1024u * 1024u;

// One set of per-frame shared images (see "Double buffering" above).
@interface MMCTarget : NSObject
@property(nonatomic) IOSurfaceRef surface;                // BGRA8 color
@property(nonatomic) IOSurfaceRef depthSurface;           // R32Float depth values
@property(nonatomic, strong) id<MTLTexture> color;        // on surface
@property(nonatomic, strong) id<MTLTexture> depthOut;     // on depthSurface
@property(nonatomic, strong) id<MTLTexture> lightmap;     // RGBA8 16x16 copy of Minecraft's lightmap
@property(nonatomic) IOSurfaceRef glDepthSurface;         // R32Float, written by OpenGL
@property(nonatomic) IOSurfaceRef transSurface;           // BGRA8
@property(nonatomic) IOSurfaceRef transDepthSurface;      // R32Float
@property(nonatomic, strong) id<MTLTexture> glDepthIn;
@property(nonatomic, strong) id<MTLTexture> transColor;
@property(nonatomic, strong) id<MTLTexture> transDepthOut;
@property(nonatomic) IOSurfaceRef tileMaskSurface;        // R32Float, one texel per 16x16 tile
@property(nonatomic, strong) id<MTLTexture> tileMask;
@end

@implementation MMCTarget
- (void)dealloc {
    IOSurfaceRef surfaces[] = { _surface, _depthSurface, _glDepthSurface, _transSurface, _transDepthSurface, _tileMaskSurface };
    for (size_t i = 0; i < sizeof(surfaces) / sizeof(surfaces[0]); i++) {
        if (surfaces[i] != NULL) {
            CFRelease(surfaces[i]);
        }
    }
}
@end

static const int kTargetCount = 2;
static const NSUInteger kTileSize = 16;  // must match kTileSize in terrain.metal and TILE_SIZE in composite.fsh

@interface MMCFrame : NSObject
@property(nonatomic, strong) id<MTLDevice> device;
@property(nonatomic, strong) id<MTLCommandQueue> queue;
@property(nonatomic, strong) id<MTLRenderPipelineState> solidPipeline;   // fragment shader without discard
@property(nonatomic, strong) id<MTLRenderPipelineState> cutoutPipeline;  // fragment shader with alpha test
@property(nonatomic, strong) id<MTLRenderPipelineState> translucentPipeline;  // premultiplied alpha blending
// Same, without the test against OpenGL's depth: translucent terrain drawn inside the main pass (pass 3).
@property(nonatomic, strong) id<MTLRenderPipelineState> mergedTranslucentPipeline;
@property(nonatomic, strong) id<MTLComputePipelineState> tileCopyPipeline;    // translucent tile copy-out
@property(nonatomic, strong) MMCWorldRenderer *worldRenderer;                 // captured world draws (sky, ...)
@property(nonatomic, strong) id<MTLTexture> transPrivColor;  // private BGRA8, translucent layer before copy-out
@property(nonatomic, strong) id<MTLTexture> transPrivDepth;  // private R32Float, translucent depth before copy-out
@property(nonatomic, strong) id<MTLDepthStencilState> depthLessEqualWrite;
@property(nonatomic, strong) id<MTLTexture> depth;        // Depth32Float, private; written by the opaque pass and
                                                          // reused by the translucent pass of the same frame
// Attachment 1 of a final pass (nothing after it needs depth in OpenGL): on-chip only, never stored.
@property(nonatomic, strong) id<MTLTexture> depthOutScratch;
@property(nonatomic, strong) id<MTLTexture> blockAtlas;   // RGBA8, mipmapped copy of Minecraft's block atlas
@property(nonatomic, strong) id<MTLBuffer> quadIndices;   // 0,1,2, 2,3,0 per quad (uint32)
// Animated-texture updates waiting for the next draw, applied with a blit at the start of that
// command buffer so they are ordered with (and never race) GPU work still using the atlas.
@property(nonatomic, strong) NSMutableData *pendingAtlasBytes;
@property(nonatomic, strong) NSMutableData *pendingAtlasRegions;  // MMCAtlasRegion[]
@property(nonatomic) NSUInteger quadIndexCapacity;        // in quads
@property(nonatomic, strong) NSArray<MMCTarget *> *targets;
@property(nonatomic) NSUInteger width;
@property(nonatomic) NSUInteger height;
// Written by command buffer completion handlers (another thread), read on the render thread.
@property(atomic) float lastGpuMillis;
@property(atomic) float lastTranslucentGpuMillis;
@property(atomic, copy) NSString *lastAsyncError;
// Early terrain (milestone 8.5): the opaque pass is started at Sodium's SOLID pass. Its parallel encoder holds
// the sky (encoded on the render thread) and the opaque terrain (encoded on terrainQueue meanwhile); the
// flush adds the rest and commits.
@property(nonatomic, strong) dispatch_queue_t terrainQueue;
@property(nonatomic, strong) dispatch_group_t terrainGroup;
@property(nonatomic, strong) id<MTLCommandBuffer> pendingCommandBuffer;
@property(nonatomic, strong) id<MTLParallelRenderCommandEncoder> pendingEncoder;
@property(nonatomic, strong) NSArray *pendingRetained;   // vertex buffers the worker encodes from
@property(nonatomic) jint pendingIndex;
@property(nonatomic) uint64_t pendingBeginNanos;        // render-thread time spent in the begin call
@property(atomic) float lastWorkerMillis;                // worker encode time of the last early pass
// Fabulous graphics (milestone 8.7): one color + depth image per extra layer (translucent, item entities,
// particles, weather, clouds), made on the first Fabulous frame, and the pipeline that merges them.
@property(nonatomic, strong) NSArray<id<MTLTexture>> *layerColors;
@property(nonatomic, strong) NSArray<id<MTLTexture>> *layerDepths;
@property(nonatomic, strong) id<MTLRenderPipelineState> fabulousPipeline;
// Fabulous layers on-chip (milestone 8.8): passes with the slot attachments 2..7 (memoryless, never in memory),
// the terrain pipelines for such passes, and the pipelines that save a layer into slot i / merge the slots.
@property(nonatomic, strong) NSArray<id<MTLTexture>> *slotTextures;
@property(nonatomic, strong) NSArray<id<MTLRenderPipelineState>> *slotTerrainPipelines;   // by terrain pass
@property(nonatomic, strong) NSArray<id<MTLRenderPipelineState>> *stashPipelines;         // by layer
@property(nonatomic, strong) id<MTLRenderPipelineState> slotsMergePipeline;
@property(nonatomic, strong) id<MTLDepthStencilState> alwaysWriteDepth;
@property(nonatomic, strong) id<MTLDepthStencilState> alwaysNoDepth;
@property(nonatomic) BOOL pendingSlots;   // the early pass was begun with the slot attachments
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

        // Terrain pipeline variants, specialised with function constants:
        //   0 solid: no alpha test (keeps hidden surface removal), 1 cutout: alpha test,
        //   2 translucent: premultiplied output with alpha blending, tested against OpenGL's depth (separate pass),
        //   3 translucent drawn inside the main pass (no OpenGL depth to test against).
        //   4..7 the same for render passes with the Fabulous slot attachments.
        id<MTLRenderPipelineState> pipelines[8] = { nil };
        static NSString *const labels[4] = {
            @"metalmc terrain solid", @"metalmc terrain cutout", @"metalmc terrain translucent",
            @"metalmc terrain translucent (merged)",
        };
        for (int index = 0; index < 8; index++) {
            int variant = index & 3;
            MTLFunctionConstantValues *constants = [MTLFunctionConstantValues new];
            bool alphaTest = variant == 1;
            bool translucent = variant >= 2;
            bool glDepthTest = variant == 2;
            [constants setConstantValue:&alphaTest type:MTLDataTypeBool atIndex:0];
            [constants setConstantValue:&translucent type:MTLDataTypeBool atIndex:1];
            [constants setConstantValue:&glDepthTest type:MTLDataTypeBool atIndex:2];

            MTLRenderPipelineDescriptor *desc = [MTLRenderPipelineDescriptor new];
            desc.label = index < 4 ? labels[variant] : [labels[variant] stringByAppendingString:@" (slots)"];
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
            if (translucent) {
                // Premultiplied "over", like vanilla's translucent blending (SRC_ALPHA, ONE_MINUS_SRC_ALPHA)
                // with the alpha already multiplied in by the shader.
                MTLRenderPipelineColorAttachmentDescriptor *c = desc.colorAttachments[0];
                c.blendingEnabled = YES;
                c.sourceRGBBlendFactor = MTLBlendFactorOne;
                c.destinationRGBBlendFactor = MTLBlendFactorOneMinusSourceAlpha;
                c.sourceAlphaBlendFactor = MTLBlendFactorOne;
                c.destinationAlphaBlendFactor = MTLBlendFactorOneMinusSourceAlpha;
            }
            if (index >= 4) {
                MMCSetSlotAttachments(desc);
            }
            pipelines[index] = [device newRenderPipelineStateWithDescriptor:desc error:&error];
            if (pipelines[index] == nil) {
                mmc_throw(env, [NSString stringWithFormat:@"Metal pipeline creation failed: %@", error.localizedDescription]);
                return 0;
            }
        }

        id<MTLFunction> tileCopy = [library newFunctionWithName:@"translucent_tile_copy"];
        id<MTLComputePipelineState> tileCopyPipeline = tileCopy
            ? [device newComputePipelineStateWithFunction:tileCopy error:&error] : nil;
        if (tileCopyPipeline == nil) {
            mmc_throw(env, [NSString stringWithFormat:@"Metal tile copy pipeline failed: %@",
                            error ? error.localizedDescription : @"translucent_tile_copy not found"]);
            return 0;
        }
        if (tileCopyPipeline.maxTotalThreadsPerThreadgroup < kTileSize * kTileSize) {
            mmc_throw(env, @"GPU does not support 16x16 threadgroups for the tile copy");
            return 0;
        }

        MTLRenderPipelineDescriptor *fd = [MTLRenderPipelineDescriptor new];
        fd.label = @"metalmc fabulous merge";
        fd.vertexFunction = [library newFunctionWithName:@"fabulous_vertex"];
        fd.fragmentFunction = [library newFunctionWithName:@"fabulous_fragment"];
        fd.colorAttachments[0].pixelFormat = MTLPixelFormatBGRA8Unorm;
        id<MTLRenderPipelineState> fabulousPipeline = (fd.vertexFunction && fd.fragmentFunction)
            ? [device newRenderPipelineStateWithDescriptor:fd error:&error] : nil;
        if (fabulousPipeline == nil) {
            mmc_throw(env, [NSString stringWithFormat:@"Metal Fabulous pipeline failed: %@",
                            error ? error.localizedDescription : @"fabulous functions not found"]);
            return 0;
        }

        NSMutableArray<id<MTLRenderPipelineState>> *stashPipelines = [NSMutableArray array];
        id<MTLRenderPipelineState> slotsMergePipeline = nil;
        for (int slot = 0; slot <= MMC_FABULOUS_SLOT_COUNT; slot++) {
            BOOL merge = slot == MMC_FABULOUS_SLOT_COUNT;
            MTLRenderPipelineDescriptor *sd = [MTLRenderPipelineDescriptor new];
            sd.label = merge ? @"metalmc fabulous merge (slots)" : [NSString stringWithFormat:@"metalmc fabulous save %d", slot];
            sd.vertexFunction = [library newFunctionWithName:@"fabulous_vertex"];
            sd.fragmentFunction = [library newFunctionWithName:merge ? @"fabulous_slots_merge" : @"fabulous_stash"];
            sd.colorAttachments[0].pixelFormat = MTLPixelFormatBGRA8Unorm;
            sd.colorAttachments[1].pixelFormat = MTLPixelFormatR32Float;
            sd.colorAttachments[1].writeMask = merge ? MTLColorWriteMaskNone : MTLColorWriteMaskRed;
            sd.depthAttachmentPixelFormat = MTLPixelFormatDepth32Float;
            MMCSetSlotAttachments(sd);
            if (!merge) {
                sd.colorAttachments[2 + slot].writeMask = MTLColorWriteMaskAll;
            }
            id<MTLRenderPipelineState> state = (sd.vertexFunction && sd.fragmentFunction)
                ? [device newRenderPipelineStateWithDescriptor:sd error:&error] : nil;
            if (state == nil) {
                mmc_throw(env, [NSString stringWithFormat:@"Metal Fabulous slot pipeline failed: %@",
                                error ? error.localizedDescription : @"fabulous slot functions not found"]);
                return 0;
            }
            if (merge) {
                slotsMergePipeline = state;
            } else {
                [stashPipelines addObject:state];
            }
        }
        MTLDepthStencilDescriptor *always = [MTLDepthStencilDescriptor new];
        always.depthCompareFunction = MTLCompareFunctionAlways;
        always.depthWriteEnabled = YES;
        id<MTLDepthStencilState> alwaysWriteDepth = [device newDepthStencilStateWithDescriptor:always];
        always.depthWriteEnabled = NO;
        id<MTLDepthStencilState> alwaysNoDepth = [device newDepthStencilStateWithDescriptor:always];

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
        frame.translucentPipeline = pipelines[2];
        frame.mergedTranslucentPipeline = pipelines[3];
        frame.tileCopyPipeline = tileCopyPipeline;
        frame.fabulousPipeline = fabulousPipeline;
        frame.slotTerrainPipelines = @[ pipelines[4], pipelines[5], pipelines[6], pipelines[7] ];
        frame.stashPipelines = stashPipelines;
        frame.slotsMergePipeline = slotsMergePipeline;
        frame.alwaysWriteDepth = alwaysWriteDepth;
        frame.alwaysNoDepth = alwaysNoDepth;
        frame.worldRenderer = [[MMCWorldRenderer alloc] initWithDevice:device library:library];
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
    td.usage = MTLTextureUsageRenderTarget | MTLTextureUsageShaderRead | MTLTextureUsageShaderWrite;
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
        dd.usage = MTLTextureUsageRenderTarget | MTLTextureUsageShaderRead;   // read by the Fabulous merge
        dd.storageMode = MTLStorageModePrivate;
        id<MTLTexture> depth = [frame.device newTextureWithDescriptor:dd];
        if (depth == nil) {
            mmc_throw(env, @"depth texture creation failed");
            return;
        }
        depth.label = @"metalmc frame depth";

        for (int i = 0; i < kTargetCount; i++) {
            MMCTarget *target = frame.targets[i];

            // Translucent-pass images.
            IOSurfaceRef glDepthSurface = createSurface(width, height, 'L00f');
            IOSurfaceRef transSurface = createSurface(width, height, 'BGRA');
            IOSurfaceRef transDepthSurface = createSurface(width, height, 'L00f');
            id<MTLTexture> glDepthIn = glDepthSurface ? surfaceTexture(frame.device, glDepthSurface, MTLPixelFormatR32Float, width, height) : nil;
            id<MTLTexture> transColor = transSurface ? surfaceTexture(frame.device, transSurface, MTLPixelFormatBGRA8Unorm, width, height) : nil;
            id<MTLTexture> transDepthOut = transDepthSurface ? surfaceTexture(frame.device, transDepthSurface, MTLPixelFormatR32Float, width, height) : nil;
            jint tilesW = (jint)((width + kTileSize - 1) / kTileSize);
            jint tilesH = (jint)((height + kTileSize - 1) / kTileSize);
            IOSurfaceRef tileMaskSurface = createSurface(tilesW, tilesH, 'L00f');
            id<MTLTexture> tileMask = tileMaskSurface
                ? surfaceTexture(frame.device, tileMaskSurface, MTLPixelFormatR32Float, tilesW, tilesH) : nil;
            if (glDepthIn == nil || transColor == nil || transDepthOut == nil || tileMask == nil) {
                if (glDepthSurface) CFRelease(glDepthSurface);
                if (transSurface) CFRelease(transSurface);
                if (transDepthSurface) CFRelease(transDepthSurface);
                if (tileMaskSurface) CFRelease(tileMaskSurface);
                mmc_throw(env, [NSString stringWithFormat:@"translucent IOSurface creation failed for %dx%d", width, height]);
                return;
            }
            if (target.glDepthSurface != NULL) CFRelease(target.glDepthSurface);
            if (target.transSurface != NULL) CFRelease(target.transSurface);
            if (target.transDepthSurface != NULL) CFRelease(target.transDepthSurface);
            if (target.tileMaskSurface != NULL) CFRelease(target.tileMaskSurface);
            target.tileMaskSurface = tileMaskSurface;
            target.tileMask = tileMask;
            target.glDepthSurface = glDepthSurface;
            target.transSurface = transSurface;
            target.transDepthSurface = transDepthSurface;
            target.glDepthIn = glDepthIn;
            target.transColor = transColor;
            target.transDepthOut = transDepthOut;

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
        MTLTextureDescriptor *pc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatBGRA8Unorm
                                                                                       width:(NSUInteger)width
                                                                                      height:(NSUInteger)height
                                                                                   mipmapped:NO];
        pc.usage = MTLTextureUsageRenderTarget | MTLTextureUsageShaderRead;
        pc.storageMode = MTLStorageModePrivate;
        MTLTextureDescriptor *pd = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatR32Float
                                                                                       width:(NSUInteger)width
                                                                                      height:(NSUInteger)height
                                                                                   mipmapped:NO];
        pd.usage = MTLTextureUsageRenderTarget | MTLTextureUsageShaderRead;
        pd.storageMode = MTLStorageModePrivate;
        frame.transPrivColor = [frame.device newTextureWithDescriptor:pc];
        frame.transPrivDepth = [frame.device newTextureWithDescriptor:pd];
        if (frame.transPrivColor == nil || frame.transPrivDepth == nil) {
            mmc_throw(env, @"private translucent texture creation failed");
            return;
        }
        frame.transPrivColor.label = @"metalmc translucent color (private)";
        frame.transPrivDepth.label = @"metalmc translucent depth (private)";

        MTLTextureDescriptor *sd = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatR32Float
                                                                                       width:(NSUInteger)width
                                                                                      height:(NSUInteger)height
                                                                                   mipmapped:NO];
        sd.usage = MTLTextureUsageRenderTarget;
        sd.storageMode = MTLStorageModeMemoryless;
        id<MTLTexture> scratch = [frame.device newTextureWithDescriptor:sd];
        if (scratch == nil) {
            sd.storageMode = MTLStorageModePrivate;   // still never stored (DontCare), just backed by memory
            scratch = [frame.device newTextureWithDescriptor:sd];
        }
        if (scratch == nil) {
            mmc_throw(env, @"depth scratch texture creation failed");
            return;
        }
        scratch.label = @"metalmc depth out scratch (final pass)";
        frame.depthOutScratch = scratch;

        // Fabulous slots: on-chip only. Without memoryless support the layers go to images instead (nil).
        NSMutableArray<id<MTLTexture>> *slots = [NSMutableArray array];
        MTLTextureDescriptor *slotDesc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MMC_FABULOUS_SLOT_FORMAT
                                                                                            width:(NSUInteger)width
                                                                                           height:(NSUInteger)height
                                                                                        mipmapped:NO];
        slotDesc.usage = MTLTextureUsageRenderTarget;
        slotDesc.storageMode = MTLStorageModeMemoryless;
        for (int i = 0; i < MMC_FABULOUS_SLOT_COUNT; i++) {
            id<MTLTexture> slot = [frame.device newTextureWithDescriptor:slotDesc];
            if (slot == nil) {
                slots = nil;
                break;
            }
            slot.label = [NSString stringWithFormat:@"metalmc fabulous slot %d (on-chip)", i];
            [slots addObject:slot];
        }
        frame.slotTextures = slots;
        frame.layerColors = nil;   // Fabulous layers are made again at the new size when needed
        frame.layerDepths = nil;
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

// Attaches one target's IOSurfaces to GL texture names (GL_TEXTURE_RECTANGLE), in this order:
// color, depth, glDepthIn, transColor, transDepth, tileMask (the last one is tile-sized).
// Must be called on the render thread with Minecraft's GL context current.
// Returns 0 on success, otherwise the CGLError code (or -1 if no GL context is current / bad index).
// Leaves the GL_TEXTURE_RECTANGLE binding of the active unit as it was.
JNIEXPORT jint JNICALL JNI_FN(nativeFrameAttachGL)(JNIEnv *env, jclass cls, jlong framePtr, jint index,
                                                   jintArray glTextures) {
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
        jint names[6];
        if ((*env)->GetArrayLength(env, glTextures) < 6 || target.tileMaskSurface == NULL) {
            return -1;
        }
        (*env)->GetIntArrayRegion(env, glTextures, 0, 6, names);
        IOSurfaceRef surfaces[6] = { target.surface, target.depthSurface, target.glDepthSurface,
                                     target.transSurface, target.transDepthSurface, target.tileMaskSurface };
        BOOL isColor[6] = { YES, NO, NO, YES, NO, NO };
        CGLError err = kCGLNoError;
        for (int i = 0; i < 6 && err == kCGLNoError; i++) {
            GLsizei sw = i == 5 ? (GLsizei)IOSurfaceGetWidth(surfaces[i]) : w;
            GLsizei sh = i == 5 ? (GLsizei)IOSurfaceGetHeight(surfaces[i]) : h;
            err = isColor[i]
                ? attachSurface(ctx, (GLuint)names[i], surfaces[i], sw, sh, GL_RGBA8, GL_BGRA, GL_UNSIGNED_INT_8_8_8_8_REV)
                : attachSurface(ctx, (GLuint)names[i], surfaces[i], sw, sh, GL_R32F, GL_RED, GL_FLOAT);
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
        // Queued animation frames referred to the old atlas; the fresh copy already contains them.
        frame.pendingAtlasBytes = [NSMutableData data];
        frame.pendingAtlasRegions = [NSMutableData data];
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

// Queues one animated-sprite frame (one mip level) for the block atlas. The source is RGBA8 memory of a
// NativeImage: `srcPixels` points at pixel (0,0), rows are `srcStride` pixels wide, and the region starts
// at (srcX, srcY). The pixels are copied now (Java may change the image afterwards).
// Returns false if the queue is full (caller should re-copy the whole atlas) or the region is invalid.
JNIEXPORT jboolean JNICALL JNI_FN(nativeFrameQueueAtlasRegion)(JNIEnv *env, jclass cls, jlong framePtr, jint level,
                                                               jint dstX, jint dstY, jint width, jint height,
                                                               jlong srcPixels, jint srcStride, jint srcX, jint srcY) {
    @autoreleasepool {
        MMCFrame *frame = MMC_OBJ(MMCFrame *, framePtr);
        id<MTLTexture> atlas = frame.blockAtlas;
        if (atlas == nil || srcPixels == 0 || width <= 0 || height <= 0 || level < 0
                || (NSUInteger)level >= atlas.mipmapLevelCount || dstX < 0 || dstY < 0 || srcX < 0 || srcY < 0
                || srcX + width > srcStride) {
            return JNI_FALSE;
        }
        NSUInteger levelWidth = MAX((NSUInteger)1, atlas.width >> level);
        NSUInteger levelHeight = MAX((NSUInteger)1, atlas.height >> level);
        if ((NSUInteger)(dstX + width) > levelWidth || (NSUInteger)(dstY + height) > levelHeight) {
            return JNI_FALSE;
        }
        NSUInteger rowBytes = (NSUInteger)width * 4;
        if (frame.pendingAtlasBytes.length + rowBytes * (NSUInteger)height > kMaxPendingAtlasBytes) {
            return JNI_FALSE;
        }
        MMCAtlasRegion region = {
            (uint32_t)level, (uint32_t)dstX, (uint32_t)dstY, (uint32_t)width, (uint32_t)height,
            (uint64_t)frame.pendingAtlasBytes.length,
        };
        const uint8_t *src = (const uint8_t *)(intptr_t)srcPixels;
        for (jint row = 0; row < height; row++) {
            const uint8_t *line = src + ((size_t)(srcY + row) * (size_t)srcStride + (size_t)srcX) * 4;
            [frame.pendingAtlasBytes appendBytes:line length:rowBytes];
        }
        [frame.pendingAtlasRegions appendBytes:&region length:sizeof(region)];
        return JNI_TRUE;
    }
}

// Encodes queued animated-texture updates as a blit into the atlas, then clears the queue.
static void encodeAtlasUpdates(MMCFrame *frame, id<MTLCommandBuffer> cb) {
    NSUInteger count = frame.pendingAtlasRegions.length / sizeof(MMCAtlasRegion);
    if (count == 0 || frame.blockAtlas == nil) {
        return;
    }
    id<MTLBuffer> staging = [frame.device newBufferWithBytes:frame.pendingAtlasBytes.bytes
                                                      length:frame.pendingAtlasBytes.length
                                                     options:MTLResourceStorageModeShared];
    const MMCAtlasRegion *regions = frame.pendingAtlasRegions.bytes;
    id<MTLBlitCommandEncoder> blit = [cb blitCommandEncoder];
    blit.label = @"metalmc animated textures";
    for (NSUInteger i = 0; i < count; i++) {
        const MMCAtlasRegion *r = &regions[i];
        [blit copyFromBuffer:staging
                sourceOffset:(NSUInteger)r->offset
           sourceBytesPerRow:(NSUInteger)r->width * 4
         sourceBytesPerImage:(NSUInteger)r->width * r->height * 4
                  sourceSize:MTLSizeMake(r->width, r->height, 1)
                   toTexture:frame.blockAtlas
            destinationSlice:0
            destinationLevel:r->level
           destinationOrigin:MTLOriginMake(r->x, r->y, 0)];
    }
    [blit endEncoding];
    frame.pendingAtlasBytes.length = 0;
    frame.pendingAtlasRegions.length = 0;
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

static id<MTLRenderPipelineState> pipelineForPass(MMCFrame *frame, uint32_t pass, BOOL slots) {
    if (slots) {
        return frame.slotTerrainPipelines[MIN(pass, 3u)];
    }
    switch (pass) {
        case 0: return frame.solidPipeline;
        case 1: return frame.cutoutPipeline;
        case 2: return frame.translucentPipeline;
        default: return frame.mergedTranslucentPipeline;
    }
}

// Shared encoder state for all terrain draws.
static void setTerrainStateWith(MMCFrame *frame, id<MTLRenderCommandEncoder> enc, const float *uniforms,
                                id<MTLTexture> lightmap, id<MTLTexture> atlas) {
    [enc setDepthStencilState:frame.depthLessEqualWrite];
    // Back-face culling like Minecraft's terrain render types. Required, not just an optimisation:
    // plants (cross models) are made of coplanar front/back quad pairs that z-fight without it.
    // Metal's NDC matches OpenGL's (y up), so OpenGL's counter-clockwise front faces carry over.
    [enc setFrontFacingWinding:MTLWindingCounterClockwise];
    [enc setCullMode:MTLCullModeBack];
    [enc setDepthBias:0 slopeScale:0 clamp:0];  // a captured world draw before may have set polygon offset
    [enc setVertexBytes:uniforms length:28 * sizeof(float) atIndex:1];
    [enc setFragmentBytes:uniforms length:28 * sizeof(float) atIndex:1];
    [enc setVertexTexture:lightmap atIndex:0];
    [enc setFragmentTexture:atlas atIndex:0];
}

static void setTerrainState(MMCFrame *frame, MMCTarget *target, id<MTLRenderCommandEncoder> enc, const float *uniforms) {
    setTerrainStateWith(frame, enc, uniforms, target.lightmap, frame.blockAtlas);
}

// Encodes the draw list, switching pipelines when the pass changes (draws are sorted by pass).
static void encodeDrawsWith(MMCFrame *frame, id<MTLRenderCommandEncoder> enc, const MMCDraw *draws, jint drawCount,
                            id<MTLBuffer> quadIndices, BOOL slots) {
    uint32_t currentPass = UINT32_MAX;
    for (jint i = 0; i < drawCount; i++) {
        const MMCDraw *d = &draws[i];
        if (d->quadCount == 0 || d->buffer == 0) {
            continue;
        }
        if (d->pass != currentPass) {
            currentPass = d->pass;
            [enc setRenderPipelineState:pipelineForPass(frame, currentPass, slots)];
        }
        id<MTLBuffer> vertices = (__bridge id<MTLBuffer>)(void *)(uintptr_t)d->buffer;
        [enc setVertexBuffer:vertices offset:(NSUInteger)d->firstVertex * kVertexStride atIndex:0];
        [enc setVertexBytes:d->offset length:sizeof(d->offset) atIndex:2];
        [enc drawIndexedPrimitives:MTLPrimitiveTypeTriangle
                        indexCount:(NSUInteger)d->quadCount * 6
                         indexType:MTLIndexTypeUInt32
                       indexBuffer:quadIndices
                 indexBufferOffset:0];
    }
}

static void encodeDraws(MMCFrame *frame, id<MTLRenderCommandEncoder> enc, const MMCDraw *draws, jint drawCount,
                        BOOL slots) {
    encodeDrawsWith(frame, enc, draws, drawCount, frame.quadIndices, slots);
}

// Common checks for the draw functions. Returns an error message or nil.
static NSString *validateDraw(MMCFrame *frame, jint index, JNIEnv *env, jobject drawList, jint drawCount,
                              const MMCDraw **outDraws) {
    NSString *asyncError = frame.lastAsyncError;
    if (asyncError != nil) {
        return asyncError;
    }
    if (index < 0 || index >= kTargetCount) {
        return @"bad target index";
    }
    MMCTarget *target = frame.targets[index];
    if (target.color == nil || target.depthOut == nil || target.transColor == nil || frame.depth == nil
            || frame.transPrivColor == nil) {
        return @"frame has no textures (resize not called)";
    }
    if (frame.blockAtlas == nil) {
        return @"block atlas not uploaded";
    }
    const MMCDraw *draws = (*env)->GetDirectBufferAddress(env, drawList);
    jlong capacity = (*env)->GetDirectBufferCapacity(env, drawList);
    if (drawCount > 0 && (draws == NULL || capacity < (jlong)drawCount * (jlong)sizeof(MMCDraw))) {
        return @"draw list buffer too small or not direct";
    }
    NSUInteger maxQuads = 0;
    for (jint i = 0; i < drawCount; i++) {
        maxQuads = MAX(maxQuads, (NSUInteger)draws[i].quadCount);
    }
    if (![frame ensureQuadIndices:maxQuads]) {
        return [NSString stringWithFormat:@"could not allocate quad indices for %lu quads", (unsigned long)maxQuads];
    }
    *outDraws = draws;
    return nil;
}

// Commits, waits per syncMode, and reports timings (CPU encode, CPU wait, latest GPU time).
static NSString *commitAndWait(MMCFrame *frame, id<MTLCommandBuffer> cb, jint syncMode, BOOL translucent,
                               uint64_t tStart, JNIEnv *env, jfloatArray timings) {
    __weak MMCFrame *weakFrame = frame;
    [cb addCompletedHandler:^(id<MTLCommandBuffer> done) {
        MMCFrame *f = weakFrame;
        if (f == nil) {
            return;
        }
        if (done.status == MTLCommandBufferStatusCompleted) {
            float ms = (float)((done.GPUEndTime - done.GPUStartTime) * 1000.0);
            if (translucent) {
                f.lastTranslucentGpuMillis = ms;
            } else {
                f.lastGpuMillis = ms;
            }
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
        translucent ? frame.lastTranslucentGpuMillis : frame.lastGpuMillis,
    };
    (*env)->SetFloatArrayRegion(env, timings, 0, 3, t);
    if (syncMode != 1 && cb.status != MTLCommandBufferStatusCompleted) {
        return [NSString stringWithFormat:@"command buffer failed: %@", cb.error.localizedDescription];
    }
    return nil;
}

// Encodes the captured world draws [from, to). Returns nil or an error message.
static NSString *encodeWorld(MMCFrame *frame, MMCTarget *target, id<MTLRenderCommandEncoder> enc,
                             const MMCWorldDraw *world, jint from, jint to, BOOL slots, id<MTLBuffer> staging) {
    if (to <= from) {
        return nil;
    }
    frame.worldRenderer.slotLayout = slots;
    return [frame.worldRenderer encodeDraws:world + from count:to - from staging:staging
                                quadIndices:frame.quadIndices quadCapacity:frame.quadIndexCapacity
                                   lightmap:target.lightmap blockAtlas:frame.blockAtlas
                                 screenSize:simd_make_float2((float)frame.width, (float)frame.height)
                                    encoder:enc];
}

// Encodes the world draws in [from, to) of one Fabulous layer, in capture order (all of them if not Fabulous).
static NSString *encodeWorldLayer(MMCFrame *frame, MMCTarget *target, id<MTLRenderCommandEncoder> enc,
                                  const MMCWorldDraw *world, jint from, jint to, uint32_t layer, BOOL fabulous,
                                  BOOL slots, id<MTLBuffer> staging) {
    if (!fabulous) {
        return encodeWorld(frame, target, enc, world, from, to, slots, staging);
    }
    NSMutableData *selected = [NSMutableData data];
    for (jint i = from; i < to; i++) {
        if (world[i].layer == layer) {
            [selected appendBytes:&world[i] length:sizeof(MMCWorldDraw)];
        }
    }
    jint count = (jint)(selected.length / sizeof(MMCWorldDraw));
    return count > 0 ? encodeWorld(frame, target, enc, selected.bytes, 0, count, slots, staging) : nil;
}

static BOOL ensureFabulousLayers(MMCFrame *frame) {
    if (frame.layerColors != nil) {
        return YES;
    }
    NSMutableArray *colors = [NSMutableArray array];
    NSMutableArray *depths = [NSMutableArray array];
    for (int i = 0; i < MMC_LAYER_COUNT - 1; i++) {
        MTLTextureDescriptor *cd = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatBGRA8Unorm
                                                                                       width:frame.width
                                                                                      height:frame.height
                                                                                   mipmapped:NO];
        cd.usage = MTLTextureUsageRenderTarget | MTLTextureUsageShaderRead;
        cd.storageMode = MTLStorageModePrivate;
        MTLTextureDescriptor *dd = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatDepth32Float
                                                                                       width:frame.width
                                                                                      height:frame.height
                                                                                   mipmapped:NO];
        dd.usage = MTLTextureUsageRenderTarget | MTLTextureUsageShaderRead;
        dd.storageMode = MTLStorageModePrivate;
        id<MTLTexture> color = [frame.device newTextureWithDescriptor:cd];
        id<MTLTexture> depth = [frame.device newTextureWithDescriptor:dd];
        if (color == nil || depth == nil) {
            return NO;
        }
        color.label = [NSString stringWithFormat:@"metalmc fabulous layer %d color", i + 1];
        depth.label = [NSString stringWithFormat:@"metalmc fabulous layer %d depth", i + 1];
        [colors addObject:color];
        [depths addObject:depth];
    }
    frame.layerColors = colors;
    frame.layerDepths = depths;
    return YES;
}

// Fabulous graphics (milestone 8.7), after the main pass (whose depth must be stored): draws each non-empty
// layer into its own color + depth image and merges them into target.color, far to near.
// Like Minecraft, the translucent, item entity and particle layers start from the main layer's depth;
// weather and clouds start empty. The translucent terrain (transDraws) goes first into the translucent layer.
// The layers other than main that have something to draw: bit (layer - 1).
static uint32_t activeFabulousLayers(const MMCWorldDraw *world, jint worldCount, jint transCount) {
    uint32_t active = transCount > 0 ? 1u : 0u;
    for (jint i = 0; i < worldCount; i++) {
        if (world[i].layer > MMC_LAYER_MAIN && world[i].layer < MMC_LAYER_COUNT) {
            active |= 1u << (world[i].layer - 1);
        }
    }
    return active;
}

static NSString *encodeFabulous(MMCFrame *frame, MMCTarget *target, id<MTLCommandBuffer> cb,
                                const MMCWorldDraw *world, jint worldCount, id<MTLBuffer> staging,
                                const MMCDraw *transDraws, jint transCount, const float *uniforms) {
    uint32_t active = activeFabulousLayers(world, worldCount, transCount);
    if (active == 0) {
        return nil;
    }
    if (!ensureFabulousLayers(frame)) {
        return @"could not allocate the Fabulous layer images";
    }
    id<MTLBlitCommandEncoder> blit = nil;
    for (uint32_t layer = MMC_LAYER_TRANSLUCENT; layer <= MMC_LAYER_PARTICLES; layer++) {
        if (active & (1u << (layer - 1))) {
            if (blit == nil) {
                blit = [cb blitCommandEncoder];
            }
            [blit copyFromTexture:frame.depth toTexture:frame.layerDepths[layer - 1]];
        }
    }
    [blit endEncoding];

    for (uint32_t layer = MMC_LAYER_TRANSLUCENT; layer < MMC_LAYER_COUNT; layer++) {
        if (!(active & (1u << (layer - 1)))) {
            continue;
        }
        BOOL startsFromMain = layer <= MMC_LAYER_PARTICLES;
        MTLRenderPassDescriptor *pass = [MTLRenderPassDescriptor renderPassDescriptor];
        pass.colorAttachments[0].texture = frame.layerColors[layer - 1];
        pass.colorAttachments[0].loadAction = MTLLoadActionClear;
        pass.colorAttachments[0].clearColor = MTLClearColorMake(0, 0, 0, 0);
        pass.colorAttachments[0].storeAction = MTLStoreActionStore;
        pass.colorAttachments[1].texture = frame.depthOutScratch;   // the pipelines' depth output: unused here
        pass.colorAttachments[1].loadAction = MTLLoadActionDontCare;
        pass.colorAttachments[1].storeAction = MTLStoreActionDontCare;
        pass.depthAttachment.texture = frame.layerDepths[layer - 1];
        pass.depthAttachment.loadAction = startsFromMain ? MTLLoadActionLoad : MTLLoadActionClear;
        pass.depthAttachment.clearDepth = 1.0;
        pass.depthAttachment.storeAction = MTLStoreActionStore;
        id<MTLRenderCommandEncoder> enc = [cb renderCommandEncoderWithDescriptor:pass];
        enc.label = [NSString stringWithFormat:@"metalmc fabulous layer %u", layer];
        NSString *problem = nil;
        if (layer == MMC_LAYER_TRANSLUCENT && transCount > 0) {
            setTerrainState(frame, target, enc, uniforms);
            encodeDraws(frame, enc, transDraws, transCount, NO);
        }
        problem = encodeWorldLayer(frame, target, enc, world, 0, worldCount, layer, YES, NO, staging);
        [enc endEncoding];
        if (problem != nil) {
            return problem;
        }
    }

    MTLRenderPassDescriptor *merge = [MTLRenderPassDescriptor renderPassDescriptor];
    merge.colorAttachments[0].texture = target.color;
    merge.colorAttachments[0].loadAction = MTLLoadActionLoad;
    merge.colorAttachments[0].storeAction = MTLStoreActionStore;
    id<MTLRenderCommandEncoder> enc = [cb renderCommandEncoderWithDescriptor:merge];
    enc.label = @"metalmc fabulous merge";
    [enc setRenderPipelineState:frame.fabulousPipeline];
    [enc setFragmentTexture:frame.depth atIndex:0];
    for (NSUInteger i = 0; i < frame.layerColors.count; i++) {
        [enc setFragmentTexture:frame.layerColors[i] atIndex:1 + i];
        [enc setFragmentTexture:frame.layerDepths[i] atIndex:6 + i];
    }
    [enc setFragmentBytes:&active length:sizeof(active) atIndex:0];
    [enc drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
    [enc endEncoding];
    return nil;
}

// Fabulous layers on-chip: can this frame use a pass with the slot attachments?
static BOOL slotsAvailable(MMCFrame *frame) {
    return frame.slotTextures.count == MMC_FABULOUS_SLOT_COUNT && frame.stashPipelines.count == MMC_FABULOUS_SLOT_COUNT;
}

static void addSlotAttachments(MMCFrame *frame, MTLRenderPassDescriptor *pass) {
    for (int i = 0; i < MMC_FABULOUS_SLOT_COUNT; i++) {
        pass.colorAttachments[2 + i].texture = frame.slotTextures[i];
        pass.colorAttachments[2 + i].loadAction = MTLLoadActionDontCare;
        pass.colorAttachments[2 + i].storeAction = MTLStoreActionDontCare;
    }
}

// Saves the layer in attachments 0/1 into its slot and readies them for the next layer (fabulous_stash).
static void encodeStash(MMCFrame *frame, id<MTLRenderCommandEncoder> enc, uint32_t savedLayer, BOOL nextStartsEmpty) {
    uint32_t params[2] = { savedLayer == MMC_LAYER_MAIN ? 1u : 0u, nextStartsEmpty ? 1u : 0u };
    [enc setRenderPipelineState:frame.stashPipelines[savedLayer]];
    [enc setDepthStencilState:frame.alwaysWriteDepth];
    [enc setCullMode:MTLCullModeNone];
    [enc setDepthBias:0 slopeScale:0 clamp:0];
    [enc setFragmentBytes:params length:sizeof(params) atIndex:0];
    [enc drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
}

// Fabulous graphics with the layers on-chip (milestone 8.8), at the end of the main pass (which has the slot
// attachments): the main layer is saved into slot 0, then each non-empty layer is drawn in attachments 0/1
// and the depth buffer, starting from transparent black and the main depth (translucent, item entities,
// particles) or empty depth (weather, clouds) like Minecraft's layer targets, and saved into its slot. Finally
// attachment 1 and the depth buffer get the main depth back and the slots are merged into attachment 0.
static NSString *encodeFabulousSlots(MMCFrame *frame, MMCTarget *target, id<MTLRenderCommandEncoder> enc,
                                     const MMCWorldDraw *world, jint worldCount, id<MTLBuffer> staging,
                                     const MMCDraw *transDraws, jint transCount, const float *uniforms) {
    uint32_t active = activeFabulousLayers(world, worldCount, transCount);
    if (active == 0) {
        return nil;
    }
    uint32_t current = MMC_LAYER_MAIN;
    for (uint32_t layer = MMC_LAYER_TRANSLUCENT; layer < MMC_LAYER_COUNT; layer++) {
        if (!(active & (1u << (layer - 1)))) {
            continue;
        }
        encodeStash(frame, enc, current, layer >= MMC_LAYER_WEATHER);
        if (layer == MMC_LAYER_TRANSLUCENT && transCount > 0) {
            setTerrainState(frame, target, enc, uniforms);
            encodeDraws(frame, enc, transDraws, transCount, YES);
        }
        NSString *problem = encodeWorldLayer(frame, target, enc, world, 0, worldCount, layer, YES, YES, staging);
        if (problem != nil) {
            return problem;
        }
        current = layer;
    }
    encodeStash(frame, enc, current, NO);
    [enc setRenderPipelineState:frame.slotsMergePipeline];
    [enc setDepthStencilState:frame.alwaysNoDepth];
    [enc setFragmentBytes:&active length:sizeof(active) atIndex:0];
    [enc drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
    return nil;
}

// Reads the captured world draw records and copies their vertex data into a Metal buffer.
static NSString *loadWorld(MMCFrame *frame, JNIEnv *env, jobject worldDraws, jint worldCount, jobject worldStaging,
                           jint stagingLength, const MMCWorldDraw **outWorld, id<MTLBuffer> *outStaging) {
    *outWorld = NULL;
    *outStaging = nil;
    if (worldCount <= 0) {
        return nil;
    }
    const MMCWorldDraw *world = (*env)->GetDirectBufferAddress(env, worldDraws);
    jlong worldCapacity = (*env)->GetDirectBufferCapacity(env, worldDraws);
    if (world == NULL || worldCapacity < (jlong)worldCount * (jlong)sizeof(MMCWorldDraw)) {
        return @"world draw buffer too small or not direct";
    }
    NSUInteger worldQuads = 0;
    for (jint i = 0; i < worldCount; i++) {
        if (world[i].mode == MMC_WORLD_QUADS) {
            worldQuads = MAX(worldQuads, (NSUInteger)world[i].vertexCount / 4);
        }
    }
    if (![frame ensureQuadIndices:worldQuads]) {
        return @"could not allocate quad indices for world draws";
    }
    if (stagingLength > 0) {
        const void *bytes = (*env)->GetDirectBufferAddress(env, worldStaging);
        if (bytes == NULL || (*env)->GetDirectBufferCapacity(env, worldStaging) < stagingLength) {
            return @"world staging buffer too small or not direct";
        }
        *outStaging = [frame.device newBufferWithBytes:bytes length:(NSUInteger)stagingLength
                                               options:MTLResourceStorageModeShared];
    }
    *outWorld = world;
    return nil;
}

// Drops an early pass that was never flushed (interrupted frame): waits for the worker, ends the encoders,
// and releases the command buffer without committing it.
static void abandonEarly(MMCFrame *frame) {
    if (frame.pendingEncoder == nil) {
        return;
    }
    dispatch_group_wait(frame.terrainGroup, DISPATCH_TIME_FOREVER);
    [frame.pendingEncoder endEncoding];
    frame.pendingEncoder = nil;
    frame.pendingCommandBuffer = nil;
    frame.pendingRetained = nil;
}

// Starts the opaque pass at Sodium's SOLID pass (milestone 8.5): encodes the sky now (render thread) and the
// opaque terrain on a worker thread, while Minecraft goes on with entities etc. nativeFrameDrawTerrain then
// waits for the worker, adds the world draws captured since and the translucent terrain, and commits.
// Whether depth is stored (separate translucent pass / mid-frame flush) or not (final pass) is decided then.
//   drawList: the opaqueDrawCount solid/cutout draws (copied; the Java buffer may change afterwards)
//   worldDraws / worldBeforeTerrain / worldStaging / stagingLength: the sky draws captured so far
//   clearColor: as for nativeFrameDrawTerrain
// Returns null on success or an error message.
JNIEXPORT jstring JNICALL JNI_FN(nativeFrameBeginTerrain)(JNIEnv *env, jclass cls, jlong framePtr, jint index,
                                                          jfloatArray uniforms, jobject drawList, jint opaqueDrawCount,
                                                          jobject worldDraws, jint worldBeforeTerrain,
                                                          jobject worldStaging, jint stagingLength,
                                                          jfloatArray clearColor, jint fabulousMode) {
    @autoreleasepool {
        uint64_t tStart = clock_gettime_nsec_np(CLOCK_UPTIME_RAW);
        MMCFrame *frame = MMC_OBJ(MMCFrame *, framePtr);
        abandonEarly(frame);
        const MMCDraw *draws = NULL;
        NSString *problem = validateDraw(frame, index, env, drawList, opaqueDrawCount, &draws);
        if (problem != nil) {
            return mmc_jstring(env, problem);
        }
        const MMCWorldDraw *world = NULL;
        id<MTLBuffer> staging = nil;
        problem = loadWorld(frame, env, worldDraws, worldBeforeTerrain, worldStaging, stagingLength, &world, &staging);
        if (problem != nil) {
            return mmc_jstring(env, problem);
        }
        MMCTarget *target = frame.targets[index];
        float clear[4];
        (*env)->GetFloatArrayRegion(env, clearColor, 0, 4, clear);
        NSMutableData *uniformData = [NSMutableData dataWithLength:28 * sizeof(float)];
        (*env)->GetFloatArrayRegion(env, uniforms, 0, 28, uniformData.mutableBytes);
        jint opaque = MAX(0, opaqueDrawCount);
        NSData *drawData = [NSData dataWithBytes:draws length:(NSUInteger)opaque * sizeof(MMCDraw)];
        // Keep the vertex buffers alive until the worker has encoded them (the command buffer retains them
        // from then on); Java may release a section's buffer meanwhile.
        NSMutableArray *retained = [NSMutableArray array];
        uint64_t previous = 0;
        for (jint i = 0; i < opaque; i++) {
            if (draws[i].buffer != 0 && draws[i].buffer != previous) {
                previous = draws[i].buffer;
                [retained addObject:(__bridge id)(void *)(uintptr_t)previous];
            }
        }

        MTLRenderPassDescriptor *pass = [MTLRenderPassDescriptor renderPassDescriptor];
        pass.colorAttachments[0].texture = target.color;
        pass.colorAttachments[0].loadAction = MTLLoadActionClear;
        pass.colorAttachments[0].clearColor = MTLClearColorMake(clear[0], clear[1], clear[2], clear[3]);
        pass.colorAttachments[0].storeAction = MTLStoreActionStore;
        pass.colorAttachments[1].texture = target.depthOut;
        pass.colorAttachments[1].loadAction = MTLLoadActionClear;
        pass.colorAttachments[1].clearColor = MTLClearColorMake(1.0, 0, 0, 0);
        pass.colorAttachments[1].storeAction = MTLStoreActionUnknown;   // set at the flush
        pass.depthAttachment.texture = frame.depth;
        pass.depthAttachment.loadAction = MTLLoadActionClear;
        pass.depthAttachment.clearDepth = 1.0;
        pass.depthAttachment.storeAction = MTLStoreActionUnknown;
        BOOL slots = fabulousMode == 2 && slotsAvailable(frame);
        if (slots) {
            addSlotAttachments(frame, pass);
        }

        id<MTLCommandBuffer> cb = [frame.queue commandBuffer];
        cb.label = @"metalmc world";
        encodeAtlasUpdates(frame, cb);
        id<MTLParallelRenderCommandEncoder> parallel = [cb parallelRenderCommandEncoderWithDescriptor:pass];
        // Sub-encoders run in creation order: sky, terrain, then the flush's rest.
        id<MTLRenderCommandEncoder> sky = [parallel renderCommandEncoder];
        NSString *worldError = encodeWorld(frame, target, sky, world, 0, MAX(0, worldBeforeTerrain), slots, staging);
        [sky endEncoding];
        if (worldError != nil) {
            [parallel endEncoding];
            return mmc_jstring(env, worldError);
        }
        id<MTLRenderCommandEncoder> terrain = [parallel renderCommandEncoder];

        if (frame.terrainQueue == nil) {
            dispatch_queue_attr_t attr = dispatch_queue_attr_make_with_qos_class(DISPATCH_QUEUE_SERIAL,
                                                                                QOS_CLASS_USER_INTERACTIVE, 0);
            frame.terrainQueue = dispatch_queue_create("metalmc.terrain", attr);
            frame.terrainGroup = dispatch_group_create();
        }
        id<MTLTexture> lightmap = target.lightmap;
        id<MTLTexture> atlas = frame.blockAtlas;
        id<MTLBuffer> quadIndices = frame.quadIndices;   // validateDraw sized it for these draws
        dispatch_group_async(frame.terrainGroup, frame.terrainQueue, ^{
            uint64_t w0 = clock_gettime_nsec_np(CLOCK_UPTIME_RAW);
            setTerrainStateWith(frame, terrain, uniformData.bytes, lightmap, atlas);
            encodeDrawsWith(frame, terrain, drawData.bytes, opaque, quadIndices, slots);
            [terrain endEncoding];
            frame.lastWorkerMillis = (float)((clock_gettime_nsec_np(CLOCK_UPTIME_RAW) - w0) / 1.0e6);
        });
        frame.pendingCommandBuffer = cb;
        frame.pendingEncoder = parallel;
        frame.pendingRetained = retained;
        frame.pendingIndex = index;
        frame.pendingSlots = slots;
        frame.pendingBeginNanos = clock_gettime_nsec_np(CLOCK_UPTIME_RAW) - tStart;
        return NULL;
    }
}

// The flush of an early pass: same parameters as nativeFrameDrawTerrain (uniforms and clearColor were given
// to nativeFrameBeginTerrain; world draws before worldBeforeTerrain are already encoded).
static jstring finishEarly(JNIEnv *env, MMCFrame *frame, jint index, jint syncMode, jfloatArray uniforms,
                           jobject drawList, jint drawCount,
                           jint opaqueDrawCount, jobject worldDraws, jint worldCount, jint worldBeforeTerrain,
                           jint worldBeforeTranslucent, jobject worldStaging, jint stagingLength, jboolean finalPass,
                           jint fabulousMode, jfloatArray timings, uint64_t tStart) {
    BOOL fabulous = fabulousMode != 0;
    BOOL slots = frame.pendingSlots;
    uint64_t tWait = clock_gettime_nsec_np(CLOCK_UPTIME_RAW);
    dispatch_group_wait(frame.terrainGroup, DISPATCH_TIME_FOREVER);
    uint64_t waitedWorker = clock_gettime_nsec_np(CLOCK_UPTIME_RAW) - tWait;
    id<MTLCommandBuffer> cb = frame.pendingCommandBuffer;
    id<MTLParallelRenderCommandEncoder> parallel = frame.pendingEncoder;
    uint64_t beginNanos = frame.pendingBeginNanos;
    frame.pendingCommandBuffer = nil;
    frame.pendingEncoder = nil;
    frame.pendingRetained = nil;

    const MMCDraw *draws = NULL;
    NSString *problem = validateDraw(frame, index, env, drawList, drawCount, &draws);
    const MMCWorldDraw *world = NULL;
    id<MTLBuffer> staging = nil;
    if (problem == nil) {
        problem = loadWorld(frame, env, worldDraws, worldCount, worldStaging, stagingLength, &world, &staging);
    }
    if (problem == nil) {
        MMCTarget *target = frame.targets[index];
        jint before = MAX(0, MIN(worldBeforeTerrain, worldCount));
        jint beforeTrans = MAX(before, MIN(worldBeforeTranslucent, worldCount));
        jint opaque = MAX(0, MIN(opaqueDrawCount, drawCount));
        id<MTLRenderCommandEncoder> enc = [parallel renderCommandEncoder];
        problem = encodeWorldLayer(frame, target, enc, world, before, beforeTrans, MMC_LAYER_MAIN, fabulous, slots,
                                   staging);
        // Same uniforms as the opaque terrain: the camera is captured again at TRANSLUCENT but unchanged.
        float frameUniforms[28];
        (*env)->GetFloatArrayRegion(env, uniforms, 0, 28, frameUniforms);
        if (problem == nil && drawCount > opaque && !fabulous) {
            setTerrainState(frame, target, enc, frameUniforms);
            encodeDraws(frame, enc, draws + opaque, drawCount - opaque, slots);
        }
        if (problem == nil) {
            problem = encodeWorldLayer(frame, target, enc, world, beforeTrans, worldCount, MMC_LAYER_MAIN, fabulous,
                                       slots, staging);
        }
        if (problem == nil && fabulous && slots) {
            problem = encodeFabulousSlots(frame, target, enc, world, worldCount, staging, draws + opaque,
                                          drawCount - opaque, frameUniforms);
        }
        [enc endEncoding];
        MTLStoreAction store = finalPass ? MTLStoreActionDontCare : MTLStoreActionStore;
        [parallel setColorStoreAction:store atIndex:1];
        // Fabulous layers in images read the main depth buffer after the pass.
        [parallel setDepthStoreAction:fabulous && !slots ? MTLStoreActionStore : store];
        [parallel endEncoding];
        if (problem == nil && fabulous && !slots) {
            problem = encodeFabulous(frame, target, cb, world, worldCount, staging, draws + opaque,
                                     drawCount - opaque, frameUniforms);
        }
    } else {
        MTLStoreAction store = finalPass ? MTLStoreActionDontCare : MTLStoreActionStore;
        [parallel setColorStoreAction:store atIndex:1];
        [parallel setDepthStoreAction:store];
        [parallel endEncoding];
    }
    if (problem != nil) {
        return mmc_jstring(env, problem);
    }
    // Report render-thread time only: the begin call plus this one, minus waiting for the worker.
    NSString *error = commitAndWait(frame, cb, syncMode, NO, tStart - beginNanos + waitedWorker, env, timings);
    if ((*env)->GetArrayLength(env, timings) >= 5) {
        float extra[2] = { frame.lastWorkerMillis, (float)(waitedWorker / 1.0e6) };
        (*env)->SetFloatArrayRegion(env, timings, 3, 2, extra);
    }
    return error != nil ? mmc_jstring(env, error) : NULL;
}

// Draws the opaque world into target `index` and waits according to `syncMode` (see top of file):
// first the captured world draws (milestone 8: the sky) in OpenGL's order, then the terrain.
//   uniforms: 28 floats = FrameUniforms in terrain.metal (view-projection column-major with
//             Metal's 0..1 depth range, texCoordShrink, fog parameters; see the shader)
//   drawList: direct ByteBuffer of drawCount MMCDraw entries; the first opaqueDrawCount are solid/cutout,
//             the rest translucent terrain drawn in this same pass (pass 3, milestone 8.2c)
//   worldDraws / worldCount: direct ByteBuffer of MMCWorldDraw records (world.h); the first
//             worldBeforeTerrain of them (the sky) are drawn before the terrain, the ones up to
//             worldBeforeTranslucent (entities, ...) after the opaque terrain, the rest after the translucent
//   worldStaging / stagingLength: vertex data of the captured immediate draws
//   clearColor: 4 floats; alpha 1 when Metal draws the whole background (sky captured), else 0
//   finalPass: nothing after this pass needs the world's depth in OpenGL (end of the level): depthOut is
//             not written and the depth buffer not stored; only the color image is valid
//   fabulousMode: 0 = not Fabulous; else Fabulous graphics (milestone 8.7): world draws carry a layer; only MAIN
//             ones (and no translucent terrain) go into the main pass's own drawing, the other layers are drawn
//             and merged after it: 1 = in separate images (encodeFabulous), 2 = on-chip in the same pass
//             (encodeFabulousSlots, milestone 8.8; falls back to 1 if the GPU can't)
//   timings:  out, 3 floats in milliseconds: CPU encode+commit, CPU wait, GPU execution (most recent known)
// Returns null on success or an error message.
JNIEXPORT jstring JNICALL JNI_FN(nativeFrameDrawTerrain)(JNIEnv *env, jclass cls, jlong framePtr, jint index,
                                                         jint syncMode, jfloatArray uniforms, jobject drawList,
                                                         jint drawCount, jint opaqueDrawCount,
                                                         jobject worldDraws, jint worldCount,
                                                         jint worldBeforeTerrain, jint worldBeforeTranslucent,
                                                         jobject worldStaging, jint stagingLength,
                                                         jfloatArray clearColor, jboolean finalPass,
                                                         jint fabulousMode, jfloatArray timings) {
    @autoreleasepool {
        uint64_t tStart = clock_gettime_nsec_np(CLOCK_UPTIME_RAW);
        MMCFrame *frame = MMC_OBJ(MMCFrame *, framePtr);
        if (frame.pendingEncoder != nil) {
            if (frame.pendingIndex == index) {
                return finishEarly(env, frame, index, syncMode, uniforms, drawList, drawCount, opaqueDrawCount,
                                   worldDraws, worldCount, worldBeforeTerrain, worldBeforeTranslucent, worldStaging,
                                   stagingLength, finalPass, fabulousMode, timings, tStart);
            }
            abandonEarly(frame);
        }
        BOOL fabulous = fabulousMode != 0;
        BOOL slots = fabulous && fabulousMode == 2 && slotsAvailable(frame);
        const MMCDraw *draws = NULL;
        NSString *problem = validateDraw(frame, index, env, drawList, drawCount, &draws);
        if (problem != nil) {
            return mmc_jstring(env, problem);
        }
        MMCTarget *target = frame.targets[index];
        float frameUniforms[28];
        (*env)->GetFloatArrayRegion(env, uniforms, 0, 28, frameUniforms);
        float clear[4];
        (*env)->GetFloatArrayRegion(env, clearColor, 0, 4, clear);

        // Captured world draws and their vertex data.
        const MMCWorldDraw *world = NULL;
        id<MTLBuffer> staging = nil;
        if (worldCount > 0) {
            world = (*env)->GetDirectBufferAddress(env, worldDraws);
            jlong worldCapacity = (*env)->GetDirectBufferCapacity(env, worldDraws);
            if (world == NULL || worldCapacity < (jlong)worldCount * (jlong)sizeof(MMCWorldDraw)) {
                return mmc_jstring(env, @"world draw buffer too small or not direct");
            }
            NSUInteger worldQuads = 0;
            for (jint i = 0; i < worldCount; i++) {
                if (world[i].mode == MMC_WORLD_QUADS) {
                    worldQuads = MAX(worldQuads, (NSUInteger)world[i].vertexCount / 4);
                }
            }
            if (![frame ensureQuadIndices:worldQuads]) {
                return mmc_jstring(env, @"could not allocate quad indices for world draws");
            }
            if (stagingLength > 0) {
                const void *bytes = (*env)->GetDirectBufferAddress(env, worldStaging);
                if (bytes == NULL || (*env)->GetDirectBufferCapacity(env, worldStaging) < stagingLength) {
                    return mmc_jstring(env, @"world staging buffer too small or not direct");
                }
                staging = [frame.device newBufferWithBytes:bytes length:(NSUInteger)stagingLength
                                                   options:MTLResourceStorageModeShared];
            }
        }

        MTLRenderPassDescriptor *pass = [MTLRenderPassDescriptor renderPassDescriptor];
        pass.colorAttachments[0].texture = target.color;
        pass.colorAttachments[0].loadAction = MTLLoadActionClear;
        pass.colorAttachments[0].clearColor = MTLClearColorMake(clear[0], clear[1], clear[2], clear[3]);
        pass.colorAttachments[0].storeAction = MTLStoreActionStore;
        // A final pass (the whole world, nothing drawn by OpenGL after it needs the world's depth) keeps
        // depth on-chip: no R32F IOSurface write, no depth buffer store. Otherwise depth goes to OpenGL
        // (depthOut) and is kept for a separate translucent pass of this frame.
        BOOL keepDepth = !finalPass;
        pass.colorAttachments[1].texture = keepDepth ? target.depthOut : frame.depthOutScratch;
        pass.colorAttachments[1].loadAction = MTLLoadActionClear;
        pass.colorAttachments[1].clearColor = MTLClearColorMake(1.0, 0, 0, 0);  // "no terrain" = far plane
        pass.colorAttachments[1].storeAction = keepDepth ? MTLStoreActionStore : MTLStoreActionDontCare;
        pass.depthAttachment.texture = frame.depth;
        pass.depthAttachment.loadAction = MTLLoadActionClear;
        pass.depthAttachment.clearDepth = 1.0;
        pass.depthAttachment.storeAction = keepDepth || (fabulous && !slots) ? MTLStoreActionStore
                                                                             : MTLStoreActionDontCare;
        if (slots) {
            addSlotAttachments(frame, pass);
        }

        id<MTLCommandBuffer> cb = [frame.queue commandBuffer];
        cb.label = @"metalmc terrain";
        encodeAtlasUpdates(frame, cb);
        id<MTLRenderCommandEncoder> enc = [cb renderCommandEncoderWithDescriptor:pass];
        // Order: world [0, before) (sky), opaque terrain, world [before, beforeTrans) (entities, ...),
        // translucent terrain (if merged), world [beforeTrans, count) (whatever came after it).
        jint before = MAX(0, MIN(worldBeforeTerrain, worldCount));
        jint beforeTrans = MAX(before, MIN(worldBeforeTranslucent, worldCount));
        jint opaque = MAX(0, MIN(opaqueDrawCount, drawCount));
        NSString *worldError = encodeWorldLayer(frame, target, enc, world, 0, before, MMC_LAYER_MAIN, fabulous, slots,
                                                  staging);
        if (worldError == nil) {
            setTerrainState(frame, target, enc, frameUniforms);
            encodeDraws(frame, enc, draws, opaque, slots);
            worldError = encodeWorldLayer(frame, target, enc, world, before, beforeTrans, MMC_LAYER_MAIN, fabulous,
                                          slots, staging);
        }
        if (worldError == nil && drawCount > opaque && !fabulous) {
            setTerrainState(frame, target, enc, frameUniforms);
            encodeDraws(frame, enc, draws + opaque, drawCount - opaque, slots);
        }
        if (worldError == nil) {
            worldError = encodeWorldLayer(frame, target, enc, world, beforeTrans, worldCount, MMC_LAYER_MAIN, fabulous,
                                          slots, staging);
        }
        if (worldError == nil && fabulous && slots) {
            worldError = encodeFabulousSlots(frame, target, enc, world, worldCount, staging, draws + opaque,
                                             drawCount - opaque, frameUniforms);
        }
        [enc endEncoding];
        if (worldError == nil && fabulous && !slots) {
            worldError = encodeFabulous(frame, target, cb, world, worldCount, staging, draws + opaque,
                                        drawCount - opaque, frameUniforms);
        }
        if (worldError != nil) {
            return mmc_jstring(env, worldError);
        }

        NSString *error = commitAndWait(frame, cb, syncMode, NO, tStart, env, timings);
        return error != nil ? mmc_jstring(env, error) : NULL;
    }
}

// Draws translucent terrain for target `index`, inside the screen rectangle (rectX, rectY, rectW, rectH)
// in Metal pixel coordinates (origin top-left). OpenGL must already have copied its depth buffer into the
// target's glDepthIn image for that rectangle (and flushed). Reuses the opaque pass's depth buffer; draws
// the translucent sections (far to near) with blending, depth test and depth writes like vanilla, into
// private textures; then copies the covered 16x16 tiles into transColor/transDepth and writes tileMask.
// Same parameters and timings as nativeFrameDrawTerrain.
JNIEXPORT jstring JNICALL JNI_FN(nativeFrameDrawTranslucent)(JNIEnv *env, jclass cls, jlong framePtr, jint index,
                                                             jint syncMode, jfloatArray uniforms, jobject drawList,
                                                             jint drawCount, jint rectX, jint rectY, jint rectW,
                                                             jint rectH, jfloatArray timings) {
    @autoreleasepool {
        uint64_t tStart = clock_gettime_nsec_np(CLOCK_UPTIME_RAW);
        MMCFrame *frame = MMC_OBJ(MMCFrame *, framePtr);
        const MMCDraw *draws = NULL;
        NSString *problem = validateDraw(frame, index, env, drawList, drawCount, &draws);
        if (problem != nil) {
            return mmc_jstring(env, problem);
        }
        if (rectX < 0 || rectY < 0 || rectW <= 0 || rectH <= 0
                || (NSUInteger)(rectX + rectW) > frame.width || (NSUInteger)(rectY + rectH) > frame.height) {
            return mmc_jstring(env, [NSString stringWithFormat:@"bad translucent rectangle %d,%d %dx%d", rectX, rectY, rectW, rectH]);
        }
        MMCTarget *target = frame.targets[index];
        float frameUniforms[28];
        (*env)->GetFloatArrayRegion(env, uniforms, 0, 28, frameUniforms);

        MTLRenderPassDescriptor *pass = [MTLRenderPassDescriptor renderPassDescriptor];
        pass.colorAttachments[0].texture = frame.transPrivColor;
        pass.colorAttachments[0].loadAction = MTLLoadActionClear;
        pass.colorAttachments[0].clearColor = MTLClearColorMake(0, 0, 0, 0);
        pass.colorAttachments[0].storeAction = MTLStoreActionStore;
        pass.colorAttachments[1].texture = frame.transPrivDepth;
        pass.colorAttachments[1].loadAction = MTLLoadActionClear;
        pass.colorAttachments[1].clearColor = MTLClearColorMake(1.0, 0, 0, 0);  // "no translucent surface"
        pass.colorAttachments[1].storeAction = MTLStoreActionStore;
        pass.depthAttachment.texture = frame.depth;                   // opaque terrain depth of this frame
        pass.depthAttachment.loadAction = MTLLoadActionLoad;
        pass.depthAttachment.storeAction = MTLStoreActionDontCare;

        id<MTLCommandBuffer> cb = [frame.queue commandBuffer];
        cb.label = @"metalmc translucent";
        id<MTLRenderCommandEncoder> enc = [cb renderCommandEncoderWithDescriptor:pass];
        setTerrainState(frame, target, enc, frameUniforms);
        [enc setFragmentTexture:target.glDepthIn atIndex:1];
        MTLScissorRect scissor = { (NSUInteger)rectX, (NSUInteger)rectY, (NSUInteger)rectW, (NSUInteger)rectH };
        [enc setScissorRect:scissor];
        encodeDraws(frame, enc, draws, drawCount, NO);
        [enc endEncoding];

        // Copy only the tiles that received translucent pixels into the shared images, and mark them.
        id<MTLComputeCommandEncoder> compute = [cb computeCommandEncoder];
        compute.label = @"metalmc translucent tile copy";
        [compute setComputePipelineState:frame.tileCopyPipeline];
        [compute setTexture:frame.transPrivColor atIndex:0];
        [compute setTexture:frame.transPrivDepth atIndex:1];
        [compute setTexture:target.transColor atIndex:2];
        [compute setTexture:target.transDepthOut atIndex:3];
        [compute setTexture:target.tileMask atIndex:4];
        [compute dispatchThreads:MTLSizeMake(frame.width, frame.height, 1)
           threadsPerThreadgroup:MTLSizeMake(kTileSize, kTileSize, 1)];
        [compute endEncoding];

        NSString *error = commitAndWait(frame, cb, syncMode, YES, tStart, env, timings);
        return error != nil ? mmc_jstring(env, error) : NULL;
    }
}
