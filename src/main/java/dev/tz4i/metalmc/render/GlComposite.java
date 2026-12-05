package dev.tz4i.metalmc.render;

import com.mojang.blaze3d.platform.GlStateManager;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL31;

/**
 * Draws the Metal terrain image into the currently bound framebuffer with premultiplied-alpha blending,
 * and writes the Metal terrain depth into its depth buffer, so later OpenGL draws (entities, water,
 * particles) are hidden behind Metal terrain. Both inputs are GL_TEXTURE_RECTANGLEs backed by IOSurfaces.
 *
 * Minecraft and Sodium cache some GL state on the Java side. Everything this class changes is
 * either set through {@link GlStateManager} (so the cache stays right) or put back exactly as it
 * was found.
 */
final class GlComposite {
	private final int program;
	private final int vao;
	private final int opacityUniform;
	private final int useTileMaskUniform;
	private final int replaceUniform;
	private final int noDepthUniform;

	GlComposite(String vertexSource, String fragmentSource) {
		program = link(vertexSource, fragmentSource, "Composite");

		int previousProgram = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
		GL20.glUseProgram(program);
		GL20.glUniform1i(GL20.glGetUniformLocation(program, "MetalImage"), 0);
		GL20.glUniform1i(GL20.glGetUniformLocation(program, "MetalDepth"), 1);
		GL20.glUniform1i(GL20.glGetUniformLocation(program, "TileMask"), 2);
		GL20.glUseProgram(previousProgram);
		opacityUniform = GL20.glGetUniformLocation(program, "Opacity");
		useTileMaskUniform = GL20.glGetUniformLocation(program, "UseTileMask");
		replaceUniform = GL20.glGetUniformLocation(program, "Replace");
		noDepthUniform = GL20.glGetUniformLocation(program, "NoDepth");

		// Core profile needs a VAO bound to draw, even with no vertex attributes.
		vao = GL30.glGenVertexArrays();
	}

	/** Compiles and links a vertex + fragment shader pair; throws with the driver's log on failure. */
	static int link(String vertexSource, String fragmentSource, String name) {
		int vs = compile(GL20.GL_VERTEX_SHADER, vertexSource, name);
		int fs = compile(GL20.GL_FRAGMENT_SHADER, fragmentSource, name);
		int program = GL20.glCreateProgram();
		GL20.glAttachShader(program, vs);
		GL20.glAttachShader(program, fs);
		GL20.glLinkProgram(program);
		GL20.glDeleteShader(vs);
		GL20.glDeleteShader(fs);
		if (GL20.glGetProgrami(program, GL20.GL_LINK_STATUS) == GL11.GL_FALSE) {
			String log = GL20.glGetProgramInfoLog(program);
			GL20.glDeleteProgram(program);
			throw new IllegalStateException(name + " shader link failed: " + log);
		}
		return program;
	}

	private static int compile(int type, String source, String name) {
		int shader = GL20.glCreateShader(type);
		GL20.glShaderSource(shader, source);
		GL20.glCompileShader(shader);
		if (GL20.glGetShaderi(shader, GL20.GL_COMPILE_STATUS) == GL11.GL_FALSE) {
			String log = GL20.glGetShaderInfoLog(shader);
			GL20.glDeleteShader(shader);
			throw new IllegalStateException(name + " shader compile failed: " + log);
		}
		return shader;
	}

	/**
	 * Blends the color rectangle texture over the current framebuffer, scaled by {@code opacity}
	 * (the image is premultiplied, so scaling all four channels fades it), and writes the depth rectangle
	 * texture into the depth buffer wherever there is terrain. Viewport must match the texture size.
	 */
	void draw(int colorTexture, int depthTexture, float opacity) {
		draw(colorTexture, depthTexture, opacity, null, 0, false);
	}

	/**
	 * Like {@link #draw(int, int, float)}, limited to {@code scissor} = {x, y, width, height} in GL window
	 * coordinates (origin bottom-left), or the whole viewport if null. If {@code tileMaskTexture} is not 0,
	 * pixels in tiles not marked in that mask (one texel per 16x16 tile) are skipped. With {@code replace},
	 * every pixel's color is overwritten (Metal drew the whole background, sky included) instead of blended.
	 */
	void draw(int colorTexture, int depthTexture, float opacity, int[] scissor, int tileMaskTexture, boolean replace) {
		draw(colorTexture, depthTexture, opacity, scissor, tileMaskTexture, replace, true);
	}

	/**
	 * With {@code withDepth} false only the color is composited: the depth image is neither read nor written
	 * (OpenGL's depth buffer is left alone), and pixels Metal left fully transparent are skipped instead.
	 * For a final Metal pass, after which nothing needs the world's depth.
	 */
	void draw(int colorTexture, int depthTexture, float opacity, int[] scissor, int tileMaskTexture, boolean replace,
			boolean withDepth) {
		draw(colorTexture, depthTexture, opacity, scissor, tileMaskTexture, replace, withDepth, false);
	}

