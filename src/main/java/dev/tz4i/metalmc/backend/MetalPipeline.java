package dev.tz4i.metalmc.backend;

import java.util.List;

import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PolygonMode;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;

import dev.tz4i.metalmc.MetalMC;
import dev.tz4i.metalmc.MetalNative;

/**
 * A render pipeline: both SPIR-V stages translated to MSL (MslTranslator), compiled by Metal, plus the fixed
 * function state. The native side builds one MTLRenderPipelineState per attachment-format combination on first use.
 * A pipeline that fails to build has handle 0 and no slots: its draws are skipped (logged once) instead of crashing
 * the game.
 */
final class MetalPipeline implements BackendRenderPipeline {
	private final String name;
	private final List<BindGroupLayout.UniformDescription> uniforms;
	private final MslTranslator.Slots slots;
	private long handle;
	private boolean closed;

	private MetalPipeline(String name, List<BindGroupLayout.UniformDescription> uniforms, MslTranslator.Slots slots, long handle) {
		this.name = name;
		this.uniforms = uniforms;
		this.slots = slots;
		this.handle = handle;
	}

	/** Development: `-Dmetalmc.dumpMsl=<part of a pipeline name>` writes matching translations to run/metalmc-msl/. */
	private static final String DUMP_MSL = System.getProperty("metalmc.dumpMsl");

	private static void dumpMsl(String pipeline, ShaderType type, String source) {
		if (DUMP_MSL == null || !pipeline.contains(DUMP_MSL)) {
			return;
		}
		try {
			java.nio.file.Path dir = java.nio.file.Path.of("metalmc-msl");
			java.nio.file.Files.createDirectories(dir);
			String file = pipeline.replaceAll("[^A-Za-z0-9_.-]", "_") + "." + type.name().toLowerCase() + ".metal";
			java.nio.file.Files.writeString(dir.resolve(file), source);
		} catch (java.io.IOException e) {
			MetalMC.LOGGER.warn("Could not write MSL dump for {}", pipeline, e);
		}
	}

	static MetalPipeline create(long backend, BackendRenderPipeline.CreateInfo info) {
		try {
			MslTranslator.Slots slots = MslTranslator.Slots.assign(info.uniforms());
			MslTranslator.Result vertex = null;
			MslTranslator.Result fragment = null;
			for (BackendRenderPipeline.CreateInfo.Shader shader : info.shaders()) {
				MslTranslator.Result result = MslTranslator.translate(shader, info.uniforms(), slots);
				dumpMsl(info.name(), shader.module().type(), result.source());
				if (shader.module().type() == ShaderType.VERTEX) {
					vertex = result;
				} else {
					fragment = result;
				}
			}
			if (vertex == null) {
				throw new IllegalArgumentException("no vertex shader");
			}

			List<BackendRenderPipeline.CreateInfo.AttribBinding> attribList = info.attribBindings();
			int[] attribs = new int[attribList.size() * 3];
			String[] attribFormats = new String[attribList.size()];
			for (int i = 0; i < attribList.size(); i++) {
				BackendRenderPipeline.CreateInfo.AttribBinding a = attribList.get(i);
				attribs[i * 3] = a.location();
				attribs[i * 3 + 1] = a.bufferSlot();
				attribs[i * 3 + 2] = a.offset();
				attribFormats[i] = a.format().name();
			}
			List<BackendRenderPipeline.CreateInfo.VertexBuffer> bufferList = info.vertexBuffers();
			int[] buffers = new int[bufferList.size() * 3];
			for (int i = 0; i < bufferList.size(); i++) {
				BackendRenderPipeline.CreateInfo.VertexBuffer b = bufferList.get(i);
				buffers[i * 3] = b.bufferSlot();
				buffers[i * 3 + 1] = b.stride();
				buffers[i * 3 + 2] = b.stepRate();
			}

			List<ColorTargetState> targets = info.colorTargetStates();
			String[] colorFormats = new String[targets.size()];
			int[] blend = new int[targets.size() * 8];
			for (int i = 0; i < targets.size(); i++) {
				ColorTargetState target = targets.get(i);
				if (target == null) {
					continue;
				}
				colorFormats[i] = target.format().name();
				int o = i * 8;
				if (target.blendFunction().isPresent()) {
					BlendFunction f = target.blendFunction().get();
					blend[o] = 1;
					blend[o + 1] = f.color().sourceFactor().ordinal();
					blend[o + 2] = f.color().destFactor().ordinal();
					blend[o + 3] = f.color().op().ordinal();
					blend[o + 4] = f.alpha().sourceFactor().ordinal();
					blend[o + 5] = f.alpha().destFactor().ordinal();
					blend[o + 6] = f.alpha().op().ordinal();
				}
				blend[o + 7] = target.writeMask();
			}

			DepthStencilState depth = info.depthStencilState();
			String[] error = new String[1];
			long handle = MetalNative.nativePipelineCreate(backend, info.name(), vertex.source(), vertex.entryPoint(),
					fragment != null ? fragment.source() : null, fragment != null ? fragment.entryPoint() : null, attribs, attribFormats,
					buffers, colorFormats, blend, depth != null ? depth.depthTest().ordinal() : -1, depth != null && depth.writeDepth(),
					depth != null ? depth.depthBiasScaleFactor() : 0f, depth != null ? depth.depthBiasConstant() : 0f, info.cull(),
					info.polygonMode() == PolygonMode.WIREFRAME, info.primitiveTopology().ordinal(), error);
			if (handle == 0) {
				throw new IllegalStateException(error[0]);
			}
			if (MetalStats.LOG && !info.uniforms().isEmpty()) {
				MetalMC.LOGGER.info("Metal backend: pipeline {} slots: {}", info.name(), slots.describe(info.uniforms()));
			}
			return new MetalPipeline(info.name(), info.uniforms(), slots, handle);
		} catch (Exception e) {
			MetalMC.LOGGER.error("Metal backend: pipeline {} failed: {}", info.name(), e.getMessage());
			return new MetalPipeline(info.name(), info.uniforms(), null, 0);
		}
	}

	String name() {
		return name;
	}

	List<BindGroupLayout.UniformDescription> uniforms() {
		return uniforms;
	}

	/** Null when the pipeline failed to build. */
	MslTranslator.Slots slots() {
		return slots;
	}

	long handle() {
		return handle;
	}

	@Override
	public boolean isClosed() {
		return closed;
	}

	@Override
	public void close() {
		closed = true;
		if (handle != 0) {
			MetalNative.nativeRelease(handle);
			handle = 0;
		}
	}
}
