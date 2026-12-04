package dev.tz4i.metalmc.mixin.world;

import com.mojang.blaze3d.vertex.PoseStack;

import dev.tz4i.metalmc.render.MetalOverlay;
import dev.tz4i.metalmc.world.WorldCapture;

import net.minecraft.client.Camera;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LightTexture;

import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Marks the sky part of the frame (captured for Metal) and cleans up captures at the end of each frame.
 * Note: other mods may cancel renderSky at HEAD (Sodium does when the camera is underwater), which skips the
 * RETURN hook; the sky phase is therefore also ended when Sodium starts the solid terrain and at frame end.
 */
@Mixin(LevelRenderer.class)
public abstract class LevelRendererWorldMixin {
	@Inject(method = "renderSky", at = @At("HEAD"))
	private void metalmc$skyBegin(PoseStack poseStack, Matrix4f projection, float partialTick, Camera camera,
			boolean thickFog, Runnable setupFog, CallbackInfo ci) {
		if (WorldCapture.needsSkyBuffers()) {
			LevelRendererSkyInvoker sky = (LevelRendererSkyInvoker) this;
			sky.metalmc$createStars();
			sky.metalmc$createLightSky();
			sky.metalmc$createDarkSky();
			WorldCapture.skyBuffersRebuilt();
		}
		WorldCapture.beginSky();
	}

	@Inject(method = "renderSky", at = @At("RETURN"))
	private void metalmc$skyEnd(PoseStack poseStack, Matrix4f projection, float partialTick, Camera camera,
			boolean thickFog, Runnable setupFog, CallbackInfo ci) {
		WorldCapture.endSky();
	}

	@Inject(method = "renderLevel", at = @At("RETURN"))
	private void metalmc$frameEnd(PoseStack poseStack, float partialTick, long finishNanos, boolean renderBlockOutline,
			Camera camera, GameRenderer gameRenderer, LightTexture lightTexture, Matrix4f projection, CallbackInfo ci) {
		// Normally Metal consumed the captures at the opaque pass; this drops leftovers of a frame that never got there.
		WorldCapture.endSky();
		MetalOverlay.flushOpaque("end of frame");
		WorldCapture.reset();
	}
}
