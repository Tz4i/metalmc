// MetalMC native bridge: captured world draws (milestone 8).
// Copyright 2026 Tz4i. Licensed under the Apache License, Version 2.0.
#pragma once

#import <Metal/Metal.h>
#include <stdint.h>

enum {
    MMC_WORLD_PROGRAM_POSITION = 0,
    MMC_WORLD_PROGRAM_POSITION_COLOR = 1,
    MMC_WORLD_PROGRAM_POSITION_TEX = 2,
    MMC_WORLD_PROGRAM_POSITION_TEX_COLOR = 3,
    MMC_WORLD_PROGRAM_COUNT = 4,
};

enum {
    MMC_WORLD_FORMAT_POSITION = 0,
    MMC_WORLD_FORMAT_POSITION_COLOR = 1,
    MMC_WORLD_FORMAT_POSITION_TEX = 2,
    MMC_WORLD_FORMAT_POSITION_TEX_COLOR = 3,
    MMC_WORLD_FORMAT_COUNT = 4,
};

enum {
    MMC_WORLD_QUADS = 0,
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
};

// One captured draw. Must match WorldCapture.DRAW_STRIDE and its field offsets in Java.
// Bytes 64..239 are passed to the shaders as WorldUniforms (world.metal).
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
    uint32_t padding0;         // 236
    uint32_t padding1[4];      // 240
} MMCWorldDraw;
_Static_assert(sizeof(MMCWorldDraw) == 256, "MMCWorldDraw must be 256 bytes");

#define MMC_WORLD_UNIFORMS_OFFSET 64
#define MMC_WORLD_UNIFORMS_SIZE 176

@interface MMCWorldRenderer : NSObject
- (instancetype)initWithDevice:(id<MTLDevice>)device library:(id<MTLLibrary>)library;
// Encodes the draws into `enc`. Returns nil or an error message.
- (NSString *)encodeDraws:(const MMCWorldDraw *)draws count:(int)count staging:(id<MTLBuffer>)staging
               quadIndices:(id<MTLBuffer>)quadIndices quadCapacity:(NSUInteger)quadCapacity
                   encoder:(id<MTLRenderCommandEncoder>)enc;
@end
