package dev.tz4i.metalmc.mixin;

import dev.tz4i.metalmc.render.TerrainTextures;

import net.minecraft.client.renderer.texture.SpriteLoader;
import net.minecraft.client.renderer.texture.TextureAtlas;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Keeps the Metal block atlas in sync: a full re-copy whenever Minecraft re-uploads the atlas (resource
 * reloads), and marks the per-tick animation pass of the block atlas so animated frames are mirrored.
 */
@Mixin(TextureAtlas.class)
public abstract class TextureAtlasMixin {
	@Inject(method = "cycleAnimationFrames", at = @At("HEAD"))
	private void metalmc$beginAnimation(CallbackInfo ci) {
		TerrainTextures.setCapturingAnimation(TextureAtlas.LOCATION_BLOCKS.equals(((TextureAtlas) (Object) this).location()));
	}

	@Inject(method = "cycleAnimationFrames", at = @At("RETURN"))
	private void metalmc$endAnimation(CallbackInfo ci) {
		TerrainTextures.setCapturingAnimation(false);
	}

	@Inject(method = "upload", at = @At("RETURN"))
	private void metalmc$onUpload(SpriteLoader.Preparations preparations, CallbackInfo ci) {
		if (TextureAtlas.LOCATION_BLOCKS.equals(((TextureAtlas) (Object) this).location())) {
			TerrainTextures.markAtlasDirty();
		}
	}
}
