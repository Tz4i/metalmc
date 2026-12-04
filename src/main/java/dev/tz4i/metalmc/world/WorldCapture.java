package dev.tz4i.metalmc.world;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.VertexBuffer;

import dev.tz4i.metalmc.MetalMC;
import dev.tz4i.metalmc.render.MetalOverlay;

import net.minecraft.client.renderer.ShaderInstance;

import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL14;
import org.lwjgl.system.MemoryStack;

/**
 * Milestone 8: captures Minecraft world draws that Metal can reproduce, instead of letting OpenGL draw them.
 * For now only inside LevelRenderer.renderSky (the sky). Each captured draw becomes a 256-byte record
 * (MMCWorldDraw in world.h) with its vertex data, matrices, shader color, fog, texture and OpenGL blend /
 * depth / cull state; the records are replayed by Metal at the start of the opaque terrain pass.
 *
 * All or nothing per frame: if any sky draw can't be captured, OpenGL draws it and Metal does not take over
 * the background that frame. Render thread only.
 */
public final class WorldCapture {
	/** Bytes per record; must match sizeof(MMCWorldDraw). */
	public static final int DRAW_STRIDE = 256;

	/** Minecraft's projection produces OpenGL clip depth (-1..1); Metal clips to 0..1 (z' = 0.5z + 0.5w). */
	private static final Matrix4f GL_TO_METAL_DEPTH = new Matrix4f(
			1, 0, 0, 0,
			0, 1, 0, 0,
			0, 0, 0.5f, 0,
			0, 0, 0.5f, 1);

	private static final int FLAG_BLEND = 1, FLAG_DEPTH_TEST = 2, FLAG_DEPTH_WRITE = 4, FLAG_CULL = 8, FLAG_LINEAR = 16, FLAG_REPEAT = 32;

	private static ByteBuffer draws = ByteBuffer.allocateDirect(DRAW_STRIDE * 32).order(ByteOrder.nativeOrder());
	private static ByteBuffer staging = ByteBuffer.allocateDirect(64 * 1024).order(ByteOrder.nativeOrder());
	private static int drawCount;
	private static int stagingLength;

	private static boolean inSky;
	private static boolean skyStarted;
	private static boolean failedThisFrame;
	private static boolean loggedFailure;
	private static final Matrix4f PROJECTION = new Matrix4f();

	private WorldCapture() {
	}

	// ---- frame phases ------------------------------------------------------------------------------------

	private static boolean skyBuffersRebuilt;

	/** True once Metal is active and the sky's static buffers still need rebuilding so they get mirrored. */
	public static boolean needsSkyBuffers() {
		return !skyBuffersRebuilt && MetalOverlay.isDrawingTerrain();
	}

	public static void skyBuffersRebuilt() {
		skyBuffersRebuilt = true;
	}

	/** LevelRenderer.renderSky starts: capture its draws if Metal will draw this frame. */
	public static void beginSky() {
		inSky = MetalOverlay.isDrawingTerrain();
		skyStarted |= inSky;
	}

	public static void endSky() {
		inSky = false;
	}

	/**
	 * True when Metal draws the whole background this frame: the sky was captured completely, so the Metal
	 * image starts from Minecraft's fog-color clear and replaces OpenGL's background.
	 */
	public static boolean ownsBackground() {
		return skyStarted && !failedThisFrame;
	}

	/** Forget this frame's captures (after Metal drew them, or at the end of a frame that never drew). */
	public static void reset() {
		drawCount = 0;
		stagingLength = 0;
		skyStarted = false;
		failedThisFrame = false;
	}

	public static ByteBuffer draws() {
		return draws;
	}

	public static int drawCount() {
		return drawCount;
	}

	public static ByteBuffer staging() {
		return staging;
	}

	public static int stagingLength() {
		return stagingLength;
	}

	// ---- capture -----------------------------------------------------------------------------------------

	/**
	 * BufferUploader.drawWithShader: an immediate draw with its vertex data still on the CPU.
	 * @return true if captured (the caller must cancel the OpenGL draw and release the buffer)
	 */
	public static boolean captureImmediate(BufferBuilder.RenderedBuffer rendered) {
		if (!inSky || !RenderSystem.isOnRenderThread()) {
			return false;
		}
		BufferBuilder.DrawState state = rendered.drawState();
		ShaderInstance shader = RenderSystem.getShader();
		int format = WorldFormats.format(state.format());
		int mode = WorldFormats.mode(state.mode());
		int program = WorldFormats.program(shader);
		if (format < 0 || mode < 0 || program != format || !state.sequentialIndex() || state.indexOnly()) {
			fail("immediate draw: shader " + (shader != null ? shader.getName() : "none") + ", format " + state.format() + ", mode " + state.mode());
			return false;
		}
		ByteBuffer vertices = rendered.vertexBuffer();
		int length = vertices.remaining();
		int offset = appendStaging(vertices, length);
		return record(program, format, mode, state.vertexCount(), 0L, offset,
				RenderSystem.getModelViewMatrix(), RenderSystem.getProjectionMatrix());
	}

	/**
	 * VertexBuffer.drawWithShader: a cached buffer. Captured if it is a mirrored static buffer.
	 * @return true if captured (the caller must cancel the OpenGL draw)
	 */
	public static boolean captureBuffer(VertexBuffer buffer, Matrix4f modelView, Matrix4f projection, ShaderInstance shader) {
		if (!inSky || !RenderSystem.isOnRenderThread()) {
			return false;
		}
		StaticBufferMirror.Mirror mirror = StaticBufferMirror.get(buffer);
		int program = WorldFormats.program(shader);
		if (mirror == null || program != mirror.format()) {
			fail("buffer draw: shader " + (shader != null ? shader.getName() : "none") + ", mirrored " + (mirror != null));
			return false;
		}
		return record(program, mirror.format(), mirror.mode(), mirror.vertexCount(), mirror.buffer(), 0, modelView, projection);
	}

