package dev.tz4i.metalmc.render;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.platform.NativeImage;

import dev.tz4i.metalmc.MetalMC;
import dev.tz4i.metalmc.MetalNative;
import dev.tz4i.metalmc.mixin.LightTextureAccessor;
import dev.tz4i.metalmc.mixin.NativeImageAccessor;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlas;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.system.MemoryUtil;

/**
 * Keeps Metal copies of the two textures terrain needs:
 * - the block atlas: read back from OpenGL (all mip levels) after each resource reload, plus every
 *   animated sprite frame mirrored as it is uploaded (applied on the GPU before the next Metal draw)
 * - the lightmap: copied from Minecraft's CPU-side 16x16 image every frame
 * Render thread only.
 */
public final class TerrainTextures {
	private static boolean atlasDirty = true;
	private static boolean capturingAnimation;
	private static int queuedRegions;
	private static int atlasWidth;
	private static int atlasHeight;
	private static final ByteBuffer LIGHTMAP = MemoryUtil.memAlloc(16 * 16 * 4).order(ByteOrder.nativeOrder());

	private TerrainTextures() {
	}

	/** Called when the block atlas is (re)uploaded to OpenGL, e.g. after F3+T or a resource pack change. */
	public static void markAtlasDirty() {
		atlasDirty = true;
	}

	/** Set while TextureAtlas.cycleAnimationFrames runs for the block atlas. */
	public static void setCapturingAnimation(boolean capturing) {
		capturingAnimation = capturing;
	}

	public static boolean isCapturingAnimation() {
		return capturingAnimation;
	}

	/**
	 * Mirrors one animated sprite frame into the Metal block atlas (all mip levels). Only while Metal draws
	 * the terrain; otherwise the atlas is re-copied in full when Metal takes over again.
	 */
	public static void queueSpriteFrame(int width, int height, int x, int y, int frameX, int frameY,
			NativeImage[] images, int levels) {
		long frame = MetalOverlay.nativeFrame();
		if (frame == 0 || atlasDirty || !MetalOverlay.isDrawingTerrain()) {
			return;
		}
		try {
			for (int level = 0; level < levels && level < images.length; level++) {
				NativeImage image = images[level];
				if (image.format() != NativeImage.Format.RGBA) {
					atlasDirty = true;
					return;
				}
				long pixels = ((NativeImageAccessor) (Object) image).metalmc$getPixels();
				boolean ok = MetalNative.nativeFrameQueueAtlasRegion(frame, level, x >> level, y >> level,
						width >> level, height >> level, pixels, image.getWidth(), frameX >> level, frameY >> level);
				if (!ok) {
					// Queue full or unexpected region: fall back to a full atlas copy next frame.
					atlasDirty = true;
					return;
				}
				queuedRegions++;
			}
		} catch (Throwable t) {
			MetalMC.LOGGER.error("Could not mirror an animated texture frame to Metal; re-copying the atlas", t);
			atlasDirty = true;
		}
	}

	/** Animated-texture regions queued since the last call (for the stats HUD). */
	static int takeQueuedRegions() {
		int count = queuedRegions;
		queuedRegions = 0;
		return count;
	}

	public static int atlasWidth() {
		return atlasWidth;
	}

	public static int atlasHeight() {
		return atlasHeight;
	}

	/** Uploads whatever changed since the last frame; the lightmap goes into target {@code index}. */
	static void sync(long frame, int index) {
		if (atlasDirty) {
			copyAtlas(frame);
			atlasDirty = false;
		}
		copyLightmap(frame, index);
	}

	private static void copyAtlas(long frame) {
		int textureId = Minecraft.getInstance().getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS).getId();
		// Bind through GlStateManager so Minecraft's binding cache stays correct.
		GlStateManager._bindTexture(textureId);

		int width = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_WIDTH);
		int height = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_HEIGHT);
		int maxLevel = GL11.glGetTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL);
		int levels = 1;
		while (levels <= maxLevel && (width >> levels) > 0 && (height >> levels) > 0) {
			levels++;
		}

		MetalNative.nativeFrameCreateAtlas(frame, width, height, levels);
		ByteBuffer pixels = MemoryUtil.memAlloc(width * height * 4);
		try {
			for (int level = 0; level < levels; level++) {
				int w = Math.max(1, width >> level);
				int h = Math.max(1, height >> level);
				pixels.clear();
				GL11.glPixelStorei(GL11.GL_PACK_ALIGNMENT, 4);
				GL11.glGetTexImage(GL11.GL_TEXTURE_2D, level, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, pixels);
				MetalNative.nativeFrameUploadAtlasLevel(frame, level, w, h, pixels);
			}
		} finally {
			MemoryUtil.memFree(pixels);
		}
		atlasWidth = width;
		atlasHeight = height;
		MetalMC.LOGGER.info("Copied block atlas to Metal: {}x{}, {} mip levels", width, height, levels);
	}

	private static void copyLightmap(long frame, int index) {
		NativeImage image = ((LightTextureAccessor) Minecraft.getInstance().gameRenderer.lightTexture()).metalmc$getLightPixels();
		// getPixelRGBA returns the pixel as stored; in native (little-endian) order that is bytes R, G, B, A.
		IntBuffer ints = LIGHTMAP.asIntBuffer();
		for (int y = 0; y < 16; y++) {
			for (int x = 0; x < 16; x++) {
				ints.put(y * 16 + x, image.getPixelRGBA(x, y));
			}
		}
		MetalNative.nativeFrameUploadLightmap(frame, index, LIGHTMAP);
	}
}
