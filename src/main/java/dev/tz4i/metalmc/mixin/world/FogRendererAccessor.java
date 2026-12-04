package dev.tz4i.metalmc.mixin.world;

import net.minecraft.client.renderer.FogRenderer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Minecraft's frame clear color (the fog color), which Metal uses when it draws the whole background. */
@Mixin(FogRenderer.class)
public interface FogRendererAccessor {
	@Accessor("fogRed")
	static float metalmc$getFogRed() {
		throw new AssertionError();
	}

	@Accessor("fogGreen")
	static float metalmc$getFogGreen() {
		throw new AssertionError();
	}

	@Accessor("fogBlue")
	static float metalmc$getFogBlue() {
		throw new AssertionError();
	}
}
