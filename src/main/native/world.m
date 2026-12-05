// MetalMC native bridge: replaying Minecraft world draws captured from OpenGL (milestone 8).
// Copyright 2026 Tz4i. Licensed under the Apache License, Version 2.0.
//
// Java captures a draw (vertex data, matrices, shader color, fog, texture, and the OpenGL blend / depth /
// cull state that was set for it) into a fixed 384-byte MMCWorldDraw record instead of letting OpenGL draw
// it. Here those records are replayed into a Metal render encoder with matching pipeline state.

#import <Metal/Metal.h>
#include <string.h>
#import "metalmc.h"
#import "world.h"

// ---- GL enum values (from the OpenGL spec), so we don't need GL headers here ----
enum {
    GL_ZERO_ = 0, GL_ONE_ = 1,
    GL_SRC_COLOR_ = 0x0300, GL_ONE_MINUS_SRC_COLOR_ = 0x0301, GL_SRC_ALPHA_ = 0x0302, GL_ONE_MINUS_SRC_ALPHA_ = 0x0303,
    GL_DST_ALPHA_ = 0x0304, GL_ONE_MINUS_DST_ALPHA_ = 0x0305, GL_DST_COLOR_ = 0x0306, GL_ONE_MINUS_DST_COLOR_ = 0x0307,
    GL_SRC_ALPHA_SATURATE_ = 0x0308,
    GL_NEVER_ = 0x0200, GL_LESS_ = 0x0201, GL_EQUAL_ = 0x0202, GL_LEQUAL_ = 0x0203, GL_GREATER_ = 0x0204,
    GL_NOTEQUAL_ = 0x0205, GL_GEQUAL_ = 0x0206, GL_ALWAYS_ = 0x0207,
};

static MTLBlendFactor blendFactor(uint32_t gl) {
    switch (gl) {
        case GL_ZERO_: return MTLBlendFactorZero;
        case GL_ONE_: return MTLBlendFactorOne;
        case GL_SRC_COLOR_: return MTLBlendFactorSourceColor;
        case GL_ONE_MINUS_SRC_COLOR_: return MTLBlendFactorOneMinusSourceColor;
        case GL_SRC_ALPHA_: return MTLBlendFactorSourceAlpha;
        case GL_ONE_MINUS_SRC_ALPHA_: return MTLBlendFactorOneMinusSourceAlpha;
        case GL_DST_ALPHA_: return MTLBlendFactorDestinationAlpha;
        case GL_ONE_MINUS_DST_ALPHA_: return MTLBlendFactorOneMinusDestinationAlpha;
        case GL_DST_COLOR_: return MTLBlendFactorDestinationColor;
        case GL_ONE_MINUS_DST_COLOR_: return MTLBlendFactorOneMinusDestinationColor;
        case GL_SRC_ALPHA_SATURATE_: return MTLBlendFactorSourceAlphaSaturated;
        default: return MTLBlendFactorOne;
    }
}

static uint32_t blendIndex(uint32_t gl) {
    // Small stable index for pipeline cache keys (0..15).
    switch (gl) {
        case GL_ZERO_: return 0;
        case GL_ONE_: return 1;
        default: return (gl >= 0x0300 && gl <= 0x0308) ? 2 + (gl - 0x0300) : 15;
    }
}

static MTLCompareFunction compareFunction(uint32_t gl) {
    switch (gl) {
        case GL_NEVER_: return MTLCompareFunctionNever;
        case GL_LESS_: return MTLCompareFunctionLess;
        case GL_EQUAL_: return MTLCompareFunctionEqual;
        case GL_LEQUAL_: return MTLCompareFunctionLessEqual;
        case GL_GREATER_: return MTLCompareFunctionGreater;
        case GL_NOTEQUAL_: return MTLCompareFunctionNotEqual;
        case GL_GEQUAL_: return MTLCompareFunctionGreaterEqual;
        default: return MTLCompareFunctionAlways;
    }
}

