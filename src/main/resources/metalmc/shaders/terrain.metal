// MetalMC terrain shader.
// Copyright 2026 Tz4i. Licensed under the Apache License, Version 2.0.
//
// Reads Sodium 0.5.13's compact chunk vertex format (20 bytes per vertex):
//   offset  0: uint2   position, three 20-bit axes split into high/low 10-bit halves
//   offset  8: uchar4  color (rgb = tint, a = ambient occlusion shade), normalized
//   offset 12: ushort2 block texture coordinate: low 15 bits = coordinate / 32768,
//                      top bit = sign of a small inward bias (see FrameUniforms.texCoordShrink)
//   offset 16: uchar4  x = block light, y = sky light (lightmap coordinates * 256),
//                      z = material bits, w = local section index (unused: we draw per section)
// Positions are relative to the section origin, in [-8, 24) blocks.
//
// Material bits: bit 0 = use mipmaps (if 0, bias sampling toward the full-size level),
//                bits 1-2 = alpha cutoff index into {0, 0.1, 0.5, 1.0}.

#include <metal_stdlib>
using namespace metal;

struct TerrainVertexIn {
    uint2   position  [[attribute(0)]];
    float4  color     [[attribute(1)]];
    ushort2 texcoord  [[attribute(2)]];
    uchar4  lightData [[attribute(3)]];
};

// Must match the 28 floats written by MetalTerrain.prepare() (offsets in floats on the right).
struct FrameUniforms {
    float4x4 viewProjection;  //  0: Metal clip space (depth 0..1), camera-relative world space in
    float2 texCoordShrink;    // 16: per-axis inward bias applied with the texcoord's sign bit
    float fogStart;           // 18: Minecraft's terrain fog, as set up by FogRenderer for this frame
    float fogEnd;             // 19
    float4 fogColor;          // 20: rgb = fog color, a = how strongly fog applies
    uint fogShape;            // 24: 0 = sphere, 1 = cylinder (FogShape.getIndex())
    uint padding0;            // 25
    uint padding1;            // 26
    uint padding2;            // 27
};

struct TerrainVertexOut {
    float4 position [[position]];
    float4 color;             // tint * lightmap; alpha = AO shade
    float2 texCoord;
    float mipBias;
    float alphaCutoff;
    float fogDistance;
};

constant float kPositionScale = 32.0 / 1048576.0;  // 20-bit fixed point spanning 32 blocks
constant float kPositionOffset = -8.0;
constant float kAlphaCutoffs[4] = { 0.0, 0.1, 0.5, 1.0 };

// Set per pipeline: false for the solid pass, true for the cutout pass. With it false the compiler
// removes discard_fragment() entirely, which lets Apple GPUs skip shading hidden pixels (hidden
// surface removal only works for pipelines whose fragment shader cannot discard).
constant bool kAlphaTest [[function_constant(0)]];
// Set for the translucent pass: output premultiplied alpha (texture alpha) for blending, like vanilla's
// translucent shader (no alpha test there either).
constant bool kTranslucent [[function_constant(1)]];
// Set for the separate translucent pass only: discard fragments behind OpenGL's depth (entities drawn by
// OpenGL in between). Off when the translucent terrain is drawn in the same pass as everything else.
constant bool kGlDepthTest [[function_constant(2)]];

static float3 decodePosition(uint2 packed) {
    uint3 high = (uint3(packed.x) >> uint3(0, 10, 20)) & 0x3FFu;
    uint3 low  = (uint3(packed.y) >> uint3(0, 10, 20)) & 0x3FFu;
    uint3 fixedPoint = (high << 10) | low;
    return float3(fixedPoint) * kPositionScale + kPositionOffset;
}

// Distance used for fog: straight-line (sphere), or the larger of horizontal and vertical (cylinder).
static float fogDistance(uint shape, float3 cameraRelative) {
    if (shape == 1u) {
        return max(length(cameraRelative.xz), abs(cameraRelative.y));
    }
    return length(cameraRelative);
}

// Minecraft's linear fog: none before fogStart, full at fogEnd, smoothstep in between, weighted by fog alpha.
static float3 applyFog(float3 color, float distance, constant FrameUniforms &frame) {
    if (distance <= frame.fogStart) {
        return color;
    }
    float factor = distance < frame.fogEnd ? smoothstep(frame.fogStart, frame.fogEnd, distance) : 1.0;
    return mix(color, frame.fogColor.rgb, factor * frame.fogColor.a);
}

static float2 decodeTexCoord(ushort2 packed, float2 shrink) {
    uint2 raw = uint2(packed);
    float2 coord = float2(raw & 0x7FFFu) / 32768.0;
    float2 sign = select(float2(-1.0), float2(1.0), (raw >> 15) != 0u);
    return fma(sign, shrink, coord);
}

