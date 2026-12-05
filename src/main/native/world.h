// MetalMC native bridge: captured world draws (milestone 8).
// Copyright 2026 Tz4i. Licensed under the Apache License, Version 2.0.
#pragma once

#import <Metal/Metal.h>
#include <simd/simd.h>
#include <stdint.h>

enum {
    MMC_WORLD_PROGRAM_POSITION = 0,
    MMC_WORLD_PROGRAM_POSITION_COLOR = 1,
    MMC_WORLD_PROGRAM_POSITION_TEX = 2,
    MMC_WORLD_PROGRAM_POSITION_TEX_COLOR = 3,
    // Milestone 8.2: entities, block entities, text (NEW_ENTITY / POSITION_COLOR_TEX_LIGHTMAP formats)
    MMC_WORLD_PROGRAM_ENTITY_OVERLAY_CUTOUT = 4,  // entity_cutout(_no_cull)(_z_offset), smooth_cutout, translucent
    MMC_WORLD_PROGRAM_ENTITY_OVERLAY_SOLID = 5,   // entity_solid
    MMC_WORLD_PROGRAM_ENTITY_LIT_CUTOUT = 6,      // entity_translucent_cull, item_entity_translucent_cull
    MMC_WORLD_PROGRAM_ENTITY_LIT = 7,             // entity_no_outline
    MMC_WORLD_PROGRAM_ENTITY_SHADOW = 8,
    MMC_WORLD_PROGRAM_EYES = 9,
    MMC_WORLD_PROGRAM_TEXT = 10,
    MMC_WORLD_PROGRAM_END_PORTAL = 11,            // POSITION format; textures 0 (sky) and 1 (portal)
    MMC_WORLD_PROGRAM_END_GATEWAY = 12,
    MMC_WORLD_PROGRAM_LINES = 13,                 // POSITION_COLOR_NORMAL, lines widened to quads (block outline)
    MMC_WORLD_PROGRAM_PARTICLE = 14,              // PARTICLE format (POSITION_TEX_COLOR_LIGHTMAP)
    MMC_WORLD_PROGRAM_CLOUDS = 15,                // position_tex_color_normal (vanilla clouds)
    MMC_WORLD_PROGRAM_SODIUM_CLOUDS = 16,         // Sodium's "clouds" shader (POSITION_COLOR)
    MMC_WORLD_PROGRAM_CRUMBLING = 17,             // block breaking overlay (BLOCK format)
    MMC_WORLD_PROGRAM_COUNT = 18,
};

enum {
    MMC_WORLD_FORMAT_POSITION = 0,
    MMC_WORLD_FORMAT_POSITION_COLOR = 1,
    MMC_WORLD_FORMAT_POSITION_TEX = 2,
    MMC_WORLD_FORMAT_POSITION_TEX_COLOR = 3,
    MMC_WORLD_FORMAT_NEW_ENTITY = 4,
    MMC_WORLD_FORMAT_POSITION_COLOR_TEX_LIGHTMAP = 5,
    MMC_WORLD_FORMAT_POSITION_COLOR_NORMAL = 6,
    MMC_WORLD_FORMAT_PARTICLE = 7,
    MMC_WORLD_FORMAT_POSITION_TEX_COLOR_NORMAL = 8,
    MMC_WORLD_FORMAT_BLOCK = 9,
    MMC_WORLD_FORMAT_COUNT = 10,                   // at most 16 (4 bits of the pipeline cache key)
};

enum {
    MMC_WORLD_QUADS = 0,           // also Minecraft's LINES: 4 vertices per line segment, drawn as a quad
    MMC_WORLD_TRIANGLES = 1,
    MMC_WORLD_TRIANGLE_STRIP = 2,
    MMC_WORLD_TRIANGLE_FAN = 3,
};

enum {
    MMC_WORLD_BLEND = 1 << 0,
    MMC_WORLD_DEPTH_TEST = 1 << 1,
    MMC_WORLD_DEPTH_WRITE = 1 << 2,
    MMC_WORLD_CULL = 1 << 3,
    MMC_WORLD_LINEAR = 1 << 4,
    MMC_WORLD_REPEAT = 1 << 5,
    MMC_WORLD_POLYGON_OFFSET = 1 << 6,  // GL_POLYGON_OFFSET_FILL: depth bias (factor, units)
    MMC_WORLD_FRAME_LIGHTMAP = 1 << 7,  // texture 2 is Minecraft's lightmap: use this frame's Metal copy
    MMC_WORLD_BLOCK_ATLAS = 1 << 8,     // texture 0 is the block atlas: use the terrain's Metal atlas (mipmapped)
};

