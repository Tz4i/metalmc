package dev.tz4i.metalmc.mixin.census;

import net.minecraft.client.renderer.RenderStateShard;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Name of a render state shard / render type (e.g. "entity_cutout"), for the draw census. */
@Mixin(RenderStateShard.class)
public interface RenderStateShardAccessor {
	@Accessor("name")
	String metalmc$getName();
}