vertex TerrainVertexOut terrain_vertex(TerrainVertexIn in [[stage_in]],
                                       constant FrameUniforms &frame [[buffer(1)]],
                                       constant packed_float3 &sectionOffset [[buffer(2)]],
                                       texture2d<float> lightmap [[texture(0)]]) {
    constexpr sampler lightSampler(filter::linear, address::clamp_to_edge);

    float3 cameraRelative = decodePosition(in.position) + float3(sectionOffset);
    float2 lightCoord = float2(in.lightData.xy) / 256.0;
    uint material = in.lightData.z;

    TerrainVertexOut out;
    out.position = frame.viewProjection * float4(cameraRelative, 1.0);
    out.color = in.color * lightmap.sample(lightSampler, lightCoord, level(0));
    out.texCoord = decodeTexCoord(in.texcoord, frame.texCoordShrink);
    out.mipBias = (material & 1u) != 0u ? 0.0 : -4.0;
    out.alphaCutoff = kAlphaCutoffs[(material >> 1) & 3u];
    out.fogDistance = fogDistance(frame.fogShape, cameraRelative);
    return out;
}

// Two outputs: the color image, and the fragment's depth (equal to OpenGL window depth thanks to the
// projection remap) which the GL composite pass copies into Minecraft's depth buffer.
struct TerrainFragmentOut {
    float4 color [[color(0)]];
    float depth [[color(1)]];
};

// Separate translucent pass only: OpenGL's depth (terrain + entities) at each pixel, already in Metal's row order.
// The hardware depth test runs against Metal's own opaque depth; this adds the entities, which only
// OpenGL knows about. Small tolerance because OpenGL stored the depth with less precision.
constant float kEntityDepthTolerance = 1.0 / 1048576.0;

fragment TerrainFragmentOut terrain_fragment(TerrainVertexOut in [[stage_in]],
                                             constant FrameUniforms &frame [[buffer(1)]],
                                             texture2d<float> blockAtlas [[texture(0)]],
                                             texture2d<float, access::read> glDepth [[texture(1), function_constant(kGlDepthTest)]]) {
    if (kGlDepthTest && in.position.z > glDepth.read(uint2(in.position.xy)).r + kEntityDepthTolerance) {
        discard_fragment();
    }
    // Minecraft's block atlas: nearest texels, linear blend between mip levels.
    constexpr sampler atlasSampler(mag_filter::nearest, min_filter::nearest, mip_filter::linear,
                                   address::clamp_to_edge);

    float4 texel = blockAtlas.sample(atlasSampler, in.texCoord, bias(in.mipBias));
    if (kAlphaTest && texel.a < in.alphaCutoff) {
        discard_fragment();
    }
    TerrainFragmentOut out;
    float3 shaded = applyFog(texel.rgb * in.color.rgb * in.color.a, in.fogDistance, frame);
    out.color = kTranslucent ? float4(shaded * texel.a, texel.a) : float4(shaded, 1.0);
    out.depth = in.position.z;
    return out;
}

// ---- Translucent tile copy-out ----
// One 16x16 threadgroup per screen tile. If any pixel of the tile received a translucent fragment (its depth
// is below 1.0), the whole tile is copied from the private (compressed) textures into the shared IOSurface
// images, and the tile is marked in the tile mask. Writing uncompressed IOSurfaces is the expensive part, so
// this keeps the cost proportional to the translucent pixels actually visible. The tile mask is written for
// every tile every frame; OpenGL's composite skips unmarked tiles, so stale pixels are never read.

constant uint kTileSize = 16;

kernel void translucent_tile_copy(texture2d<float, access::read> srcColor [[texture(0)]],
                                  texture2d<float, access::read> srcDepth [[texture(1)]],
                                  texture2d<float, access::write> dstColor [[texture(2)]],
                                  texture2d<float, access::write> dstDepth [[texture(3)]],
                                  texture2d<float, access::write> tileMask [[texture(4)]],
                                  uint2 gid [[thread_position_in_grid]],
                                  uint2 tid [[thread_position_in_threadgroup]],
                                  uint2 tile [[threadgroup_position_in_grid]]) {
    threadgroup atomic_uint covered;
    bool leader = tid.x == 0 && tid.y == 0;
    if (leader) {
        atomic_store_explicit(&covered, 0u, memory_order_relaxed);
    }
    threadgroup_barrier(mem_flags::mem_threadgroup);

    float4 color = srcColor.read(gid);
    float depth = srcDepth.read(gid).r;
    if (depth < 1.0) {
        atomic_store_explicit(&covered, 1u, memory_order_relaxed);
    }
    threadgroup_barrier(mem_flags::mem_threadgroup);

    bool any = atomic_load_explicit(&covered, memory_order_relaxed) != 0u;
    if (any) {
        dstColor.write(color, gid);
        dstDepth.write(float4(depth, 0.0, 0.0, 0.0), gid);
    }
    if (leader) {
        tileMask.write(float4(any ? 1.0 : 0.0), tile);
    }
}
