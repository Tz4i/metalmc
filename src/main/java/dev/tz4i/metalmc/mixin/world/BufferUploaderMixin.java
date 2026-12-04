package dev.tz4i.metalmc.mixin.world;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;

import dev.tz4i.metalmc.world.WorldCapture;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Immediate draws (vertex data still on the CPU) that Metal can take over are captured instead of drawn. */
@Mixin(BufferUploader.class)
public abstract class BufferUploaderMixin {
	@Inject(method = "drawWithShader", at = @At("HEAD"), cancellable = true)
	private static void metalmc$capture(BufferBuilder.RenderedBuffer rendered, CallbackInfo ci) {
		if (WorldCapture.captureImmediate(rendered)) {
			// OpenGL's path would upload and then release the buffer; we skip it, so release here.
			rendered.release();
			ci.cancel();
		}
	}
}
