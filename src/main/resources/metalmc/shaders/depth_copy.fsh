#version 150

// Copies Minecraft's depth buffer (terrain + entities) into a shared R32F image for Metal's translucent pass.
// OpenGL writes row 0 of the image as its BOTTOM row, Metal reads row 0 as the TOP row: flip Y here so
// Metal can read the image with plain pixel coordinates.
uniform sampler2D SceneDepth;

out vec4 fragColor;

void main() {
    ivec2 size = textureSize(SceneDepth, 0);
    ivec2 pixel = ivec2(int(gl_FragCoord.x), size.y - 1 - int(gl_FragCoord.y));
    fragColor = vec4(texelFetch(SceneDepth, pixel, 0).r, 0.0, 0.0, 1.0);
}
