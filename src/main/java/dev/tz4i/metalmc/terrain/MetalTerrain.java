package dev.tz4i.metalmc.terrain;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import dev.tz4i.metalmc.render.TerrainTextures;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;

import me.jellysquid.mods.sodium.client.gl.device.RenderDevice;

import net.minecraft.core.SectionPos;

import org.joml.Matrix4f;

/**
 * Builds the per-frame inputs for the native terrain draw from {@link MetalChunkStore} and
 * {@link TerrainCamera}. Render thread only.
 */
public final class MetalTerrain {
	/** Bytes per draw entry; must match MMCDraw in frame.m. */
	public static final int DRAW_STRIDE = 32;

	/**
	 * Minecraft's projection produces OpenGL clip depth (-1..1); Metal clips to 0..1.
	 * z' = 0.5 * z + 0.5 * w. (JOML constructor takes columns.)
	 */
	private static final Matrix4f GL_TO_METAL_DEPTH = new Matrix4f(
			1, 0, 0, 0,
			0, 1, 0, 0,
			0, 0, 0.5f, 0,
			0, 0, 0.5f, 1);

	/** Passes drawn so far: solid and cutout. Translucent comes later. */
	private static final int[] PASSES = { 0, 1 };

	private static final Matrix4f VIEW_PROJECTION = new Matrix4f();
	/** FrameUniforms in terrain.metal: 16 floats view-projection, texCoordShrink x/y, 2 padding. */
	private static final float[] UNIFORMS = new float[20];
	private static ByteBuffer drawList = ByteBuffer.allocateDirect(DRAW_STRIDE * 4096).order(ByteOrder.nativeOrder());
	private static int drawCount;

	private MetalTerrain() {
	}

	/** Fills the uniforms and draw list for this frame. Call after the block atlas is synced. */
	public static void prepare() {
		VIEW_PROJECTION.set(GL_TO_METAL_DEPTH)
				.mul(TerrainCamera.projection())
				.mul(TerrainCamera.modelView())
				.get(UNIFORMS, 0);
		// Same inward texcoord bias Sodium uses (one quantization step minus a sub-texel), so
		// Metal samples exactly the texels the OpenGL terrain does without bleeding into neighbours.
		double subTexel = 1 << RenderDevice.INSTANCE.getSubTexelPrecisionBits();
		double quantStep = 1.0 / 32768.0;
		UNIFORMS[16] = (float) (quantStep - (1.0 / TerrainTextures.atlasWidth()) / subTexel);
		UNIFORMS[17] = (float) (quantStep - (1.0 / TerrainTextures.atlasHeight()) / subTexel);
		UNIFORMS[18] = 0;
		UNIFORMS[19] = 0;

		double cx = TerrainCamera.x();
		double cy = TerrainCamera.y();
		double cz = TerrainCamera.z();

		drawCount = 0;
		drawList.clear();
		for (int pass : PASSES) {
			for (Long2ObjectMap.Entry<MetalChunkStore.SectionMesh> entry : MetalChunkStore.meshes(pass).long2ObjectEntrySet()) {
				long key = entry.getLongKey();
				MetalChunkStore.SectionMesh mesh = entry.getValue();
				int quads = mesh.bytes() / (MetalChunkStore.VERTEX_STRIDE * 4);
				if (quads == 0) {
					continue;
				}
				ensureCapacity(drawCount + 1);
				int base = drawCount * DRAW_STRIDE;
				drawList.putLong(base, mesh.buffer());
				// Subtract in double precision so far-from-origin worlds stay exact.
				drawList.putFloat(base + 8, (float) (SectionPos.x(key) * 16.0 - cx));
				drawList.putFloat(base + 12, (float) (SectionPos.y(key) * 16.0 - cy));
				drawList.putFloat(base + 16, (float) (SectionPos.z(key) * 16.0 - cz));
				drawList.putInt(base + 20, quads);
				drawList.putLong(base + 24, 0L);
				drawCount++;
			}
		}
	}

	private static void ensureCapacity(int draws) {
		if (draws * DRAW_STRIDE <= drawList.capacity()) {
			return;
		}
		ByteBuffer bigger = ByteBuffer.allocateDirect(Math.max(draws * DRAW_STRIDE, drawList.capacity() * 2)).order(ByteOrder.nativeOrder());
		drawList.clear();
		bigger.put(drawList);
		drawList = bigger;
	}

	public static float[] uniforms() {
		return UNIFORMS;
	}

	public static ByteBuffer drawList() {
		return drawList;
	}

	public static int drawCount() {
		return drawCount;
	}
}
