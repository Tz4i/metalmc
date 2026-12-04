package dev.tz4i.metalmc.mixin.world;

import com.mojang.blaze3d.shaders.BlendMode;

import net.minecraft.client.renderer.ShaderInstance;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** A shader's own blend mode (from its JSON), which Minecraft applies right before drawing. */
@Mixin(ShaderInstance.class)
public interface ShaderInstanceAccessor {
	@Accessor("blend")
	BlendMode metalmc$getBlend();
}
