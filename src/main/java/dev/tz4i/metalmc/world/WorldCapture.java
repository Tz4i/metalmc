package dev.tz4i.metalmc.world;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;

import dev.tz4i.metalmc.MetalMC;
import dev.tz4i.metalmc.mixin.LightTextureAccessor;
import dev.tz4i.metalmc.mixin.world.RenderSystemAccessor;
import dev.tz4i.metalmc.mixin.world.ShaderInstanceAccessor;
import dev.tz4i.metalmc.render.MetalOverlay;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.client.renderer.texture.TextureAtlas;

import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryStack;

/**
 * Milestone 8: captures Minecraft world draws that Metal can reproduce, instead of letting OpenGL draw them.
 * Two phases per frame:
 * <ul>
 * <li>sky: inside LevelRenderer.renderSky; drawn by Metal before the terrain. All or nothing: one draw Metal
 *     can't do and OpenGL draws the sky that frame.</li>
 * <li>world: from Sodium's solid terrain pass until Metal's opaque pass is flushed ({@link #isPending}).
 *     Metal's opaque pass waits so that later world draws (entities, ...) can join it; they are drawn after
 *     the terrain. The first draw that is not captured flushes the pass (MetalOverlay.flushOpaque) before
 *     OpenGL draws it, so draw order and depth stay correct: Metal draws a prefix of the frame.</li>
 * </ul>
 * Each captured draw becomes a 384-byte record
 * (MMCWorldDraw in world.h) with its vertex data, matrices, shader color, fog, texture and OpenGL blend /
 * depth / cull state; the records are replayed by Metal at the start of the opaque terrain pass.
 *
 * All or nothing per frame: if any sky draw can't be captured, OpenGL draws it and Metal does not take over
 * the background that frame. Render thread only.
 */
public final class WorldCapture {
	/** Bytes per record; must match sizeof(MMCWorldDraw). */
	public static final int DRAW_STRIDE = 384;

	/** Minecraft's projection produces OpenGL clip depth (-1..1); Metal clips to 0..1 (z' = 0.5z + 0.5w). */
	private static final Matrix4f GL_TO_METAL_DEPTH = new Matrix4f(
			1, 0, 0, 0,
			0, 1, 0, 0,
			0, 0, 0.5f, 0,
			0, 0, 0.5f, 1);

	private static final int FLAG_BLEND = 1, FLAG_DEPTH_TEST = 2, FLAG_DEPTH_WRITE = 4, FLAG_CULL = 8, FLAG_LINEAR = 16, FLAG_REPEAT = 32,
			FLAG_POLYGON_OFFSET = 64, FLAG_FRAME_LIGHTMAP = 128, FLAG_BLOCK_ATLAS = 256;

	private static ByteBuffer draws = ByteBuffer.allocateDirect(DRAW_STRIDE * 32).order(ByteOrder.nativeOrder());
	private static ByteBuffer staging = ByteBuffer.allocateDirect(64 * 1024).order(ByteOrder.nativeOrder());
	private static int drawCount;
	private static int stagingLength;

	private static boolean inSky;
	/** True while Metal's opaque pass is prepared but not yet drawn: world draws are captured into it. */
	private static boolean pending;
	/** Records captured before the terrain (the sky); the rest are drawn after it. */
	private static int beforeTerrain;
	/** Records captured before the translucent terrain, if Metal draws it in the same pass; else -1. */
	private static int beforeTranslucent = -1;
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

	/** Metal prepared its opaque pass and waits: capture world draws from now on. */
	public static void beginWorld() {
		inSky = false;
		pending = true;
		beforeTerrain = drawCount;
	}

	/** Metal's opaque pass is about to be drawn: stop capturing (OpenGL draws the rest of this frame). */
	public static void endWorld() {
		pending = false;
	}

	public static boolean isPending() {
		return pending;
	}

	/** The translucent terrain joins the pending pass here: records captured so far are drawn before it. */
	public static void markTranslucent() {
		beforeTranslucent = drawCount;
	}

	/** Number of records (from the start) that Metal draws before the translucent terrain (all if none merged). */
	public static int beforeTranslucent() {
		return beforeTranslucent < 0 ? drawCount : Math.min(beforeTranslucent, drawCount);
	}

