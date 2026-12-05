package dev.tz4i.metalmc.mixin.world;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.VertexBuffer;

import com.mojang.blaze3d.systems.RenderSystem;

import dev.tz4i.metalmc.render.MetalOverlay;
import dev.tz4i.metalmc.world.StaticBufferMirror;
import dev.tz4i.metalmc.world.OutlineDraws;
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
		if (usage == VertexBuffer.Usage.STATIC || StaticBufferMirror.mirrorsDynamicUploads()) {
			StaticBufferMirror.onUpload((VertexBuffer) (Object) this, rendered);
		}
	}

	@Inject(method = "close", at = @At("HEAD"))
	private void metalmc$release(CallbackInfo ci) {
		StaticBufferMirror.release((VertexBuffer) (Object) this);
	}

	/**
	 * Every OpenGL draw ends here. While Metal's opaque pass is waiting, a draw reaching OpenGL was not
	 * captured: draw Metal's pass first, so this draw lands on top of it with the right depth.
	 * (Everything the flush changes in OpenGL is put back, so the state set up for this draw stays.)
	 */
	@Inject(method = "draw", at = @At("HEAD"))
	private void metalmc$flushBeforeGl(CallbackInfo ci) {
		// Glowing outlines go to their own target and never touch the main framebuffer: no flush needed.
		if (MetalOverlay.isOpaquePending() && !OutlineDraws.isOutlineDraw()) {
			ShaderInstance shader = RenderSystem.getShader();
			MetalOverlay.flushOpaque(shader != null ? shader.getName() : "draw without shader");
		}
	}

	@Inject(method = "drawWithShader", at = @At("HEAD"), cancellable = true)
	private void metalmc$capture(Matrix4f modelView, Matrix4f projection, ShaderInstance shader, CallbackInfo ci) {
		if (WorldCapture.captureBuffer((VertexBuffer) (Object) this, modelView, projection, shader)) {
			ci.cancel();
		}
	}
}
