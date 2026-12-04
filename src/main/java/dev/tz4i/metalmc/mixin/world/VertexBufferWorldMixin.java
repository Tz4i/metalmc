package dev.tz4i.metalmc.mixin.world;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.VertexBuffer;

import dev.tz4i.metalmc.world.StaticBufferMirror;
import dev.tz4i.metalmc.world.WorldCapture;

import net.minecraft.client.renderer.ShaderInstance;

import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Mirrors static vertex buffers into Metal, and captures draws of mirrored buffers that Metal takes over. */
@Mixin(VertexBuffer.class)
public abstract class VertexBufferWorldMixin {
	@Shadow
	@Final
	private VertexBuffer.Usage usage;

	@Inject(method = "upload", at = @At("HEAD"))
	private void metalmc$mirror(BufferBuilder.RenderedBuffer rendered, CallbackInfo ci) {
		if (usage == VertexBuffer.Usage.STATIC) {
			StaticBufferMirror.onUpload((VertexBuffer) (Object) this, rendered);
		}
	}

	@Inject(method = "close", at = @At("HEAD"))
	private void metalmc$release(CallbackInfo ci) {
		StaticBufferMirror.release((VertexBuffer) (Object) this);
	}

	@Inject(method = "drawWithShader", at = @At("HEAD"), cancellable = true)
	private void metalmc$capture(Matrix4f modelView, Matrix4f projection, ShaderInstance shader, CallbackInfo ci) {
		if (WorldCapture.captureBuffer((VertexBuffer) (Object) this, modelView, projection, shader)) {
			ci.cancel();
		}
	}
}
