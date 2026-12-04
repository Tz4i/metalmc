package dev.tz4i.metalmc.mixin.world;

import net.minecraft.client.renderer.LevelRenderer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * Rebuilds the sky's static vertex buffers. They are first built when the level renderer is created, before
 * MetalMC has a Metal device, so they get rebuilt once later to be mirrored into Metal on upload.
 * (The stars use a fixed random seed, so the rebuilt sky is identical.)
 */
@Mixin(LevelRenderer.class)
public interface LevelRendererSkyInvoker {
	@Invoker("createStars")
	void metalmc$createStars();

	@Invoker("createLightSky")
	void metalmc$createLightSky();

	@Invoker("createDarkSky")
	void metalmc$createDarkSky();
}
