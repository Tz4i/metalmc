package dev.tz4i.metalmc.backend;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.List;
import java.util.function.Supplier;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import com.mojang.renderpearl.util.TextureViewAndSampler;

import dev.tz4i.metalmc.MetalMC;
import dev.tz4i.metalmc.MetalNative;

import org.jspecify.annotations.Nullable;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryUtil;

/**
 * Records into the MTLRenderCommandEncoder that MetalCommandEncoder opened. Uniform i of the bound pipeline sits at
 * Metal slot i (see MslTranslator); the frontend re-sends all uniforms after every setPipeline.
 */
final class MetalRenderPass implements RenderPassBackend {
	private static boolean warnedTexelBuffer;

	private final long encoder;
	private @Nullable MetalPipeline pipeline;
	private boolean drawable;   // pipeline bound and its Metal state exists
	private int indexBytes = 2;

	MetalRenderPass(long encoder) {
		this.encoder = encoder;
	}

	@Override
	public void pushDebugGroup(Supplier<String> label) {
	}

	@Override
	public void popDebugGroup() {
	}

	@Override
	public void setPipeline(BackendRenderPipeline pipeline) {
		MetalStats.pipelines++;
		this.pipeline = (MetalPipeline) pipeline;
		drawable = this.pipeline.handle() != 0 && MetalNative.nativePassSetPipeline(encoder, this.pipeline.handle());
	}

	@Override
	public void setUniform(int index, @Nullable Object value) {
		if (value == null || pipeline == null || pipeline.slots() == null) {
			return;
		}
		MetalStats.uniforms++;
		List<BindGroupLayout.UniformDescription> uniforms = pipeline.uniforms();
		if (index < 0 || index >= uniforms.size()) {
			return;
		}
		UniformType type = uniforms.get(index).type();
		MslTranslator.Slots slots = pipeline.slots();
		if (value instanceof GpuBufferSlice slice) {
			if (type == UniformType.TEXEL_BUFFER) {
				GpuFormat format = uniforms.get(index).gpuFormat();
				if (!MetalNative.nativePassSetTexelBuffer(encoder, slots.texture()[index], ((MetalBuffer) slice.buffer()).handle(), slice.offset(), slice.length(),
						format.name(), format.blockSize()) && !warnedTexelBuffer) {
					warnedTexelBuffer = true;
					MetalMC.LOGGER.warn("Metal backend: texel buffer {} ({}, offset {}) could not be bound", uniforms.get(index).name(), format,
							slice.offset());
				}
				return;
			}
			if (slots.buffer()[index] >= 0) {
				MetalNative.nativePassSetBuffer(encoder, slots.buffer()[index], ((MetalBuffer) slice.buffer()).handle(), slice.offset());
			}
		} else if (value instanceof TextureViewAndSampler pair) {
			if (slots.samplerTable() && slots.texture()[index] >= 0 && slots.sampler()[index] >= 0) {
				MetalNative.nativePassSetTableTexture(encoder, slots.texture()[index], slots.sampler()[index], slots.samplerCount(),
						((MetalTextureView) pair.view()).handle(), ((MetalSampler) pair.sampler()).handle());
			} else if (slots.texture()[index] >= 0 && slots.sampler()[index] >= 0) {
				MetalNative.nativePassSetTexture(encoder, slots.texture()[index], slots.sampler()[index], ((MetalTextureView) pair.view()).handle(),
						((MetalSampler) pair.sampler()).handle());
			}
		}
	}

	@Override
	public void pushConstants(ByteBuffer value) {
		MetalNative.nativePassSetPushConstants(encoder, MemoryUtil.memAddress(value), value.remaining());
	}

	@Override
	public void enableScissor(int x, int y, int width, int height) {
		MetalNative.nativePassScissor(encoder, true, x, y, width, height);
	}

	@Override
	public void disableScissor() {
		MetalNative.nativePassScissor(encoder, false, 0, 0, 0, 0);
	}

	@Override
	public void setVertexBuffer(int slot, @Nullable GpuBufferSlice vertexBuffer) {
		if (vertexBuffer != null) {
			MetalNative.nativePassSetVertexBuffer(encoder, slot, ((MetalBuffer) vertexBuffer.buffer()).handle(), vertexBuffer.offset());
		}
	}

