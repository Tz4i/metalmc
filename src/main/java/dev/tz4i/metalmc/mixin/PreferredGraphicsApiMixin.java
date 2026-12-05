package dev.tz4i.metalmc.mixin;

import com.mojang.renderpearl.api.device.GpuBackend;

import dev.tz4i.metalmc.MetalMC;
import dev.tz4i.metalmc.backend.MetalBackend;

import net.minecraft.client.PreferredGraphicsApi;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Puts the Metal backend first when the graphics API option is "Default". Choosing OpenGL or Vulkan in the video
 * settings skips Metal; so does Minecraft itself after a crashed startup (it switches the option to OpenGL).
 */
@Mixin(PreferredGraphicsApi.class)
public abstract class PreferredGraphicsApiMixin {
	@Inject(method = "getBackendsToTry", at = @At("RETURN"), cancellable = true)
	private void metalmc$preferMetal(CallbackInfoReturnable<GpuBackend[]> cir) {
		if ((Object) this != PreferredGraphicsApi.DEFAULT || !MetalMC.isMetalActive()) {
			return;
		}
		GpuBackend[] others = cir.getReturnValue();
		GpuBackend[] backends = new GpuBackend[others.length + 1];
		backends[0] = new MetalBackend();
		System.arraycopy(others, 0, backends, 1, others.length);
		cir.setReturnValue(backends);
	}
}
