package dev.tz4i.metalmc.backend;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.buffers.TransientMemory;
import com.mojang.renderpearl.api.commands.GpuFence;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import com.mojang.renderpearl.backend.api.RenderPassBackend;

import dev.tz4i.metalmc.MetalMC;
import dev.tz4i.metalmc.MetalNative;

import org.joml.Vector4fc;
import org.lwjgl.system.MemoryUtil;

/**
 * Records the frame into one Metal command buffer (native MMCEncoder): copies, clears and render passes, in the
 * order Minecraft issues them. submit() commits it.
 */
final class MetalCommandEncoder implements CommandEncoderBackend {
	private final long handle;
	private final MetalTransientMemory transientMemory;

	MetalCommandEncoder(MetalDevice device) {
		this.handle = MetalNative.nativeEncoderCreate(device.backend());
		this.transientMemory = new MetalTransientMemory(device.backend());
	}

	long handle() {
		return handle;
	}

	@Override
	public void submit() {
		long t = System.nanoTime();
		MetalNative.nativeEncoderSubmit(handle);
		MetalStats.submitWaitNanos += System.nanoTime() - t;
		MetalStats.submits++;
		transientMemory.rotate();
	}

	@Override
	public TransientMemory transientMemory() {
		return transientMemory;
	}

	@Override
	public RenderPassBackend createRenderPass(RenderPassDescriptor descriptor) {
		List<RenderPassDescriptor.Attachment<Optional<Vector4fc>>> colors = descriptor.colorAttachments();
		long[] views = new long[colors.size()];
		float[] clears = new float[colors.size() * 4];
		for (int i = 0; i < colors.size(); i++) {
			RenderPassDescriptor.Attachment<Optional<Vector4fc>> attachment = colors.get(i);
			clears[i * 4] = Float.NaN;
			if (attachment == null) {
				continue;
			}
			views[i] = ((MetalTextureView) attachment.textureView()).handle();
			if (attachment.clearValue().isPresent()) {
				Vector4fc c = attachment.clearValue().get();
				clears[i * 4] = c.x();
				clears[i * 4 + 1] = c.y();
				clears[i * 4 + 2] = c.z();
				clears[i * 4 + 3] = MetalFormats.clearAlpha(attachment.textureView().texture().getFormat(), c.w());
			}
		}
		long depthView = 0;
		double clearDepth = Double.NaN;
		RenderPassDescriptor.Attachment<OptionalDouble> depth = descriptor.depthAttachment();
		if (depth != null) {
			depthView = ((MetalTextureView) depth.textureView()).handle();
			if (depth.clearValue().isPresent()) {
				clearDepth = depth.clearValue().getAsDouble();
			}
		}
		RenderPass.RenderArea area = descriptor.renderArea();
		if (!MetalNative.nativeEncoderBeginPass(handle, descriptor.label().get(), views, clears, depthView, clearDepth, area.x(), area.y(),
				area.width(), area.height())) {
			throw new IllegalStateException("Metal refused render pass " + descriptor.label().get());
		}
		MetalStats.passes++;
		return new MetalRenderPass(handle);
	}

	@Override
	public void submitRenderPass() {
		MetalNative.nativeEncoderEndPass(handle);
	}

	@Override
	public void clearColorTexture(GpuTexture colorTexture, Vector4fc clearColor) {
		MetalNative.nativeEncoderClear(handle, ((MetalTexture) colorTexture).handle(), clearColor.x(), clearColor.y(), clearColor.z(),
				MetalFormats.clearAlpha(colorTexture.getFormat(), clearColor.w()), 0, 0, 0);
	}

	@Override
	public void clearColorAndDepthTextures(GpuTexture colorTexture, Vector4fc clearColor, GpuTexture depthTexture, double clearDepth) {
		MetalNative.nativeEncoderClear(handle, ((MetalTexture) colorTexture).handle(), clearColor.x(), clearColor.y(), clearColor.z(),
				MetalFormats.clearAlpha(colorTexture.getFormat(), clearColor.w()), ((MetalTexture) depthTexture).handle(), clearDepth, 0);
	}

	@Override
	public void clearColorAndDepthTextures(GpuTexture colorTexture, Vector4fc clearColor, GpuTexture depthTexture, double clearDepth,
			int regionX, int regionY, int regionWidth, int regionHeight, int mipLevel) {
		boolean whole = regionX == 0 && regionY == 0 && regionWidth >= colorTexture.getWidth(mipLevel)
				&& regionHeight >= colorTexture.getHeight(mipLevel);
		if (!whole) {
			MetalNative.nativeEncoderClearRegion(handle, ((MetalTexture) colorTexture).handle(), clearColor.x(), clearColor.y(), clearColor.z(),
					MetalFormats.clearAlpha(colorTexture.getFormat(), clearColor.w()), ((MetalTexture) depthTexture).handle(), clearDepth, regionX, regionY, regionWidth, regionHeight, mipLevel);
			return;
		}
		MetalNative.nativeEncoderClear(handle, ((MetalTexture) colorTexture).handle(), clearColor.x(), clearColor.y(), clearColor.z(),
				MetalFormats.clearAlpha(colorTexture.getFormat(), clearColor.w()), ((MetalTexture) depthTexture).handle(), clearDepth, mipLevel);
	}

