package dev.tz4i.metalmc.mixin.sodium;

import dev.tz4i.metalmc.render.MetalOverlay;
import dev.tz4i.metalmc.terrain.TerrainCamera;
import dev.tz4i.metalmc.world.WorldCapture;

import me.jellysquid.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import me.jellysquid.mods.sodium.client.render.chunk.RenderSectionManager;
import me.jellysquid.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import me.jellysquid.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Replaces Sodium's OpenGL terrain draws with Metal.
 * Sodium calls renderLayer(SOLID) and then renderLayer(CUTOUT) back to back; Metal draws both passes at
 * SOLID, and CUTOUT is skipped if Metal drew. renderLayer(TRANSLUCENT) comes later in the frame, after
 * entities; Metal draws it there (against OpenGL's depth) if it drew the opaque terrain this frame.
 * If Metal is off or fails, nothing is cancelled and Sodium draws as usual.
 */
@Mixin(value = RenderSectionManager.class, remap = false)
public abstract class RenderSectionManagerMixin {
	@Unique
	private boolean metalmc$metalDrewOpaque;

	@Inject(
			method = "renderLayer(Lme/jellysquid/mods/sodium/client/render/chunk/ChunkRenderMatrices;Lme/jellysquid/mods/sodium/client/render/chunk/terrain/TerrainRenderPass;DDD)V",
			at = @At("HEAD"),
			cancellable = true)
	private void metalmc$renderLayer(ChunkRenderMatrices matrices, TerrainRenderPass pass, double x, double y, double z, CallbackInfo ci) {
		if (pass == DefaultTerrainRenderPasses.SOLID) {
			// The sky is always drawn before the solid terrain; end its capture phase here too, in case a
			// mod cancelled renderSky before our RETURN hook could run (Sodium does so underwater).
			WorldCapture.endSky();
			TerrainCamera.capture(matrices.projection(), matrices.modelView(), x, y, z);
			metalmc$metalDrewOpaque = MetalOverlay.drawOpaqueTerrain(((RenderSectionManager) (Object) this).getRenderLists());
			if (metalmc$metalDrewOpaque) {
				ci.cancel();
			}
		} else if (pass == DefaultTerrainRenderPasses.CUTOUT) {
			if (metalmc$metalDrewOpaque) {
				ci.cancel();
			}
			metalmc$metalDrewOpaque = false;
		} else if (pass == DefaultTerrainRenderPasses.TRANSLUCENT) {
			MetalOverlay.flushOpaque("translucent terrain");
			TerrainCamera.capture(matrices.projection(), matrices.modelView(), x, y, z);
			if (MetalOverlay.drawTranslucentTerrain()) {
				ci.cancel();
			}
		}
	}
}
