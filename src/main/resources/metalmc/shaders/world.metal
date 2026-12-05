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
    float gameTime;            // RenderSystem shader game time (0..1 over a Minecraft day)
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
// position_tex_color_normal (clouds): texture times vertex color, alpha test at 0.1, fog. The normal is unused.
fragment WorldFragmentOut clouds_fragment(WorldVertexOut in [[stage_in]], constant WorldUniforms &u [[buffer(1)]],
                                          texture2d<float> tex [[texture(0)]], sampler smp [[sampler(0)]]) {
    float4 color = tex.sample(smp, in.uv) * in.color * u.colorModulator;
    if (color.a < 0.1) {
        discard_fragment();
    }
    return worldOut(worldLinearFog(color, in.fogDistance, u), in.position);
}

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

// particles: like text (vertex color times lightmap, alpha test), fog distance from the plain position.
vertex EntityVertexOut particle_vertex(TextVertexIn in [[stage_in]], constant WorldUniforms &u [[buffer(1)]],
                                       texture2d<float> lightmap [[texture(2)]]) {
    EntityVertexOut out = entityTransform(in.position, in.uv0, u);
    out.color = in.color * entityLightmap(lightmap, in.uv2);
    out.fogDistance = worldFogDistance(u.modelView, in.position, u.fogShape);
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

// ---- end portal / end gateway (block entities) ----
// The surface shows two textures in screen space: a dim star field, plus layers of the portal texture, each
// rotated, scaled and scrolled over time by its own amount, and tinted by its own color. Only the position
// is used from the vertices; texture coordinates come from the clip-space position.

struct EndPortalVertexIn {
    float3 position [[attribute(0)]];
};

struct EndPortalVertexOut {
    float4 position [[position]];
    float3 screen;   // (x, y, w): x/w and y/w are 0..1 across the screen, y up (like OpenGL)
};

vertex EndPortalVertexOut end_portal_vertex(EndPortalVertexIn in [[stage_in]], constant WorldUniforms &u [[buffer(1)]]) {
    EndPortalVertexOut out;
    out.position = u.projection * u.modelView * float4(in.position, 1.0);
    // Interpolated undivided, divided per fragment: perspective-correct screen coordinates.
    out.screen = float3(0.5 * (out.position.xy + out.position.w), out.position.w);
    return out;
}

// Tint of the star field (index 0) and of portal layer i + 1 (index i).
constant float3 kEndPortalTints[16] = {
    float3(0.022087, 0.098399, 0.110818), float3(0.011892, 0.095924, 0.089485),
    float3(0.027636, 0.101689, 0.100326), float3(0.046564, 0.109883, 0.114838),
    float3(0.064901, 0.117696, 0.097189), float3(0.063761, 0.086895, 0.123646),
    float3(0.084817, 0.111994, 0.166380), float3(0.097489, 0.154120, 0.091064),
    float3(0.106152, 0.131144, 0.195191), float3(0.097721, 0.110188, 0.187229),
    float3(0.133516, 0.138278, 0.148582), float3(0.070006, 0.243332, 0.235792),
    float3(0.196766, 0.142899, 0.214696), float3(0.047281, 0.315338, 0.321970),
    float3(0.204675, 0.390010, 0.302066), float3(0.080955, 0.314821, 0.661491),
};

// Texture coordinates of portal layer `layer` (1-based) for screen position `s` (0..1).
static float2 endPortalLayerUV(float2 s, float layer, float gameTime) {
    float angle = (layer * layer * 4321.0 + layer * 9.0) * 2.0 * (M_PI_F / 180.0);
    float c = cos(angle);
    float n = sin(angle);
    float scale = (4.5 - layer / 4.0) * 2.0;
    float2 rotated = scale * float2(s.x * c - s.y * n, s.x * n + s.y * c);
    float2 scrolled = rotated + float2(17.0 / layer, (2.0 + layer / 1.5) * (gameTime * 1.5));
    return scrolled * 0.5 + 0.25;
}

static WorldFragmentOut endPortalColor(EndPortalVertexOut in, constant WorldUniforms &u, int layers,
                                       texture2d<float> sky, texture2d<float> portal) {
    // Both textures: nearest texels, repeating (the layer coordinates keep growing with time).
    constexpr sampler smp(filter::nearest, address::repeat);
    float2 s = in.screen.xy / in.screen.z;
    float3 color = sky.sample(smp, s).rgb * kEndPortalTints[0];
    for (int i = 0; i < layers; i++) {
        color += portal.sample(smp, endPortalLayerUV(s, float(i + 1), u.gameTime)).rgb * kEndPortalTints[i];
    }
    return worldOut(float4(color, 1.0), in.position);
}

fragment WorldFragmentOut end_portal_fragment(EndPortalVertexOut in [[stage_in]], constant WorldUniforms &u [[buffer(1)]],
                                              texture2d<float> sky [[texture(0)]], texture2d<float> portal [[texture(1)]]) {
    return endPortalColor(in, u, 15, sky, portal);
}

fragment WorldFragmentOut end_gateway_fragment(EndPortalVertexOut in [[stage_in]], constant WorldUniforms &u [[buffer(1)]],
                                               texture2d<float> sky [[texture(0)]], texture2d<float> portal [[texture(1)]]) {
    return endPortalColor(in, u, 16, sky, portal);
}

// ---- lines (block outline, ...) ----
// Minecraft stores each line segment as 4 vertices (both end points twice), with the segment's direction in
// the normal, and draws them as quads: each vertex is pushed sideways in screen space, even vertices to one
// side and odd ones to the other, so the line is LineWidth pixels wide whatever its distance.

struct LinesVertexIn {
    float3 position [[attribute(0)]];
    float4 color    [[attribute(1)]];
    float3 normal   [[attribute(5)]];
};

struct LineParams {
    float2 screenSize;   // pixels
    float lineWidth;     // pixels
    float padding;
};

vertex WorldVertexOut lines_vertex(LinesVertexIn in [[stage_in]], uint vertexId [[vertex_id]],
                                   constant WorldUniforms &u [[buffer(1)]], constant LineParams &line [[buffer(4)]]) {
    // Pulled slightly towards the camera, so an outline wins against the block faces it surrounds.
    const float shrink = 1.0 - 1.0 / 256.0;
    float4 viewStart = u.modelView * float4(in.position, 1.0);
    float4 viewEnd = u.modelView * float4(in.position + in.normal, 1.0);
    float4 clipStart = u.projection * float4(viewStart.xyz * shrink, viewStart.w);
    float4 clipEnd = u.projection * float4(viewEnd.xyz * shrink, viewEnd.w);
    float3 ndcStart = clipStart.xyz / clipStart.w;
    float2 ndcEnd = clipEnd.xy / clipEnd.w;

    float2 direction = normalize((ndcEnd - ndcStart.xy) * line.screenSize);
    float2 offset = float2(-direction.y, direction.x) * line.lineWidth / line.screenSize;
    if (offset.x < 0.0) {
        offset = -offset;   // same side for both ends of the segment
    }
    float side = (vertexId & 1u) == 0u ? 1.0 : -1.0;

    WorldVertexOut out;
    out.position = float4((ndcStart + float3(offset * side, 0.0)) * clipStart.w, clipStart.w);
    out.color = in.color;
    out.uv = float2(0.0);
    out.fogDistance = worldFogDistance(u.modelView, in.position, u.fogShape);
    return out;
}

fragment WorldFragmentOut lines_fragment(WorldVertexOut in [[stage_in]], constant WorldUniforms &u [[buffer(1)]]) {
    return worldOut(worldLinearFog(in.color * u.colorModulator, in.fogDistance, u), in.position);
}

// ---- Sodium's clouds ----
// Sodium replaces vanilla's clouds with its own geometry (POSITION_COLOR) and shader: flat vertex color tinted
// by the shader color, pulled 30% towards the fog color, and faded out (alpha) over a wide band starting at
// FogStart, by horizontal distance from the camera.

struct SodiumCloudsVertexIn {
    float3 position [[attribute(0)]];
    float4 color    [[attribute(1)]];
};

vertex WorldVertexOut sodium_clouds_vertex(SodiumCloudsVertexIn in [[stage_in]], constant WorldUniforms &u [[buffer(1)]]) {
    WorldVertexOut out;
    out.position = u.projection * u.modelView * float4(in.position, 1.0);
    out.color = in.color;
    out.uv = float2(0.0);
    out.fogDistance = length((u.modelView * float4(in.position.x, 0.0, in.position.z, 1.0)).xyz);
    return out;
}

fragment WorldFragmentOut sodium_clouds_fragment(WorldVertexOut in [[stage_in]], constant WorldUniforms &u [[buffer(1)]]) {
    float4 color = in.color * u.colorModulator;
    if (color.a < 0.1) {
        discard_fragment();
    }
    float fadeEnd = u.fogStart + (u.fogEnd - u.fogStart) * 4.0;
    float fade = in.fogDistance <= u.fogStart ? 1.0
        : in.fogDistance >= fadeEnd ? 0.0
        : smoothstep(fadeEnd, u.fogStart, in.fogDistance);
    float alpha = clamp(color.a * fade * u.fogColor.a, 0.0, 1.0);
    return worldOut(float4(mix(u.fogColor.rgb, color.rgb, 0.7), alpha), in.position);
}
