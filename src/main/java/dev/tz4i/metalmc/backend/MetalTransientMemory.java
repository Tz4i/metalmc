package dev.tz4i.metalmc.backend;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.buffers.TransientMemory;

import org.lwjgl.system.MemoryUtil;

/**
 * Per-frame scratch memory: allocations are bump-allocated from 4 MiB shared MTLBuffers. Each frame slot keeps
 * its chunks until the slot comes round again (FRAMES submits later); by then the GPU has finished with them
 * (nativeEncoderSubmit keeps the GPU at most FRAMES - 1 submits behind). Bigger allocations get their own buffer.
 */
final class MetalTransientMemory implements TransientMemory {
	private static final int FRAMES = 3;
	private static final long CHUNK_SIZE = 4L << 20;
	private static final int ALL_USAGES = 0x3FF;

	private final long backend;
	@SuppressWarnings("unchecked")
	private final List<MetalBuffer>[] chunks = new List[FRAMES];
	@SuppressWarnings("unchecked")
	private final List<MetalBuffer>[] oversized = new List[FRAMES];
	@SuppressWarnings("unchecked")
	private final List<Long>[] cpuBlocks = new List[FRAMES];
	private final ArrayDeque<MetalBuffer> freeChunks = new ArrayDeque<>();
	private int frame;
	private MetalBuffer current;
	private long currentOffset;

	MetalTransientMemory(long backend) {
		this.backend = backend;
		for (int i = 0; i < FRAMES; i++) {
			chunks[i] = new ArrayList<>();
			oversized[i] = new ArrayList<>();
			cpuBlocks[i] = new ArrayList<>();
		}
	}

	/** Called after each submit: moves to the next slot and recycles what it held. */
	void rotate() {
		frame = (frame + 1) % FRAMES;
		freeChunks.addAll(chunks[frame]);
		chunks[frame].clear();
		for (MetalBuffer buffer : oversized[frame]) {
			buffer.close();
		}
		oversized[frame].clear();
		for (long address : cpuBlocks[frame]) {
			MemoryUtil.nmemAlignedFree(address);
		}
		cpuBlocks[frame].clear();
		current = null;
	}

	/** A slice of `size` bytes at an `alignment`-aligned offset, valid until this slot is recycled. */
	GpuBufferSlice allocate(long size, long alignment) {
		long align = Math.max(4, alignment);
		long length = Math.max(size, 1);
		if (length > CHUNK_SIZE / 2) {
			MetalBuffer buffer = new MetalBuffer(backend, ALL_USAGES, length);
			oversized[frame].add(buffer);
			return buffer.slice(0, size);
		}
		long offset = current == null ? 0 : alignUp(currentOffset, align);
		if (current == null || offset + length > CHUNK_SIZE) {
			current = freeChunks.isEmpty() ? new MetalBuffer(backend, ALL_USAGES, CHUNK_SIZE) : freeChunks.poll();
			chunks[frame].add(current);
			offset = 0;
		}
		currentOffset = offset + length;
		return current.slice(offset, size);
	}

	private GpuBufferSlice.MappedView mapped(GpuBufferSlice slice) {
		return slice.map(true, true);
	}

	@Override
	public ByteBuffer allocateCpu(long size, long alignment, long minimumAllocation, long elementSize) {
		long address = MemoryUtil.nmemAlignedAllocChecked(Math.max(16, alignment), Math.max(1, size));
		cpuBlocks[frame].add(address);
		return MemoryUtil.memByteBuffer(address, (int) size);
	}

	@Override
	public GpuBufferSlice.MappedView allocateStaging(long size, long alignment, @GpuBuffer.Usage int usage, long minimumAllocation,
			long elementSize) {
		return mapped(allocate(size, alignment));
	}

	@Override
	public GpuBufferSlice allocateGpu(long size, long alignment, @GpuBuffer.Usage int usage, long minimumAllocation, long elementSize) {
		return allocate(size, alignment);
	}

	@Override
	public GpuBufferSlice.MappedView allocateGpuMapped(long size, long alignment, @GpuBuffer.Usage int usage, long minimumAllocation,
			long elementSize) {
		return mapped(allocate(size, alignment));
	}

	@Override
	public GpuBufferSlice uploadStaging(List<ByteBuffer> data, long alignment, @GpuBuffer.Usage int usage, long minimumAllocation,
			long elementSize) {
		return upload(data, alignment);
	}

	@Override
	public GpuBufferSlice uploadGpu(List<ByteBuffer> data, long alignment, @GpuBuffer.Usage int usage, long minimumAllocation,
			long elementSize) {
		return upload(data, alignment);
	}

	/** All pieces back to back in one allocation. */
	private GpuBufferSlice upload(List<ByteBuffer> data, long alignment) {
		long total = 0;
		for (ByteBuffer b : data) {
			total += b.remaining();
		}
		GpuBufferSlice slice = allocate(total, alignment);
		MetalBuffer buffer = (MetalBuffer) slice.buffer();
		long offset = slice.offset();
		for (ByteBuffer b : data) {
			buffer.write(offset, b);
			offset += b.remaining();
		}
		return slice;
	}

	@Override
	public List<GpuBufferSlice> multiUploadStaging(List<ByteBuffer> data, long alignment, @GpuBuffer.Usage int usage) {
		return multiUpload(data, alignment);
	}

	@Override
	public List<GpuBufferSlice> multiUploadGpu(List<ByteBuffer> data, long alignment, @GpuBuffer.Usage int usage) {
		return multiUpload(data, alignment);
	}

	private List<GpuBufferSlice> multiUpload(List<ByteBuffer> data, long alignment) {
		List<GpuBufferSlice> slices = new ArrayList<>(data.size());
		for (ByteBuffer b : data) {
			GpuBufferSlice slice = allocate(b.remaining(), alignment);
			((MetalBuffer) slice.buffer()).write(slice.offset(), b);
			slices.add(slice);
		}
		return slices;
	}

	private static long alignUp(long value, long alignment) {
		return (value + alignment - 1) / alignment * alignment;
	}
}