	/** Number of records (from the start) that Metal draws before the terrain. */
	public static int beforeTerrain() {
		return pending || drawCount > 0 ? Math.min(beforeTerrain, drawCount) : 0;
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
		beforeTerrain = 0;
		beforeTranslucent = -1;
		pending = false;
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
		if (!(inSky || pending) || !RenderSystem.isOnRenderThread()) {
			return false;
		}
		int layer = boundLayer();
		if (layer < 0) {
			return false;
		}
		BufferBuilder.DrawState state = rendered.drawState();
		ShaderInstance shader = RenderSystem.getShader();
		int format = WorldFormats.format(state.format());
		int mode = WorldFormats.mode(state.mode());
		int program = WorldFormats.program(shader);
		if (format < 0 || mode < 0 || program < 0 || WorldFormats.formatOf(program) != format || state.indexOnly()
				|| state.vertexCount() == 0) {
			return notCaptured("immediate draw: shader " + (shader != null ? shader.getName() : "none")
					+ ", format " + state.format() + ", mode " + state.mode());
		}
		int recordIndex = drawCount;
		if (!record(shader, program, format, mode, state.vertexCount(), 0L, RenderSystem.getModelViewMatrix(),
				RenderSystem.getProjectionMatrix(), layer)) {
			return false;
		}
		int base = recordIndex * DRAW_STRIDE;
		draws.putInt(base + 24, appendStaging(rendered.vertexBuffer()));
		if (!state.sequentialIndex()) {
			// Sorted (translucent) quads come with their own triangle indices.
			draws.putInt(base + 344, appendStaging(rendered.indexBuffer()));
			draws.putInt(base + 348, state.indexCount());
			draws.putInt(base + 352, state.indexType() == VertexFormat.IndexType.SHORT ? 1 : 2);
		}
		return true;
	}

	/**
	 * VertexBuffer.drawWithShader: a cached buffer. Captured if it is a mirrored static buffer.
	 * @return true if captured (the caller must cancel the OpenGL draw)
	 */
	public static boolean captureBuffer(VertexBuffer buffer, Matrix4f modelView, Matrix4f projection, ShaderInstance shader) {
		if (!(inSky || pending) || !RenderSystem.isOnRenderThread()) {
			return false;
		}
		int layer = boundLayer();
		if (layer < 0) {
			return false;
		}
		StaticBufferMirror.Mirror mirror = StaticBufferMirror.get(buffer);
		int program = WorldFormats.program(shader);
		if (mirror == null || program < 0 || WorldFormats.formatOf(program) != mirror.format()) {
			return notCaptured("buffer draw: shader " + (shader != null ? shader.getName() : "none") + ", mirrored " + (mirror != null));
		}
		return record(shader, program, mirror.format(), mirror.mode(), mirror.vertexCount(), mirror.buffer(), modelView, projection,
				layer);
	}

	/** A draw Metal can't take: in the sky phase OpenGL takes the whole sky; in the world phase it flushes. */
	private static boolean notCaptured(String what) {
		if (!pending) {
			fail(what);
		}
		return false;   // world phase: reaching VertexBuffer.draw flushes Metal's pass first
	}

