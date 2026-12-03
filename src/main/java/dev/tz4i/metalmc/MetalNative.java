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
	public static final int ABI_VERSION = 10;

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

	/** Attaches target {@code index}'s color (BGRA8) and depth (R32F) IOSurfaces to two GL texture names (GL_TEXTURE_RECTANGLE). Returns 0 or a CGLError code. */
	public static native int nativeFrameAttachGL(long frame, int index, int glColorTexture, int glDepthTexture);

	/** (Re)creates the Metal block atlas texture (RGBA8) with this size and mip level count. */
	public static native void nativeFrameCreateAtlas(long frame, int width, int height, int levels);

	/** Copies one mip level of tightly packed RGBA8 pixels into the Metal block atlas. */
	public static native void nativeFrameUploadAtlasLevel(long frame, int level, int width, int height, java.nio.ByteBuffer pixels);

	/** Copies the 16x16 RGBA8 lightmap (1024 bytes) into target {@code index}'s Metal lightmap. */
	public static native void nativeFrameUploadLightmap(long frame, int index, java.nio.ByteBuffer pixels);

	/**
	 * Draws chunk meshes into target {@code index} (0 or 1, alternating per frame) and waits for the GPU
	 * according to {@code syncMode}: 0 = until completed, 1 = until scheduled. Returns null or an error message.
	 *
	 * @param uniforms 20 floats: view-projection (column-major, Metal depth 0..1), texCoordShrink x/y, 2 padding
	 * @param drawList direct, native-order buffer of {@code drawCount} 32-byte entries (see MetalTerrain)
	 * @param timings  out: 3 floats in ms: CPU encode+commit, CPU wait, GPU execution time (latest known)
	 */
	public static native String nativeFrameDrawTerrain(long frame, int index, int syncMode, float[] uniforms,
			java.nio.ByteBuffer drawList, int drawCount, float[] timings);
}
