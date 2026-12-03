// Milestone 2 test shader: one triangle, red corner at the TOP, green bottom-left, blue bottom-right.
// If red shows up at the bottom in-game, the image is upside down.
#include <metal_stdlib>
using namespace metal;

struct VertexOut {
    float4 position [[position]];
    float3 color;
};

constant float2 kPositions[3] = { float2(0.0, 0.6), float2(-0.6, -0.6), float2(0.6, -0.6) };
constant float3 kColors[3] = { float3(1, 0, 0), float3(0, 1, 0), float3(0, 0, 1) };

vertex VertexOut test_vertex(uint vid [[vertex_id]]) {
    VertexOut out;
    out.position = float4(kPositions[vid], 0.0, 1.0);
    out.color = kColors[vid];
    return out;
}

// Output is premultiplied alpha. Brightness pulses about twice per second so you can see
// Metal is drawing every frame.
fragment float4 test_fragment(VertexOut in [[stage_in]], constant float &time [[buffer(0)]]) {
    float pulse = 0.7 + 0.3 * sin(time * 6.0);
    float alpha = 0.6;
    return float4(in.color * pulse * alpha, alpha);
}
