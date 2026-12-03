package dev.tz4i.metalmc.mixin;

import com.mojang.blaze3d.platform.NativeImage;

import dev.tz4i.metalmc.render.TerrainTextures;

import net.minecraft.client.renderer.texture.SpriteContents;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Every animated sprite frame (plain and interpolated) reaches the atlas through
 * {@code SpriteContents.upload(x, y, frameX, frameY, images)}: for each mip level i it copies a
 * (width >> i) x (height >> i) block from (frameX >> i, frameY >> i) in images[i] to (x >> i, y >> i).
 * The same block is queued for the Metal block atlas.
 */
@Mixin(SpriteContents.class)
public abstract class SpriteContentsMixin {
	@Shadow
	@Final
	int width;

	@Shadow
	@Final
	int height;

	@Shadow
	NativeImage[] byMipLevel;

	@Inject(method = "upload(IIII[Lcom/mojang/blaze3d/platform/NativeImage;)V", at = @At("HEAD"))
	private void metalmc$queueForMetal(int x, int y, int frameX, int frameY, NativeImage[] images, CallbackInfo ci) {
		if (TerrainTextures.isCapturingAnimation()) {
			TerrainTextures.queueSpriteFrame(this.width, this.height, x, y, frameX, frameY, images, this.byMipLevel.length);
		}
	}
}
