// Step B test for the Mesa patches: OpenGL (Zink on KosmicKrisp) draws into a Metal texture.
//   eglCreateImage(EGL_METAL_TEXTURE_ANGLE, id<MTLTexture>, {EGL_WIDTH, EGL_HEIGHT, EGL_LINUX_DRM_FOURCC_EXT})
//   -> glEGLImageTargetTexStorageEXT -> GL texture in an FBO.
//   1. GL clears + draws a triangle into it, Metal reads the texture back.
//   2. Metal clears the texture, GL reads it with glReadPixels.
// CPU waits only (glFinish / waitUntilCompleted).
// Run with GALLIUM_DRIVER=zink, VK_DRIVER_FILES=<kosmickrisp icd>, MESA_GL_VERSION_OVERRIDE=3.3.
#import <Metal/Metal.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <EGL/eglext_angle.h>
#include <GL/glcorearb.h>
#include <stdio.h>
#include <stdlib.h>

#define W 512
#define H 256
#define DRM_FORMAT_ABGR8888 0x34324241 /* 'AB24': R G B A bytes in memory = MTLPixelFormatRGBA8Unorm */

typedef void (*PFNGLEGLIMAGETARGETTEXSTORAGEEXTPROC)(GLenum, GLeglImageOES, const GLint *);
#define GLF(type, name) static type name;
#define GL_FUNCS(X) \
    X(PFNGLGENTEXTURESPROC, glGenTextures) X(PFNGLBINDTEXTUREPROC, glBindTexture) \
    X(PFNGLGENFRAMEBUFFERSPROC, glGenFramebuffers) X(PFNGLBINDFRAMEBUFFERPROC, glBindFramebuffer) \
    X(PFNGLFRAMEBUFFERTEXTURE2DPROC, glFramebufferTexture2D) X(PFNGLCHECKFRAMEBUFFERSTATUSPROC, glCheckFramebufferStatus) \
    X(PFNGLVIEWPORTPROC, glViewport) X(PFNGLCLEARCOLORPROC, glClearColor) X(PFNGLCLEARPROC, glClear) \
    X(PFNGLENABLEPROC, glEnable) X(PFNGLDISABLEPROC, glDisable) X(PFNGLSCISSORPROC, glScissor) \
    X(PFNGLFINISHPROC, glFinish) X(PFNGLREADPIXELSPROC, glReadPixels) X(PFNGLGETERRORPROC, glGetError) \
    X(PFNGLGETSTRINGPROC, glGetString) X(PFNGLCREATESHADERPROC, glCreateShader) \
    X(PFNGLSHADERSOURCEPROC, glShaderSource) X(PFNGLCOMPILESHADERPROC, glCompileShader) \
    X(PFNGLCREATEPROGRAMPROC, glCreateProgram) X(PFNGLATTACHSHADERPROC, glAttachShader) \
    X(PFNGLLINKPROGRAMPROC, glLinkProgram) X(PFNGLUSEPROGRAMPROC, glUseProgram) \
    X(PFNGLGENVERTEXARRAYSPROC, glGenVertexArrays) X(PFNGLBINDVERTEXARRAYPROC, glBindVertexArray) \
    X(PFNGLDRAWARRAYSPROC, glDrawArrays) X(PFNGLEGLIMAGETARGETTEXSTORAGEEXTPROC, glEGLImageTargetTexStorageEXT)
GL_FUNCS(GLF)
#define GLLOAD(type, name) name = (type)eglGetProcAddress(#name); if (!name) { printf("FAIL: no %s\n", #name); return 1; }

static int near(const uint8_t *p, int r, int g, int b, int a) {
    return abs(p[0] - r) <= 1 && abs(p[1] - g) <= 1 && abs(p[2] - b) <= 1 && abs(p[3] - a) <= 1;
}
static int expect(const char *what, const uint8_t *p, int r, int g, int b, int a) {
    int ok = near(p, r, g, b, a);
    printf("  %-44s %s: got %3d %3d %3d %3d, want %3d %3d %3d %3d\n", what, ok ? "OK  " : "FAIL", p[0], p[1], p[2], p[3], r, g, b, a);
    return ok;
}

