package dev.tz4i.metalmc.mixin.world;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.platform.TextureUtil;

import dev.tz4i.metalmc.world.TextureMirror;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Drops Metal copies of GL textures when Minecraft (re)allocates or releases the texture id. */
@Mixin(TextureUtil.class)
public abstract class TextureLifecycleMixin {
	// Every prepareImage overload ends in this one.
	@Inject(method = "prepareImage(Lcom/mojang/blaze3d/platform/NativeImage$InternalGlFormat;IIII)V", at = @At("HEAD"))
	private static void metalmc$prepare(NativeImage.InternalGlFormat format, int id, int levels, int width, int height, CallbackInfo ci) {
		TextureMirror.invalidate(id);
	}

	@Inject(method = "releaseTextureId", at = @At("HEAD"))
	private static void metalmc$release(int id, CallbackInfo ci) {
		TextureMirror.invalidate(id);
	}
}
