package dev.tz4i.metalmc.mixin.world;

import dev.tz4i.metalmc.render.GlGpuTimer;
import dev.tz4i.metalmc.render.MetalOverlay;
import dev.tz4i.metalmc.world.WorldCapture;

import net.minecraft.client.renderer.GameRenderer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * End of the level: right after LevelRenderer.renderLevel returned (other mods' hooks at its end included),
 * the pending Metal pass is drawn as the frame's final world pass, before Minecraft clears depth for the hand.
 */
@Mixin(GameRenderer.class)
public abstract class GameRendererWorldMixin {
	@Inject(method = "renderLevel",
			at = @At(value = "INVOKE",
					target = "Lnet/minecraft/client/renderer/LevelRenderer;renderLevel(Lcom/mojang/blaze3d/vertex/PoseStack;FJZLnet/minecraft/client/Camera;Lnet/minecraft/client/renderer/GameRenderer;Lnet/minecraft/client/renderer/LightTexture;Lorg/joml/Matrix4f;)V"))
	private void metalmc$levelStart(CallbackInfo ci) {
		GlGpuTimer.begin();
	}

	@Inject(method = "renderLevel",
			at = @At(value = "INVOKE",
					target = "Lnet/minecraft/client/renderer/LevelRenderer;renderLevel(Lcom/mojang/blaze3d/vertex/PoseStack;FJZLnet/minecraft/client/Camera;Lnet/minecraft/client/renderer/GameRenderer;Lnet/minecraft/client/renderer/LightTexture;Lorg/joml/Matrix4f;)V",
					shift = At.Shift.AFTER))
	private void metalmc$levelDone(CallbackInfo ci) {
		WorldCapture.endSky();
		MetalOverlay.flushFinal();
		// Normally Metal consumed the captures; this drops leftovers of a frame that never got that far.
		WorldCapture.reset();
		GlGpuTimer.end();
	}
}
