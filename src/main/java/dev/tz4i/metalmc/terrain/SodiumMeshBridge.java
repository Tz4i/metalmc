package dev.tz4i.metalmc.terrain;

import java.util.Collection;

import dev.tz4i.metalmc.render.MetalOverlay;

import me.jellysquid.mods.sodium.client.gl.util.VertexRange;
import me.jellysquid.mods.sodium.client.render.chunk.RenderSection;
import me.jellysquid.mods.sodium.client.render.chunk.compile.ChunkBuildOutput;
import me.jellysquid.mods.sodium.client.render.chunk.data.BuiltSectionMeshParts;
import me.jellysquid.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import me.jellysquid.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;

import net.minecraft.core.SectionPos;

/**
 * Translates Sodium's chunk mesh events into {@link MetalChunkStore} calls.
 * Called from the mixins in dev.tz4i.metalmc.mixin.sodium on the render thread.
 * Exceptions never escape into Sodium: they turn the store off and get logged.
 */
public final class SodiumMeshBridge {
	private SodiumMeshBridge() {
	}

	/**
	 * Same semantics as Sodium's upload: for each pass, drop the old mesh, then store the new one if any.
	 *
	 * @return true if Sodium should skip its own OpenGL upload: Metal draws the terrain, so a second copy
	 *     of every mesh in OpenGL memory would be pure overhead (switching to OpenGL reloads all chunks).
	 */
	public static boolean onMeshesUploaded(Collection<ChunkBuildOutput> results) {
		if (!MetalChunkStore.isEnabled()) {
			return false;
		}
		try {
			TerrainRenderPass[] passes = DefaultTerrainRenderPasses.ALL;
			for (ChunkBuildOutput result : results) {
				long key = sectionKey(result.render);
				for (int pass = 0; pass < passes.length && pass < MetalChunkStore.PASS_COUNT; pass++) {
					BuiltSectionMeshParts mesh = result.getMesh(passes[pass]);
					if (mesh == null) {
						MetalChunkStore.remove(key, pass);
					} else {
						var data = mesh.getVertexData();
						MetalChunkStore.put(key, pass, data.getDirectBuffer(), data.getLength(), toRanges(mesh.getVertexRanges()));
					}
				}
			}
		} catch (Throwable t) {
			MetalChunkStore.fail("copying chunk meshes", t);
			MetalOverlay.requestOpenGlMeshes();
			return false;
		}
		return MetalChunkStore.isEnabled() && MetalOverlay.isDrawingTerrain();
	}

	public static void onSectionRemoved(RenderSection section) {
		if (!MetalChunkStore.isEnabled()) {
			return;
		}
		try {
			MetalChunkStore.removeSection(sectionKey(section));
		} catch (Throwable t) {
			MetalChunkStore.fail("removing a section", t);
		}
	}

	public static void onAllRemoved() {
		if (!MetalChunkStore.isEnabled()) {
			return;
		}
		try {
			MetalChunkStore.clear();
		} catch (Throwable t) {
			MetalChunkStore.fail("clearing all sections", t);
		}
	}

	private static long sectionKey(RenderSection section) {
		return SectionPos.asLong(section.getChunkX(), section.getChunkY(), section.getChunkZ());
	}

	private static int[] toRanges(VertexRange[] ranges) {
		int[] out = new int[MetalChunkStore.FACING_COUNT * 2];
		for (int f = 0; f < ranges.length && f < MetalChunkStore.FACING_COUNT; f++) {
			VertexRange range = ranges[f];
			if (range != null) {
				out[f * 2] = range.vertexStart();
				out[f * 2 + 1] = range.vertexCount();
			}
		}
		return out;
	}
}
