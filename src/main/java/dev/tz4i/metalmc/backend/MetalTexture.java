package dev.tz4i.metalmc.backend;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;

import dev.tz4i.metalmc.MetalNative;

import org.jspecify.annotations.Nullable;

/** An MTLTexture (private storage; filled with GPU copies). */
final class MetalTexture implements GpuTexture {
	private final String label;
	private final @GpuTexture.Usage int usage;
	private final GpuFormat format;
	private final int width;
	private final int height;
	private final int depthOrLayers;
	private final int mipLevels;
	private long handle;

	MetalTexture(long backend, @Nullable String label, @GpuTexture.Usage int usage, GpuFormat format, int width, int height,
			int depthOrLayers, int mipLevels) {
		this.label = label == null ? "" : label;
		this.usage = usage;
		this.format = format;
		this.width = width;
		this.height = height;
		this.depthOrLayers = depthOrLayers;
		this.mipLevels = mipLevels;
		this.handle = MetalNative.nativeTextureNew(backend, label, format.name(), usage, width, height, depthOrLayers, mipLevels);
		if (handle == 0) {
			throw new IllegalArgumentException("Could not create Metal texture '" + this.label + "' (" + format + ", " + width + "x" + height
					+ ")");
		}
	}

	long handle() {
		return handle;
	}

	@Override
	public int getWidth(int mipLevel) {
		return Math.max(1, width >> mipLevel);
	}

	@Override
	public int getHeight(int mipLevel) {
		return Math.max(1, height >> mipLevel);
	}

	@Override
	public int getDepthOrLayers() {
		return depthOrLayers;
	}

	@Override
	public int getMipLevels() {
		return mipLevels;
	}

	@Override
	public GpuFormat getFormat() {
		return format;
	}

	@Override
	public @GpuTexture.Usage int usage() {
		return usage;
	}

	@Override
	public String getLabel() {
		return label;
	}

	@Override
	public boolean isClosed() {
		return handle == 0;
	}

	@Override
	public void close() {
		if (handle != 0) {
			MetalNative.nativeRelease(handle);
			handle = 0;
		}
	}
}
