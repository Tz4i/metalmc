package dev.tz4i.metalmc.mixin;

import dev.tz4i.metalmc.render.TerrainTextures;

import net.minecraft.client.renderer.texture.SpriteLoader;
import net.minecraft.client.renderer.texture.TextureAtlas;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Re-copies the block atlas to Metal whenever Minecraft re-uploads it (resource reloads). */
@Mixin(TextureAtlas.class)
public abstract class TextureAtlasMixin {
	@Inject(method = "upload", at = @At("RETURN"))
	private void metalmc$onUpload(SpriteLoader.Preparations preparations, CallbackInfo ci) {
		if (TextureAtlas.LOCATION_BLOCKS.equals(((TextureAtlas) (Object) this).location())) {
			TerrainTextures.markAtlasDirty();
		}
	}
}
