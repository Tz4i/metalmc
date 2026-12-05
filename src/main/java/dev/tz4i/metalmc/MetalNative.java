package dev.tz4i.metalmc;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * JNI bindings to libmetalmc.dylib (src/main/native/*.m).
 * Native object pointers are passed around as Java longs (0 = null).
 */
public final class MetalNative {
	/** Must match METALMC_ABI_VERSION in metalmc.h. */
	public static final int ABI_VERSION = 23;

	private static final String RESOURCE = "/natives/libmetalmc.dylib";
	private static boolean loaded;

	private MetalNative() {
	}

	/**
	 * Extracts the .dylib from the mod jar to a temp file and loads it.
	 * Throws if it is missing, fails to load, or was built from a different native ABI version.
	 */
	public static synchronized void load() throws IOException {
		if (loaded) {
			return;
		}
		Path dir = Files.createTempDirectory("metalmc");
		Path lib = dir.resolve("libmetalmc.dylib");
		try (InputStream in = MetalNative.class.getResourceAsStream(RESOURCE)) {
			if (in == null) {
				throw new IOException(RESOURCE + " is missing from the mod jar (was it built on macOS?)");
			}
			Files.copy(in, lib, StandardCopyOption.REPLACE_EXISTING);
		}
		lib.toFile().deleteOnExit();
		dir.toFile().deleteOnExit();

		System.load(lib.toAbsolutePath().toString());

		int abi = nativeAbiVersion();
		if (abi != ABI_VERSION) {
			throw new IllegalStateException("libmetalmc.dylib ABI version " + abi + " does not match Java side " + ABI_VERSION + " (rebuild the native library)");
		}
		loaded = true;
	}

	public static native int nativeAbiVersion();

	/** @return a retained MTLDevice pointer, or 0 if no Metal device exists. Free with {@link #nativeRelease}. */
	public static native long nativeCreateDevice();

	/** Releases any retained Objective-C object returned by the native side. */
	public static native void nativeRelease(long ptr);

	public static native String nativeDeviceInfo(long device);

	/** Copies the first {@code length} bytes of a direct ByteBuffer into a new shared MTLBuffer. Free with {@link #nativeRelease}. */
	public static native long nativeBufferCreate(long device, java.nio.ByteBuffer data, int length);

	// --- Shared Metal/OpenGL frame (frame.m) ---

	/** Creates the frame object and compiles the terrain shader. Throws IllegalStateException on failure. */
	public static native long nativeFrameCreate(long device, String metalShaderSource);

	/** (Re)creates the IOSurface, Metal color texture and depth texture at this pixel size. Re-attach the GL texture afterwards. */
	public static native void nativeFrameResize(long frame, int width, int height);

	/**
	 * Attaches target {@code index}'s IOSurfaces to GL texture names (GL_TEXTURE_RECTANGLE), in this order:
	 * color (BGRA8), depth (R32F), glDepthIn (R32F), transColor (BGRA8), transDepth (R32F),
	 * tileMask (R32F, one texel per 16x16 tile).
	 * Returns 0 or a CGLError code.
	 */
	public static native int nativeFrameAttachGL(long frame, int index, int[] glTextures);

	/** (Re)creates the Metal block atlas texture (RGBA8) with this size and mip level count. */
	public static native void nativeFrameCreateAtlas(long frame, int width, int height, int levels);

	/** Copies one mip level of tightly packed RGBA8 pixels into the Metal block atlas. */
	public static native void nativeFrameUploadAtlasLevel(long frame, int level, int width, int height, java.nio.ByteBuffer pixels);

	/**
	 * Queues one animated-sprite frame (one mip level) for the Metal block atlas; applied on the GPU at the
	 * start of the next terrain draw. {@code srcPixels} is the RGBA8 NativeImage memory, {@code srcStride} its
	 * width in pixels. Returns false if the queue is full or the region is invalid (re-copy the whole atlas).
	 */
	public static native boolean nativeFrameQueueAtlasRegion(long frame, int level, int dstX, int dstY, int width, int height,
			long srcPixels, int srcStride, int srcX, int srcY);

	/** Copies the 16x16 RGBA8 lightmap (1024 bytes) into target {@code index}'s Metal lightmap. */
	public static native void nativeFrameUploadLightmap(long frame, int index, java.nio.ByteBuffer pixels);

	/**
	 * Draws the opaque world into target {@code index} (0 or 1, alternating per frame): first the captured
	 * world draws that come before the terrain (the first {@code worldBeforeTerrain} records: the sky), then
	 * the chunk meshes, then the remaining captured draws (entities, ...). Waits for the GPU according to
	 * {@code syncMode}: 0 = until completed, 1 = until scheduled. {@code clearColor} has alpha 1 when Metal
	 * draws the whole background. Returns null or an error message.
	 *
	 * @param uniforms 28 floats = FrameUniforms in terrain.metal (view-projection, texCoordShrink, fog)
	 * @param drawList direct, native-order buffer of {@code drawCount} 32-byte entries (see MetalTerrain)
	 * @param timings  out: 3 floats in ms: CPU encode+commit, CPU wait, GPU execution time (latest known);
	 *                 if it has 5 and the pass was begun early: also worker encode time, render-thread wait for it
	 */
	public static native String nativeFrameDrawTerrain(long frame, int index, int syncMode, float[] uniforms,
			java.nio.ByteBuffer drawList, int drawCount, int opaqueDrawCount, java.nio.ByteBuffer worldDraws, int worldCount,
			int worldBeforeTerrain, int worldBeforeTranslucent, java.nio.ByteBuffer worldStaging, int stagingLength, float[] clearColor, boolean finalPass, int fabulousMode,
			float[] timings);

	/** Creates an RGBA8 Metal texture from tightly packed pixels (a mirror of a GL texture). Free with {@link #nativeRelease}. */
	public static native long nativeTextureCreate(long device, int width, int height, java.nio.ByteBuffer pixels);

	/**
	 * Draws translucent terrain for target {@code index} inside a screen rectangle (Metal pixel coordinates,
	 * origin top-left), reusing this frame's opaque depth and testing entity depth against the target's
	 * glDepthIn image, which OpenGL must already have filled for that rectangle (and flushed). Only the 16x16
	 * tiles that received translucent pixels are copied into transColor/transDepth; tileMask marks them.
	 * Draws must be pass 2, ordered far to near.
	 */
	/**
	 * Starts the opaque pass at Sodium's SOLID pass (milestone 8.5): the sky draws captured so far are encoded
	 * now and the {@code opaqueDrawCount} terrain draws on a worker thread. The next
	 * {@link #nativeFrameDrawTerrain} call for the same target finishes and commits it.
	 * @return null on success, else an error message
	 */
	public static native String nativeFrameBeginTerrain(long frame, int index, float[] uniforms,
			java.nio.ByteBuffer drawList, int opaqueDrawCount, java.nio.ByteBuffer worldDraws, int worldBeforeTerrain,
			java.nio.ByteBuffer worldStaging,
			int stagingLength, float[] clearColor, int fabulousMode);

	public static native String nativeFrameDrawTranslucent(long frame, int index, int syncMode, float[] uniforms,
			java.nio.ByteBuffer drawList, int drawCount, int rectX, int rectY, int rectW, int rectH, float[] timings);
}
