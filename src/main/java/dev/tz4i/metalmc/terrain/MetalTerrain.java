package dev.tz4i.metalmc.terrain;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Iterator;

import com.mojang.blaze3d.systems.RenderSystem;

import dev.tz4i.metalmc.render.TerrainTextures;

import me.jellysquid.mods.sodium.client.gl.device.RenderDevice;
import me.jellysquid.mods.sodium.client.render.chunk.LocalSectionIndex;
import me.jellysquid.mods.sodium.client.render.chunk.lists.ChunkRenderList;
import me.jellysquid.mods.sodium.client.render.chunk.lists.SortedRenderLists;
import me.jellysquid.mods.sodium.client.render.chunk.region.RenderRegion;
import me.jellysquid.mods.sodium.client.util.iterator.ByteIterator;

import net.minecraft.core.SectionPos;

import org.joml.Matrix4f;

/**
 * Builds the per-frame inputs for the native terrain draw from {@link MetalChunkStore} and
 * {@link TerrainCamera}. Render thread only.
 */
public final class MetalTerrain {
	/** Bytes per draw entry; must match MMCDraw in frame.m: buffer, offset xyz, quad count, first vertex, pass. */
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

	/** Opaque passes, drawn together: solid and cutout. Translucent (2) is drawn later in the frame. */
	private static final int[] PASSES = { 0, 1 };
	private static final int TRANSLUCENT_PASS = 2;

	private static final Matrix4f VIEW_PROJECTION = new Matrix4f();
	/** FrameUniforms in terrain.metal (28 floats; see the offsets listed there). */
	private static final float[] UNIFORMS = new float[28];
	private static ByteBuffer drawList = ByteBuffer.allocateDirect(DRAW_STRIDE * 4096).order(ByteOrder.nativeOrder());
	private static int drawCount;
	private static int sectionCount;
	// Per-frame scratch arrays for the visible sections (reused, grown on demand).
	private static long[] visibleKeys = new long[1024];
	private static int[] visibleFacingMasks = new int[1024];
	private static float[] visibleOffsets = new float[1024 * 3];
	private static int visibleCount;
	/** Blocks of slack for faces of block models that stick out of their block. */
	private static final float FACING_MARGIN = 2.0f;

	private MetalTerrain() {
	}

	/**
	 * Fills the uniforms and draw list for this frame from Sodium's visible sections.
	 * Call after the block atlas is synced.
	 */
	public static void prepare(SortedRenderLists visible) {
		computeUniforms();
		double cx = TerrainCamera.x();
		double cy = TerrainCamera.y();
		double cz = TerrainCamera.z();

		drawCount = 0;
		sectionCount = 0;
		drawList.clear();

		// 1) Collect Sodium's visible sections for this frame (after its frustum and occlusion culling),
		//    near to far, with their camera-relative offset and visible face directions.
		visibleCount = 0;
		Iterator<ChunkRenderList> lists = visible.iterator(false);
		while (lists.hasNext()) {
			ChunkRenderList list = lists.next();
			ByteIterator sections = list.sectionsWithGeometryIterator(false);
			if (sections == null) {
				continue;
			}
			RenderRegion region = list.getRegion();
			while (sections.hasNext()) {
				int local = sections.nextByteAsInt();
				int sx = region.getChunkX() + LocalSectionIndex.unpackX(local);
				int sy = region.getChunkY() + LocalSectionIndex.unpackY(local);
				int sz = region.getChunkZ() + LocalSectionIndex.unpackZ(local);
				ensureVisibleCapacity(visibleCount + 1);
				visibleKeys[visibleCount] = SectionPos.asLong(sx, sy, sz);
				// Subtract in double precision so far-from-origin worlds stay exact.
				float ox = (float) (sx * 16.0 - cx);
				float oy = (float) (sy * 16.0 - cy);
				float oz = (float) (sz * 16.0 - cz);
				visibleOffsets[visibleCount * 3] = ox;
				visibleOffsets[visibleCount * 3 + 1] = oy;
				visibleOffsets[visibleCount * 3 + 2] = oz;
				visibleFacingMasks[visibleCount] = visibleFacings(ox, oy, oz);
				visibleCount++;
			}
		}

		// 2) Emit all solid draws, then all cutout draws: the native side switches pipelines once,
		//    and the solid pipeline (no discard) keeps the GPU's hidden surface removal working.
		for (int pass : PASSES) {
			for (int i = 0; i < visibleCount; i++) {
				MetalChunkStore.SectionMesh mesh = MetalChunkStore.meshes(pass).get(visibleKeys[i]);
				if (mesh != null) {
					addDraws(mesh, pass, visibleFacingMasks[i],
							visibleOffsets[i * 3], visibleOffsets[i * 3 + 1], visibleOffsets[i * 3 + 2]);
				}
			}
		}
		sectionCount = visibleCount;
	}