	@Override
	public void clearDepthTexture(GpuTexture depthTexture, double clearDepth) {
		MetalNative.nativeEncoderClear(handle, 0, 0, 0, 0, 0, ((MetalTexture) depthTexture).handle(), clearDepth, 0);
	}

	/** Copies `data` to a staging slice now; the GPU copies it into place in command order. */
	@Override
	public void writeToBuffer(GpuBufferSlice destination, ByteBuffer data) {
		int length = data.remaining();
		MetalBuffer target = (MetalBuffer) destination.buffer();
		if (length % 4 != 0 || destination.offset() % 4 != 0) {
			target.write(destination.offset(), data);   // Metal buffer copies need 4-byte multiples
			return;
		}
		GpuBufferSlice staging = transientMemory.allocate(length, 4);
		((MetalBuffer) staging.buffer()).write(staging.offset(), data);
		MetalNative.nativeEncoderCopyBuffer(handle, ((MetalBuffer) staging.buffer()).handle(), staging.offset(), target.handle(),
				destination.offset(), length);
	}

	@Override
	public void copyToBuffer(GpuBufferSlice source, GpuBufferSlice target) {
		MetalNative.nativeEncoderCopyBuffer(handle, ((MetalBuffer) source.buffer()).handle(), source.offset(),
				((MetalBuffer) target.buffer()).handle(), target.offset(), Math.min(source.length(), target.length()));
	}

	@Override
	public void writeToTexture(GpuTexture destination, ByteBuffer source, int mipLevel, int depthOrLayer, int destX, int destY, int width,
			int height) {
		GpuFormat format = destination.getFormat();
		int bytesPerRow = width * MetalFormats.storedBlockSize(format);
		int length = bytesPerRow * height;
		GpuBufferSlice staging = transientMemory.allocate(length, 16);
		long target = ((MetalBuffer) staging.buffer()).address() + staging.offset();
		if (MetalFormats.isPaddedRgb(format)) {
			MetalFormats.expand(format, MemoryUtil.memAddress(source), target, (long) width * height);
		} else {
			MemoryUtil.memCopy(MemoryUtil.memAddress(source), target, length);
		}
		MetalNative.nativeEncoderBufferToTexture(handle, ((MetalBuffer) staging.buffer()).handle(), staging.offset(), bytesPerRow,
				((MetalTexture) destination).handle(), mipLevel, depthOrLayer, destX, destY, width, height);
	}

	@Override
	public void copyBufferToTexture(GpuBufferSlice source, int sourceX, int sourceY, int sourceWidth, int sourceHeight,
			GpuTexture destination, int destinationX, int destinationY, int copyWidth, int copyHeight, int mipLevel, int arrayLayer) {
		if (MetalFormats.isPaddedRgb(destination.getFormat())) {
			warnPaddedCopy(destination.getFormat(), "copyBufferToTexture");
			return;
		}
		int pixel = destination.getFormat().blockSize();
		long offset = source.offset() + ((long) sourceY * sourceWidth + sourceX) * pixel;
		MetalNative.nativeEncoderBufferToTexture(handle, ((MetalBuffer) source.buffer()).handle(), offset, sourceWidth * pixel,
				((MetalTexture) destination).handle(), mipLevel, arrayLayer, destinationX, destinationY, copyWidth, copyHeight);
	}

	@Override
	public void copyTextureToBuffer(GpuTexture source, GpuBuffer destination, long offset, Runnable callback, int mipLevel) {
		copyTextureToBuffer(source, destination, offset, callback, mipLevel, 0, 0, source.getWidth(mipLevel), source.getHeight(mipLevel));
	}

	@Override
	public void copyTextureToBuffer(GpuTexture source, GpuBuffer destination, long offset, Runnable callback, int mipLevel, int x, int y,
			int width, int height) {
		if (MetalFormats.isPaddedRgb(source.getFormat())) {
			// The GPU texture holds 4 components per pixel, the buffer is sized for 3: copying would write past it.
			warnPaddedCopy(source.getFormat(), "copyTextureToBuffer");
			RenderSystem.queueFencedTask(callback);
			return;
		}
		MetalNative.nativeEncoderTextureToBuffer(handle, ((MetalTexture) source).handle(), mipLevel, x, y, width, height,
				((MetalBuffer) destination).handle(), offset, width * source.getFormat().blockSize());
		RenderSystem.queueFencedTask(callback);   // runs once the GPU has finished the copy
	}

	@Override
	public void copyTextureToTexture(GpuTexture source, GpuTexture destination, int mipLevel, int destX, int destY, int sourceX, int sourceY,
			int width, int height) {
		MetalNative.nativeEncoderTextureToTexture(handle, ((MetalTexture) source).handle(), ((MetalTexture) destination).handle(), mipLevel,
				destX, destY, sourceX, sourceY, width, height);
	}

	@Override
	public GpuFence createFence() {
		return new MetalFence(handle);
	}

	@Override
	public void writeTimestamp(GpuQueryPool pool, int index) {
	}

	private static boolean warnedPaddedCopy;

	private static void warnPaddedCopy(GpuFormat format, String what) {
		if (!warnedPaddedCopy) {
			warnedPaddedCopy = true;
			MetalMC.LOGGER.warn("Metal backend: {} of a {} texture is not supported yet (stored as 4 components on Metal); skipped", what, format);
		}
	}
}
