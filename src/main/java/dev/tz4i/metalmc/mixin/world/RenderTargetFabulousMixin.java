package dev.tz4i.metalmc.mixin.world;

import com.mojang.blaze3d.pipeline.RenderTarget;

import dev.tz4i.metalmc.world.FabulousLayers;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Fabulous layer targets aren't cleared / given the main depth by OpenGL while Metal draws them (milestone 8.7). */
@Mixin(RenderTarget.class)
public abstract class RenderTargetFabulousMixin {
	@Inject(method = "clear", at = @At("HEAD"), cancellable = true)
	private void metalmc$skipClear(boolean onOsx, CallbackInfo ci) {
		if (FabulousLayers.skipClear((RenderTarget) (Object) this)) {
			ci.cancel();
		}
	}

	@Inject(method = "copyDepthFrom", at = @At("HEAD"), cancellable = true)
	private void metalmc$skipDepthCopy(RenderTarget from, CallbackInfo ci) {
		if (FabulousLayers.skipDepthCopy((RenderTarget) (Object) this, from)) {
			ci.cancel();
		}
	}
}