	@Override
	public void setIndexBuffer(GpuBuffer indexBuffer, IndexType indexType) {
		indexBytes = indexType.bytes;
		MetalNative.nativePassSetIndexBuffer(encoder, ((MetalBuffer) indexBuffer).handle(), indexBytes);
	}

	@Override
	public void drawIndexed(int indexCount, int instanceCount, int firstIndex, int vertexOffset, int firstInstance) {
		MetalStats.draws++;
		if (drawable) {
			MetalNative.nativePassDrawIndexed(encoder, indexCount, instanceCount, (long) firstIndex * indexBytes, vertexOffset, firstInstance);
		}
	}

	@Override
	public void multiDrawIndexed(IntBuffer drawParameters, int instanceCount, int firstInstance, int drawCount) {
		throw new UnsupportedOperationException("Metal backend does not report multiDrawDirectInterleaved");
	}

	@Override
	public void multiDrawIndexed(PointerBuffer firstIndexOffsets, IntBuffer indexCounts, IntBuffer vertexOffsets, int drawCount) {
		if (!drawable) {
			return;
		}
		MetalStats.draws++;
		MetalStats.multiDrawEntries += drawCount;
		long start = System.nanoTime();
		// GL-style: byte offsets into the index buffer.
		if (indexCounts.isDirect() && vertexOffsets.isDirect() && firstIndexOffsets.remaining() >= drawCount
				&& indexCounts.remaining() >= drawCount && vertexOffsets.remaining() >= drawCount) {
			MetalNative.nativePassMultiDrawIndexed(encoder, MemoryUtil.memAddress(firstIndexOffsets), MemoryUtil.memAddress(indexCounts),
					MemoryUtil.memAddress(vertexOffsets), drawCount);
		} else {
			for (int i = 0; i < drawCount; i++) {
				MetalNative.nativePassDrawIndexed(encoder, indexCounts.get(indexCounts.position() + i), 1,
						firstIndexOffsets.get(firstIndexOffsets.position() + i), vertexOffsets.get(vertexOffsets.position() + i), 0);
			}
		}
		MetalStats.multiDrawNanos += System.nanoTime() - start;
	}

	@Override
	public void drawIndexedIndirect(GpuBufferSlice commands, int drawCount) {
		MetalStats.draws++;
		MetalStats.multiDrawEntries += drawCount;
		if (drawable) {
			MetalNative.nativePassDrawIndirect(encoder, true, ((MetalBuffer) commands.buffer()).handle(), commands.offset(), drawCount);
		}
	}

	@Override
	public void draw(int vertexCount, int instanceCount, int firstVertex, int firstInstance) {
		MetalStats.draws++;
		if (drawable) {
			MetalNative.nativePassDraw(encoder, vertexCount, instanceCount, firstVertex, firstInstance);
		}
	}

	@Override
	public void multiDraw(IntBuffer drawParameters, int instanceCount, int firstInstance, int drawCount) {
		throw new UnsupportedOperationException("Metal backend does not report multiDrawDirectInterleaved");
	}

	@Override
	public void multiDraw(IntBuffer firstVertices, IntBuffer vertexCounts, int drawCount) {
		if (!drawable) {
			return;
		}
		if (firstVertices.isDirect() && vertexCounts.isDirect() && firstVertices.remaining() >= drawCount
				&& vertexCounts.remaining() >= drawCount) {
			MetalNative.nativePassMultiDraw(encoder, MemoryUtil.memAddress(firstVertices), MemoryUtil.memAddress(vertexCounts), drawCount);
			return;
		}
		for (int i = 0; i < drawCount; i++) {
			MetalNative.nativePassDraw(encoder, vertexCounts.get(vertexCounts.position() + i), 1, firstVertices.get(firstVertices.position() + i), 0);
		}
	}

	@Override
	public void drawIndirect(GpuBufferSlice commands, int drawCount) {
		if (drawable) {
			MetalNative.nativePassDrawIndirect(encoder, false, ((MetalBuffer) commands.buffer()).handle(), commands.offset(), drawCount);
		}
	}

	@Override
	public void writeTimestamp(GpuQueryPool pool, int index) {
	}
}
