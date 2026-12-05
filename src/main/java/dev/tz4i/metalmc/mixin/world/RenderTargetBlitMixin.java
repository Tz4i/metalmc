package dev.tz4i.metalmc.mixin.world;

import com.mojang.blaze3d.pipeline.RenderTarget;

import dev.tz4i.metalmc.render.StatsHud;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Times Minecraft's end-of-frame copy of the main framebuffer to the window for the stats HUD (the two-argument
 * blitToScreen is only used for that; the outline overlay uses the three-argument one).
 */
@Mixin(RenderTarget.class)
public abstract class RenderTargetBlitMixin {
	@Inject(method = "blitToScreen(II)V", at = @At("HEAD"))
	private void metalmc$blitBegin(int width, int height, CallbackInfo ci) {
		StatsHud.blitBegin();
	}

	@Inject(method = "blitToScreen(II)V", at = @At("RETURN"))
	private void metalmc$blitEnd(int width, int height, CallbackInfo ci) {
		StatsHud.blitEnd();
	}
}
