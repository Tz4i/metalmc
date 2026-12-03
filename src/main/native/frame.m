// MetalMC native bridge: the shared Metal/OpenGL frame (IOSurface) and the milestone-2 test draw.
// Copyright 2026 Tz4i. Licensed under the Apache License, Version 2.0.
//
// One IOSurface is the image Metal renders into. The same IOSurface is attached to an
// OpenGL GL_TEXTURE_RECTANGLE (the only target macOS allows for IOSurfaces in GL), which
// the Java side then draws over Minecraft's framebuffer.
//
// Orientation: Metal writes row 0 at the TOP of the image; GL treats row 0 as the BOTTOM.
// The GL composite shader flips Y when sampling.

#import <Metal/Metal.h>
#import <IOSurface/IOSurface.h>
#import <OpenGL/OpenGL.h>
#import <OpenGL/CGLIOSurface.h>
#import <OpenGL/gl3.h>
#import "metalmc.h"

@interface MMCFrame : NSObject
@property(nonatomic, strong) id<MTLDevice> device;
@property(nonatomic, strong) id<MTLCommandQueue> queue;
@property(nonatomic, strong) id<MTLRenderPipelineState> testPipeline;
@property(nonatomic, strong) id<MTLTexture> color;
@property(nonatomic) IOSurfaceRef surface;
@property(nonatomic) NSUInteger width;
@property(nonatomic) NSUInteger height;
@end

@implementation MMCFrame
- (void)dealloc {
    if (_surface != NULL) {
        CFRelease(_surface);
    }
}
@end

// Creates the frame object and compiles the test shader from source.
// Returns a retained pointer; throws IllegalStateException on failure.
JNIEXPORT jlong JNICALL JNI_FN(nativeFrameCreate)(JNIEnv *env, jclass cls, jlong devicePtr, jstring shaderSource) {
    @autoreleasepool {
        id<MTLDevice> device = MMC_OBJ(id<MTLDevice>, devicePtr);

        const char *src = (*env)->GetStringUTFChars(env, shaderSource, NULL);
        NSString *source = [NSString stringWithUTF8String:src];
        (*env)->ReleaseStringUTFChars(env, shaderSource, src);

        NSError *error = nil;
        id<MTLLibrary> library = [device newLibraryWithSource:source options:[MTLCompileOptions new] error:&error];
        if (library == nil) {
            mmc_throw(env, [NSString stringWithFormat:@"Metal shader compile failed: %@", error.localizedDescription]);
            return 0;
        }

        MTLRenderPipelineDescriptor *desc = [MTLRenderPipelineDescriptor new];
        desc.label = @"metalmc test triangle";
        desc.vertexFunction = [library newFunctionWithName:@"test_vertex"];
        desc.fragmentFunction = [library newFunctionWithName:@"test_fragment"];
        desc.colorAttachments[0].pixelFormat = MTLPixelFormatBGRA8Unorm;
        if (desc.vertexFunction == nil || desc.fragmentFunction == nil) {
            mmc_throw(env, @"Metal shader is missing test_vertex or test_fragment");
            return 0;
        }
        id<MTLRenderPipelineState> pipeline = [device newRenderPipelineStateWithDescriptor:desc error:&error];
        if (pipeline == nil) {
            mmc_throw(env, [NSString stringWithFormat:@"Metal pipeline creation failed: %@", error.localizedDescription]);
            return 0;
        }

        MMCFrame *frame = [MMCFrame new];
        frame.device = device;
        frame.queue = [device newCommandQueue];
        frame.queue.label = @"metalmc";
        frame.testPipeline = pipeline;
        return (jlong)(intptr_t)CFBridgingRetain(frame);
    }
}

