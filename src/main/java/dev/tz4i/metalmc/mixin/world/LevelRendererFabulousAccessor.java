package dev.tz4i.metalmc.mixin.world;

import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.PostChain;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Minecraft's Fabulous layer merge ("transparency" post effect) and outline effect, to recognize them. */
@Mixin(LevelRenderer.class)
public interface LevelRendererFabulousAccessor {
	@Accessor("transparencyChain")
	PostChain metalmc$getTransparencyChain();

	/** The glowing-outline post effect (blurs the outline target; never reads the main framebuffer). */
	@Accessor("entityEffect")
	PostChain metalmc$getEntityEffect();
}
