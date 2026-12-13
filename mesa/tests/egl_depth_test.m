// Depth test for the Mesa patches: a Metal depth texture shared with OpenGL (Zink on KosmicKrisp).
//   eglCreateImage(EGL_METAL_TEXTURE_ANGLE, id<MTLTexture>, {EGL_WIDTH, EGL_HEIGHT,
//                  EGL_TEXTURE_INTERNAL_FORMAT_ANGLE = GL_DEPTH_COMPONENT32F or GL_DEPTH32F_STENCIL8})
//   1. Metal clears depth to 0.25, GL depth-tests against it (two quads: depth 0.5 must fail, 0.1 must pass).
//   2. GL clears depth to 0.75 and draws a quad writing 0.5 on the left half, Metal reads the depth back.
//   3. (d32s8 only) GL clears stencil to 0x5A, Metal reads the stencil back.
//   4. GL samples the depth texture (texelFetch) into a color target.
// Usage: egl_depth_test [d32|d32s8|d16]. Texture usage is MetalMC's (ShaderRead | PixelFormatView | RenderTarget).
// Run with GALLIUM_DRIVER=zink, VK_DRIVER_FILES=<kosmickrisp icd>, MESA_GL_VERSION_OVERRIDE=3.3.
#import <Metal/Metal.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <EGL/eglext_angle.h>
#include <GL/glcorearb.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define W 256
#define H 128

typedef void (*PFNGLEGLIMAGETARGETTEXSTORAGEEXTPROC)(GLenum, GLeglImageOES, const GLint *);
#define GLF(type, name) static type name;
#define GL_FUNCS(X) \
    X(PFNGLGENTEXTURESPROC, glGenTextures) X(PFNGLBINDTEXTUREPROC, glBindTexture) \
    X(PFNGLGENFRAMEBUFFERSPROC, glGenFramebuffers) X(PFNGLBINDFRAMEBUFFERPROC, glBindFramebuffer) \
    X(PFNGLFRAMEBUFFERTEXTURE2DPROC, glFramebufferTexture2D) X(PFNGLCHECKFRAMEBUFFERSTATUSPROC, glCheckFramebufferStatus) \
    X(PFNGLGENRENDERBUFFERSPROC, glGenRenderbuffers) X(PFNGLBINDRENDERBUFFERPROC, glBindRenderbuffer) \
    X(PFNGLRENDERBUFFERSTORAGEPROC, glRenderbufferStorage) X(PFNGLFRAMEBUFFERRENDERBUFFERPROC, glFramebufferRenderbuffer) \
    X(PFNGLVIEWPORTPROC, glViewport) X(PFNGLCLEARCOLORPROC, glClearColor) X(PFNGLCLEARPROC, glClear) \
    X(PFNGLCLEARDEPTHPROC, glClearDepth) X(PFNGLCLEARSTENCILPROC, glClearStencil) \
    X(PFNGLDEPTHFUNCPROC, glDepthFunc) X(PFNGLDEPTHMASKPROC, glDepthMask) \
    X(PFNGLTEXPARAMETERIPROC, glTexParameteri) X(PFNGLENABLEPROC, glEnable) X(PFNGLDISABLEPROC, glDisable) \
    X(PFNGLFINISHPROC, glFinish) X(PFNGLREADPIXELSPROC, glReadPixels) X(PFNGLGETERRORPROC, glGetError) \
    X(PFNGLGETSTRINGPROC, glGetString) X(PFNGLCREATESHADERPROC, glCreateShader) \
    X(PFNGLSHADERSOURCEPROC, glShaderSource) X(PFNGLCOMPILESHADERPROC, glCompileShader) \
    X(PFNGLCREATEPROGRAMPROC, glCreateProgram) X(PFNGLATTACHSHADERPROC, glAttachShader) \
    X(PFNGLLINKPROGRAMPROC, glLinkProgram) X(PFNGLUSEPROGRAMPROC, glUseProgram) \
    X(PFNGLGETUNIFORMLOCATIONPROC, glGetUniformLocation) X(PFNGLUNIFORM1FPROC, glUniform1f) \
    X(PFNGLGENVERTEXARRAYSPROC, glGenVertexArrays) X(PFNGLBINDVERTEXARRAYPROC, glBindVertexArray) \
    X(PFNGLDRAWARRAYSPROC, glDrawArrays) X(PFNGLEGLIMAGETARGETTEXSTORAGEEXTPROC, glEGLImageTargetTexStorageEXT)
GL_FUNCS(GLF)
#define GLLOAD(type, name) name = (type)eglGetProcAddress(#name); if (!name) { printf("FAIL: no %s\n", #name); return 1; }

