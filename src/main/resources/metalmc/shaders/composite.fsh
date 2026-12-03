#version 150

// The Metal image (IOSurface) as a rectangle texture, sampled in pixel coordinates.
uniform sampler2DRect MetalImage;
// Debug fade (1 = fully opaque Metal image). The image is premultiplied, so scale all channels.
uniform float Opacity;

out vec4 fragColor;

void main() {
    // Metal's row 0 is the top of the image, GL's is the bottom: flip Y.
    ivec2 size = textureSize(MetalImage);
    vec2 coord = vec2(gl_FragCoord.x, float(size.y) - gl_FragCoord.y);
    fragColor = texture(MetalImage, coord) * Opacity;
}
