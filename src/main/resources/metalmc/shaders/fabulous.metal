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

// Blends the main layer and the active layers (bit layer-1 of activeLayers) far to near.
static float4 fabulousMerge(float4 mainColor, float mainDepth, thread const float4 *layerColor,
                            thread const float *layerDepth, uint activeLayers) {
    float4 colors[kFabulousLayers + 1];
    float depths[kFabulousLayers + 1];
    colors[0] = mainColor;
    depths[0] = mainDepth;
    uint count = 1;
    for (uint layer = 0; layer < kFabulousLayers; layer++) {
        if ((activeLayers & (1u << layer)) == 0 || layerColor[layer].a <= 0.0) {
            continue;
        }
        float depth = layerDepth[layer];
        // Keep the list sorted far to near; equal depths keep their layer order.
        uint slot = count++;
        while (slot > 0 && depths[slot - 1] < depth) {
            colors[slot] = colors[slot - 1];
            depths[slot] = depths[slot - 1];
            slot--;
        }
        colors[slot] = layerColor[layer];
        depths[slot] = depth;
    }
    float4 result = colors[0];
    for (uint i = 1; i < count; i++) {
        result = result * (1.0 - colors[i].a) + colors[i];
    }
    return result;
}

// Layers in separate images: reads the main layer from the attachment it is being drawn over (Apple GPUs can
// read the current pixel) and the layers from their images.
fragment float4 fabulous_fragment(FabulousVertexOut in [[stage_in]],
                                  float4 mainColor [[color(0)]],
                                  depth2d<float, access::read> mainDepth [[texture(0)]],
                                  array<texture2d<float, access::read>, kFabulousLayers> layerColors [[texture(1)]],
                                  array<depth2d<float, access::read>, kFabulousLayers> layerDepths [[texture(6)]],
                                  constant uint &activeLayers [[buffer(0)]]) {
    uint2 pixel = uint2(in.position.xy);
    float4 colors[kFabulousLayers];
    float depths[kFabulousLayers];
    for (uint layer = 0; layer < kFabulousLayers; layer++) {
        bool active = (activeLayers & (1u << layer)) != 0;
        colors[layer] = active ? layerColors[layer].read(pixel) : float4(0.0);
        depths[layer] = active ? layerDepths[layer].read(pixel) : 1.0;
    }
    return fabulousMerge(mainColor, mainDepth.read(pixel), colors, depths, activeLayers);
}

// Layers on-chip (milestone 8.8): the whole Fabulous frame is one render pass. Attachment 0 is the layer being
// drawn, 1 its depth (the copy of the depth buffer the world shaders write), 2 to 7 hold the finished main
// layer and layers 1 to 5 as (packed RGBA8 color, depth bits). Nothing but attachment 0 (and 1 for OpenGL) is
// ever written to memory.
struct FabulousSlotsOut {
    float4 color [[color(0)]];
    float depth [[color(1)]];
    uint2 slot0 [[color(2)]];
    uint2 slot1 [[color(3)]];
    uint2 slot2 [[color(4)]];
    uint2 slot3 [[color(5)]];
    uint2 slot4 [[color(6)]];
    uint2 slot5 [[color(7)]];
    float bufferDepth [[depth(any)]];
};

struct FabulousStashParams {
    uint mainIsCurrent;   // the layer being saved is the main layer
    uint nextStartsEmpty; // the next layer starts with empty depth (weather, clouds) instead of the main depth
};

// Saves the finished layer into its slot (the pipeline only lets that slot be written), then gets the
// attachments ready for the next layer: transparent black, and the main depth or empty depth (both in the
// depth buffer and in attachment 1).
fragment FabulousSlotsOut fabulous_stash(FabulousVertexOut in [[stage_in]],
                                         float4 color [[color(0)]],
                                         float depth [[color(1)]],
                                         uint2 mainSlot [[color(2)]],
                                         constant FabulousStashParams &p [[buffer(0)]]) {
    uint2 packed = uint2(pack_float_to_unorm4x8(color), as_type<uint>(depth));
    float mainDepth = p.mainIsCurrent != 0 ? depth : as_type<float>(mainSlot.y);
    float next = p.nextStartsEmpty != 0 ? 1.0 : mainDepth;
    FabulousSlotsOut out;
    out.color = float4(0.0);
    out.depth = next;
    out.slot0 = out.slot1 = out.slot2 = out.slot3 = out.slot4 = out.slot5 = packed;
    out.bufferDepth = next;
    return out;
}

static void unpackSlot(uint2 slot, thread float4 &color, thread float &depth) {
    color = unpack_unorm4x8_to_float(slot.x);
    depth = as_type<float>(slot.y);
}

// Merges the saved layers into attachment 0 (only active slots are read: the others hold garbage).
fragment float4 fabulous_slots_merge(FabulousVertexOut in [[stage_in]],
                                     uint2 slot0 [[color(2)]], uint2 slot1 [[color(3)]], uint2 slot2 [[color(4)]],
                                     uint2 slot3 [[color(5)]], uint2 slot4 [[color(6)]], uint2 slot5 [[color(7)]],
                                     constant uint &activeLayers [[buffer(0)]]) {
    float4 mainColor;
    float mainDepth;
    unpackSlot(slot0, mainColor, mainDepth);
    uint2 slots[kFabulousLayers] = { slot1, slot2, slot3, slot4, slot5 };
    float4 colors[kFabulousLayers];
    float depths[kFabulousLayers];
    for (uint layer = 0; layer < kFabulousLayers; layer++) {
        if ((activeLayers & (1u << layer)) != 0) {
            unpackSlot(slots[layer], colors[layer], depths[layer]);
        } else {
            colors[layer] = float4(0.0);
            depths[layer] = 1.0;
        }
    }
    return fabulousMerge(mainColor, mainDepth, colors, depths, activeLayers);
}