int main(void) {
    @autoreleasepool {
    id<MTLDevice> mtl = MTLCreateSystemDefaultDevice();
    id<MTLCommandQueue> mq = [mtl newCommandQueue];
    MTLTextureDescriptor *td = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatRGBA8Unorm width:W height:H mipmapped:NO];
    td.usage = MTLTextureUsageRenderTarget | MTLTextureUsageShaderRead | MTLTextureUsageShaderWrite | MTLTextureUsagePixelFormatView;
    if (getenv("METALMC_USAGE")) { // exactly what MetalMC's backend.m gives render-attachment textures
        td.usage = MTLTextureUsageShaderRead | MTLTextureUsagePixelFormatView | MTLTextureUsageRenderTarget;
        printf("texture usage: MetalMC's (ShaderRead | PixelFormatView | RenderTarget)\n");
    }
    td.storageMode = MTLStorageModePrivate;
    id<MTLTexture> tex = [mtl newTextureWithDescriptor:td];

    PFNEGLGETPLATFORMDISPLAYEXTPROC gpd = (void *)eglGetProcAddress("eglGetPlatformDisplayEXT");
    EGLDisplay d = gpd(EGL_PLATFORM_SURFACELESS_MESA, NULL, NULL);
    if (!eglInitialize(d, NULL, NULL) || !eglBindAPI(EGL_OPENGL_API)) { printf("FAIL: EGL init\n"); return 1; }
    EGLint ca[] = { EGL_CONTEXT_MAJOR_VERSION, 3, EGL_CONTEXT_MINOR_VERSION, 3,
        EGL_CONTEXT_OPENGL_PROFILE_MASK, EGL_CONTEXT_OPENGL_CORE_PROFILE_BIT, EGL_NONE };
    EGLContext c = eglCreateContext(d, EGL_NO_CONFIG_KHR, EGL_NO_CONTEXT, ca);
    if (c == EGL_NO_CONTEXT || !eglMakeCurrent(d, EGL_NO_SURFACE, EGL_NO_SURFACE, c)) { printf("FAIL: EGL context\n"); return 1; }
    GL_FUNCS(GLLOAD)
    printf("GL %s | %s\n", glGetString(GL_VERSION), glGetString(GL_RENDERER));

    EGLAttrib ia[] = { EGL_WIDTH, W, EGL_HEIGHT, H, EGL_LINUX_DRM_FOURCC_EXT, DRM_FORMAT_ABGR8888, EGL_NONE };
    if (getenv("INTERNAL_FORMAT")) { // format by GL sized format instead of DRM fourcc
        ia[4] = EGL_TEXTURE_INTERNAL_FORMAT_ANGLE; ia[5] = GL_RGBA8;
        printf("format: EGL_TEXTURE_INTERNAL_FORMAT_ANGLE = GL_RGBA8\n");
    }
    EGLImage img = eglCreateImage(d, EGL_NO_CONTEXT, EGL_METAL_TEXTURE_ANGLE, (__bridge EGLClientBuffer)tex, ia);
    if (img == EGL_NO_IMAGE) { printf("FAIL: eglCreateImage error 0x%x\n", eglGetError()); return 1; }
    printf("eglCreateImage(EGL_METAL_TEXTURE_ANGLE): OK\n");

    GLuint gltex, fbo;
    glGenTextures(1, &gltex); glBindTexture(GL_TEXTURE_2D, gltex);
    glEGLImageTargetTexStorageEXT(GL_TEXTURE_2D, (GLeglImageOES)img, NULL);
    GLenum err = glGetError();
    if (err) { printf("FAIL: glEGLImageTargetTexStorageEXT GL error 0x%x\n", err); return 1; }
    glGenFramebuffers(1, &fbo); glBindFramebuffer(GL_FRAMEBUFFER, fbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, gltex, 0);
    if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) { printf("FAIL: FBO incomplete\n"); return 1; }
    glViewport(0, 0, W, H);

    // --- 1. GL draws: blue background, red 32x32 square at GL (0,0) (bottom-left), green triangle on the right half
    glClearColor(0.25f, 0.5f, 0.75f, 1); glClear(GL_COLOR_BUFFER_BIT);
    glEnable(GL_SCISSOR_TEST); glScissor(0, 0, 32, 32); glClearColor(1, 0, 0, 1); glClear(GL_COLOR_BUFFER_BIT);
    glDisable(GL_SCISSOR_TEST);
    const char *vs = "#version 330 core\nconst vec2 p[3] = vec2[](vec2(0.2,-0.8), vec2(0.9,-0.8), vec2(0.9,0.8));\n"
                     "void main(){ gl_Position = vec4(p[gl_VertexID], 0.0, 1.0); }\n";
    const char *fs = "#version 330 core\nout vec4 o; void main(){ o = vec4(0.0, 1.0, 0.0, 1.0); }\n";
    GLuint s1 = glCreateShader(GL_VERTEX_SHADER), s2 = glCreateShader(GL_FRAGMENT_SHADER), prog = glCreateProgram();
    glShaderSource(s1, 1, &vs, NULL); glCompileShader(s1); glShaderSource(s2, 1, &fs, NULL); glCompileShader(s2);
    glAttachShader(prog, s1); glAttachShader(prog, s2); glLinkProgram(prog); glUseProgram(prog);
    GLuint vao; glGenVertexArrays(1, &vao); glBindVertexArray(vao);
    glDrawArrays(GL_TRIANGLES, 0, 3);
    glFinish();
    if ((err = glGetError())) printf("  GL error 0x%x\n", err);

    id<MTLBuffer> rb = [mtl newBufferWithLength:W * H * 4 options:MTLResourceStorageModeShared];
    id<MTLCommandBuffer> mcb = [mq commandBuffer];
    id<MTLBlitCommandEncoder> blit = [mcb blitCommandEncoder];
    [blit copyFromTexture:tex sourceSlice:0 sourceLevel:0 sourceOrigin:MTLOriginMake(0, 0, 0) sourceSize:MTLSizeMake(W, H, 1)
                 toBuffer:rb destinationOffset:0 destinationBytesPerRow:W * 4 destinationBytesPerImage:W * H * 4];
    [blit endEncoding]; [mcb commit]; [mcb waitUntilCompleted];
    const uint8_t *px = rb.contents;
    #define PX(x, row) (px + ((row) * W + (x)) * 4)
    int ok = 1;
    printf("1. GL draws -> Metal reads (Metal row 0 = first row in memory):\n");
    ok &= expect("background (100, 128)", PX(100, 128), 64, 128, 191, 255);
    ok &= expect("triangle (440, 128)", PX(440, 128), 0, 255, 0, 255);
    int redTop = near(PX(10, 10), 255, 0, 0, 255), redBottom = near(PX(10, H - 11), 255, 0, 0, 255);
    printf("  red square (GL bottom-left) is at Metal rows %s\n",
        redTop ? "0..31 (GL row 0 = Metal row 0)" : redBottom ? "H-32..H-1 (flipped)" : "NOWHERE");
    ok &= redTop || redBottom;

    // --- 2. Metal clears, GL reads
    MTLRenderPassDescriptor *rp = [MTLRenderPassDescriptor renderPassDescriptor];
    rp.colorAttachments[0].texture = tex; rp.colorAttachments[0].loadAction = MTLLoadActionClear;
    rp.colorAttachments[0].storeAction = MTLStoreActionStore; rp.colorAttachments[0].clearColor = MTLClearColorMake(1, 0.5, 0, 1);
    mcb = [mq commandBuffer]; [[mcb renderCommandEncoderWithDescriptor:rp] endEncoding]; [mcb commit]; [mcb waitUntilCompleted];
    uint8_t back[4 * 4];
    glReadPixels(200, 100, 2, 2, GL_RGBA, GL_UNSIGNED_BYTE, back);
    printf("2. Metal clears -> GL reads:\n");
    ok &= expect("glReadPixels (200, 100)", back, 255, 128, 0, 255);

    eglDestroyImage(d, img);
    eglMakeCurrent(d, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroyContext(d, c); eglTerminate(d);
    printf("%s\n", ok ? "ALL OK" : "SOME TESTS FAILED");
    return ok ? 0 : 1;
    }
}
