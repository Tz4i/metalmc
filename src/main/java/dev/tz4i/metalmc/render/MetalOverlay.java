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

import me.jellysquid.mods.sodium.client.render.chunk.lists.SortedRenderLists;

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
	/** Two sets of shared images (double buffering), alternated every frame. */
	private static final int[] glColorTextures = new int[2];
	private static final int[] glDepthTextures = new int[2];
	private static int targetIndex;
	private static GlComposite composite;
	private static int width;
	private static int height;
	private static boolean failed;
	private static int lastDrawCount;
	private static int lastSectionCount;
	// Animated-texture regions per second. Animations advance 20 times per second (client ticks), so most
	// frames carry none; counting per second gives a stable number.
	private static int animatedRegionsThisSecond;
	private static int animatedRegionsPerSecond;
	private static long animatedSecondStart;
	private static final float[] NATIVE_TIMINGS = new float[3];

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

	/**
	 * How long the CPU waits for the Metal draw before OpenGL samples the result. Toggled with J for testing.
	 * SCHEDULED (default) only waits until the GPU has accepted the work and relies on the driver to order
	 * IOSurface accesses between Metal and OpenGL; tested without artifacts (no flicker, no trailing).
	 * COMPLETED waits for the whole GPU draw: the safe fallback if artifacts ever show up.
	 */
	public enum SyncMode {
		COMPLETED("completed", 0), SCHEDULED("scheduled", 1);

		final String label;
		final int nativeValue;

		SyncMode(String label, int nativeValue) {
			this.label = label;
			this.nativeValue = nativeValue;
		}

		public String label() {
			return label;
		}
	}

	private static SyncMode syncMode = SyncMode.SCHEDULED;

	public static SyncMode syncMode() {
		return syncMode;
	}

	public static SyncMode toggleSyncMode() {
		syncMode = syncMode == SyncMode.COMPLETED ? SyncMode.SCHEDULED : SyncMode.COMPLETED;
		return syncMode;
	}

	public static Mode mode() {
		return mode;
	}

	public static Mode cycleMode() {
		mode = Mode.values()[(mode.ordinal() + 1) % Mode.values().length];
		if (mode == Mode.METAL) {
			// Animated textures were not mirrored while OpenGL drew the terrain: re-copy the atlas.
			TerrainTextures.markAtlasDirty();
		}
		return mode;
	}

	/** Native frame pointer, or 0 before the first Metal frame. */
	public static long nativeFrame() {
		return frame;
	}

	/** True while Metal is (still) the active terrain renderer. */
	public static boolean isDrawingTerrain() {
		return !failed && mode == Mode.METAL && MetalMC.isMetalActive();
	}

	private MetalOverlay() {
	}

	/**
	 * Called when Sodium is about to draw the SOLID pass, with {@link TerrainCamera} already captured.
	 * Draws solid + cutout in Metal and composites the result into the current framebuffer.
	 *
	 * @return true if Metal drew the opaque terrain (Sodium must skip its solid and cutout draws)
	 */
	public static boolean drawOpaqueTerrain(SortedRenderLists visible) {
		if (failed || !MetalMC.isMetalActive() || mode != Mode.METAL || !TerrainCamera.isValid()) {
			lastDrawCount = 0;
			return false;
		}
		RenderSystem.assertOnRenderThread();
		try {
			RenderTarget target = Minecraft.getInstance().getMainRenderTarget();
			ensureResources(target.width, target.height);

			targetIndex ^= 1;
			long t0 = System.nanoTime();
			TerrainTextures.sync(frame, targetIndex);
			FrameTimings.sync = FrameTimings.smooth(FrameTimings.sync, FrameTimings.millisSince(t0));
			countAnimatedRegions(TerrainTextures.takeQueuedRegions());

			long t1 = System.nanoTime();
			MetalTerrain.prepare(visible);
			TerrainCamera.consume();
			FrameTimings.prep = FrameTimings.smooth(FrameTimings.prep, FrameTimings.millisSince(t1));

			String error = MetalNative.nativeFrameDrawTerrain(frame, targetIndex, syncMode.nativeValue,
					MetalTerrain.uniforms(), MetalTerrain.drawList(), MetalTerrain.drawCount(), NATIVE_TIMINGS);
			if (error != null) {
				throw new IllegalStateException(error);
			}
			FrameTimings.encode = FrameTimings.smooth(FrameTimings.encode, NATIVE_TIMINGS[0]);
			FrameTimings.waitGpu = FrameTimings.smooth(FrameTimings.waitGpu, NATIVE_TIMINGS[1]);
			FrameTimings.gpu = FrameTimings.smooth(FrameTimings.gpu, NATIVE_TIMINGS[2]);
			lastDrawCount = MetalTerrain.drawCount();
			lastSectionCount = MetalTerrain.sectionCount();

			// Sodium draws into whatever framebuffer is bound (the main target); so do we.
			long t2 = System.nanoTime();
			composite.draw(glColorTextures[targetIndex], glDepthTextures[targetIndex], 1.0f);
			FrameTimings.composite = FrameTimings.smooth(FrameTimings.composite, FrameTimings.millisSince(t2));
			return true;
		} catch (Throwable t) {
			failed = true;
			lastDrawCount = 0;
			MetalMC.LOGGER.error("Metal terrain failed; switching back to Sodium's OpenGL terrain for this session", t);
			return false;
		}
	}

	/** Draw calls Metal issued in the last frame, for the F3 screen. */
	public static int lastDrawCount() {
		return lastDrawCount;
	}

	/** Animated-texture regions (sprite frames x mip levels) sent to Metal during the last full second, for the HUD. */
	public static int animatedRegionsPerSecond() {
		return animatedRegionsPerSecond;
	}

	private static void countAnimatedRegions(int regions) {
		long now = System.nanoTime();
		if (now - animatedSecondStart >= 1_000_000_000L) {
			animatedRegionsPerSecond = animatedRegionsThisSecond;
			animatedRegionsThisSecond = 0;
			animatedSecondStart = now;
		}
		animatedRegionsThisSecond += regions;
	}

	/** Sections Metal drew in the last frame, for the F3 screen. */
	public static int lastSectionCount() {
		return lastSectionCount;
	}

	public static boolean hasFailed() {
		return failed;
	}

	private static void ensureResources(int w, int h) throws IOException {
		if (frame == 0) {
			frame = MetalNative.nativeFrameCreate(MetalMC.device(), readResource("/metalmc/shaders/terrain.metal"));
			for (int i = 0; i < 2; i++) {
				glColorTextures[i] = GL11.glGenTextures();
				glDepthTextures[i] = GL11.glGenTextures();
			}
			composite = new GlComposite(
					readResource("/metalmc/shaders/composite.vsh"),
					readResource("/metalmc/shaders/composite.fsh"));
			MetalMC.LOGGER.info("Metal terrain renderer created (terrain shader compiled, GL composite ready)");
		}
		if (w != width || h != height) {
			MetalNative.nativeFrameResize(frame, w, h);
			for (int i = 0; i < 2; i++) {
				int err = MetalNative.nativeFrameAttachGL(frame, i, glColorTextures[i], glDepthTextures[i]);
				if (err != 0) {
					throw new IllegalStateException("CGLTexImageIOSurface2D failed with error " + err + " (target " + i + ")");
				}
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
