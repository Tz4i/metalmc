package dev.tz4i.metalmc.mixin;

import com.mojang.blaze3d.platform.NativeImage;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Address of a NativeImage's pixel memory, so animated sprite frames can be copied to Metal without extra copies. */
@Mixin(NativeImage.class)
public interface NativeImageAccessor {
	@Accessor("pixels")
	long metalmc$getPixels();
}
