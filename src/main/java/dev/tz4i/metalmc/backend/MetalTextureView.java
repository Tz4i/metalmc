package dev.tz4i.metalmc.backend;

import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;

import dev.tz4i.metalmc.MetalNative;

/** A view of some mip levels of a texture (the texture itself when it covers all of them). */
final class MetalTextureView implements GpuTextureView {
	private final MetalTexture texture;
	private final int baseMipLevel;
	private final int mipLevels;
	private long handle;

	MetalTextureView(MetalTexture texture, int baseMipLevel, int mipLevels) {
		this.texture = texture;
		this.baseMipLevel = baseMipLevel;
		this.mipLevels = mipLevels;
		this.handle = MetalNative.nativeTextureViewNew(texture.handle(), baseMipLevel, mipLevels);
		if (handle == 0) {
			throw new IllegalStateException("Could not create a view of Metal texture '" + texture.getLabel() + "'");
		}
	}

	long handle() {
		return handle;
	}

	@Override
	public boolean isClosed() {
		return handle == 0 || texture.isClosed();
	}

	@Override
	public GpuTexture texture() {
		return texture;
	}

	@Override
	public int baseMipLevel() {
		return baseMipLevel;
	}

	@Override
	public int mipLevels() {
		return mipLevels;
	}

	@Override
	public int getWidth(int mipLevel) {
		return texture.getWidth(baseMipLevel + mipLevel);
	}

	@Override
	public int getHeight(int mipLevel) {
		return texture.getHeight(baseMipLevel + mipLevel);
	}

	@Override
	public void close() {
		if (handle != 0) {
			MetalNative.nativeRelease(handle);
			handle = 0;
		}
	}
}
