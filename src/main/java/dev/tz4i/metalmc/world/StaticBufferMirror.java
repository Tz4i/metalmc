package dev.tz4i.metalmc.world;

import java.nio.ByteBuffer;
import java.util.IdentityHashMap;
import java.util.Map;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.VertexBuffer;

import dev.tz4i.metalmc.MetalMC;
import dev.tz4i.metalmc.MetalNative;

/**
 * Metal copies of Minecraft's STATIC VertexBuffers in the formats Metal can draw (the sky plane, stars and
 * dark half of the sky are uploaded once and drawn every frame). Made when Minecraft uploads the buffer,
 * freed when it closes it. Render thread only.
 */
public final class StaticBufferMirror {
	/** A mirrored buffer: retained MTLBuffer plus how to draw it. */
	public record Mirror(long buffer, int format, int mode, int vertexCount) {
	}

	private static final Map<VertexBuffer, Mirror> MIRRORS = new IdentityHashMap<>();

	private StaticBufferMirror() {
	}

	private static boolean mirrorDynamicUploads;

	/** While true, DYNAMIC buffers are mirrored on upload too (Sodium's cloud renderer; render thread only). */
	public static void setMirrorDynamicUploads(boolean mirror) {
		mirrorDynamicUploads = mirror;
	}

	public static boolean mirrorsDynamicUploads() {
		return mirrorDynamicUploads;
	}

	public static void onUpload(VertexBuffer owner, BufferBuilder.RenderedBuffer rendered) {
		release(owner);
		if (!MetalMC.isMetalActive()) {
			return;
		}
		try {
			BufferBuilder.DrawState state = rendered.drawState();
			int format = WorldFormats.format(state.format());
			int mode = WorldFormats.mode(state.mode());
			if (format < 0 || mode < 0 || !state.sequentialIndex() || state.indexOnly() || state.vertexCount() == 0) {
				return;
			}
			ByteBuffer vertices = rendered.vertexBuffer();
			int length = vertices.remaining();
			if (length <= 0) {
				return;
			}
			ByteBuffer direct = vertices.isDirect() && vertices.position() == 0 ? vertices : null;
			if (direct == null) {
				return;
			}
			long buffer = MetalNative.nativeBufferCreate(MetalMC.device(), direct, length);
			MIRRORS.put(owner, new Mirror(buffer, format, mode, state.vertexCount()));
		} catch (Throwable t) {
			MetalMC.LOGGER.warn("Could not mirror a static vertex buffer to Metal; it will be drawn by OpenGL", t);
		}
	}

	public static Mirror get(VertexBuffer owner) {
		return MIRRORS.get(owner);
	}

	public static void release(VertexBuffer owner) {
		Mirror old = MIRRORS.remove(owner);
		if (old != null) {
			MetalNative.nativeRelease(old.buffer());
		}
	}
}