	private static boolean record(ShaderInstance shader, int program, int format, int mode, int vertexCount, long staticBuffer,
			Matrix4f modelView, Matrix4f projection, int layer) {
		long texture = 0, texture1 = 0, texture2 = 0;
		int flags = 0;
		if (WorldFormats.usesTexture0(program)) {
			int id = RenderSystem.getShaderTexture(0);
			if (id == blockAtlasId()) {
				flags |= FLAG_BLOCK_ATLAS;
			} else {
				TextureMirror.Mirror mirror = TextureMirror.get(id);
				if (mirror == null) {
					return notCaptured("texture " + id + " could not be mirrored");
				}
				texture = mirror.texture();
				flags |= mirror.linear() ? FLAG_LINEAR : 0;
				flags |= mirror.repeat() ? FLAG_REPEAT : 0;
			}
		}
		if (WorldFormats.usesTexture1(program)) {
			TextureMirror.Mirror mirror = TextureMirror.get(RenderSystem.getShaderTexture(1));
			if (mirror == null) {
				return notCaptured("texture 1 could not be mirrored");
			}
			texture1 = mirror.texture();
		}
		if (WorldFormats.usesLightmap(program)) {
			int id = RenderSystem.getShaderTexture(2);
			if (id == lightmapId()) {
				flags |= FLAG_FRAME_LIGHTMAP;
			} else {
				TextureMirror.Mirror mirror = TextureMirror.get(id);
				if (mirror == null) {
					return notCaptured("lightmap texture " + id + " could not be mirrored");
				}
				texture2 = mirror.texture();
			}
		}

		// Minecraft applies the shader's own blend mode (from its JSON) right before drawing; do it now so the
		// OpenGL state read below is the one the draw would really get. Same effect as if OpenGL drew it.
		((ShaderInstanceAccessor) shader).metalmc$getBlend().apply();

		// The OpenGL state Minecraft set up for this draw.
		boolean blend = GL11.glIsEnabled(GL11.GL_BLEND);
		boolean depthTest = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
		boolean depthWrite = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
		boolean cull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
		boolean polygonOffset = GL11.glIsEnabled(GL11.GL_POLYGON_OFFSET_FILL);
		flags |= (blend ? FLAG_BLEND : 0) | (depthTest ? FLAG_DEPTH_TEST : 0) | (depthWrite ? FLAG_DEPTH_WRITE : 0) | (cull ? FLAG_CULL : 0)
				| (polygonOffset ? FLAG_POLYGON_OFFSET : 0);
		int colorMask;
		try (MemoryStack stack = MemoryStack.stackPush()) {
			ByteBuffer mask = stack.malloc(4);
			GL11.glGetBooleanv(GL11.GL_COLOR_WRITEMASK, mask);
			colorMask = (mask.get(0) != 0 ? 1 : 0) | (mask.get(1) != 0 ? 2 : 0) | (mask.get(2) != 0 ? 4 : 0) | (mask.get(3) != 0 ? 8 : 0);
		}

		ensureDrawCapacity(drawCount + 1);
		int base = drawCount * DRAW_STRIDE;
		ByteBuffer b = draws;
		for (int i = 0; i < DRAW_STRIDE; i += 8) {
			b.putLong(base + i, 0L);
		}
		b.putInt(base, program);
		b.putInt(base + 4, format);
		b.putInt(base + 8, mode);
		b.putInt(base + 12, vertexCount);
		b.putLong(base + 16, staticBuffer);
		b.putInt(base + 28, flags);
		b.putInt(base + 32, GL11.glGetInteger(GL14.GL_BLEND_SRC_RGB));
		b.putInt(base + 36, GL11.glGetInteger(GL14.GL_BLEND_DST_RGB));
		b.putInt(base + 40, GL11.glGetInteger(GL14.GL_BLEND_SRC_ALPHA));
		b.putInt(base + 44, GL11.glGetInteger(GL14.GL_BLEND_DST_ALPHA));
		b.putInt(base + 48, GL11.glGetInteger(GL11.GL_DEPTH_FUNC));
		b.putInt(base + 52, colorMask);
		b.putLong(base + 56, texture);
		modelView.get(base + 64, b);   // JOML stores column-major, same as Metal's float4x4
		PROJECTION.set(GL_TO_METAL_DEPTH).mul(projection).get(base + 128, b);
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
		b.putFloat(base + 236, RenderSystem.getShaderGameTime());
		Vector3f[] lights = RenderSystemAccessor.metalmc$getShaderLightDirections();
		putVector(b, base + 240, lights[0]);
		putVector(b, base + 256, lights[1]);
		Matrix3f r = RenderSystem.getInverseViewRotationMatrix();
		putColumn(b, base + 272, r.m00, r.m01, r.m02);
		putColumn(b, base + 288, r.m10, r.m11, r.m12);
		putColumn(b, base + 304, r.m20, r.m21, r.m22);
		b.putLong(base + 320, texture1);
		b.putLong(base + 328, texture2);
		if (polygonOffset) {
			b.putFloat(base + 336, GL11.glGetFloat(GL11.GL_POLYGON_OFFSET_FACTOR));
			b.putFloat(base + 340, GL11.glGetFloat(GL11.GL_POLYGON_OFFSET_UNITS));
		}
		b.putFloat(base + 356, RenderSystem.getShaderLineWidth());
		b.putInt(base + 360, layer);
		FabulousLayers.countDraw(layer);
		drawCount++;
		return true;
	}

	private static void putVector(ByteBuffer b, int offset, Vector3f v) {
		if (v != null) {
			putColumn(b, offset, v.x, v.y, v.z);
		}
	}

	private static void putColumn(ByteBuffer b, int offset, float x, float y, float z) {
		b.putFloat(offset, x);
		b.putFloat(offset + 4, y);
		b.putFloat(offset + 8, z);
		b.putFloat(offset + 12, 0f);
	}

	private static int blockAtlasId() {
		return Minecraft.getInstance().getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS).getId();
	}

	private static int lightmapId() {
		return ((LightTextureAccessor) Minecraft.getInstance().gameRenderer.lightTexture()).metalmc$getLightTexture().getId();
	}

	/**
	 * The layer the draw goes to: the main framebuffer, or in a Fabulous frame Metal takes, one of the layer
	 * framebuffers (FabulousLayers). Draws into other targets (entity outlines) stay in OpenGL: -1.
	 */
	private static int boundLayer() {
		return FabulousLayers.layerOfFramebuffer(GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING));
	}

	private static int appendStaging(ByteBuffer vertices) {
		int length = vertices.remaining();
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
