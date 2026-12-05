package dev.tz4i.metalmc.backend;

import java.nio.ByteBuffer;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;

import dev.tz4i.metalmc.MetalNative;

import org.lwjgl.system.MemoryUtil;

/**
 * An MTLBuffer in shared storage: the CPU reads and writes its memory directly (map). Ordered writes during a
 * frame go through MetalCommandEncoder.writeToBuffer instead (staging copy on the GPU timeline).
 */
final class MetalBuffer implements GpuBuffer {
	private final @GpuBuffer.Usage int usage;
	private final long size;
	private long handle;
	private final long address;

	MetalBuffer(long backend, @GpuBuffer.Usage int usage, long size) {
		this.usage = usage;
		this.size = size;
		this.handle = MetalNative.nativeBufferNew(backend, size);
		if (handle == 0) {
			throw new IllegalStateException("Could not create a Metal buffer of " + size + " bytes");
		}
		this.address = MetalNative.nativeBufferContents(handle);
	}

	long handle() {
		return handle;
	}

	long address() {
		return address;
	}

	/** Direct CPU write; only safe when the GPU is not using this range (new buffers, transient memory). */
	void write(long offset, ByteBuffer data) {
		MemoryUtil.memCopy(MemoryUtil.memAddress(data), address + offset, data.remaining());
	}

	@Override
	public long size() {
		return size;
	}

	@Override
	public @GpuBuffer.Usage int usage() {
		return usage;
	}

	@Override
	public boolean isClosed() {
		return handle == 0;
	}

	@Override
	public GpuBufferSlice.MappedView map(long offset, long length, boolean read, boolean write) {
		return new GpuBufferSlice.MappedView(slice(offset, length), MemoryUtil.memByteBuffer(address + offset, (int) length), () -> {
		});
	}

	@Override
	public void close() {
		if (handle != 0) {
			MetalNative.nativeRelease(handle);   // command buffers that still use it keep it alive
			handle = 0;
		}
	}
}