static NSString *const kFragmentFunctions[MMC_WORLD_PROGRAM_COUNT] = {
    @"world_position_fragment",
    @"world_position_color_fragment",
    @"world_position_tex_fragment",
    @"world_position_tex_color_fragment",
    @"entity_overlay_cutout_fragment",
    @"entity_overlay_solid_fragment",
    @"entity_lit_cutout_fragment",
    @"entity_lit_fragment",
    @"entity_shadow_fragment",
    @"entity_eyes_fragment",
    @"text_fragment",
    @"end_portal_fragment",
    @"end_gateway_fragment",
    @"lines_fragment",
    @"text_fragment",
    @"clouds_fragment",
    @"sodium_clouds_fragment",
    @"world_position_tex_color_fragment",
};

static NSString *const kVertexFunctions[MMC_WORLD_PROGRAM_COUNT] = {
    @"world_vertex", @"world_vertex", @"world_vertex", @"world_vertex",
    @"entity_overlay_vertex", @"entity_overlay_vertex",
    @"entity_lit_vertex", @"entity_lit_vertex",
    @"entity_plain_vertex", @"entity_plain_vertex",
    @"text_vertex",
    @"end_portal_vertex", @"end_portal_vertex",
    @"lines_vertex",
    @"particle_vertex",
    @"world_vertex",
    @"sodium_clouds_vertex",
    @"world_vertex",
};

// Which shader attributes each program's vertex function reads (bit i = attribute i:
// 0 position, 1 color, 2 uv0, 3 uv1, 4 uv2, 5 normal).
static const uint32_t kProgramAttributes[MMC_WORLD_PROGRAM_COUNT] = {
    0x07, 0x07, 0x07, 0x07,
    0x3F, 0x3F, 0x3F, 0x3F, 0x3F, 0x3F,
    0x17,
    0x01, 0x01,
    0x23,
    0x17,
    0x07,
    0x03,
    0x07,
};

// Vertex layouts: { stride, color, uv0, uv1, uv2, normal } byte offsets (-1 = not in this format);
// position is always float3 at 0.
static const int kFormats[MMC_WORLD_FORMAT_COUNT][6] = {
    { 12, -1, -1, -1, -1, -1 },   // POSITION
    { 16, 12, -1, -1, -1, -1 },   // POSITION_COLOR
    { 20, -1, 12, -1, -1, -1 },   // POSITION_TEX
    { 24, 20, 12, -1, -1, -1 },   // POSITION_TEX_COLOR
    { 36, 12, 16, 24, 28, 32 },   // NEW_ENTITY
    { 28, 12, 16, -1, 24, -1 },   // POSITION_COLOR_TEX_LIGHTMAP
    { 20, 12, -1, -1, -1, 16 },   // POSITION_COLOR_NORMAL (+ 1 byte padding)
    { 28, 20, 12, -1, 24, -1 },   // PARTICLE (POSITION_TEX_COLOR_LIGHTMAP)
    { 28, 20, 12, -1, -1, 24 },   // POSITION_TEX_COLOR_NORMAL (+ 1 byte padding)
    { 32, 12, 16, -1, 24, 28 },   // BLOCK (+ 1 byte padding)
};

// Constant defaults for attributes a layout does not have (bound at buffer index 3).
typedef struct {
    uint8_t color[4];   // white
    float uv0[2];
    int16_t uv1[2];     // overlay "none" (OverlayTexture.NO_OVERLAY = u 0, v 10)
    int16_t uv2[2];     // full light (240, 240)
    int8_t normal[4];   // up
} MMCWorldDefaults;
static const MMCWorldDefaults kDefaults = { { 255, 255, 255, 255 }, { 0, 0 }, { 0, 10 }, { 240, 240 }, { 0, 127, 0, 0 } };

static const MTLVertexFormat kAttributeFormats[6] = {
    MTLVertexFormatFloat3, MTLVertexFormatUChar4Normalized, MTLVertexFormatFloat2,
    MTLVertexFormatShort2, MTLVertexFormatShort2, MTLVertexFormatChar3Normalized,
};
static const NSUInteger kDefaultOffsets[6] = {
    0, offsetof(MMCWorldDefaults, color), offsetof(MMCWorldDefaults, uv0),
    offsetof(MMCWorldDefaults, uv1), offsetof(MMCWorldDefaults, uv2), offsetof(MMCWorldDefaults, normal),
};

