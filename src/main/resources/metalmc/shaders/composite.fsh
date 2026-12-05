#version 150

// The Metal terrain image and its depth (IOSurfaces), as rectangle textures sampled in pixel coordinates.
uniform sampler2DRect MetalImage;
uniform sampler2DRect MetalDepth;
// Optional (translucent pass): one texel per 16x16 tile, 1 = the tile was written this frame. Pixels in
// other tiles hold stale data from earlier frames and must be skipped.
uniform sampler2DRect TileMask;
uniform int UseTileMask;
// 1 = Metal drew the whole background (sky included): write every pixel instead of only terrain pixels.
uniform int Replace;
// 1 = color only (final Metal pass): MetalDepth holds no data this frame, OpenGL's depth is not written.
uniform int NoDepth;
// Fade factor (1 = fully opaque). The image is premultiplied, so scale all channels.
uniform float Opacity;

const int TILE_SIZE = 16;  // must match kTileSize in terrain.metal / frame.m

out vec4 fragColor;

void main() {
    // Metal's row 0 is the top of the image, GL's is the bottom: flip Y.
    ivec2 size = textureSize(MetalImage);
    vec2 coord = vec2(gl_FragCoord.x, float(size.y) - gl_FragCoord.y);

    if (UseTileMask != 0 && texelFetch(TileMask, ivec2(coord) / TILE_SIZE).r < 0.5) {
        discard;
    }

    vec4 color = texture(MetalImage, coord);
    if (NoDepth != 0) {
        // Premultiplied: a fully transparent pixel would not change anything; skip it.
        if (Replace == 0 && color.a <= 0.0) {
            discard;
        }
        gl_FragDepth = 1.0;   // ignored: depth test and depth writes are off
        fragColor = color * Opacity;
        return;
    }

    // Metal depth is already OpenGL window depth. 1.0 = no terrain here: leave GL's color and depth alone,
    // unless Metal drew the background too (then the sky pixel is written; its depth 1.0 equals the clear).
    float depth = texture(MetalDepth, coord).r;
    if (Replace == 0 && depth >= 1.0) {
        discard;
    }
    gl_FragDepth = depth;
    fragColor = color * Opacity;
}
