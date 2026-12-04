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

    // Metal depth is already OpenGL window depth. 1.0 = no terrain here: leave GL's color and depth alone,
    // unless Metal drew the background too (then the sky pixel is written; its depth 1.0 equals the clear).
    float depth = texture(MetalDepth, coord).r;
    if (Replace == 0 && depth >= 1.0) {
        discard;
    }
    gl_FragDepth = depth;
    fragColor = texture(MetalImage, coord) * Opacity;
}
