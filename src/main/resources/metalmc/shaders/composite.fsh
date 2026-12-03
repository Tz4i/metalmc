#version 150

// The Metal terrain image and its depth (IOSurfaces), as rectangle textures sampled in pixel coordinates.
uniform sampler2DRect MetalImage;
uniform sampler2DRect MetalDepth;
// Fade factor (1 = fully opaque). The image is premultiplied, so scale all channels.
uniform float Opacity;

out vec4 fragColor;

void main() {
    // Metal's row 0 is the top of the image, GL's is the bottom: flip Y.
    ivec2 size = textureSize(MetalImage);
    vec2 coord = vec2(gl_FragCoord.x, float(size.y) - gl_FragCoord.y);

    // Metal depth is already OpenGL window depth. 1.0 = no terrain here: leave GL's color and depth alone.
    float depth = texture(MetalDepth, coord).r;
    if (depth >= 1.0) {
        discard;
    }
    gl_FragDepth = depth;
    fragColor = texture(MetalImage, coord) * Opacity;
}
