package dev.tz4i.metalmc.mixin.sodium;

import dev.tz4i.metalmc.terrain.SodiumMeshBridge;

import me.jellysquid.mods.sodium.client.render.chunk.RenderSection;
import me.jellysquid.mods.sodium.client.render.chunk.region.RenderRegion;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Drops a section's Metal meshes when Sodium unloads the section. */
@Mixin(value = RenderRegion.class, remap = false)
public abstract class RenderRegionMixin {
	@Inject(method = "removeSection(Lme/jellysquid/mods/sodium/client/render/chunk/RenderSection;)V", at = @At("HEAD"))
	private void metalmc$removeSection(RenderSection section, CallbackInfo ci) {
		SodiumMeshBridge.onSectionRemoved(section);
	}
}
