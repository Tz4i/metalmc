// MetalMC: Fabulous graphics (milestone 8.7). Merges the world layers Minecraft keeps apart in Fabulous mode
// (main, translucent, item entities, particles, weather, clouds) per pixel, far to near.
// Written for MetalMC; behaves like the 1.20.1 "transparency" post effect: each layer holds premultiplied
// color and the depth of what was drawn into it, layers with alpha 0 are skipped, and the rest are blended
// "over" one another from the farthest to the nearest, starting from the main layer.
// Copyright 2026 Tz4i. Licensed under the Apache License, Version 2.0.

#include <metal_stdlib>
using namespace metal;

struct FabulousVertexOut {
    float4 position [[position]];
};

// One triangle covering the screen.
vertex FabulousVertexOut fabulous_vertex(uint vid [[vertex_id]]) {
    float2 p = float2(float((vid << 1) & 2), float(vid & 2));
    FabulousVertexOut out;
    out.position = float4(p * 2.0 - 1.0, 0.0, 1.0);
    return out;
}

constant uint kFabulousLayers = 5;   // translucent, item entities, particles, weather, clouds

// Reads the main layer from the attachment it is being drawn over (Apple GPUs can read the current pixel).
fragment float4 fabulous_fragment(FabulousVertexOut in [[stage_in]],
                                  float4 mainColor [[color(0)]],
                                  depth2d<float, access::read> mainDepth [[texture(0)]],
                                  array<texture2d<float, access::read>, kFabulousLayers> layerColors [[texture(1)]],
                                  array<depth2d<float, access::read>, kFabulousLayers> layerDepths [[texture(6)]],
                                  constant uint &activeLayers [[buffer(0)]]) {
    uint2 pixel = uint2(in.position.xy);
    float4 colors[kFabulousLayers + 1];
    float depths[kFabulousLayers + 1];
    colors[0] = mainColor;
    depths[0] = mainDepth.read(pixel);
    uint count = 1;
    for (uint layer = 0; layer < kFabulousLayers; layer++) {
        if ((activeLayers & (1u << layer)) == 0) {
            continue;
        }
        float4 color = layerColors[layer].read(pixel);
        if (color.a <= 0.0) {
            continue;
        }
        float depth = layerDepths[layer].read(pixel);
        // Keep the list sorted far to near; equal depths keep their layer order.
        uint slot = count++;
        while (slot > 0 && depths[slot - 1] < depth) {
            colors[slot] = colors[slot - 1];
            depths[slot] = depths[slot - 1];
            slot--;
        }
        colors[slot] = color;
        depths[slot] = depth;
    }
    float4 result = colors[0];
    for (uint i = 1; i < count; i++) {
        result = result * (1.0 - colors[i].a) + colors[i];
    }
    return result;
}
