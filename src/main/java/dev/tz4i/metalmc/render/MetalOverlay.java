package dev.tz4i.metalmc.render;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;

import dev.tz4i.metalmc.MetalMC;
import dev.tz4i.metalmc.MetalNative;
import dev.tz4i.metalmc.terrain.MetalChunkStore;
import dev.tz4i.metalmc.terrain.MetalTerrain;
import dev.tz4i.metalmc.terrain.TerrainCamera;

import net.minecraft.client.Minecraft;

import org.lwjgl.opengl.GL11;

/**
 * Draws the opaque terrain (solid + cutout passes) with Metal into a shared IOSurface, and blends that
 * image into OpenGL's framebuffer at the moment Sodium would have drawn those passes. Sky and clouds are
 * already drawn by then; entities, translucent terrain, particles, hand and GUI come after, in OpenGL.
 *
 * Runs on the render thread only. Any error turns Metal terrain off for the rest of the session and
 * Sodium's OpenGL terrain takes over again.
 */
public final class MetalOverlay {
	private static long frame;
	private static int glColorTexture;
	private static int glDepthTexture;
	private static GlComposite composite;
	private static int width;
	private static int height;
	private static boolean failed;
	private static int lastDrawCount;

	/** Who draws the opaque terrain. Toggled at runtime with the O key, for A/B comparison. */
	public enum Mode {
		METAL("Metal"), OPENGL("OpenGL (Sodium)");

		final String label;

		Mode(String label) {
			this.label = label;
		}

		public String label() {
			return label;
		}
	}

	private static Mode mode = Mode.METAL;

	public static Mode mode() {
		return mode;
	}

	public static Mode cycleMode() {
		mode = Mode.values()[(mode.ordinal() + 1) % Mode.values().length];
		return mode;
	}

	private MetalOverlay() {
	}

	/**
	 * Called when Sodium is about to draw the SOLID pass, with {@link TerrainCamera} already captured.
	 * Draws solid + cutout in Metal and composites the result into the current framebuffer.
	 *
	 * @return true if Metal drew the opaque terrain (Sodium must skip its solid and cutout draws)
	 */
	public static boolean drawOpaqueTerrain() {
		if (failed || !MetalMC.isMetalActive() || mode != Mode.METAL || !TerrainCamera.isValid()) {
			lastDrawCount = 0;
			return false;
		}
		RenderSystem.assertOnRenderThread();
		try {
			RenderTarget target = Minecraft.getInstance().getMainRenderTarget();
			ensureResources(target.width, target.height);

			TerrainTextures.sync(frame);
			MetalTerrain.prepare();
			TerrainCamera.consume();
			String error = MetalNative.nativeFrameDrawTerrain(frame, MetalTerrain.uniforms(),
					MetalTerrain.drawList(), MetalTerrain.drawCount());
			if (error != null) {
				throw new IllegalStateException(error);
			}
			lastDrawCount = MetalTerrain.drawCount();

			// Sodium draws into whatever framebuffer is bound (the main target); so do we.
			composite.draw(glColorTexture, glDepthTexture, 1.0f);
			return true;
		} catch (Throwable t) {
			failed = true;
			lastDrawCount = 0;
			MetalMC.LOGGER.error("Metal terrain failed; switching back to Sodium's OpenGL terrain for this session", t);
			return false;
		}
	}

	/** Meshes drawn by Metal in the last frame, for the F3 screen. */
	public static int lastDrawCount() {
		return lastDrawCount;
	}

	public static boolean hasFailed() {
		return failed;
	}

	private static void ensureResources(int w, int h) throws IOException {
		if (frame == 0) {
			frame = MetalNative.nativeFrameCreate(MetalMC.device(), readResource("/metalmc/shaders/terrain.metal"));
			glColorTexture = GL11.glGenTextures();
			glDepthTexture = GL11.glGenTextures();
			composite = new GlComposite(
					readResource("/metalmc/shaders/composite.vsh"),
					readResource("/metalmc/shaders/composite.fsh"));
			MetalMC.LOGGER.info("Metal terrain renderer created (terrain shader compiled, GL composite ready)");
		}
		if (w != width || h != height) {
			MetalNative.nativeFrameResize(frame, w, h);
			int err = MetalNative.nativeFrameAttachGL(frame, glColorTexture, glDepthTexture);
			if (err != 0) {
				throw new IllegalStateException("CGLTexImageIOSurface2D failed with error " + err);
			}
			width = w;
			height = h;
			MetalMC.LOGGER.info("Metal frame IOSurface is now {}x{}", w, h);
		}
	}

	private static String readResource(String path) throws IOException {
		try (InputStream in = MetalOverlay.class.getResourceAsStream(path)) {
			if (in == null) {
				throw new IOException("Missing resource " + path);
			}
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
	}
}
