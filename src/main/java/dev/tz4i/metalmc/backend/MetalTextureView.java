package dev.tz4i.metalmc.backend;

import com.mojang.renderpearl.backend.common.BaseGpuTextureView;

import dev.tz4i.metalmc.MetalNative;

/** A view of some mip levels of a texture (the texture itself when it covers all of them). */
final class MetalTextureView extends BaseGpuTextureView {
	private long handle;

	MetalTextureView(MetalTexture texture, int baseMipLevel, int mipLevels) {
		super(texture, baseMipLevel, mipLevels);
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
		return handle == 0 || texture().isClosed();
	}

	@Override
	public void close() {
		if (handle != 0) {
			MetalNative.nativeRelease(handle);
			handle = 0;
		}
	}
}
