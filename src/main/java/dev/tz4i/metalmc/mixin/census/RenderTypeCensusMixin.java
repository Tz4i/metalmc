package dev.tz4i.metalmc.mixin.census;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.VertexSorting;

import dev.tz4i.metalmc.census.DrawCensus;

import net.minecraft.client.renderer.RenderType;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Draw census: tags draws issued while a RenderType batch is drawn with that render type's name. */
@Mixin(RenderType.class)
public abstract class RenderTypeCensusMixin {
	@Inject(method = "end", at = @At("HEAD"))
	private void metalmc$censusBegin(BufferBuilder builder, VertexSorting sorting, CallbackInfo ci) {
		if (DrawCensus.isRecording()) {
			DrawCensus.setRenderType(((RenderStateShardAccessor) (Object) this).metalmc$getName());
		}
	}

	@Inject(method = "end", at = @At("RETURN"))
	private void metalmc$censusEnd(BufferBuilder builder, VertexSorting sorting, CallbackInfo ci) {
		DrawCensus.setRenderType(null);
	}
}