	/**
	 * Fills the uniforms and draw list for the translucent pass of the same frame: the sections collected
	 * by {@link #prepare} in reverse order (far to near, as Sodium draws translucent terrain), pass 2 only.
	 */
	public static void prepareTranslucent() {
		computeUniforms();
		drawCount = 0;
		drawList.clear();
		for (int i = visibleCount - 1; i >= 0; i--) {
			MetalChunkStore.SectionMesh mesh = MetalChunkStore.meshes(TRANSLUCENT_PASS).get(visibleKeys[i]);
			if (mesh != null) {
				addDraws(mesh, TRANSLUCENT_PASS, visibleFacingMasks[i],
						visibleOffsets[i * 3], visibleOffsets[i * 3 + 1], visibleOffsets[i * 3 + 2]);
			}
		}
	}

	/** View-projection, texcoord shrink and fog for this frame (FrameUniforms in terrain.metal). */
	private static void computeUniforms() {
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
		// Terrain fog exactly as Minecraft set it up for this frame (same source Sodium uses).
		UNIFORMS[18] = RenderSystem.getShaderFogStart();
		UNIFORMS[19] = RenderSystem.getShaderFogEnd();
		float[] fogColor = RenderSystem.getShaderFogColor();
		System.arraycopy(fogColor, 0, UNIFORMS, 20, 4);
		UNIFORMS[24] = Float.intBitsToFloat(RenderSystem.getShaderFogShape().getIndex());  // uint in the shader
		UNIFORMS[25] = 0;
		UNIFORMS[26] = 0;
		UNIFORMS[27] = 0;
	}

	private static void ensureVisibleCapacity(int count) {
		if (count <= visibleKeys.length) {
			return;
		}
		int capacity = Math.max(count, visibleKeys.length * 2);
		visibleKeys = Arrays.copyOf(visibleKeys, capacity);
		visibleFacingMasks = Arrays.copyOf(visibleFacingMasks, capacity);
		visibleOffsets = Arrays.copyOf(visibleOffsets, capacity * 3);
	}

	/**
	 * Which face directions of a section can face the camera, as a bit mask over Sodium's ModelQuadFacing
	 * order (POS_X, POS_Y, POS_Z, NEG_X, NEG_Y, NEG_Z, UNASSIGNED). {@code o} is section origin minus camera.
	 * A face pointing +X can only be seen from its +X side, so +X faces are skipped when the camera is
	 * entirely on the -X side of the section, and so on. A margin keeps block models that stick out of
	 * their block (up to one block) safe. Unassigned faces are always drawn.
	 */
	private static int visibleFacings(float ox, float oy, float oz) {
		int mask = 1 << 6;
		if (ox < FACING_MARGIN) mask |= 1;                // camera x > section min x - margin
		if (oy < FACING_MARGIN) mask |= 1 << 1;
		if (oz < FACING_MARGIN) mask |= 1 << 2;
		if (ox + 16 > -FACING_MARGIN) mask |= 1 << 3;     // camera x < section max x + margin
		if (oy + 16 > -FACING_MARGIN) mask |= 1 << 4;
		if (oz + 16 > -FACING_MARGIN) mask |= 1 << 5;
		return mask;
	}

	/** Adds one draw per run of consecutive visible facings that are stored next to each other. */
	private static void addDraws(MetalChunkStore.SectionMesh mesh, int pass, int facings, float ox, float oy, float oz) {
		int[] ranges = mesh.ranges();
		int runStart = -1;
		int runEnd = -1;
		for (int f = 0; f < MetalChunkStore.FACING_COUNT; f++) {
			int start = ranges[f * 2];
			int count = ranges[f * 2 + 1];
			if (count == 0 || (facings & (1 << f)) == 0) {
				continue;
			}
			if (runStart >= 0 && start == runEnd) {
				runEnd += count;
				continue;
			}
			if (runStart >= 0) {
				putDraw(mesh.buffer(), pass, runStart, runEnd - runStart, ox, oy, oz);
			}
			runStart = start;
			runEnd = start + count;
		}
		if (runStart >= 0) {
			putDraw(mesh.buffer(), pass, runStart, runEnd - runStart, ox, oy, oz);
		}
	}

	private static void putDraw(long buffer, int pass, int firstVertex, int vertexCount, float ox, float oy, float oz) {
		ensureCapacity(drawCount + 1);
		int base = drawCount * DRAW_STRIDE;
		drawList.putLong(base, buffer);
		drawList.putFloat(base + 8, ox);
		drawList.putFloat(base + 12, oy);
		drawList.putFloat(base + 16, oz);
		drawList.putInt(base + 20, vertexCount / 4);
		drawList.putInt(base + 24, firstVertex);
		drawList.putInt(base + 28, pass);
		drawCount++;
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

	/** Visible sections (from Sodium's render lists) in the last prepared frame. */
	public static int sectionCount() {
		return sectionCount;
	}
}