static MTLVertexDescriptor *worldVertexDescriptor(uint32_t program, uint32_t format) {
    const int *f = kFormats[format];
    uint32_t wanted = kProgramAttributes[program];
    MTLVertexDescriptor *vd = [MTLVertexDescriptor vertexDescriptor];
    vd.attributes[0].format = MTLVertexFormatFloat3;
    vd.attributes[0].offset = 0;
    vd.attributes[0].bufferIndex = 0;
    BOOL usesDefaults = NO;
    for (int a = 1; a < 6; a++) {
        if (!(wanted & (1u << a))) {
            continue;
        }
        int offset = f[a];
        vd.attributes[a].format = kAttributeFormats[a];
        vd.attributes[a].offset = offset >= 0 ? (NSUInteger)offset : kDefaultOffsets[a];
        vd.attributes[a].bufferIndex = offset >= 0 ? 0 : 3;
        usesDefaults |= offset < 0;
    }
    vd.layouts[0].stride = (NSUInteger)f[0];
    vd.layouts[0].stepFunction = MTLVertexStepFunctionPerVertex;
    if (usesDefaults) {
        // Only declare the defaults buffer when an attribute reads it: Metal rejects unused layouts.
        vd.layouts[3].stride = sizeof(MMCWorldDefaults);
        vd.layouts[3].stepFunction = MTLVertexStepFunctionConstant;
        vd.layouts[3].stepRate = 0;
    }
    return vd;
}

@implementation MMCWorldRenderer {
    id<MTLDevice> _device;
    id<MTLLibrary> _library;
    NSMutableDictionary<NSNumber *, id<MTLRenderPipelineState>> *_pipelines;
    NSMutableDictionary<NSNumber *, id<MTLDepthStencilState>> *_depthStates;
    id<MTLSamplerState> _samplers[4];   // bit 0 = linear filtering, bit 1 = repeat
    id<MTLSamplerState> _atlasSampler;  // block atlas: nearest, level 0 (entity render types turn mipmaps off)
    id<MTLBuffer> _fanIndices;
    NSUInteger _fanCapacity;            // in triangles
}

- (instancetype)initWithDevice:(id<MTLDevice>)device library:(id<MTLLibrary>)library {
    if ((self = [super init])) {
        _device = device;
        _library = library;
        _pipelines = [NSMutableDictionary dictionary];
        _depthStates = [NSMutableDictionary dictionary];
        for (int i = 0; i < 4; i++) {
            MTLSamplerDescriptor *sd = [MTLSamplerDescriptor new];
            sd.minFilter = sd.magFilter = (i & 1) ? MTLSamplerMinMagFilterLinear : MTLSamplerMinMagFilterNearest;
            sd.sAddressMode = sd.tAddressMode = (i & 2) ? MTLSamplerAddressModeRepeat : MTLSamplerAddressModeClampToEdge;
            _samplers[i] = [device newSamplerStateWithDescriptor:sd];
        }
        MTLSamplerDescriptor *ad = [MTLSamplerDescriptor new];
        ad.minFilter = ad.magFilter = MTLSamplerMinMagFilterNearest;
        ad.mipFilter = MTLSamplerMipFilterNotMipmapped;   // entity render types sample level 0 only
        ad.sAddressMode = ad.tAddressMode = MTLSamplerAddressModeClampToEdge;
        _atlasSampler = [device newSamplerStateWithDescriptor:ad];
    }
    return self;
}

