package dev.tz4i.metalmc.world;

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;

import com.mojang.blaze3d.platform.GlStateManager;

import dev.tz4i.metalmc.MetalMC;
import dev.tz4i.metalmc.MetalNative;

import org.lwjgl.opengl.GL11;
import org.lwjgl.system.MemoryUtil;

/**
 * Metal copies of OpenGL textures used by captured world draws, keyed by GL texture id. A texture is read
 * back from OpenGL the first time a captured draw uses it, and dropped when Minecraft (re)allocates or
 * deletes that id. Render thread only.
 */
public final class TextureMirror {
	/** A mirrored texture: retained MTLTexture plus the GL sampling mode. */
	public record Mirror(long texture, boolean linear, boolean repeat) {
	}

	private static final Map<Integer, Mirror> MIRRORS = new HashMap<>();

	private TextureMirror() {
	}

	/** The Metal copy of GL texture {@code id}, reading it back if needed; null if it can't be mirrored. */
	public static Mirror get(int id) {
		if (id <= 0) {
			return null;
		}
		Mirror mirror = MIRRORS.get(id);
		if (mirror == null) {
			mirror = readBack(id);
			if (mirror != null) {
				MIRRORS.put(id, mirror);
			}
		}
		return mirror;
	}

	/** Called when Minecraft (re)allocates or deletes a texture id. */
	public static void invalidate(int id) {
		Mirror old = MIRRORS.remove(id);
		if (old != null) {
			MetalNative.nativeRelease(old.texture());
		}
	}

	private static Mirror readBack(int id) {
		int previous = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
		GlStateManager._bindTexture(id);
		try {
			int width = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_WIDTH);
			int height = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_HEIGHT);
			if (width <= 0 || height <= 0 || (long) width * height > 64L * 1024 * 1024) {
				return null;
			}
			boolean linear = GL11.glGetTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER) == GL11.GL_LINEAR;
			boolean repeat = GL11.glGetTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S) == GL11.GL_REPEAT;
			ByteBuffer pixels = MemoryUtil.memAlloc(width * height * 4);
			try {
				GL11.glPixelStorei(GL11.GL_PACK_ALIGNMENT, 4);
				GL11.glGetTexImage(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, pixels);
				long texture = MetalNative.nativeTextureCreate(MetalMC.device(), width, height, pixels);
				return new Mirror(texture, linear, repeat);
			} finally {
				MemoryUtil.memFree(pixels);
			}
		} catch (Throwable t) {
			MetalMC.LOGGER.warn("Could not mirror GL texture {} to Metal", id, t);
			return null;
		} finally {
			GlStateManager._bindTexture(previous);
		}
	}
}