// (Re)creates the IOSurface and its Metal texture at the given pixel size.
// The GL texture must be re-attached afterwards with nativeFrameAttachGL.
JNIEXPORT void JNICALL JNI_FN(nativeFrameResize)(JNIEnv *env, jclass cls, jlong framePtr, jint width, jint height) {
    @autoreleasepool {
        MMCFrame *frame = MMC_OBJ(MMCFrame *, framePtr);
        if (width <= 0 || height <= 0) {
            mmc_throw(env, [NSString stringWithFormat:@"Invalid frame size %dx%d", width, height]);
            return;
        }

        NSDictionary *props = @{
            (id)kIOSurfaceWidth: @(width),
            (id)kIOSurfaceHeight: @(height),
            (id)kIOSurfaceBytesPerElement: @4,
            (id)kIOSurfacePixelFormat: @((uint32_t)'BGRA'),
        };
        IOSurfaceRef surface = IOSurfaceCreate((__bridge CFDictionaryRef)props);
        if (surface == NULL) {
            mmc_throw(env, [NSString stringWithFormat:@"IOSurfaceCreate failed for %dx%d", width, height]);
            return;
        }

        MTLTextureDescriptor *td = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatBGRA8Unorm
                                                                                       width:(NSUInteger)width
                                                                                      height:(NSUInteger)height
                                                                                   mipmapped:NO];
        td.usage = MTLTextureUsageRenderTarget | MTLTextureUsageShaderRead;
        id<MTLTexture> color = [frame.device newTextureWithDescriptor:td iosurface:surface plane:0];
        if (color == nil) {
            CFRelease(surface);
            mmc_throw(env, @"newTextureWithDescriptor:iosurface: failed");
            return;
        }
        color.label = @"metalmc frame color";

        if (frame.surface != NULL) {
            CFRelease(frame.surface);
        }
        frame.surface = surface;  // keeps the +1 from IOSurfaceCreate
        frame.color = color;
        frame.width = (NSUInteger)width;
        frame.height = (NSUInteger)height;
    }
}

// Attaches the frame's IOSurface to the given GL texture name as a GL_TEXTURE_RECTANGLE.
// Must be called on the render thread with Minecraft's GL context current.
// Returns 0 on success, otherwise the CGLError code (or -1 if no GL context is current).
// Leaves the GL_TEXTURE_RECTANGLE binding of the active unit as it was.
JNIEXPORT jint JNICALL JNI_FN(nativeFrameAttachGL)(JNIEnv *env, jclass cls, jlong framePtr, jint glTexture) {
    @autoreleasepool {
        MMCFrame *frame = MMC_OBJ(MMCFrame *, framePtr);
        CGLContextObj ctx = CGLGetCurrentContext();
        if (ctx == NULL || frame.surface == NULL) {
            return -1;
        }
        GLint previous = 0;
        glGetIntegerv(GL_TEXTURE_BINDING_RECTANGLE, &previous);
        glBindTexture(GL_TEXTURE_RECTANGLE, (GLuint)glTexture);
        CGLError err = CGLTexImageIOSurface2D(ctx, GL_TEXTURE_RECTANGLE, GL_RGBA8,
                                              (GLsizei)frame.width, (GLsizei)frame.height,
                                              GL_BGRA, GL_UNSIGNED_INT_8_8_8_8_REV, frame.surface, 0);
        glTexParameteri(GL_TEXTURE_RECTANGLE, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_RECTANGLE, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_RECTANGLE, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_RECTANGLE, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        glBindTexture(GL_TEXTURE_RECTANGLE, (GLuint)previous);
        return (jint)err;
    }
}

// Milestone 2 test: clear to transparent, draw one triangle, and wait for the GPU so the
// IOSurface is complete before OpenGL samples it. Returns null on success or an error message.
JNIEXPORT jstring JNICALL JNI_FN(nativeFrameDrawTest)(JNIEnv *env, jclass cls, jlong framePtr, jfloat time) {
    @autoreleasepool {
        MMCFrame *frame = MMC_OBJ(MMCFrame *, framePtr);
        if (frame.color == nil) {
            return mmc_jstring(env, @"frame has no texture (resize not called)");
        }

        MTLRenderPassDescriptor *pass = [MTLRenderPassDescriptor renderPassDescriptor];
        pass.colorAttachments[0].texture = frame.color;
        pass.colorAttachments[0].loadAction = MTLLoadActionClear;
        pass.colorAttachments[0].clearColor = MTLClearColorMake(0, 0, 0, 0);
        pass.colorAttachments[0].storeAction = MTLStoreActionStore;

        id<MTLCommandBuffer> cb = [frame.queue commandBuffer];
        cb.label = @"metalmc test frame";
        id<MTLRenderCommandEncoder> enc = [cb renderCommandEncoderWithDescriptor:pass];
        [enc setRenderPipelineState:frame.testPipeline];
        float t = time;
        [enc setFragmentBytes:&t length:sizeof(t) atIndex:0];
        [enc drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
        [enc endEncoding];
        [cb commit];
        [cb waitUntilCompleted];

        if (cb.status != MTLCommandBufferStatusCompleted) {
            return mmc_jstring(env, [NSString stringWithFormat:@"command buffer failed: %@", cb.error.localizedDescription]);
        }
        return NULL;
    }
}
