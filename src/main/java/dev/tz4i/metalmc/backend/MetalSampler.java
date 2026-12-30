package dev.tz4i.metalmc.backend;

import java.util.OptionalDouble;

import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;

import dev.tz4i.metalmc.MetalNative;

import org.jspecify.annotations.Nullable;

/** An MTLSamplerState. */
final class MetalSampler implements GpuSampler {
	private final AddressMode addressModeU;
	private final AddressMode addressModeV;
	private final FilterMode minFilter;
	private final FilterMode magFilter;
	private final int maxAnisotropy;
	private final OptionalDouble maxLod;
	private final @Nullable CompareOp compare;
	private long handle;

	MetalSampler(long backend, AddressMode addressModeU, AddressMode addressModeV, FilterMode minFilter, FilterMode magFilter,
			int maxAnisotropy, OptionalDouble maxLod) {
		this(backend, addressModeU, addressModeV, minFilter, magFilter, maxAnisotropy, maxLod, null);
	}

	/** `compare` non-null: a comparison sampler for shadow maps (not reachable through renderpearl's own API). */
	MetalSampler(long backend, AddressMode addressModeU, AddressMode addressModeV, FilterMode minFilter, FilterMode magFilter,
			int maxAnisotropy, OptionalDouble maxLod, @Nullable CompareOp compare) {
		this.addressModeU = addressModeU;
		this.addressModeV = addressModeV;
		this.minFilter = minFilter;
		this.magFilter = magFilter;
		this.maxAnisotropy = maxAnisotropy;
		this.maxLod = maxLod;
		this.compare = compare;
		this.handle = MetalNative.nativeSamplerNew(backend, addressModeU == AddressMode.REPEAT ? 0 : 1,
				addressModeV == AddressMode.REPEAT ? 0 : 1, minFilter == FilterMode.NEAREST ? 0 : 1, magFilter == FilterMode.NEAREST ? 0 : 1,
				maxAnisotropy, maxLod.isPresent() ? (float) maxLod.getAsDouble() : -1.0f, compare != null ? compare.ordinal() : -1);
		if (handle == 0) {
			throw new IllegalStateException("Could not create a Metal sampler");
		}
	}

	/** The comparison of a shadow sampler, or null for an ordinary sampler. */
	public @Nullable CompareOp compare() {
		return compare;
	}

	long handle() {
		return handle;
	}

	@Override
	public AddressMode getAddressModeU() {
		return addressModeU;
	}

	@Override
	public AddressMode getAddressModeV() {
		return addressModeV;
	}

	@Override
	public FilterMode getMinFilter() {
		return minFilter;
	}

	@Override
	public FilterMode getMagFilter() {
		return magFilter;
	}

	@Override
	public int getMaxAnisotropy() {
		return maxAnisotropy;
	}

	@Override
	public OptionalDouble getMaxLod() {
		return maxLod;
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
