package dev.tz4i.metalmc.mixin.sodium;

import dev.tz4i.metalmc.world.StaticBufferMirror;

import me.jellysquid.mods.sodium.client.render.immediate.CloudRenderer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Sodium draws the clouds itself, from a DYNAMIC vertex buffer that it only rebuilds when the cloud cells
 * around the camera change. Uploads made while it renders are mirrored to Metal like static buffers, so the
 * cloud draws can be captured.
 */
@Mixin(value = CloudRenderer.class, remap = false)
public abstract class CloudRendererMixin {
	@Inject(method = "render", at = @At("HEAD"))
	private void metalmc$begin(CallbackInfo ci) {
		StaticBufferMirror.setMirrorDynamicUploads(true);
	}

	@Inject(method = "render", at = @At("RETURN"))
	private void metalmc$end(CallbackInfo ci) {
		StaticBufferMirror.setMirrorDynamicUploads(false);
	}
}
