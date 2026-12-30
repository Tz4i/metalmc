package dev.tz4i.metalmc.backend;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.device.DeviceFeatures;
import com.mojang.renderpearl.api.device.DeviceInfo;
import com.mojang.renderpearl.api.device.DeviceLimits;
import com.mojang.renderpearl.api.device.DeviceType;
import com.mojang.renderpearl.api.device.HintsAndWorkarounds;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import com.mojang.renderpearl.backend.api.GpuDeviceBackend;
import com.mojang.renderpearl.backend.api.GpuSurfaceBackend;

import org.jspecify.annotations.Nullable;

/**
 * The Metal device as Minecraft's renderer sees it. Milestone 26.2: real buffers, textures, samplers, copies and
 * render passes; pipelines and draws are still placeholders (26.3).
 */
public final class MetalDevice implements GpuDeviceBackend {
	private final long backend;
	private final DeviceInfo deviceInfo;
	private final MetalCommandEncoder encoder;

	MetalDevice(long backend, String nativeInfo) {
		this.backend = backend;
		this.deviceInfo = buildDeviceInfo(nativeInfo);
		this.encoder = new MetalCommandEncoder(this);
		MetalExtensions.device = this;
	}

	long backend() {
		return backend;
	}

	private static DeviceInfo buildDeviceInfo(String nativeInfo) {
		String name = match(nativeInfo, "name=\"([^\"]*)\"", "Apple GPU");
		String family = match(nativeInfo, "family=(\\w+)", "?");
		String macos = match(nativeInfo, "macOS=([\\w.]+)", "?");
		long maxBuffer = Long.parseLong(match(nativeInfo, "maxBuffer=(\\d+) MiB", "1024")) * 1024L * 1024L;
		DeviceLimits limits = new DeviceLimits(16, 256, 16384, maxBuffer, 1 << 20, 8, 1 << 20);
		// (wireframe, shaderDrawParameters, multiDrawDirectInterleaved, multiDrawDirectSeparate, multiDrawIndirect,
		//  drawIndirect, nonZeroFirstInstance, persistentMapping). Multi-draws are loops on the native side for now.
		DeviceFeatures features = new DeviceFeatures(true, false, false, true, true, true, true, true);
		HintsAndWorkarounds hints = new HintsAndWorkarounds(false, false, false, false);
		return new DeviceInfo(name, "Apple", "Metal, GPU family " + family + ", macOS " + macos, true, "Metal (MetalMC)",
				1.0f, limits, features, Set.of(), hints, DeviceType.INTEGRATED);
	}

	private static String match(String text, String regex, String fallback) {
		Matcher m = Pattern.compile(regex).matcher(text);
		return m.find() ? m.group(1) : fallback;
	}

	@Override
	public GpuSurfaceBackend createSurface(long windowHandle, BooleanSupplier isIconified) {
		return new MetalSurface(this, windowHandle, isIconified);
	}

	@Override
	public CommandEncoderBackend createCommandEncoder() {
		return encoder;
	}

	@Override
	public GpuSampler createSampler(AddressMode addressModeU, AddressMode addressModeV, FilterMode minFilter, FilterMode magFilter,
			int maxAnisotropy, OptionalDouble maxLod) {
		return new MetalSampler(backend, addressModeU, addressModeV, minFilter, magFilter, maxAnisotropy, maxLod);
	}

	@Override
	public GpuTexture createTexture(@Nullable String label, @GpuTexture.Usage int usage, GpuFormat format, int width, int height,
			int depthOrLayers, int mipLevels) {
		return new MetalTexture(backend, label, usage, format, width, height, depthOrLayers, mipLevels);
	}

	@Override
	public GpuTextureView createTextureView(GpuTexture texture, int baseMipLevel, int mipLevels) {
		return new MetalTextureView((MetalTexture) texture, baseMipLevel, mipLevels);
	}

	@Override
	public GpuBuffer createBuffer(@Nullable Supplier<String> label, @GpuBuffer.Usage int usage, long size) {
		return new MetalBuffer(backend, usage, size);
	}

	@Override
	public GpuBuffer createBuffer(@Nullable Supplier<String> label, @GpuBuffer.Usage int usage, ByteBuffer data) {
		MetalBuffer buffer = new MetalBuffer(backend, usage, data.remaining());
		buffer.write(0, data);
		return buffer;
	}

	@Override
	public List<String> getLastDebugMessages() {
		return List.of();
	}

	@Override
	public boolean isDebuggingEnabled() {
		return false;
	}

	@Override
	public BackendRenderPipeline.Pending compilePipeline(BackendRenderPipeline.CreateInfo createInfo) {
		MetalPipeline pipeline = MetalPipeline.create(backend, createInfo);
		return () -> pipeline;
	}

	@Override
	public void close() {
	}

	@Override
	public GpuQueryPool createTimestampQueryPool(int size) {
		return new MetalQueryPool(size);
	}

	@Override
	public long getTimestampCalibrationOffset() {
		return 0;
	}

	@Override
	public DeviceInfo getDeviceInfo() {
		return deviceInfo;
	}
}
