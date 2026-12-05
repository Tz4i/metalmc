package dev.tz4i.metalmc.mixin.world;

import dev.tz4i.metalmc.world.FabulousLayers;
import dev.tz4i.metalmc.world.OutlineDraws;

import net.minecraft.client.renderer.PostChain;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Minecraft's Fabulous layer merge is skipped when Metal merged the layers itself (milestone 8.7). */
@Mixin(PostChain.class)
public abstract class PostChainFabulousMixin {
	@Inject(method = "process", at = @At("HEAD"), cancellable = true)
	private void metalmc$skipMerge(float partialTick, CallbackInfo ci) {
		if (FabulousLayers.skipMerge((PostChain) (Object) this)) {
			ci.cancel();
			return;
		}
		OutlineDraws.beginEffect((PostChain) (Object) this);
	}

	@Inject(method = "process", at = @At("RETURN"))
	private void metalmc$endEffect(float partialTick, CallbackInfo ci) {
		OutlineDraws.endEffect();
	}
}
