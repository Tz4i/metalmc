package dev.tz4i.metalmc.mixin.world;

import dev.tz4i.metalmc.world.TextureMirror;

import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.DynamicTexture;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Dynamic textures (maps, the overlay texture) change their pixels in place: drop the Metal copy. */
@Mixin(DynamicTexture.class)
public abstract class DynamicTextureMixin {
	@Inject(method = "upload", at = @At("HEAD"))
	private void metalmc$changed(CallbackInfo ci) {
		TextureMirror.invalidate(((AbstractTexture) (Object) this).getId());
	}
}
