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
import org.joml.Vector4f;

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
	/**
	 * Translucent draws appended to the opaque pass ({@link #appendTranslucent}): same meshes as pass 2, but the
	 * native side uses a pipeline that does not test against OpenGL's depth (nothing was drawn by OpenGL).
	 */
	private static final int MERGED_TRANSLUCENT_PASS = 3;

	private static final Matrix4f VIEW_PROJECTION = new Matrix4f();
	/** FrameUniforms in terrain.metal (28 floats; see the offsets listed there). */
	private static final float[] UNIFORMS = new float[28];
	private static ByteBuffer drawList = ByteBuffer.allocateDirect(DRAW_STRIDE * 4096).order(ByteOrder.nativeOrder());
	private static int drawCount;
	/** Draws in the list before the appended translucent ones (= drawCount if none were appended). */
	private static int opaqueDrawCount;
	private static int sectionCount;
	private static long quadCount;

	/**
	 * Performance diagnostics (key L): NORMAL; NO_FACE_CULLING draws every face direction (about half the
	 * draws, more triangles); NO_DRAWS keeps only the per-frame clears and copies (fixed overhead).
	 */
	public enum DebugMode {
		NORMAL("normal"), NO_FACE_CULLING("no face culling"), NO_DRAWS("no draws"),
		/** Metal draws as usual but OpenGL never reads its image (measures the Metal -> OpenGL hand-off). */
		NO_COMPOSITE("no composite (world missing)");

		final String label;

		DebugMode(String label) {
			this.label = label;
		}

		public String label() {
			return label;
		}
	}

	private static DebugMode debugMode = DebugMode.NORMAL;

	public static DebugMode debugMode() {
		return debugMode;
	}

	public static DebugMode cycleDebugMode() {
		debugMode = DebugMode.values()[(debugMode.ordinal() + 1) % DebugMode.values().length];
		return debugMode;
	}

	/** Quads (2 triangles each) in the last prepared draw list. */
	public static long quadCount() {
		return quadCount;
	}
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
		quadCount = 0;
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
		if (debugMode == DebugMode.NO_DRAWS) {
			drawCount = 0;
			quadCount = 0;
		}
		opaqueDrawCount = drawCount;
	}

	/**
	 * Appends this frame's translucent draws (far to near) to the opaque draw list prepared by {@link #prepare},
	 * so Metal draws them in the same pass (milestone 8.2c). Returns the number of quads appended.
	 */
	public static long appendTranslucent() {
		long quadsBefore = quadCount;
		if (debugMode != DebugMode.NO_DRAWS) {
			for (int i = visibleCount - 1; i >= 0; i--) {
				MetalChunkStore.SectionMesh mesh = MetalChunkStore.meshes(TRANSLUCENT_PASS).get(visibleKeys[i]);
				if (mesh != null) {
					addDraws(mesh, MERGED_TRANSLUCENT_PASS, visibleFacingMasks[i],
							visibleOffsets[i * 3], visibleOffsets[i * 3 + 1], visibleOffsets[i * 3 + 2]);
				}
			}
		}
		return quadCount - quadsBefore;
	}

	/** Removes the draws added by {@link #appendTranslucent} again (after an error while appending). */
	public static void dropAppended() {
		drawCount = opaqueDrawCount;
	}

	/** Draws before the appended translucent ones; equals {@link #drawCount} if none were appended. */
	public static int opaqueDrawCount() {
		return opaqueDrawCount;
	}

	/**
	 * Fills the uniforms and draw list for the translucent pass of the same frame: the sections collected
	 * by {@link #prepare} in reverse order (far to near, as Sodium draws translucent terrain), pass 2 only.
	 */
	public static void prepareTranslucent(int screenWidth, int screenHeight) {
		computeUniforms();
		drawCount = 0;
		opaqueDrawCount = 0;
		quadCount = 0;
		drawList.clear();
		rectMinX = Float.POSITIVE_INFINITY;
		rectMinY = Float.POSITIVE_INFINITY;
		rectMaxX = Float.NEGATIVE_INFINITY;
		rectMaxY = Float.NEGATIVE_INFINITY;
		for (int i = visibleCount - 1; i >= 0; i--) {
			MetalChunkStore.SectionMesh mesh = MetalChunkStore.meshes(TRANSLUCENT_PASS).get(visibleKeys[i]);
			if (mesh != null) {
				int before = drawCount;
				addDraws(mesh, TRANSLUCENT_PASS, visibleFacingMasks[i],
						visibleOffsets[i * 3], visibleOffsets[i * 3 + 1], visibleOffsets[i * 3 + 2]);
				if (drawCount > before) {
					includeSectionInRect(visibleOffsets[i * 3], visibleOffsets[i * 3 + 1], visibleOffsets[i * 3 + 2],
							screenWidth, screenHeight);
				}
			}
		}
		finishRect(screenWidth, screenHeight);
		if (debugMode == DebugMode.NO_DRAWS) {
			drawCount = 0;
			quadCount = 0;
		}
	}

	// Screen rectangle covered by this frame's translucent draws, in Metal pixels (origin top-left).
	private static float rectMinX, rectMinY, rectMaxX, rectMaxY;
	private static int rectX, rectY, rectW, rectH;
	/** Blocks of slack around a section's 16^3 box: block models can stick out of their block. */
	private static final float RECT_MARGIN = 1.0f;
	private static final Vector4f CORNER = new Vector4f();

	/** Clip-space w below which a point counts as behind the camera (Minecraft's near plane is 0.05). */
	private static final float NEAR_W = 0.05f;
	private static final float[] CLIP = new float[8 * 4];
	/** The 12 edges of a box, as pairs of corner indices (corner bit 0 = x, 1 = y, 2 = z). */
	private static final int[] BOX_EDGES = {
			0, 1, 2, 3, 4, 5, 6, 7,   // along x
			0, 2, 1, 3, 4, 6, 5, 7,   // along y
			0, 4, 1, 5, 2, 6, 3, 7,   // along z
	};

	/**
	 * Grows the rectangle by the screen area of a section's (padded) bounding box. Parts of the box behind
	 * the camera are clipped away at the near plane (cutting the box's edges there), so a water section
	 * just behind you no longer forces the whole screen; a box around the camera still covers everything.
	 */
	private static void includeSectionInRect(float ox, float oy, float oz, int screenWidth, int screenHeight) {
		int inFront = 0;
		for (int c = 0; c < 8; c++) {
			float x = ox + ((c & 1) != 0 ? 16 + RECT_MARGIN : -RECT_MARGIN);
			float y = oy + ((c & 2) != 0 ? 16 + RECT_MARGIN : -RECT_MARGIN);
			float z = oz + ((c & 4) != 0 ? 16 + RECT_MARGIN : -RECT_MARGIN);
			VIEW_PROJECTION.transform(CORNER.set(x, y, z, 1.0f));
			CLIP[c * 4] = CORNER.x;
			CLIP[c * 4 + 1] = CORNER.y;
			CLIP[c * 4 + 2] = CORNER.z;
			CLIP[c * 4 + 3] = CORNER.w;
			if (CORNER.w > NEAR_W) {
				inFront++;
				includeClipPoint(CORNER.x, CORNER.w, CORNER.y, screenWidth, screenHeight);
			}
		}
		if (inFront == 8 || inFront == 0) {
			return;  // fully in front (done), or fully behind the camera (contributes nothing)
		}
		// The box crosses the near plane: add where its edges cross it.
		for (int e = 0; e < BOX_EDGES.length; e += 2) {
			int a = BOX_EDGES[e] * 4;
			int b = BOX_EDGES[e + 1] * 4;
			float wa = CLIP[a + 3];
			float wb = CLIP[b + 3];
			if ((wa > NEAR_W) == (wb > NEAR_W)) {
				continue;
			}
			float t = (NEAR_W - wa) / (wb - wa);
			float x = CLIP[a] + (CLIP[b] - CLIP[a]) * t;
			float y = CLIP[a + 1] + (CLIP[b + 1] - CLIP[a + 1]) * t;
			includeClipPoint(x, NEAR_W, y, screenWidth, screenHeight);
		}
	}

	/** Adds a clip-space point (w > 0) to the rectangle, clamped to the screen. */
	private static void includeClipPoint(float x, float w, float y, int screenWidth, int screenHeight) {
		float px = Math.max(0, Math.min(screenWidth, (x / w * 0.5f + 0.5f) * screenWidth));
		float py = Math.max(0, Math.min(screenHeight, (0.5f - y / w * 0.5f) * screenHeight));  // Metal rows go down
		rectMinX = Math.min(rectMinX, px);
		rectMinY = Math.min(rectMinY, py);
		rectMaxX = Math.max(rectMaxX, px);
		rectMaxY = Math.max(rectMaxY, py);
	}

	private static void finishRect(int screenWidth, int screenHeight) {
		int x0 = Math.max(0, (int) Math.floor(rectMinX) - 2);
		int y0 = Math.max(0, (int) Math.floor(rectMinY) - 2);
		int x1 = Math.min(screenWidth, (int) Math.ceil(rectMaxX) + 2);
		int y1 = Math.min(screenHeight, (int) Math.ceil(rectMaxY) + 2);
		if (drawCount == 0 || x1 <= x0 || y1 <= y0) {
			rectX = rectY = rectW = rectH = 0;
		} else {
			rectX = x0;
			rectY = y0;
			rectW = x1 - x0;
			rectH = y1 - y0;
		}
	}

	/** The translucent rectangle as {x, y, width, height} in Metal pixels; width 0 = nothing to draw. */
	public static int rectX() {
		return rectX;
	}

	public static int rectY() {
		return rectY;
	}

	public static int rectWidth() {
		return rectW;
	}

	public static int rectHeight() {
		return rectH;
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
		if (debugMode == DebugMode.NO_FACE_CULLING) {
			return 0x7F;
		}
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
		quadCount += vertexCount / 4;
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
