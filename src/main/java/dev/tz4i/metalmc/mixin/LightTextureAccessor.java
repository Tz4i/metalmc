package dev.tz4i.metalmc.mixin;

import com.mojang.blaze3d.platform.NativeImage;

import net.minecraft.client.renderer.LightTexture;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Read access to the CPU-side lightmap image, which Minecraft recomputes and uploads each frame. */
@Mixin(LightTexture.class)
public interface LightTextureAccessor {
	@Accessor("lightPixels")
	NativeImage metalmc$getLightPixels();

	@Accessor("lightTexture")
	net.minecraft.client.renderer.texture.DynamicTexture metalmc$getLightTexture();
}
