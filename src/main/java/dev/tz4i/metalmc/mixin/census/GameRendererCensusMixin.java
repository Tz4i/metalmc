package dev.tz4i.metalmc.mixin.census;

import com.mojang.blaze3d.vertex.PoseStack;

import dev.tz4i.metalmc.census.DrawCensus;

import net.minecraft.client.Camera;
import net.minecraft.client.renderer.GameRenderer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Draw census: the first-person hand / held item is its own phase. */
@Mixin(GameRenderer.class)
public abstract class GameRendererCensusMixin {
	@Inject(method = "renderItemInHand", at = @At("HEAD"))
	private void metalmc$censusHandBegin(PoseStack poseStack, Camera camera, float partialTick, CallbackInfo ci) {
		DrawCensus.setPhase(DrawCensus.Phase.HAND);
	}

	@Inject(method = "renderItemInHand", at = @At("RETURN"))
	private void metalmc$censusHandEnd(PoseStack poseStack, Camera camera, float partialTick, CallbackInfo ci) {
		DrawCensus.setPhase(DrawCensus.Phase.GUI_OTHER);
	}
}
