package dev.tz4i.metalmc.mixin.world;

import com.mojang.blaze3d.systems.RenderSystem;

import org.joml.Vector3f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The two entity lighting directions Minecraft passes to its shaders (Light0_Direction, Light1_Direction). */
@Mixin(value = RenderSystem.class, remap = false)
public interface RenderSystemAccessor {
	@Accessor("shaderLightDirections")
	static Vector3f[] metalmc$getShaderLightDirections() {
		throw new AssertionError();
	}
}
