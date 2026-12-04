package dev.tz4i.metalmc.mixin.census;

import com.mojang.blaze3d.vertex.PoseStack;

import dev.tz4i.metalmc.census.DrawCensus;

import net.minecraft.client.Camera;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LightTexture;

import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Draw census: draws inside LevelRenderer.renderLevel are the WORLD phase. */
@Mixin(LevelRenderer.class)
public abstract class LevelRendererCensusMixin {
	@Inject(method = "renderLevel", at = @At("HEAD"))
	private void metalmc$censusWorldBegin(PoseStack poseStack, float partialTick, long finishNanos, boolean renderBlockOutline,
			Camera camera, GameRenderer gameRenderer, LightTexture lightTexture, Matrix4f projection, CallbackInfo ci) {
		DrawCensus.setPhase(DrawCensus.Phase.WORLD);
	}

	@Inject(method = "renderLevel", at = @At("RETURN"))
	private void metalmc$censusWorldEnd(PoseStack poseStack, float partialTick, long finishNanos, boolean renderBlockOutline,
			Camera camera, GameRenderer gameRenderer, LightTexture lightTexture, Matrix4f projection, CallbackInfo ci) {
		DrawCensus.setPhase(DrawCensus.Phase.GUI_OTHER);
		DrawCensus.endFrame();
	}
}