static int expectRGBA(const char *what, const uint8_t *p, int r, int g, int b, int a) {
    int ok = abs(p[0] - r) <= 1 && abs(p[1] - g) <= 1 && abs(p[2] - b) <= 1 && abs(p[3] - a) <= 1;
    printf("  %-40s %s: got %3d %3d %3d %3d, want %3d %3d %3d %3d\n", what, ok ? "OK  " : "FAIL", p[0], p[1], p[2], p[3], r, g, b, a);
    return ok;
}
static int expectF(const char *what, float got, float want) {
    int ok = fabsf(got - want) < 1e-4f;
    printf("  %-40s %s: got %.5f, want %.5f\n", what, ok ? "OK  " : "FAIL", got, want);
    return ok;
}

// Draws a quad over x in [x0, x1] (NDC) at NDC depth z; the colour is green when the fragment depth is < 0.3.
static GLint uX0, uX1, uZ;
static void quad(float x0, float x1, float z) {
    glUniform1f(uX0, x0); glUniform1f(uX1, x1); glUniform1f(uZ, z);
    glDrawArrays(GL_TRIANGLES, 0, 6);
}

int main(int argc, char **argv) {
    @autoreleasepool {
    int stencil = argc > 1 && strcmp(argv[1], "d32s8") == 0;
    int d16 = argc > 1 && strcmp(argv[1], "d16") == 0;
    MTLPixelFormat mfmt = stencil ? MTLPixelFormatDepth32Float_Stencil8 : d16 ? MTLPixelFormatDepth16Unorm : MTLPixelFormatDepth32Float;
    GLint glfmt = stencil ? GL_DEPTH32F_STENCIL8 : d16 ? GL_DEPTH_COMPONENT16 : GL_DEPTH_COMPONENT32F;
    printf("format: %s\n", stencil ? "Depth32Float_Stencil8 / GL_DEPTH32F_STENCIL8"
                        : d16 ? "Depth16Unorm / GL_DEPTH_COMPONENT16" : "Depth32Float / GL_DEPTH_COMPONENT32F");
    int bpp = d16 ? 2 : 4;

    id<MTLDevice> mtl = MTLCreateSystemDefaultDevice();
    id<MTLCommandQueue> mq = [mtl newCommandQueue];
    MTLTextureDescriptor *td = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:mfmt width:W height:H mipmapped:NO];
    td.usage = MTLTextureUsageShaderRead | MTLTextureUsagePixelFormatView | MTLTextureUsageRenderTarget;
    td.storageMode = MTLStorageModePrivate;
    id<MTLTexture> tex = [mtl newTextureWithDescriptor:td];

    // Metal clears depth to 0.25 (and stencil to 0) before GL sees the texture
    MTLRenderPassDescriptor *rp = [MTLRenderPassDescriptor renderPassDescriptor];
    rp.depthAttachment.texture = tex; rp.depthAttachment.loadAction = MTLLoadActionClear;
    rp.depthAttachment.storeAction = MTLStoreActionStore; rp.depthAttachment.clearDepth = 0.25;
    if (stencil) {
        rp.stencilAttachment.texture = tex; rp.stencilAttachment.loadAction = MTLLoadActionClear;
        rp.stencilAttachment.storeAction = MTLStoreActionStore; rp.stencilAttachment.clearStencil = 0;
    }
    id<MTLCommandBuffer> mcb = [mq commandBuffer];
    [[mcb renderCommandEncoderWithDescriptor:rp] endEncoding]; [mcb commit]; [mcb waitUntilCompleted];

    PFNEGLGETPLATFORMDISPLAYEXTPROC gpd = (void *)eglGetProcAddress("eglGetPlatformDisplayEXT");
    EGLDisplay d = gpd(EGL_PLATFORM_SURFACELESS_MESA, NULL, NULL);
    if (!eglInitialize(d, NULL, NULL) || !eglBindAPI(EGL_OPENGL_API)) { printf("FAIL: EGL init\n"); return 1; }
    EGLint ca[] = { EGL_CONTEXT_MAJOR_VERSION, 3, EGL_CONTEXT_MINOR_VERSION, 3,
        EGL_CONTEXT_OPENGL_PROFILE_MASK, EGL_CONTEXT_OPENGL_CORE_PROFILE_BIT, EGL_NONE };
    EGLContext c = eglCreateContext(d, EGL_NO_CONFIG_KHR, EGL_NO_CONTEXT, ca);
    if (c == EGL_NO_CONTEXT || !eglMakeCurrent(d, EGL_NO_SURFACE, EGL_NO_SURFACE, c)) { printf("FAIL: EGL context\n"); return 1; }
    GL_FUNCS(GLLOAD)
    printf("GL %s | %s\n", glGetString(GL_VERSION), glGetString(GL_RENDERER));

    EGLAttrib ia[] = { EGL_WIDTH, W, EGL_HEIGHT, H, EGL_TEXTURE_INTERNAL_FORMAT_ANGLE, glfmt, EGL_NONE };
    EGLImage img = eglCreateImage(d, EGL_NO_CONTEXT, EGL_METAL_TEXTURE_ANGLE, (__bridge EGLClientBuffer)tex, ia);
    if (img == EGL_NO_IMAGE) { printf("FAIL: eglCreateImage error 0x%x\n", eglGetError()); return 1; }
    printf("eglCreateImage(EGL_METAL_TEXTURE_ANGLE, depth): OK\n");

    GLuint gltex, fbo, color;
    glGenTextures(1, &gltex); glBindTexture(GL_TEXTURE_2D, gltex);
    glEGLImageTargetTexStorageEXT(GL_TEXTURE_2D, (GLeglImageOES)img, NULL);
    GLenum err = glGetError();
    if (err) { printf("FAIL: glEGLImageTargetTexStorageEXT GL error 0x%x\n", err); return 1; }
    glGenRenderbuffers(1, &color); glBindRenderbuffer(GL_RENDERBUFFER, color);
    glRenderbufferStorage(GL_RENDERBUFFER, GL_RGBA8, W, H);
    glGenFramebuffers(1, &fbo); glBindFramebuffer(GL_FRAMEBUFFER, fbo);
    glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_RENDERBUFFER, color);
    glFramebufferTexture2D(GL_FRAMEBUFFER, stencil ? GL_DEPTH_STENCIL_ATTACHMENT : GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, gltex, 0);
    GLenum st = glCheckFramebufferStatus(GL_FRAMEBUFFER);
    if (st != GL_FRAMEBUFFER_COMPLETE) { printf("FAIL: FBO incomplete 0x%x\n", st); return 1; }
    glViewport(0, 0, W, H);

    const char *vs = "#version 330 core\nuniform float x0, x1, z;\n"
                     "const vec2 q[6] = vec2[](vec2(0,0), vec2(1,0), vec2(1,1), vec2(0,0), vec2(1,1), vec2(0,1));\n"
                     "void main(){ vec2 t = q[gl_VertexID]; gl_Position = vec4(mix(x0, x1, t.x), t.y * 2.0 - 1.0, z, 1.0); }\n";
    const char *fs = "#version 330 core\nout vec4 o;\n"
                     "void main(){ o = gl_FragCoord.z < 0.3 ? vec4(0,1,0,1) : vec4(1,0,0,1); }\n";
    GLuint s1 = glCreateShader(GL_VERTEX_SHADER), s2 = glCreateShader(GL_FRAGMENT_SHADER), prog = glCreateProgram();
    glShaderSource(s1, 1, &vs, NULL); glCompileShader(s1); glShaderSource(s2, 1, &fs, NULL); glCompileShader(s2);
    glAttachShader(prog, s1); glAttachShader(prog, s2); glLinkProgram(prog); glUseProgram(prog);
    uX0 = glGetUniformLocation(prog, "x0"); uX1 = glGetUniformLocation(prog, "x1"); uZ = glGetUniformLocation(prog, "z");
    GLuint vao; glGenVertexArrays(1, &vao); glBindVertexArray(vao);

    // --- 1. depth test against Metal's 0.25: left quad at depth 0.5 (fails), right quad at depth 0.1 (passes)
    glClearColor(0.25f, 0.5f, 0.75f, 1); glClear(GL_COLOR_BUFFER_BIT);
    glEnable(GL_DEPTH_TEST); glDepthFunc(GL_LESS); glDepthMask(GL_FALSE);
    quad(-1, 0, 0.0f);   // window depth 0.5
    quad(0, 1, -0.8f);   // window depth 0.1
    uint8_t px[2][4];
    glReadPixels(W / 4, H / 2, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, px[0]);
    glReadPixels(3 * W / 4, H / 2, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, px[1]);
    int ok = 1;
    printf("1. Metal depth 0.25 -> GL depth test:\n");
    ok &= expectRGBA("left, depth 0.5 rejected (background)", px[0], 64, 128, 191, 255);
    ok &= expectRGBA("right, depth 0.1 passes (green)", px[1], 0, 255, 0, 255);

    // --- 2. GL writes depth: clear to 0.75, quad on the left half writes 0.5
    glDepthMask(GL_TRUE); glDepthFunc(GL_ALWAYS);
    glClearDepth(0.75); glClearStencil(0x5A);
    glClear(GL_DEPTH_BUFFER_BIT | (stencil ? GL_STENCIL_BUFFER_BIT : 0));
    quad(-1, 0, 0.0f);
    glFinish();
    if ((err = glGetError())) printf("  GL error 0x%x\n", err);

    id<MTLBuffer> rb = [mtl newBufferWithLength:W * H * 4 options:MTLResourceStorageModeShared];
    id<MTLBuffer> sb = [mtl newBufferWithLength:W * H options:MTLResourceStorageModeShared];
    mcb = [mq commandBuffer];
    id<MTLBlitCommandEncoder> blit = [mcb blitCommandEncoder];
    [blit copyFromTexture:tex sourceSlice:0 sourceLevel:0 sourceOrigin:MTLOriginMake(0, 0, 0) sourceSize:MTLSizeMake(W, H, 1)
                 toBuffer:rb destinationOffset:0 destinationBytesPerRow:W * bpp destinationBytesPerImage:W * H * bpp
                  options:stencil ? MTLBlitOptionDepthFromDepthStencil : MTLBlitOptionNone];
    if (stencil)
        [blit copyFromTexture:tex sourceSlice:0 sourceLevel:0 sourceOrigin:MTLOriginMake(0, 0, 0) sourceSize:MTLSizeMake(W, H, 1)
                     toBuffer:sb destinationOffset:0 destinationBytesPerRow:W destinationBytesPerImage:W * H
                      options:MTLBlitOptionStencilFromDepthStencil];
    [blit endEncoding]; [mcb commit]; [mcb waitUntilCompleted];
    #define DZ(i) (d16 ? ((const uint16_t *)rb.contents)[i] / 65535.0f : ((const float *)rb.contents)[i])
    printf("2. GL writes depth -> Metal reads:\n");
    ok &= expectF("left half (quad)", DZ((H / 2) * W + W / 4), 0.5f);
    ok &= expectF("right half (clear)", DZ((H / 2) * W + 3 * W / 4), 0.75f);
    if (stencil) {
        const uint8_t *s = sb.contents;
        int sok = s[(H / 2) * W + W / 2] == 0x5A;
        printf("3. GL clears stencil -> Metal reads:\n  %-40s %s: got 0x%02X, want 0x5A\n", "stencil (128, 64)", sok ? "OK  " : "FAIL", s[(H / 2) * W + W / 2]);
        ok &= sok;
    }

    // --- 4. GL samples the depth texture: left 0.5 -> 128, right 0.75 -> 191
    GLuint fbo2, color2;
    glGenRenderbuffers(1, &color2); glBindRenderbuffer(GL_RENDERBUFFER, color2);
    glRenderbufferStorage(GL_RENDERBUFFER, GL_RGBA8, W, H);
    glGenFramebuffers(1, &fbo2); glBindFramebuffer(GL_FRAMEBUFFER, fbo2);
    glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_RENDERBUFFER, color2);
    glBindTexture(GL_TEXTURE_2D, gltex);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_COMPARE_MODE, GL_NONE);
    const char *fs2 = "#version 330 core\nuniform sampler2D depthTex; out vec4 o;\n"
                      "void main(){ o = vec4(vec3(texelFetch(depthTex, ivec2(gl_FragCoord.xy), 0).r), 1.0); }\n";
    GLuint s3 = glCreateShader(GL_FRAGMENT_SHADER), prog2 = glCreateProgram();
    glShaderSource(s3, 1, &fs2, NULL); glCompileShader(s3);
    glAttachShader(prog2, s1); glAttachShader(prog2, s3); glLinkProgram(prog2); glUseProgram(prog2);
    uX0 = glGetUniformLocation(prog2, "x0"); uX1 = glGetUniformLocation(prog2, "x1"); uZ = glGetUniformLocation(prog2, "z");
    glDisable(GL_DEPTH_TEST);
    quad(-1, 1, 0.0f);
    glReadPixels(W / 4, H / 2, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, px[0]);
    glReadPixels(3 * W / 4, H / 2, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, px[1]);
    printf("4. GL samples the depth texture:\n");
    ok &= expectRGBA("left (0.5)", px[0], 128, 128, 128, 255);
    ok &= expectRGBA("right (0.75)", px[1], 191, 191, 191, 255);
    if ((err = glGetError())) printf("  GL error 0x%x\n", err);

    eglDestroyImage(d, img);
    eglMakeCurrent(d, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroyContext(d, c); eglTerminate(d);
    printf("%s\n", ok ? "ALL OK" : "SOME TESTS FAILED");
    return ok ? 0 : 1;
    }
}
