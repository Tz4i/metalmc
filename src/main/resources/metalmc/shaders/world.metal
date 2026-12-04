// MetalMC: Metal versions of Minecraft's simple core shaders, for world draws captured from OpenGL
// (milestone 8: sky first). Written for MetalMC to behave like the 1.20.1 shaders of the same name.
// Copyright 2026 Tz4i. Licensed under the Apache License, Version 2.0.
//
// Vertex layouts (Minecraft's DefaultVertexFormat, tightly packed):
//   POSITION            float3 pos                                   (12 bytes)
//   POSITION_COLOR      float3 pos, uchar4 color                     (16 bytes)
//   POSITION_TEX        float3 pos, float2 uv                        (20 bytes)
//   POSITION_TEX_COLOR  float3 pos, float2 uv, uchar4 color          (24 bytes)
// Vertex attributes: 0 = position, 1 = color, 2 = uv.

#include <metal_stdlib>
using namespace metal;

// Per-draw state captured from Minecraft's RenderSystem; must match WorldDraw bytes 64..239 in world.m.
struct WorldUniforms {
    float4x4 modelView;
    float4x4 projection;       // already remapped to Metal's 0..1 depth range
    float4 colorModulator;     // RenderSystem shader color
    float4 fogColor;
    float fogStart;
    float fogEnd;
    uint fogShape;             // 0 = sphere, 1 = cylinder
    uint padding;
};

struct WorldVertexIn {
    float3 position [[attribute(0)]];
    float4 color    [[attribute(1)]];
    float2 uv       [[attribute(2)]];
};

struct WorldVertexOut {
    float4 position [[position]];
    float4 color;
    float2 uv;
    float fogDistance;
};

// Both outputs of the shared render pass: the image, and depth for OpenGL (written only when the draw
// writes depth; the pipeline masks the second attachment otherwise).
struct WorldFragmentOut {
    float4 color [[color(0)]];
    float depth [[color(1)]];
};

// View-space distance used for fog: straight-line (sphere) or max of horizontal and vertical (cylinder).
static float worldFogDistance(float4x4 modelView, float3 pos, uint shape) {
    if (shape == 0u) {
        return length((modelView * float4(pos, 1.0)).xyz);
    }
    float horizontal = length((modelView * float4(pos.x, 0.0, pos.z, 1.0)).xyz);
    float vertical = length((modelView * float4(0.0, pos.y, 0.0, 1.0)).xyz);
    return max(horizontal, vertical);
}

static float4 worldLinearFog(float4 color, float distance, constant WorldUniforms &u) {
    if (distance <= u.fogStart) {
        return color;
    }
    float amount = distance < u.fogEnd ? smoothstep(u.fogStart, u.fogEnd, distance) : 1.0;
    return float4(mix(color.rgb, u.fogColor.rgb, amount * u.fogColor.a), color.a);
}

static WorldVertexOut worldTransform(WorldVertexIn in, constant WorldUniforms &u) {
    WorldVertexOut out;
    out.position = u.projection * u.modelView * float4(in.position, 1.0);
    out.color = in.color;
    out.uv = in.uv;
    out.fogDistance = worldFogDistance(u.modelView, in.position, u.fogShape);
    return out;
}

// One vertex function serves every layout: attributes missing from a layout get the vertex
// descriptor's defaults (color = (0,0,0,1), uv = 0) and are not used by that layout's fragment function.
vertex WorldVertexOut world_vertex(WorldVertexIn in [[stage_in]], constant WorldUniforms &u [[buffer(1)]]) {
    return worldTransform(in, u);
}

static WorldFragmentOut worldOut(float4 color, float4 position) {
    WorldFragmentOut out;
    out.color = color;
    out.depth = position.z;
    return out;
}

// "position": flat ColorModulator color with fog (sky plane, stars, dark half).
fragment WorldFragmentOut world_position_fragment(WorldVertexOut in [[stage_in]], constant WorldUniforms &u [[buffer(1)]]) {
    return worldOut(worldLinearFog(u.colorModulator, in.fogDistance, u), in.position);
}

// "position_color": vertex color times ColorModulator; fully transparent pixels are dropped (sunrise glow).
fragment WorldFragmentOut world_position_color_fragment(WorldVertexOut in [[stage_in]], constant WorldUniforms &u [[buffer(1)]]) {
    if (in.color.a == 0.0) {
        discard_fragment();
    }
    return worldOut(in.color * u.colorModulator, in.position);
}

// "position_tex": texture times ColorModulator; fully transparent texels are dropped (sun, moon).
fragment WorldFragmentOut world_position_tex_fragment(WorldVertexOut in [[stage_in]], constant WorldUniforms &u [[buffer(1)]],
                                                      texture2d<float> tex [[texture(0)]], sampler smp [[sampler(0)]]) {
    float4 color = tex.sample(smp, in.uv);
    if (color.a == 0.0) {
        discard_fragment();
    }
    return worldOut(color * u.colorModulator, in.position);
}

// "position_tex_color": texture times vertex color times ColorModulator; alpha below 0.1 dropped (End sky).
fragment WorldFragmentOut world_position_tex_color_fragment(WorldVertexOut in [[stage_in]], constant WorldUniforms &u [[buffer(1)]],
                                                            texture2d<float> tex [[texture(0)]], sampler smp [[sampler(0)]]) {
    float4 color = tex.sample(smp, in.uv) * in.color;
    if (color.a < 0.1) {
        discard_fragment();
    }
    return worldOut(color * u.colorModulator, in.position);
}
