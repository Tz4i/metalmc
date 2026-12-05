// MetalMC's own shaders for the Metal backend (Minecraft's shaders come from SPIR-V via SPIRV-Cross).
// Copyright 2026 Tz4i. Licensed under the Apache License, Version 2.0.
#include <metal_stdlib>
using namespace metal;

struct PresentVertexOut {
    float4 position [[position]];
    float2 uv;
};

// Fullscreen triangle. Rendered images keep clip-space "up" in their last row, like on renderpearl's GL and Vulkan
// backends (Vulkan's present blit flips too), so the window gets the image turned over.
vertex PresentVertexOut present_vertex(uint vid [[vertex_id]]) {
    float2 uv = float2((vid << 1) & 2, vid & 2);
    PresentVertexOut out;
    out.position = float4(uv.x * 2.0 - 1.0, 1.0 - uv.y * 2.0, 0.0, 1.0);
    out.uv = float2(uv.x, 1.0 - uv.y);
    return out;
}

fragment float4 present_fragment(PresentVertexOut in [[stage_in]], texture2d<float> source [[texture(0)]],
                                 sampler s [[sampler(0)]]) {
    return float4(source.sample(s, in.uv).rgb, 1.0);
}

// Partial clears: a fullscreen triangle, limited to the region by viewport and scissor, writing the clear color
// and (through the vertex z) the clear depth.
struct ClearParams {
    float4 color;
    float depth;
};

vertex float4 clear_vertex(uint vid [[vertex_id]], constant ClearParams &p [[buffer(0)]]) {
    float2 uv = float2((vid << 1) & 2, vid & 2);
    return float4(uv * 2.0 - 1.0, p.depth, 1.0);
}

fragment float4 clear_fragment(constant ClearParams &p [[buffer(0)]]) {
    return p.color;
}

// Depth-only clears have no color target, so no fragment function.
