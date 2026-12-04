package dev.tz4i.metalmc.mixin.census;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;

import dev.tz4i.metalmc.census.DrawCensus;

import net.minecraft.client.renderer.ShaderInstance;

import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Draw census: every Minecraft draw call (immediate BufferUploader draws included) ends in VertexBuffer.draw().
 * Counting there (instead of at drawWithShader) means draws that MetalMC captured and cancelled for Metal are
 * not counted: the census shows only what OpenGL still draws. drawWithShader passes its shader explicitly,
 * so it is remembered for the draw() call that follows.
 */
@Mixin(VertexBuffer.class)
public abstract class VertexBufferCensusMixin {
	@Shadow
	private VertexFormat format;

	@Shadow
	private VertexFormat.Mode mode;

	@Shadow
	private int indexCount;

	@Shadow
	@Final
	private VertexBuffer.Usage usage;

	@Unique
	private static ShaderInstance metalmc$pendingShader;

	@Inject(method = "drawWithShader", at = @At("HEAD"))
	private void metalmc$censusShader(Matrix4f modelView, Matrix4f projection, ShaderInstance shader, CallbackInfo ci) {
		metalmc$pendingShader = shader;
	}

	@Inject(method = "draw", at = @At("HEAD"))
	private void metalmc$censusDraw(CallbackInfo ci) {
		ShaderInstance shader = metalmc$pendingShader != null ? metalmc$pendingShader : RenderSystem.getShader();
		metalmc$pendingShader = null;
		if (DrawCensus.isRecording()) {
			DrawCensus.record(format, mode, indexCount, usage.name(), shader);
		}
	}
}