- (id<MTLRenderPipelineState>)pipelineFor:(const MMCWorldDraw *)d error:(NSString **)problem {
    BOOL blend = (d->flags & MMC_WORLD_BLEND) != 0;
    BOOL depthWrite = (d->flags & MMC_WORLD_DEPTH_WRITE) != 0;
    uint64_t key = ((uint64_t)d->program << 32)
        | ((uint64_t)d->format << 4)
        | ((uint64_t)(blend ? 1 : 0) << 8)
        | ((uint64_t)(depthWrite ? 1 : 0) << 9)
        | ((uint64_t)(d->colorMask & 0xF) << 10)
        | ((uint64_t)blendIndex(d->blendSrcRgb) << 16)
        | ((uint64_t)blendIndex(d->blendDstRgb) << 20)
        | ((uint64_t)blendIndex(d->blendSrcAlpha) << 24)
        | ((uint64_t)blendIndex(d->blendDstAlpha) << 28)
        | (uint64_t)(_slotLayout ? 1 : 0);
    id<MTLRenderPipelineState> pipeline = _pipelines[@(key)];
    if (pipeline != nil) {
        return pipeline;
    }
    MTLRenderPipelineDescriptor *desc = [MTLRenderPipelineDescriptor new];
    desc.label = [NSString stringWithFormat:@"metalmc world %@ (format %u)", kFragmentFunctions[d->program], d->format];
    desc.vertexFunction = [_library newFunctionWithName:kVertexFunctions[d->program]];
    desc.fragmentFunction = [_library newFunctionWithName:kFragmentFunctions[d->program]];
    if (desc.vertexFunction == nil || desc.fragmentFunction == nil) {
        *problem = [NSString stringWithFormat:@"world shader functions missing for program %u", d->program];
        return nil;
    }
    desc.vertexDescriptor = worldVertexDescriptor(d->program, d->format);
    MTLRenderPipelineColorAttachmentDescriptor *c = desc.colorAttachments[0];
    c.pixelFormat = MTLPixelFormatBGRA8Unorm;
    c.writeMask = ((d->colorMask & 1) ? MTLColorWriteMaskRed : 0) | ((d->colorMask & 2) ? MTLColorWriteMaskGreen : 0)
        | ((d->colorMask & 4) ? MTLColorWriteMaskBlue : 0) | ((d->colorMask & 8) ? MTLColorWriteMaskAlpha : 0);
    if (blend) {
        c.blendingEnabled = YES;
        c.sourceRGBBlendFactor = blendFactor(d->blendSrcRgb);
        c.destinationRGBBlendFactor = blendFactor(d->blendDstRgb);
        c.sourceAlphaBlendFactor = blendFactor(d->blendSrcAlpha);
        c.destinationAlphaBlendFactor = blendFactor(d->blendDstAlpha);
    }
    desc.colorAttachments[1].pixelFormat = MTLPixelFormatR32Float;
    desc.colorAttachments[1].writeMask = depthWrite ? MTLColorWriteMaskRed : MTLColorWriteMaskNone;
    desc.depthAttachmentPixelFormat = MTLPixelFormatDepth32Float;
    if (_slotLayout) {
        MMCSetSlotAttachments(desc);
    }
    NSError *error = nil;
    pipeline = [_device newRenderPipelineStateWithDescriptor:desc error:&error];
    if (pipeline == nil) {
        *problem = [NSString stringWithFormat:@"world pipeline failed (%@): %@", desc.label, error.localizedDescription];
        return nil;
    }
    _pipelines[@(key)] = pipeline;
    return pipeline;
}

- (id<MTLDepthStencilState>)depthStateFor:(const MMCWorldDraw *)d {
    BOOL test = (d->flags & MMC_WORLD_DEPTH_TEST) != 0;
    BOOL write = (d->flags & MMC_WORLD_DEPTH_WRITE) != 0;
    // OpenGL: with the depth test disabled, nothing is tested AND nothing is written.
    MTLCompareFunction func = test ? compareFunction(d->depthFunc) : MTLCompareFunctionAlways;
    BOOL effectiveWrite = test && write;
    uint32_t key = ((uint32_t)func << 1) | (effectiveWrite ? 1 : 0);
    id<MTLDepthStencilState> state = _depthStates[@(key)];
    if (state == nil) {
        MTLDepthStencilDescriptor *dd = [MTLDepthStencilDescriptor new];
        dd.depthCompareFunction = func;
        dd.depthWriteEnabled = effectiveWrite;
        state = [_device newDepthStencilStateWithDescriptor:dd];
        _depthStates[@(key)] = state;
    }
    return state;
}

