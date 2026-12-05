package dev.tz4i.metalmc.mixin.world;

import com.mojang.blaze3d.systems.RenderSystem;

import dev.tz4i.metalmc.render.StatsHud;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Times the buffer swap (glfwSwapBuffers + event polling) for the stats HUD. A long swap means the CPU is
 * waiting for the GPU (the frame is GPU-bound); a short one means the CPU is the limit.
 */
@Mixin(value = RenderSystem.class, remap = false)
public abstract class RenderSystemSwapMixin {
	@Inject(method = "flipFrame", at = @At("HEAD"))
	private static void metalmc$swapBegin(long window, CallbackInfo ci) {
		StatsHud.swapBegin();
	}

	@Inject(method = "flipFrame", at = @At("RETURN"))
	private static void metalmc$swapEnd(long window, CallbackInfo ci) {
		StatsHud.swapEnd();
	}
}