	/**
	 * With {@code blendAlpha} the framebuffer's alpha is blended too (premultiplied "over") instead of kept:
	 * for Fabulous graphics' translucent layer, which starts transparent and must end up with the layer's alpha.
	 */
	void draw(int colorTexture, int depthTexture, float opacity, int[] scissor, int tileMaskTexture, boolean replace,
			boolean withDepth, boolean blendAlpha) {
		// Save state that Minecraft does not track (or tracks by "last value set").
		int prevProgram = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
		int prevVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
		int prevActiveTexture = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
		boolean prevBlend = GL11.glIsEnabled(GL11.GL_BLEND);
		boolean prevDepthTest = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
		boolean prevCull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
		boolean prevDepthMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
		int prevDepthFunc = GL11.glGetInteger(GL11.GL_DEPTH_FUNC);
		// The composite may run in the middle of Minecraft's draw setup (a flush before an OpenGL draw).
		int prevSrcRgb = GL11.glGetInteger(GL14.GL_BLEND_SRC_RGB);
		int prevDstRgb = GL11.glGetInteger(GL14.GL_BLEND_DST_RGB);
		int prevSrcAlpha = GL11.glGetInteger(GL14.GL_BLEND_SRC_ALPHA);
		int prevDstAlpha = GL11.glGetInteger(GL14.GL_BLEND_DST_ALPHA);
		int prevBuffer = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
		// E.g. clouds: their depth-only first pass turns color writes off before drawing (and a flush lands there).
		GL11.glGetBooleanv(GL11.GL_COLOR_WRITEMASK, COLOR_MASK);
		int prevBlendEquation = GL11.glGetInteger(GL20.GL_BLEND_EQUATION_RGB);

		GlStateManager._activeTexture(GL13.GL_TEXTURE2);
		int prevRect2 = GL11.glGetInteger(GL31.GL_TEXTURE_BINDING_RECTANGLE);
		GL11.glBindTexture(GL31.GL_TEXTURE_RECTANGLE, tileMaskTexture);
		GlStateManager._activeTexture(GL13.GL_TEXTURE1);
		int prevRect1 = GL11.glGetInteger(GL31.GL_TEXTURE_BINDING_RECTANGLE);
		GL11.glBindTexture(GL31.GL_TEXTURE_RECTANGLE, depthTexture);
		GlStateManager._activeTexture(GL13.GL_TEXTURE0);
		int prevRect0 = GL11.glGetInteger(GL31.GL_TEXTURE_BINDING_RECTANGLE);

		if (withDepth) {
			// Depth writes need the depth test enabled; ALWAYS so Metal's depth replaces what is there.
			GlStateManager._enableDepthTest();
			GlStateManager._depthFunc(GL11.GL_ALWAYS);
			GlStateManager._depthMask(true);
		} else {
			GlStateManager._disableDepthTest();
			GlStateManager._depthMask(false);
		}
		GlStateManager._disableCull();
		GlStateManager._enableBlend();
		GlStateManager._colorMask(true, true, true, true);
		GlStateManager._blendEquation(GL14.GL_FUNC_ADD);
		// Premultiplied color (or plain overwrite in replace mode); keep the framebuffer's alpha channel untouched.
		GlStateManager._blendFuncSeparate(GL11.GL_ONE, replace ? GL11.GL_ZERO : GL11.GL_ONE_MINUS_SRC_ALPHA,
				blendAlpha ? GL11.GL_ONE : GL11.GL_ZERO, blendAlpha ? GL11.GL_ONE_MINUS_SRC_ALPHA : GL11.GL_ONE);

		boolean prevScissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
		int[] prevScissorBox = new int[4];
		if (scissor != null) {
			GL11.glGetIntegerv(GL11.GL_SCISSOR_BOX, prevScissorBox);
			GlStateManager._enableScissorTest();
			GlStateManager._scissorBox(scissor[0], scissor[1], scissor[2], scissor[3]);
		}

		GL11.glBindTexture(GL31.GL_TEXTURE_RECTANGLE, colorTexture);
		GlStateManager._glUseProgram(program);
		GL20.glUniform1f(opacityUniform, opacity);
		GL20.glUniform1i(useTileMaskUniform, tileMaskTexture != 0 ? 1 : 0);
		GL20.glUniform1i(replaceUniform, replace ? 1 : 0);
		GL20.glUniform1i(noDepthUniform, withDepth ? 0 : 1);
		GlStateManager._glBindVertexArray(vao);
		GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);

		// Restore.
		if (scissor != null) {
			GlStateManager._scissorBox(prevScissorBox[0], prevScissorBox[1], prevScissorBox[2], prevScissorBox[3]);
			if (!prevScissor) {
				GlStateManager._disableScissorTest();
			}
		}
		GlStateManager._glBindVertexArray(prevVao);
		GlStateManager._glUseProgram(prevProgram);
		GL11.glBindTexture(GL31.GL_TEXTURE_RECTANGLE, prevRect0);
		GlStateManager._activeTexture(GL13.GL_TEXTURE1);
		GL11.glBindTexture(GL31.GL_TEXTURE_RECTANGLE, prevRect1);
		GlStateManager._activeTexture(GL13.GL_TEXTURE2);
		GL11.glBindTexture(GL31.GL_TEXTURE_RECTANGLE, prevRect2);
		GlStateManager._activeTexture(prevActiveTexture);
		GlStateManager._depthFunc(prevDepthFunc);
		GlStateManager._blendFuncSeparate(prevSrcRgb, prevDstRgb, prevSrcAlpha, prevDstAlpha);
		GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, prevBuffer);
		if (prevBlend) GlStateManager._enableBlend(); else GlStateManager._disableBlend();
		if (prevDepthTest) GlStateManager._enableDepthTest(); else GlStateManager._disableDepthTest();
		if (prevCull) GlStateManager._enableCull(); else GlStateManager._disableCull();
		GlStateManager._depthMask(prevDepthMask);
		GlStateManager._colorMask(COLOR_MASK.get(0) != 0, COLOR_MASK.get(1) != 0, COLOR_MASK.get(2) != 0, COLOR_MASK.get(3) != 0);
		GlStateManager._blendEquation(prevBlendEquation);
	}

	private static final java.nio.ByteBuffer COLOR_MASK = org.lwjgl.BufferUtils.createByteBuffer(4);
}
