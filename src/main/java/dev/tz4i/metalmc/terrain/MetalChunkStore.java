package dev.tz4i.metalmc.terrain;

import java.nio.ByteBuffer;

import dev.tz4i.metalmc.MetalMC;
import dev.tz4i.metalmc.MetalNative;
import dev.tz4i.metalmc.render.MetalOverlay;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

/**
 * Metal-side copies of Sodium's chunk meshes: one MTLBuffer per (section, render pass).
 *
 * Kept independent of Sodium types so the Sodium-facing code stays in {@link SodiumMeshBridge}.
 * Render thread only.
 */
public final class MetalChunkStore {
	/** Render passes, in Sodium's order: solid, cutout, translucent. */
	public static final int PASS_COUNT = 3;
	public static final String[] PASS_NAMES = { "solid", "cutout", "translucent" };
	/** Sodium's ModelQuadFacing.COUNT: up, down, east, west, south, north, unassigned. */
	public static final int FACING_COUNT = 7;
	/** Bytes per vertex in Sodium 0.5.13's compact chunk vertex format. */
	public static final int VERTEX_STRIDE = 20;

	/**
	 * @param buffer retained MTLBuffer pointer
	 * @param bytes  size of the vertex data
	 * @param ranges per facing: {@code [2*f] = first vertex, [2*f+1] = vertex count} (count 0 = none)
	 */
	public record SectionMesh(long buffer, int bytes, int[] ranges) {
	}

	@SuppressWarnings("unchecked")
	private static final Long2ObjectOpenHashMap<SectionMesh>[] MESHES = new Long2ObjectOpenHashMap[PASS_COUNT];

	static {
		for (int i = 0; i < PASS_COUNT; i++) {
			MESHES[i] = new Long2ObjectOpenHashMap<>();
		}
	}

	private static long totalBytes;
	private static boolean failed;

	private MetalChunkStore() {
	}

	public static boolean isEnabled() {
		return !failed && MetalMC.isMetalActive();
	}

	/** Replaces the mesh for (section, pass) with a Metal copy of {@code vertexData}. */
	static void put(long sectionKey, int pass, ByteBuffer vertexData, int length, int[] ranges) {
		remove(sectionKey, pass);
		long buffer = MetalNative.nativeBufferCreate(MetalMC.device(), vertexData, length);
		MESHES[pass].put(sectionKey, new SectionMesh(buffer, length, ranges));
		totalBytes += length;
	}

	static void remove(long sectionKey, int pass) {
		SectionMesh old = MESHES[pass].remove(sectionKey);
		if (old != null) {
			MetalNative.nativeRelease(old.buffer());
			totalBytes -= old.bytes();
		}
	}

	static void removeSection(long sectionKey) {
		for (int pass = 0; pass < PASS_COUNT; pass++) {
			remove(sectionKey, pass);
		}
	}

	/** Frees everything (world unload, renderer reload, render distance change). */
	public static void clear() {
		for (Long2ObjectOpenHashMap<SectionMesh> map : MESHES) {
			for (SectionMesh mesh : map.values()) {
				MetalNative.nativeRelease(mesh.buffer());
			}
			map.clear();
		}
		totalBytes = 0;
	}

	/** Called when something went wrong: free everything and stop copying meshes for this session. */
	static void fail(String what, Throwable t) {
		MetalMC.LOGGER.error("Metal chunk store failed while {}; no more meshes will be copied to Metal this session", what, t);
		failed = true;
		try {
			clear();
		} catch (Throwable inner) {
			MetalMC.LOGGER.error("Also failed to free Metal chunk buffers", inner);
		}
	}

	public static Long2ObjectMap<SectionMesh> meshes(int pass) {
		return MESHES[pass];
	}

	/** One line for the F3 screen. */
	public static String debugLine() {
		if (failed) {
			return "MetalMC terrain: FAILED (see log)";
		}
		if (!MetalMC.isMetalActive()) {
			return "MetalMC terrain: off";
		}
		return String.format("MetalMC [%s]: %d MiB, %d meshes (S %d / C %d / T %d), drawn %s",
				MetalOverlay.mode().label(),
				totalBytes / (1024 * 1024),
				MESHES[0].size() + MESHES[1].size() + MESHES[2].size(),
				MESHES[0].size(), MESHES[1].size(), MESHES[2].size(),
				MetalOverlay.hasFailed() ? "FAILED" : String.valueOf(MetalOverlay.lastDrawCount()));
	}
}
