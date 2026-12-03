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
	public static final int ABI_VERSION = 3;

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

	/** Creates the frame object and compiles the test shader. Throws IllegalStateException on failure. */
	public static native long nativeFrameCreate(long device, String metalShaderSource);

	/** (Re)creates the IOSurface + Metal texture at this pixel size. Re-attach the GL texture afterwards. */
	public static native void nativeFrameResize(long frame, int width, int height);

	/** Attaches the IOSurface to a GL texture name (GL_TEXTURE_RECTANGLE). Returns 0 or a CGLError code. */
	public static native int nativeFrameAttachGL(long frame, int glTexture);

	/** Draws the milestone-2 test triangle and waits for the GPU. Returns null or an error message. */
	public static native String nativeFrameDrawTest(long frame, float time);
}