- (BOOL)ensureFanIndices:(NSUInteger)triangles {
    if (triangles <= _fanCapacity) {
        return YES;
    }
    NSUInteger capacity = MAX((NSUInteger)256, _fanCapacity);
    while (capacity < triangles) {
        capacity *= 2;
    }
    id<MTLBuffer> buffer = [_device newBufferWithLength:capacity * 3 * sizeof(uint32_t) options:MTLResourceStorageModeShared];
    if (buffer == nil) {
        return NO;
    }
    uint32_t *indices = buffer.contents;
    for (uint32_t t = 0; t < capacity; t++) {
        indices[t * 3] = 0;
        indices[t * 3 + 1] = t + 1;
        indices[t * 3 + 2] = t + 2;
    }
    buffer.label = @"metalmc triangle fan indices";
    _fanIndices = buffer;
    _fanCapacity = capacity;
    return YES;
}

- (NSString *)encodeDraws:(const MMCWorldDraw *)draws count:(int)count staging:(id<MTLBuffer>)staging
               quadIndices:(id<MTLBuffer>)quadIndices quadCapacity:(NSUInteger)quadCapacity
                  lightmap:(id<MTLTexture>)lightmap blockAtlas:(id<MTLTexture>)blockAtlas
                screenSize:(simd_float2)screenSize
                   encoder:(id<MTLRenderCommandEncoder>)enc {
    [enc setFrontFacingWinding:MTLWindingCounterClockwise];
    [enc setVertexBytes:&kDefaults length:sizeof(kDefaults) atIndex:3];
    for (int i = 0; i < count; i++) {
        const MMCWorldDraw *d = &draws[i];
        if (d->program >= MMC_WORLD_PROGRAM_COUNT || d->format >= MMC_WORLD_FORMAT_COUNT || d->vertexCount == 0) {
            continue;
        }
        NSString *problem = nil;
        id<MTLRenderPipelineState> pipeline = [self pipelineFor:d error:&problem];
        if (pipeline == nil) {
            return problem;
        }
        [enc setRenderPipelineState:pipeline];
        [enc setDepthStencilState:[self depthStateFor:d]];
        [enc setCullMode:(d->flags & MMC_WORLD_CULL) ? MTLCullModeBack : MTLCullModeNone];
        if (d->staticBuffer != 0) {
            [enc setVertexBuffer:(__bridge id<MTLBuffer>)(void *)(uintptr_t)d->staticBuffer offset:0 atIndex:0];
        } else {
            [enc setVertexBuffer:staging offset:d->stagingOffset atIndex:0];
        }
        const void *uniforms = (const uint8_t *)d + MMC_WORLD_UNIFORMS_OFFSET;
        [enc setVertexBytes:uniforms length:MMC_WORLD_UNIFORMS_SIZE atIndex:1];
        [enc setFragmentBytes:uniforms length:MMC_WORLD_UNIFORMS_SIZE atIndex:1];
        if (d->flags & MMC_WORLD_BLOCK_ATLAS) {
            [enc setFragmentTexture:blockAtlas atIndex:0];
            [enc setFragmentSamplerState:_atlasSampler atIndex:0];
        } else if (d->texture != 0) {
            [enc setFragmentTexture:(__bridge id<MTLTexture>)(void *)(uintptr_t)d->texture atIndex:0];
            uint32_t samplerIndex = ((d->flags & MMC_WORLD_LINEAR) ? 1 : 0) | ((d->flags & MMC_WORLD_REPEAT) ? 2 : 0);
            [enc setFragmentSamplerState:_samplers[samplerIndex] atIndex:0];
        }
        if (d->texture1 != 0) {
            // Entities read it in the vertex function (overlay), the end portal in the fragment function.
            id<MTLTexture> texture1 = (__bridge id<MTLTexture>)(void *)(uintptr_t)d->texture1;
            [enc setVertexTexture:texture1 atIndex:1];
            [enc setFragmentTexture:texture1 atIndex:1];
        }
        if (d->flags & MMC_WORLD_FRAME_LIGHTMAP) {
            [enc setVertexTexture:lightmap atIndex:2];
        } else if (d->texture2 != 0) {
            [enc setVertexTexture:(__bridge id<MTLTexture>)(void *)(uintptr_t)d->texture2 atIndex:2];
        }
        if (d->program == MMC_WORLD_PROGRAM_LINES) {
            // LineParams in world.metal: screen size in pixels (Minecraft's ScreenSize) and line width.
            float line[4] = { screenSize.x, screenSize.y, d->lineWidth, 0.0f };
            [enc setVertexBytes:line length:sizeof(line) atIndex:4];
        }
        if (d->flags & MMC_WORLD_POLYGON_OFFSET) {
            [enc setDepthBias:d->polygonOffsetUnits slopeScale:d->polygonOffsetFactor clamp:0];
        } else {
            [enc setDepthBias:0 slopeScale:0 clamp:0];
        }

        uint32_t n = d->vertexCount;
        if (d->indexType != 0) {
            // Minecraft's own (depth-sorted) triangle indices, copied next to the vertices.
            if (staging == nil || d->indexCount == 0) {
                continue;
            }
            [enc drawIndexedPrimitives:MTLPrimitiveTypeTriangle indexCount:d->indexCount
                             indexType:(d->indexType == 1 ? MTLIndexTypeUInt16 : MTLIndexTypeUInt32)
                           indexBuffer:staging indexBufferOffset:d->indexOffset];
            continue;
        }
        switch (d->mode) {
            case MMC_WORLD_QUADS: {
                NSUInteger quads = n / 4;
                if (quads > quadCapacity) {
                    return [NSString stringWithFormat:@"world draw needs %lu quads, index buffer has %lu", (unsigned long)quads, (unsigned long)quadCapacity];
                }
                if (quads > 0) {
                    [enc drawIndexedPrimitives:MTLPrimitiveTypeTriangle indexCount:quads * 6
                                     indexType:MTLIndexTypeUInt32 indexBuffer:quadIndices indexBufferOffset:0];
                }
                break;
            }
            case MMC_WORLD_TRIANGLES:
                [enc drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:n];
                break;
            case MMC_WORLD_TRIANGLE_STRIP:
                [enc drawPrimitives:MTLPrimitiveTypeTriangleStrip vertexStart:0 vertexCount:n];
                break;
            case MMC_WORLD_TRIANGLE_FAN: {
                if (n < 3) {
                    break;
                }
                if (![self ensureFanIndices:n - 2]) {
                    return @"could not allocate triangle fan indices";
                }
                [enc drawIndexedPrimitives:MTLPrimitiveTypeTriangle indexCount:(n - 2) * 3
                                 indexType:MTLIndexTypeUInt32 indexBuffer:_fanIndices indexBufferOffset:0];
                break;
            }
            default:
                break;
        }
    }
    return nil;
}
@end