	private static boolean record(int program, int format, int mode, int vertexCount, long staticBuffer, int stagingOffset,
			Matrix4f modelView, Matrix4f projection) {
		long texture = 0;
		int flags = 0;
		if (program == WorldFormats.PROGRAM_POSITION_TEX || program == WorldFormats.PROGRAM_POSITION_TEX_COLOR) {
			TextureMirror.Mirror mirror = TextureMirror.get(RenderSystem.getShaderTexture(0));
			if (mirror == null) {
				fail("texture " + RenderSystem.getShaderTexture(0) + " could not be mirrored");
				return false;
			}
			texture = mirror.texture();
			flags |= mirror.linear() ? FLAG_LINEAR : 0;
			flags |= mirror.repeat() ? FLAG_REPEAT : 0;
		}

		// The OpenGL state Minecraft set up for this draw.
		boolean blend = GL11.glIsEnabled(GL11.GL_BLEND);
		boolean depthTest = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
		boolean depthWrite = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
		boolean cull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
		flags |= (blend ? FLAG_BLEND : 0) | (depthTest ? FLAG_DEPTH_TEST : 0) | (depthWrite ? FLAG_DEPTH_WRITE : 0) | (cull ? FLAG_CULL : 0);
		int colorMask;
		try (MemoryStack stack = MemoryStack.stackPush()) {
			ByteBuffer mask = stack.malloc(4);
			GL11.glGetBooleanv(GL11.GL_COLOR_WRITEMASK, mask);
			colorMask = (mask.get(0) != 0 ? 1 : 0) | (mask.get(1) != 0 ? 2 : 0) | (mask.get(2) != 0 ? 4 : 0) | (mask.get(3) != 0 ? 8 : 0);
		}

		ensureDrawCapacity(drawCount + 1);
		int base = drawCount * DRAW_STRIDE;
		ByteBuffer b = draws;
		b.putInt(base, program);
		b.putInt(base + 4, format);
		b.putInt(base + 8, mode);
		b.putInt(base + 12, vertexCount);
		b.putLong(base + 16, staticBuffer);
		b.putInt(base + 24, stagingOffset);
		b.putInt(base + 28, flags);
		b.putInt(base + 32, GL11.glGetInteger(GL14.GL_BLEND_SRC_RGB));
		b.putInt(base + 36, GL11.glGetInteger(GL14.GL_BLEND_DST_RGB));
		b.putInt(base + 40, GL11.glGetInteger(GL14.GL_BLEND_SRC_ALPHA));
		b.putInt(base + 44, GL11.glGetInteger(GL14.GL_BLEND_DST_ALPHA));
		b.putInt(base + 48, GL11.glGetInteger(GL11.GL_DEPTH_FUNC));
		b.putInt(base + 52, colorMask);
		b.putLong(base + 56, texture);
		putMatrix(b, base + 64, modelView);
		putMatrix(b, base + 128, PROJECTION.set(GL_TO_METAL_DEPTH).mul(projection));
		float[] color = RenderSystem.getShaderColor();
		for (int i = 0; i < 4; i++) {
			b.putFloat(base + 192 + i * 4, color[i]);
		}
		float[] fogColor = RenderSystem.getShaderFogColor();
		for (int i = 0; i < 4; i++) {
			b.putFloat(base + 208 + i * 4, fogColor[i]);
		}
		b.putFloat(base + 224, RenderSystem.getShaderFogStart());
		b.putFloat(base + 228, RenderSystem.getShaderFogEnd());
		b.putInt(base + 232, RenderSystem.getShaderFogShape().getIndex());
		drawCount++;
		return true;
	}

	private static void putMatrix(ByteBuffer b, int offset, Matrix4f m) {
		// JOML stores column-major, same as Metal's float4x4.
		m.get(offset, b);
	}

	private static int appendStaging(ByteBuffer vertices, int length) {
		int offset = (stagingLength + 15) & ~15;   // keep vertex data 16-byte aligned
		if (offset + length > staging.capacity()) {
			ByteBuffer bigger = ByteBuffer.allocateDirect(Math.max(offset + length, staging.capacity() * 2)).order(ByteOrder.nativeOrder());
			staging.clear();
			bigger.put(staging);
			staging = bigger;
		}
		ByteBuffer target = staging.duplicate();
		target.position(offset);
		target.put(vertices.duplicate());
		stagingLength = offset + length;
		return offset;
	}

	private static void ensureDrawCapacity(int count) {
		if (count * DRAW_STRIDE <= draws.capacity()) {
			return;
		}
		ByteBuffer bigger = ByteBuffer.allocateDirect(Math.max(count * DRAW_STRIDE, draws.capacity() * 2)).order(ByteOrder.nativeOrder());
		draws.clear();
		bigger.put(draws);
		draws = bigger;
	}

	private static void fail(String what) {
		failedThisFrame = true;
		inSky = false;   // the rest of this frame's sky goes to OpenGL too
		if (!loggedFailure) {
			loggedFailure = true;
			MetalMC.LOGGER.warn("Metal can't draw this sky draw yet; OpenGL draws the sky this frame ({}). Logged once.", what);
		}
	}
}
