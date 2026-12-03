package dev.tz4i.metalmc.mixin.sodium;

import java.util.Collection;

import dev.tz4i.metalmc.terrain.SodiumMeshBridge;

import me.jellysquid.mods.sodium.client.gl.device.CommandList;
import me.jellysquid.mods.sodium.client.render.chunk.compile.ChunkBuildOutput;
import me.jellysquid.mods.sodium.client.render.chunk.region.RenderRegion;
import me.jellysquid.mods.sodium.client.render.chunk.region.RenderRegionManager;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Copies chunk meshes to Metal when Sodium uploads them, and drops them all when Sodium resets. */
@Mixin(value = RenderRegionManager.class, remap = false)
public abstract class RenderRegionManagerMixin {
	// HEAD: the mesh NativeBuffers are still alive here (Sodium frees them after uploading).
	@Inject(
			method = "uploadMeshes(Lme/jellysquid/mods/sodium/client/gl/device/CommandList;Lme/jellysquid/mods/sodium/client/render/chunk/region/RenderRegion;Ljava/util/Collection;)V",
			at = @At("HEAD"))
	private void metalmc$copyMeshes(CommandList commandList, RenderRegion region, Collection<ChunkBuildOutput> results, CallbackInfo ci) {
		SodiumMeshBridge.onMeshesUploaded(results);
	}

	@Inject(method = "delete(Lme/jellysquid/mods/sodium/client/gl/device/CommandList;)V", at = @At("HEAD"))
	private void metalmc$deleteAll(CommandList commandList, CallbackInfo ci) {
		SodiumMeshBridge.onAllRemoved();
	}
}
