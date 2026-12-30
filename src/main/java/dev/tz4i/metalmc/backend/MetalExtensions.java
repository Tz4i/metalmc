package dev.tz4i.metalmc.backend;

import java.util.OptionalDouble;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;

import org.jspecify.annotations.Nullable;

/**
 * Metal backend features that renderpearl's own API doesn't offer, for code that knows it runs on Metal: the
 * self-test now, a shader-pack backend later. Objects made here work with the normal render pass calls (a sampler
 * goes to RenderPass.setUniform like any other). Render thread only.
 */
public final class MetalExtensions {
	/** Set when the Metal device is created. */
	static @Nullable MetalDevice device;

	private MetalExtensions() {
	}

	/** True when the game's graphics device is MetalMC's Metal backend. */
	public static boolean isActive() {
		return device != null && RenderSystem.getDevice().getDeviceInfo().backendName().startsWith("Metal");
	}

	/**
	 * A comparison sampler for shadow maps (GLSL sampler2DShadow): each lookup returns 1 where `compare` passes for
	 * (reference, stored depth) and 0 where it fails, filtered with the given filters. Renderpearl's createSampler has
	 * no compare option because vanilla never needs one.
	 *
	 * @throws IllegalStateException when Metal is not the active backend
	 */
	public static GpuSampler createComparisonSampler(AddressMode addressModeU, AddressMode addressModeV, FilterMode minFilter, FilterMode magFilter,
			CompareOp compare) {
		if (!isActive()) {
			throw new IllegalStateException("MetalMC's Metal backend is not active");
		}
		return new MetalSampler(device.backend(), addressModeU, addressModeV, minFilter, magFilter, 1, OptionalDouble.empty(), compare);
	}
}
