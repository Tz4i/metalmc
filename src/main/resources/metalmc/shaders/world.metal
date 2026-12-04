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

// Per-draw state captured from Minecraft's RenderSystem; must match MMCWorldDraw bytes 64..319 (world.h).
struct WorldUniforms {
    float4x4 modelView;
    float4x4 projection;       // already remapped to Metal's 0..1 depth range
    float4 colorModulator;     // RenderSystem shader color
    float4 fogColor;
    float fogStart;
    float fogEnd;
    uint fogShape;             // 0 = sphere, 1 = cylinder
    uint padding;
    float4 light0;             // entity lighting directions (xyz)
    float4 light1;
    float3x3 inverseViewRotation;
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

// ---- Entities, block entities and text (milestone 8.2) ---------------------------------------------------
// Vertex layouts:
//   NEW_ENTITY                   float3 pos, uchar4 color, float2 uv0, short2 uv1 (overlay), short2 uv2 (light),
//                                char3 normal, 1 byte padding                                   (36 bytes)
//   POSITION_COLOR_TEX_LIGHTMAP  float3 pos, uchar4 color, float2 uv0, short2 uv2 (light)        (28 bytes)
// Textures: 0 = the draw's texture, 1 = overlay (hurt / white flash), 2 = lightmap.

struct EntityVertexIn {
    float3 position [[attribute(0)]];
    float4 color    [[attribute(1)]];
    float2 uv0      [[attribute(2)]];
    int2 uv1        [[attribute(3)]];
    int2 uv2        [[attribute(4)]];
    float3 normal   [[attribute(5)]];
};

struct TextVertexIn {
    float3 position [[attribute(0)]];
    float4 color    [[attribute(1)]];
    float2 uv0      [[attribute(2)]];
    int2 uv2        [[attribute(4)]];
};

struct EntityVertexOut {
    float4 position [[position]];
    float4 color;          // vertex color (lit, and for some programs times the lightmap)
    float4 lightColor;     // lightmap color (overlay programs)
    float4 overlayColor;   // overlay texel (overlay programs)
    float2 uv;
    float fogDistance;
};

// Minecraft's two-light entity shading: ambient 0.4 plus 0.6 per light facing the normal.
static float4 entityMixLight(constant WorldUniforms &u, float3 normal, float4 color) {
    float3 l0 = normalize(u.light0.xyz);
    float3 l1 = normalize(u.light1.xyz);
    float lit = min(1.0, (max(0.0, dot(l0, normal)) + max(0.0, dot(l1, normal))) * 0.6 + 0.4);
    return float4(color.rgb * lit, color.a);
}

// texelFetch(lightmap, uv2 / 16): the lightmap is 16x16, light levels come packed as 0..240.
static float4 entityLightmap(texture2d<float> lightmap, int2 uv2) {
    uint2 texel = uint2(clamp(uv2 / 16, int2(0), int2(15)));
    return lightmap.read(texel);
}

static float4 entityOverlay(texture2d<float> overlay, int2 uv1) {
    uint2 size = uint2(overlay.get_width(), overlay.get_height());
    uint2 texel = min(uint2(max(uv1, int2(0))), size - 1);
    return overlay.read(texel);
}

static EntityVertexOut entityTransform(float3 position, float2 uv, constant WorldUniforms &u) {
    EntityVertexOut out;
    out.position = u.projection * u.modelView * float4(position, 1.0);
    out.uv = uv;
    out.fogDistance = worldFogDistance(u.modelView, u.inverseViewRotation * position, u.fogShape);
    out.lightColor = float4(1.0);
    out.overlayColor = float4(0.0, 0.0, 0.0, 1.0);
    return out;
}

// entity_solid / cutout / cutout_no_cull(_z_offset) / smooth_cutout / translucent:
// lit color; overlay and lightmap applied per pixel.
vertex EntityVertexOut entity_overlay_vertex(EntityVertexIn in [[stage_in]], constant WorldUniforms &u [[buffer(1)]],
                                             texture2d<float> overlay [[texture(1)]],
                                             texture2d<float> lightmap [[texture(2)]]) {
    EntityVertexOut out = entityTransform(in.position, in.uv0, u);
    out.color = entityMixLight(u, in.normal, in.color);
    out.lightColor = entityLightmap(lightmap, in.uv2);
    out.overlayColor = entityOverlay(overlay, in.uv1);
    return out;
}

// entity_translucent_cull / item_entity_translucent_cull / entity_no_outline: lit color times lightmap, no overlay.
vertex EntityVertexOut entity_lit_vertex(EntityVertexIn in [[stage_in]], constant WorldUniforms &u [[buffer(1)]],
                                         texture2d<float> lightmap [[texture(2)]]) {
    EntityVertexOut out = entityTransform(in.position, in.uv0, u);
    out.color = entityMixLight(u, in.normal, in.color) * entityLightmap(lightmap, in.uv2);
    return out;
}

// entity_shadow / eyes: plain vertex color.
vertex EntityVertexOut entity_plain_vertex(EntityVertexIn in [[stage_in]], constant WorldUniforms &u [[buffer(1)]]) {
    EntityVertexOut out = entityTransform(in.position, in.uv0, u);
    out.color = in.color;
    return out;
}

// text (signs, name tags drawn with depth): vertex color times lightmap.
vertex EntityVertexOut text_vertex(TextVertexIn in [[stage_in]], constant WorldUniforms &u [[buffer(1)]],
                                   texture2d<float> lightmap [[texture(2)]]) {
    EntityVertexOut out = entityTransform(in.position, in.uv0, u);
    out.color = in.color * entityLightmap(lightmap, in.uv2);
    return out;
}

static float4 entityOverlayShade(float4 color, EntityVertexOut in, constant WorldUniforms &u) {
    color *= in.color * u.colorModulator;
    color.rgb = mix(in.overlayColor.rgb, color.rgb, in.overlayColor.a);
    color *= in.lightColor;
    return worldLinearFog(color, in.fogDistance, u);
}

fragment WorldFragmentOut entity_overlay_cutout_fragment(EntityVertexOut in [[stage_in]], constant WorldUniforms &u [[buffer(1)]],
                                                         texture2d<float> tex [[texture(0)]], sampler smp [[sampler(0)]]) {
    float4 color = tex.sample(smp, in.uv);
    if (color.a < 0.1) {
        discard_fragment();
    }
    return worldOut(entityOverlayShade(color, in, u), in.position);
}

fragment WorldFragmentOut entity_overlay_solid_fragment(EntityVertexOut in [[stage_in]], constant WorldUniforms &u [[buffer(1)]],
                                                        texture2d<float> tex [[texture(0)]], sampler smp [[sampler(0)]]) {
    return worldOut(entityOverlayShade(tex.sample(smp, in.uv), in, u), in.position);
}

fragment WorldFragmentOut entity_lit_cutout_fragment(EntityVertexOut in [[stage_in]], constant WorldUniforms &u [[buffer(1)]],
                                                     texture2d<float> tex [[texture(0)]], sampler smp [[sampler(0)]]) {
    float4 color = tex.sample(smp, in.uv) * in.color * u.colorModulator;
    if (color.a < 0.1) {
        discard_fragment();
    }
    return worldOut(worldLinearFog(color, in.fogDistance, u), in.position);
}

fragment WorldFragmentOut entity_lit_fragment(EntityVertexOut in [[stage_in]], constant WorldUniforms &u [[buffer(1)]],
                                              texture2d<float> tex [[texture(0)]], sampler smp [[sampler(0)]]) {
    float4 color = tex.sample(smp, in.uv) * in.color * u.colorModulator;
    return worldOut(worldLinearFog(color, in.fogDistance, u), in.position);
}

fragment WorldFragmentOut entity_shadow_fragment(EntityVertexOut in [[stage_in]], constant WorldUniforms &u [[buffer(1)]],
                                                 texture2d<float> tex [[texture(0)]], sampler smp [[sampler(0)]]) {
    float4 color = tex.sample(smp, clamp(in.uv, 0.0, 1.0)) * in.color * u.colorModulator;
    return worldOut(worldLinearFog(color, in.fogDistance, u), in.position);
}

// eyes (spiders, endermen, phantoms): unlit, fades out with fog instead of taking the fog color.
fragment WorldFragmentOut entity_eyes_fragment(EntityVertexOut in [[stage_in]], constant WorldUniforms &u [[buffer(1)]],
                                               texture2d<float> tex [[texture(0)]], sampler smp [[sampler(0)]]) {
    float4 color = tex.sample(smp, in.uv) * in.color;
    float fade = in.fogDistance <= u.fogStart ? 1.0
        : in.fogDistance >= u.fogEnd ? 0.0
        : smoothstep(u.fogEnd, u.fogStart, in.fogDistance);
    return worldOut(color * u.colorModulator * fade, in.position);
}

fragment WorldFragmentOut text_fragment(EntityVertexOut in [[stage_in]], constant WorldUniforms &u [[buffer(1)]],
                                        texture2d<float> tex [[texture(0)]], sampler smp [[sampler(0)]]) {
    float4 color = tex.sample(smp, in.uv) * in.color * u.colorModulator;
    if (color.a < 0.1) {
        discard_fragment();
    }
    return worldOut(worldLinearFog(color, in.fogDistance, u), in.position);
}
