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
	public static final int ABI_VERSION = 28;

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

	// --- Metal graphics backend (backend.m) ---

	/** Creates the command queue and compiles backend.metal. 0 on failure, with the reason in error[0]. */
	public static native long nativeBackendCreate(long device, String shaderSource, String[] error);

	/** A shared-storage MTLBuffer (CPU-visible). 0 on failure. */
	public static native long nativeBufferNew(long backend, long size);

	/** CPU address of a buffer's contents. */
	public static native long nativeBufferContents(long buffer);

	/** 0 if the format is unsupported or creation failed. Usage bits as GpuTexture.USAGE_*. */
	public static native long nativeTextureNew(long backend, String label, String format, int usage, int width, int height,
			int depthOrLayers, int mipLevels);

	public static native long nativeTextureViewNew(long texture, int baseMipLevel, int mipLevels);

	/** address 0 = REPEAT, 1 = CLAMP_TO_EDGE; filter 0 = NEAREST, 1 = LINEAR; maxLod < 0 = unlimited. */
	/** compareOp: -1 for an ordinary sampler, else the CompareOp ordinal of a comparison (shadow) sampler. */
	public static native long nativeSamplerNew(long backend, int addressU, int addressV, int minFilter, int magFilter, int anisotropy,
			float maxLod, int compareOp);

	public static native long nativeEncoderCreate(long backend);

	/** Commits the frame's command buffer and limits how far the GPU may fall behind. */
	public static native void nativeEncoderSubmit(long encoder);

	public static native void nativeEncoderCopyBuffer(long encoder, long src, long srcOffset, long dst, long dstOffset, long length);

	public static native void nativeEncoderBufferToTexture(long encoder, long buffer, long offset, int bytesPerRow, long texture, int mip,
			int slice, int x, int y, int width, int height);

	public static native void nativeEncoderTextureToBuffer(long encoder, long texture, int mip, int x, int y, int width, int height,
			long buffer, long offset, int bytesPerRow);

	public static native void nativeEncoderTextureToTexture(long encoder, long src, long dst, int mip, int dstX, int dstY, int srcX, int srcY,
			int width, int height);

	/** colorViews: 0 = unused slot; clearColors: 4 per slot, NaN first = load; clearDepth NaN = load. */
	public static native boolean nativeEncoderBeginPass(long encoder, String label, long[] colorViews, float[] clearColors, long depthView,
			double clearDepth, int areaX, int areaY, int areaWidth, int areaHeight);

	public static native void nativeEncoderEndPass(long encoder);

	/** Clears a region (color and/or depth; 0 = skip) at one mip level, with a scissored draw. */
	public static native void nativeEncoderClearRegion(long encoder, long color, float r, float g, float b, float a, long depth, double clearDepth,
			int x, int y, int width, int height, int mip);

	/** Whole-texture clear (color and/or depth; 0 = skip) at one mip level. */
	public static native void nativeEncoderClear(long encoder, long color, float r, float g, float b, float a, long depth, double clearDepth,
			int mip);

	public static native long nativeFenceCreate(long encoder);

	/** timeoutNanos < 0 = forever, 0 = poll. */
	public static native boolean nativeFenceWait(long fence, long timeoutNanos);

	/** Wraps the CAMetalLayer of an SDL Metal view. 0 on failure. */
	public static native long nativeSurfaceCreate(long backend, long layer);

	public static native void nativeSurfaceConfigure(long surface, int width, int height, boolean vsync);

	/** Waits for the next drawable; false if none came. */
	public static native boolean nativeSurfaceAcquire(long surface);

	/** Draws a texture over the whole drawable, in the encoder's current command buffer. */
	public static native void nativeSurfaceBlit(long surface, long encoder, long texture);

	public static native void nativeSurfacePresent(long surface);

	// ---- pipelines and draws (milestone 26.3) ----

	/**
	 * attribs: (location, bufferSlot, offset) per attribute, attribFormats: GpuFormat names; buffers: (slot, stride,
	 * stepRate); colorFormats: null = unused target; blend: 8 ints per target (enabled, srcRGB, dstRGB, opRGB, srcA,
	 * dstA, opA, writeMask) with enum ordinals; depthCompare: CompareOp ordinal or -1 = no depth state. 0 = failed (error[0]).
	 */
	public static native long nativePipelineCreate(long backend, String label, String vertexSource, String vertexEntry, String fragmentSource,
			String fragmentEntry, int[] attribs, String[] attribFormats, int[] buffers, String[] colorFormats, int[] blend, int depthCompare,
			boolean depthWrite, float biasScale, float biasConstant, boolean cull, boolean wireframe, int topology, String[] error);

	/** false: no pipeline state for this pass's formats (draws are skipped until the next setPipeline). */
	public static native boolean nativePassSetPipeline(long encoder, long pipeline);

	public static native void nativePassSetBuffer(long encoder, int index, long buffer, long offset);

	/** Sampler-table pipelines: texture bound directly, sampler written into the table (buffer 15) at tableIndex. */

	public static native void nativePassSetTableTexture(long encoder, int textureIndex, int tableIndex, int tableSize, long texture, long sampler);


	public static native void nativePassSetTexture(long encoder, int textureIndex, int samplerIndex, long textureView, long sampler);

	/** Binds buffer bytes [offset, offset+length) as a texture buffer of formatName at texture slot index. false = not possible. */
	public static native boolean nativePassSetTexelBuffer(long encoder, int index, long buffer, long offset, long length, String formatName,
			int blockSize);

	public static native void nativePassSetPushConstants(long encoder, long address, int length);

	public static native void nativePassSetVertexBuffer(long encoder, int slot, long buffer, long offset);

	public static native void nativePassSetIndexBuffer(long encoder, long buffer, int indexBytes);

	public static native void nativePassScissor(long encoder, boolean enabled, int x, int y, int width, int height);

	public static native void nativePassDrawIndexed(long encoder, int indexCount, int instanceCount, long firstIndexByteOffset, int baseVertex,
			int firstInstance);

	public static native void nativePassDraw(long encoder, int vertexCount, int instanceCount, int firstVertex, int firstInstance);

	/**
	 * GL-style multi-draw in one call. Arguments are native addresses of direct buffers holding drawCount entries:
	 * pointer-sized byte offsets into the index buffer, int32 index counts, int32 base vertices.
	 */
	public static native void nativePassMultiDrawIndexed(long encoder, long firstIndexByteOffsets, long indexCounts, long baseVertices, int drawCount);

	/** Non-indexed multi-draw in one call: addresses of int32 first vertices and int32 vertex counts. */
	public static native void nativePassMultiDraw(long encoder, long firstVertices, long vertexCounts, int drawCount);

	public static native void nativePassDrawIndirect(long encoder, boolean indexed, long buffer, long offset, int drawCount);

	/** Development statistics, reset on read: encoders=false -> GPU nanoseconds of completed submits; true -> render encoders opened. */
	public static native long nativeStatsTake(boolean encoders);

	/** Development: returns the previous traced frame (or null) and arms tracing of the next one. */
	public static native String nativeTraceTake();
}