// Creates an RGBA8 Metal texture from tightly packed pixels (a mirror of an OpenGL texture).
// Returns a retained pointer (free with nativeRelease).
JNIEXPORT jlong JNICALL JNI_FN(nativeTextureCreate)(JNIEnv *env, jclass cls, jlong devicePtr, jint width, jint height, jobject pixels) {
    @autoreleasepool {
        id<MTLDevice> device = MMC_OBJ(id<MTLDevice>, devicePtr);
        const void *data = (*env)->GetDirectBufferAddress(env, pixels);
        jlong capacity = (*env)->GetDirectBufferCapacity(env, pixels);
        if (data == NULL || width <= 0 || height <= 0 || capacity < (jlong)width * height * 4) {
            mmc_throw(env, [NSString stringWithFormat:@"bad texture upload %dx%d", width, height]);
            return 0;
        }
        MTLTextureDescriptor *td = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatRGBA8Unorm
                                                                                       width:(NSUInteger)width
                                                                                      height:(NSUInteger)height
                                                                                   mipmapped:NO];
        td.usage = MTLTextureUsageShaderRead;
        td.storageMode = MTLStorageModeShared;
        id<MTLTexture> texture = [device newTextureWithDescriptor:td];
        if (texture == nil) {
            mmc_throw(env, @"texture creation failed");
            return 0;
        }
        [texture replaceRegion:MTLRegionMake2D(0, 0, (NSUInteger)width, (NSUInteger)height) mipmapLevel:0
                     withBytes:data bytesPerRow:(NSUInteger)width * 4];
        texture.label = @"metalmc mirrored GL texture";
        return (jlong)(intptr_t)CFBridgingRetain(texture);
    }
}