// Fabulous graphics: the world layers Minecraft keeps in separate framebuffers (milestone 8.7).
enum {
    MMC_LAYER_MAIN = 0,
    MMC_LAYER_TRANSLUCENT = 1,
    MMC_LAYER_ITEM_ENTITY = 2,
    MMC_LAYER_PARTICLES = 3,
    MMC_LAYER_WEATHER = 4,
    MMC_LAYER_CLOUDS = 5,
    MMC_LAYER_COUNT = 6,
};

// One captured draw. Must match WorldCapture.DRAW_STRIDE and its field offsets in Java.
// Bytes 64..319 are passed to the shaders as WorldUniforms (world.metal).
typedef struct {
    uint32_t program;          //   0
    uint32_t format;           //   4
    uint32_t mode;             //   8
    uint32_t vertexCount;      //  12
    uint64_t staticBuffer;     //  16  retained MTLBuffer of a mirrored static VertexBuffer, or 0
    uint32_t stagingOffset;    //  24  byte offset of the vertices in this frame's staging buffer
    uint32_t flags;            //  28  MMC_WORLD_* bits
    uint32_t blendSrcRgb;      //  32  GL enums
    uint32_t blendDstRgb;      //  36
    uint32_t blendSrcAlpha;    //  40
    uint32_t blendDstAlpha;    //  44
    uint32_t depthFunc;        //  48  GL enum
    uint32_t colorMask;        //  52  bit 0 = R .. bit 3 = A
    uint64_t texture;          //  56  MTLTexture (mirror of the GL texture), or 0
    float modelView[16];       //  64
    float projection[16];      // 128  already remapped to Metal's 0..1 depth
    float colorModulator[4];   // 192
    float fogColor[4];         // 208
    float fogStart;            // 224
    float fogEnd;              // 228
    uint32_t fogShape;         // 232
    float gameTime;            // 236  RenderSystem shader game time
    float light0[4];           // 240  entity light directions (xyz)
    float light1[4];           // 256
    float inverseViewRotation[12]; // 272  3 columns of float3, each padded to 16 bytes (Metal float3x3)
    uint64_t texture1;         // 320  overlay texture mirror (entities) or second sampler (end portal), or 0
    uint64_t texture2;         // 328  lightmap texture mirror, or 0 (see MMC_WORLD_FRAME_LIGHTMAP)
    float polygonOffsetFactor; // 336
    float polygonOffsetUnits;  // 340
    uint32_t indexOffset;      // 344  byte offset of this draw's own indices in the staging buffer
    uint32_t indexCount;       // 348
    uint32_t indexType;        // 352  0 = generated (by mode), 1 = uint16, 2 = uint32 (triangles; sorted quads)
    float lineWidth;           // 356  RenderSystem shader line width (LINES program)
    uint32_t layer;            // 360  Fabulous graphics layer (MMC_LAYER_*); always 0 otherwise
    uint32_t padding2[5];      // 364
} MMCWorldDraw;
_Static_assert(sizeof(MMCWorldDraw) == 384, "MMCWorldDraw must be 384 bytes");

#define MMC_WORLD_UNIFORMS_OFFSET 64
#define MMC_WORLD_UNIFORMS_SIZE 256

// Fabulous layers on-chip (milestone 8.8): render passes with 6 more color attachments (2..7, RG32Uint) that
// the world shaders never write. Pipelines must declare them; MMCSetSlotAttachments does.
#define MMC_FABULOUS_SLOT_COUNT 6
#define MMC_FABULOUS_SLOT_FORMAT MTLPixelFormatRG32Uint
static inline void MMCSetSlotAttachments(MTLRenderPipelineDescriptor *desc) {
    for (int i = 0; i < MMC_FABULOUS_SLOT_COUNT; i++) {
        desc.colorAttachments[2 + i].pixelFormat = MMC_FABULOUS_SLOT_FORMAT;
        desc.colorAttachments[2 + i].writeMask = MTLColorWriteMaskNone;
    }
}

@interface MMCWorldRenderer : NSObject
- (instancetype)initWithDevice:(id<MTLDevice>)device library:(id<MTLLibrary>)library;
// The render pass the next encodeDraws goes into has the Fabulous slot attachments.
@property(nonatomic) BOOL slotLayout;
// Encodes the draws into `enc`. Returns nil or an error message.
// `lightmap` and `blockAtlas` are this frame's Metal copies, used by draws flagged FRAME_LIGHTMAP / BLOCK_ATLAS.
- (NSString *)encodeDraws:(const MMCWorldDraw *)draws count:(int)count staging:(id<MTLBuffer>)staging
               quadIndices:(id<MTLBuffer>)quadIndices quadCapacity:(NSUInteger)quadCapacity
                  lightmap:(id<MTLTexture>)lightmap blockAtlas:(id<MTLTexture>)blockAtlas
                screenSize:(simd_float2)screenSize
                   encoder:(id<MTLRenderCommandEncoder>)enc;
@end
