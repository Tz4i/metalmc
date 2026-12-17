package dev.tz4i.metalmc.backend;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.common.BaseGpuTexture;

import dev.tz4i.metalmc.MetalNative;

import org.jspecify.annotations.Nullable;

/**
 * An MTLTexture (private storage; filled with GPU copies). Extends the game's base class like the GL and Vulkan
 * textures do: other code casts to it and reads its size fields (Lunar Client does).
 */
final class MetalTexture extends BaseGpuTexture {
	private long handle;

	MetalTexture(long backend, @Nullable String label, @GpuTexture.Usage int usage, GpuFormat format, int width, int height,
			int depthOrLayers, int mipLevels) {
		super(usage, label == null ? "" : label, format, width, height, depthOrLayers, mipLevels);
		this.handle = MetalNative.nativeTextureNew(backend, label, format.name(), usage, width, height, depthOrLayers, mipLevels);
		if (handle == 0) {
			throw new IllegalArgumentException("Could not create Metal texture '" + getLabel() + "' (" + format + ", " + width + "x" + height
					+ ")");
		}
	}

	long handle() {
		return handle;
	}

	@Override
	public int getWidth(int mipLevel) {
		return Math.max(1, super.getWidth(mipLevel));
	}

	@Override
	public int getHeight(int mipLevel) {
		return Math.max(1, super.getHeight(mipLevel));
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
