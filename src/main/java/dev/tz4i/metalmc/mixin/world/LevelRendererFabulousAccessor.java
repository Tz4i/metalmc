package dev.tz4i.metalmc.mixin.world;

import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.PostChain;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Minecraft's Fabulous layer merge ("transparency" post effect), to recognize it (milestone 8.7). */
@Mixin(LevelRenderer.class)
public interface LevelRendererFabulousAccessor {
	@Accessor("transparencyChain")
	PostChain metalmc$getTransparencyChain();
}
