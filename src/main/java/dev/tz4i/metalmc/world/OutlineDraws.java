package dev.tz4i.metalmc.world;

import com.mojang.blaze3d.pipeline.RenderTarget;

import dev.tz4i.metalmc.mixin.world.LevelRendererFabulousAccessor;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.PostChain;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL30;

/**
 * Glowing outlines: Minecraft draws glowing entities a second time, without depth test, into a separate outline
 * target, blurs it with the "entity_outline" post effect (which only uses its own targets) and blends it onto
 * the screen after the world. None of that reads or writes the main framebuffer, so these OpenGL draws don't
 * need Metal's pending pass drawn first: they run on the side and Metal keeps the whole world.
 * Render thread only.
 */
public final class OutlineDraws {
	private static boolean inEffect;

	private OutlineDraws() {
	}

	/** PostChain.process starts: is it the outline effect? */
	public static void beginEffect(PostChain chain) {
		inEffect = chain != null
				&& chain == ((LevelRendererFabulousAccessor) Minecraft.getInstance().levelRenderer).metalmc$getEntityEffect();
	}

	public static void endEffect() {
		inEffect = false;
	}

	/** The OpenGL draw about to happen only touches the outline targets. */
	public static boolean isOutlineDraw() {
		if (inEffect) {
			return true;
		}
		RenderTarget target = Minecraft.getInstance().levelRenderer.entityTarget();
		return target != null && GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING) == target.frameBufferId;
	}
}
