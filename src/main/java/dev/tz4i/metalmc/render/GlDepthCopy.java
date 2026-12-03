package dev.tz4i.metalmc.render;

import com.mojang.blaze3d.platform.GlStateManager;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL31;

/**
 * Copies Minecraft's depth texture (terrain + entities) into a shared R32F IOSurface texture, for Metal's
 * translucent pass: a full-screen draw into a framebuffer whose color attachment is that texture, then
 * glFlush so the work is submitted before Metal reads the IOSurface.
 *
 * All GL state touched is set through GlStateManager (so Minecraft's caches stay right) or restored.
 */
final class GlDepthCopy {
	private final int program;
	private final int vao;
	private final int[] framebuffers = new int[2];

	GlDepthCopy(String vertexSource, String fragmentSource) {
		program = GlComposite.link(vertexSource, fragmentSource, "Depth copy");
		int previousProgram = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
		GL20.glUseProgram(program);
		GL20.glUniform1i(GL20.glGetUniformLocation(program, "SceneDepth"), 0);
		GL20.glUseProgram(previousProgram);
		vao = GL30.glGenVertexArrays();
		framebuffers[0] = GL30.glGenFramebuffers();
		framebuffers[1] = GL30.glGenFramebuffers();
	}

	/** Points target {@code index}'s framebuffer at the given R32F rectangle texture (after every resize). */
	void attach(int index, int rectangleTexture) {
		int previousDraw = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
		GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, framebuffers[index]);
		GL30.glFramebufferTexture2D(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL31.GL_TEXTURE_RECTANGLE, rectangleTexture, 0);
		int status = GL30.glCheckFramebufferStatus(GL30.GL_DRAW_FRAMEBUFFER);
		GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, previousDraw);
		if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
			throw new IllegalStateException("Depth copy framebuffer incomplete: 0x" + Integer.toHexString(status));
		}
	}

	/**
	 * Copies the scene depth into target {@code index}'s image, only inside {x, y, w, h} given in Metal pixel
	 * coordinates. The copy target is stored in Metal's row order (this pass does the flip), so the
	 * rectangle maps 1:1 onto the framebuffer rows: no flip for the scissor.
	 */
	void copy(int index, int sceneDepthTexture, int width, int height, int x, int y, int w, int h) {
		int prevDraw = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
		int prevRead = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
		int prevProgram = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
		int prevVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
		int prevActiveTexture = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
		int[] prevViewport = new int[4];
		GL11.glGetIntegerv(GL11.GL_VIEWPORT, prevViewport);
		boolean prevBlend = GL11.glIsEnabled(GL11.GL_BLEND);
		boolean prevDepthTest = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
		boolean prevCull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
		boolean prevDepthMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
		boolean prevScissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
		int[] prevScissorBox = new int[4];
		GL11.glGetIntegerv(GL11.GL_SCISSOR_BOX, prevScissorBox);

		GlStateManager._activeTexture(GL13.GL_TEXTURE0);
		int prevTexture2d = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);

		GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, framebuffers[index]);
		GlStateManager._viewport(0, 0, width, height);
		GlStateManager._disableBlend();
		GlStateManager._disableDepthTest();
		GlStateManager._depthMask(false);
		GlStateManager._disableCull();
		GlStateManager._enableScissorTest();
		GlStateManager._scissorBox(x, y, w, h);
		GlStateManager._bindTexture(sceneDepthTexture);
		GlStateManager._glUseProgram(program);
		GlStateManager._glBindVertexArray(vao);
		GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);

		// Restore.
		GlStateManager._glBindVertexArray(prevVao);
		GlStateManager._glUseProgram(prevProgram);
		GlStateManager._bindTexture(prevTexture2d);
		GlStateManager._activeTexture(prevActiveTexture);
		GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDraw);
		GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevRead);
		GlStateManager._viewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3]);
		if (prevBlend) GlStateManager._enableBlend(); else GlStateManager._disableBlend();
		if (prevDepthTest) GlStateManager._enableDepthTest(); else GlStateManager._disableDepthTest();
		if (prevCull) GlStateManager._enableCull(); else GlStateManager._disableCull();
		GlStateManager._depthMask(prevDepthMask);
		GlStateManager._scissorBox(prevScissorBox[0], prevScissorBox[1], prevScissorBox[2], prevScissorBox[3]);
		if (!prevScissor) {
			GlStateManager._disableScissorTest();
		}

		// Submit the copy before Metal reads the IOSurface.
		GL11.glFlush();
	}
}
