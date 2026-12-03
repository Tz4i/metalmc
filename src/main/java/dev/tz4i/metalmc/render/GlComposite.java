package dev.tz4i.metalmc.render;

import com.mojang.blaze3d.platform.GlStateManager;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL31;

/**
 * Draws the Metal image (a GL_TEXTURE_RECTANGLE backed by the shared IOSurface) over the
 * currently bound framebuffer with premultiplied-alpha blending.
 *
 * Minecraft and Sodium cache some GL state on the Java side. Everything this class changes is
 * either set through {@link GlStateManager} (so the cache stays right) or put back exactly as it
 * was found.
 */
final class GlComposite {
	private final int program;
	private final int vao;
	private final int opacityUniform;

	GlComposite(String vertexSource, String fragmentSource) {
		int vs = compile(GL20.GL_VERTEX_SHADER, vertexSource);
		int fs = compile(GL20.GL_FRAGMENT_SHADER, fragmentSource);
		program = GL20.glCreateProgram();
		GL20.glAttachShader(program, vs);
		GL20.glAttachShader(program, fs);
		GL20.glLinkProgram(program);
		GL20.glDeleteShader(vs);
		GL20.glDeleteShader(fs);
		if (GL20.glGetProgrami(program, GL20.GL_LINK_STATUS) == GL11.GL_FALSE) {
			String log = GL20.glGetProgramInfoLog(program);
			GL20.glDeleteProgram(program);
			throw new IllegalStateException("Composite shader link failed: " + log);
		}

		int previousProgram = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
		GL20.glUseProgram(program);
		GL20.glUniform1i(GL20.glGetUniformLocation(program, "MetalImage"), 0);
		GL20.glUseProgram(previousProgram);
		opacityUniform = GL20.glGetUniformLocation(program, "Opacity");

		// Core profile needs a VAO bound to draw, even with no vertex attributes.
		vao = GL30.glGenVertexArrays();
	}

	private static int compile(int type, String source) {
		int shader = GL20.glCreateShader(type);
		GL20.glShaderSource(shader, source);
		GL20.glCompileShader(shader);
		if (GL20.glGetShaderi(shader, GL20.GL_COMPILE_STATUS) == GL11.GL_FALSE) {
			String log = GL20.glGetShaderInfoLog(shader);
			GL20.glDeleteShader(shader);
			throw new IllegalStateException("Composite shader compile failed: " + log);
		}
		return shader;
	}

	/**
	 * Blends the rectangle texture over the current framebuffer, scaled by {@code opacity}
	 * (the image is premultiplied, so scaling all four channels fades it). Viewport must match the texture size.
	 */
	void draw(int rectangleTexture, float opacity) {
		// Save state that Minecraft does not track (or tracks by "last value set").
		int prevProgram = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
		int prevVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
		int prevActiveTexture = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
		boolean prevBlend = GL11.glIsEnabled(GL11.GL_BLEND);
		boolean prevDepthTest = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
		boolean prevCull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
		boolean prevDepthMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);

		GlStateManager._activeTexture(GL13.GL_TEXTURE0);
		int prevRect = GL11.glGetInteger(GL31.GL_TEXTURE_BINDING_RECTANGLE);

		GlStateManager._disableDepthTest();
		GlStateManager._depthMask(false);
		GlStateManager._disableCull();
		GlStateManager._enableBlend();
		// Premultiplied color; keep the framebuffer's alpha channel untouched.
		GlStateManager._blendFuncSeparate(GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA, GL11.GL_ZERO, GL11.GL_ONE);

		GL11.glBindTexture(GL31.GL_TEXTURE_RECTANGLE, rectangleTexture);
		GlStateManager._glUseProgram(program);
		GL20.glUniform1f(opacityUniform, opacity);
		GlStateManager._glBindVertexArray(vao);
		GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);

		// Restore.
		GlStateManager._glBindVertexArray(prevVao);
		GlStateManager._glUseProgram(prevProgram);
		GL11.glBindTexture(GL31.GL_TEXTURE_RECTANGLE, prevRect);
		GlStateManager._activeTexture(prevActiveTexture);
		if (prevBlend) GlStateManager._enableBlend(); else GlStateManager._disableBlend();
		if (prevDepthTest) GlStateManager._enableDepthTest(); else GlStateManager._disableDepthTest();
		if (prevCull) GlStateManager._enableCull(); else GlStateManager._disableCull();
		GlStateManager._depthMask(prevDepthMask);
	}
}
