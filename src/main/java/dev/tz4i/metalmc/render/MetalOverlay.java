package dev.tz4i.metalmc.render;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;

import dev.tz4i.metalmc.MetalMC;
import dev.tz4i.metalmc.MetalNative;
import dev.tz4i.metalmc.mixin.world.FogRendererAccessor;
import dev.tz4i.metalmc.terrain.MetalChunkStore;
import dev.tz4i.metalmc.terrain.MetalTerrain;
import dev.tz4i.metalmc.terrain.TerrainCamera;
import dev.tz4i.metalmc.world.FabulousLayers;
import dev.tz4i.metalmc.world.WorldCapture;

import me.jellysquid.mods.sodium.client.render.chunk.lists.SortedRenderLists;

import net.minecraft.client.Minecraft;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL30;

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
	/**
	 * Two sets of shared images (double buffering), alternated every frame. Per target, in native order:
	 * color, depth, glDepthIn, transColor, transDepth, tileMask.
	 */
	private static final int[][] glTextures = new int[2][6];
	private static final int COLOR = 0, DEPTH = 1, GL_DEPTH_IN = 2, TRANS_COLOR = 3, TRANS_DEPTH = 4, TILE_MASK = 5;
	private static GlDepthCopy depthCopy;
	/** True between a successful Metal opaque draw and the translucent pass of the same frame. */
	private static boolean opaqueDrawnThisFrame;
	private static int targetIndex;
	private static GlComposite composite;
	private static int width;
	private static int height;
	private static boolean failed;
	private static int lastDrawCount;
	private static int lastSectionCount;
	private static int lastTranslucentDrawCount;
	private static long lastQuadCount;
	private static long lastTranslucentQuadCount;
	private static float lastTranslucentCoverage;
	private static final int[] SCISSOR = new int[4];
	// Animated-texture regions per second. Animations advance 20 times per second (client ticks), so most
	// frames carry none; counting per second gives a stable number.
	private static int animatedRegionsThisSecond;
	private static int animatedRegionsPerSecond;
	private static long animatedSecondStart;
	private static final float[] NATIVE_TIMINGS = new float[5];
	private static final float[] CLEAR = new float[4];
	private static int lastWorldDrawCount;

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
		// OpenGL needs its chunk meshes back (Metal mode skips uploading them), or can free them now.
		requestOpenGlMeshes();
		return mode;
	}

	private static boolean chunkReloadRequested;

	/**
	 * Schedules a full chunk reload (like F3+A) on the next client tick, so Sodium rebuilds and re-uploads
	 * every mesh. Needed whenever OpenGL has to draw the terrain again: Metal mode skips the OpenGL uploads.
	 */
	public static void requestOpenGlMeshes() {
		chunkReloadRequested = true;
	}

	/** Called every client tick; performs a requested chunk reload outside of rendering. */
	public static void tick(Minecraft client) {
		if (chunkReloadRequested && client.level != null && client.levelRenderer != null) {
			chunkReloadRequested = false;
			MetalMC.LOGGER.info("Reloading all chunks so {} has the chunk meshes it needs", isDrawingTerrain() ? "Metal" : "OpenGL");
			client.levelRenderer.allChanged();
		}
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

	/** True between preparing Metal's opaque pass (Sodium's SOLID pass) and drawing it ({@link #flushOpaque}). */
	private static boolean pendingOpaque;
	private static String lastFlushReason = "-";

	/**
	 * Called when Sodium is about to draw the SOLID pass, with {@link TerrainCamera} already captured.
	 * Prepares solid + cutout for Metal. The Metal pass itself waits ({@link #flushOpaque}) so that world draws
	 * after the terrain (entities, ...) can be captured into it; it is drawn and composited into the main
	 * framebuffer right before the first draw OpenGL still does, or at the translucent terrain at the latest.
	 *
	 * @return true if Metal draws the opaque terrain (Sodium must skip its solid and cutout draws)
	 */
	public static boolean drawOpaqueTerrain(SortedRenderLists visible) {
		translucentMerged = false;
		opaqueDrawnThisFrame = false;
		FabulousLayers.abandon();
		if (pendingOpaque) {
			// A frame that never reached its flush (interrupted): drop it.
			pendingOpaque = false;
			WorldCapture.reset();
		}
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
		} catch (Throwable t) {
			failed = true;
			lastDrawCount = 0;
			MetalMC.LOGGER.error("Metal terrain failed; switching back to Sodium's OpenGL terrain for this session", t);
			requestOpenGlMeshes();
			return false;
		}
		pendingOpaque = true;
		WorldCapture.beginWorld();
		// Fabulous graphics: Metal draws and merges the layers too (milestone 8.7), unless the targets are missing.
		boolean fabulous = FabulousLayers.begin();
		earlyBegun = false;
		if (earlyTerrain) {
			// Milestone 8.5: start the pass now; a worker thread encodes the terrain while Minecraft goes on.
			try {
				long t2 = System.nanoTime();
				passOwnsBackground = WorldCapture.ownsBackground();
				fillClear(passOwnsBackground);
				String error = MetalNative.nativeFrameBeginTerrain(frame, targetIndex, MetalTerrain.uniforms(),
						MetalTerrain.drawList(), MetalTerrain.opaqueDrawCount(), WorldCapture.draws(),
						WorldCapture.beforeTerrain(), WorldCapture.staging(), WorldCapture.stagingLength(), CLEAR,
						FabulousLayers.nativeMode(FabulousLayers.isActive()));
				if (error != null) {
					throw new IllegalStateException(error);
				}
				earlyBegun = true;
				FrameTimings.begin = FrameTimings.smooth(FrameTimings.begin, FrameTimings.millisSince(t2));
			} catch (Throwable t) {
				failed = true;
				pendingOpaque = false;
				lastDrawCount = 0;
				WorldCapture.reset();
				MetalMC.LOGGER.error("Metal terrain failed; switching back to Sodium's OpenGL terrain for this session", t);
				requestOpenGlMeshes();
				return false;
			}
		}
		if (Minecraft.useShaderTransparency() && !fabulous) {
			// Fabulous graphics without its layer targets: no waiting.
			flushOpaque("fabulous graphics");
		}
		return true;
	}

	/** Whether Metal's opaque pass is prepared and still waiting for world draws. */
	public static boolean isOpaquePending() {
		return pendingOpaque;
	}

	/** What made the last frame's Metal opaque pass draw (the first draw OpenGL had to do), for the HUD. */
	public static String lastFlushReason() {
		return lastFlushReason;
	}

	/**
	 * Draws the prepared Metal opaque pass (captured sky, terrain, captured world draws) and composites it into
	 * the main framebuffer. Called right before the first draw OpenGL still does after the terrain; no-op if
	 * nothing is pending. Leaves all OpenGL state (framebuffer binding included) as it found it, since the
	 * draw that triggers it has already set its own state.
	 */
	public static void flushOpaque(String reason) {
		flushOpaque(reason, false);
	}

	/**
	 * End of the level (called right after LevelRenderer.renderLevel returns, so after every world draw, mods'
	 * end-of-level events included): Minecraft clears the depth buffer before drawing the hand and the GUI
	 * does not use it, so the world's depth never has to reach OpenGL. Metal keeps it on-chip and only the
	 * color is composited (milestone 8.4).
	 */
	public static void flushFinal() {
		flushOpaque("end of frame", FINAL_PASS_ENABLED);
	}

	/** -Dmetalmc.earlyTerrain=false encodes the whole pass at the flush on the render thread (for comparison). */
	private static boolean earlyTerrain = !"false".equals(System.getProperty("metalmc.earlyTerrain"));

	/** Toggled with U for comparison. Takes effect at the next frame's SOLID pass. */
	public static boolean toggleEarlyTerrain() {
		earlyTerrain = !earlyTerrain;
		return earlyTerrain;
	}

	public static boolean earlyTerrain() {
		return earlyTerrain;
	}
	/** This frame's pass was started by nativeFrameBeginTerrain (with this background decision). */
	private static boolean earlyBegun;
	private static boolean passOwnsBackground;

	/** Clear color of the Metal pass: Minecraft's fog color if Metal draws the whole background, else transparent. */
	private static void fillClear(boolean ownsBackground) {
		if (ownsBackground) {
			CLEAR[0] = FogRendererAccessor.metalmc$getFogRed();
			CLEAR[1] = FogRendererAccessor.metalmc$getFogGreen();
			CLEAR[2] = FogRendererAccessor.metalmc$getFogBlue();
			CLEAR[3] = 1.0f;
		} else {
			CLEAR[0] = CLEAR[1] = CLEAR[2] = CLEAR[3] = 0.0f;
		}
	}

	/** -Dmetalmc.finalPass=false keeps sending depth to OpenGL at the end of the frame (for comparison). */
	private static final boolean FINAL_PASS_ENABLED = !"false".equals(System.getProperty("metalmc.finalPass"));

	private static void flushOpaque(String reason, boolean finalPass) {
		if (!pendingOpaque) {
			return;
		}
		pendingOpaque = false;
		WorldCapture.endWorld();
		lastFlushReason = reason;
		boolean fabulous = FabulousLayers.isActive();
		int skippedClears = FabulousLayers.skippedClears();
		int skippedDepthCopies = FabulousLayers.skippedDepthCopies();
		FabulousLayers.end();
		try {
			// Milestone 8: captured world draws (the sky) go first; if the whole sky was captured, Metal starts
			// from Minecraft's own clear color (the fog color) and replaces OpenGL's background.
			// An early-begun pass was cleared at the SOLID pass: keep that decision.
			boolean ownsBackground = earlyBegun ? passOwnsBackground : WorldCapture.ownsBackground();
			fillClear(ownsBackground);
			boolean early = earlyBegun;
			earlyBegun = false;
			NATIVE_TIMINGS[3] = NATIVE_TIMINGS[4] = 0.0f;
			lastWorldDrawCount = WorldCapture.drawCount();
			String error = MetalNative.nativeFrameDrawTerrain(frame, targetIndex, syncMode.nativeValue,
					MetalTerrain.uniforms(), MetalTerrain.drawList(), MetalTerrain.drawCount(),
					MetalTerrain.opaqueDrawCount(),
					WorldCapture.draws(), WorldCapture.drawCount(), WorldCapture.beforeTerrain(),
					WorldCapture.beforeTranslucent(),
					WorldCapture.staging(), WorldCapture.stagingLength(),
					CLEAR, finalPass, FabulousLayers.nativeMode(fabulous), NATIVE_TIMINGS);
			WorldCapture.reset();
			if (error != null) {
				throw new IllegalStateException(error);
			}
			FrameTimings.encode = FrameTimings.smooth(FrameTimings.encode, NATIVE_TIMINGS[0]);
			FrameTimings.waitGpu = FrameTimings.smooth(FrameTimings.waitGpu, NATIVE_TIMINGS[1]);
			FrameTimings.gpu = FrameTimings.smooth(FrameTimings.gpu, NATIVE_TIMINGS[2]);
			FrameTimings.worker = FrameTimings.smooth(FrameTimings.worker, early ? NATIVE_TIMINGS[3] : 0.0f);
			FrameTimings.workerWait = FrameTimings.smooth(FrameTimings.workerWait, early ? NATIVE_TIMINGS[4] : 0.0f);
			lastDrawCount = MetalTerrain.opaqueDrawCount();
			lastSectionCount = MetalTerrain.sectionCount();
			lastQuadCount = MetalTerrain.quadCount() - (translucentMerged ? lastTranslucentQuadCount : 0);

			// Into the main framebuffer, even if the draw that triggered the flush targets another one.
			long t2 = System.nanoTime();
			RenderTarget main = Minecraft.getInstance().getMainRenderTarget();
			int previousFramebuffer = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
			boolean rebind = previousFramebuffer != main.frameBufferId;
			if (rebind) {
				GL11.glGetIntegerv(GL11.GL_VIEWPORT, VIEWPORT);
				GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, main.frameBufferId);
				GlStateManager._viewport(0, 0, main.width, main.height);
			}
			if (MetalTerrain.debugMode() != MetalTerrain.DebugMode.NO_COMPOSITE) {
				composite.draw(glTextures[targetIndex][COLOR], glTextures[targetIndex][DEPTH], 1.0f, null, 0, ownsBackground,
						!finalPass);
			}
			if (rebind) {
				GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, previousFramebuffer);
				GlStateManager._viewport(VIEWPORT[0], VIEWPORT[1], VIEWPORT[2], VIEWPORT[3]);
			}
			if (fabulous && !finalPass) {
				// OpenGL draws the rest of this frame's layers: give it the clears / depth copies it skipped.
				FabulousLayers.replaySkipped(skippedClears, skippedDepthCopies);
			}
			FrameTimings.composite = FrameTimings.smooth(FrameTimings.composite, FrameTimings.millisSince(t2));
			opaqueDrawnThisFrame = true;
		} catch (Throwable t) {
			failed = true;
			lastDrawCount = 0;
			WorldCapture.reset();
			MetalMC.LOGGER.error("Metal terrain failed; switching back to Sodium's OpenGL terrain for this session", t);
			requestOpenGlMeshes();
			if (fabulous && !finalPass) {
				FabulousLayers.replaySkipped(skippedClears, skippedDepthCopies);
			}
		}
	}

	private static final int[] VIEWPORT = new int[4];

	/** True if this frame's translucent terrain was added to the pending Metal pass (no separate pass). */
	private static boolean translucentMerged;

	/** Whether the last frame drew its translucent terrain inside the main Metal pass, for the HUD. */
	public static boolean lastTranslucentMerged() {
		return translucentMerged;
	}

	/**
	 * Called when Sodium is about to draw the TRANSLUCENT pass. If Metal's opaque pass is still pending
	 * (OpenGL has drawn nothing in the world since the terrain), the translucent terrain simply joins it:
	 * same pass, same depth buffer, no copy of OpenGL's depth and no second composite (milestone 8.2c).
	 * Otherwise the pending pass (if any) is flushed and the separate translucent pass runs.
	 *
	 * @return true if Metal draws the translucent terrain (Sodium must skip its translucent draw)
	 */
	public static boolean renderTranslucentTerrain() {
		translucentMerged = false;
		if (pendingOpaque && !failed && mode == Mode.METAL
				&& (!Minecraft.useShaderTransparency() || FabulousLayers.isActive())) {
			try {
				int before = MetalTerrain.drawCount();
				lastTranslucentQuadCount = MetalTerrain.appendTranslucent();
				lastTranslucentDrawCount = MetalTerrain.drawCount() - before;
				lastTranslucentCoverage = 0;
				WorldCapture.markTranslucent();
				translucentMerged = true;
				FrameTimings.translucent = FrameTimings.smooth(FrameTimings.translucent, 0);
				FrameTimings.translucentGpu = FrameTimings.smooth(FrameTimings.translucentGpu, 0);
				// The opaque pass flag of the separate path: nothing left to do for this frame.
				opaqueDrawnThisFrame = false;
				return true;
			} catch (Throwable t) {
				MetalMC.LOGGER.error("Could not add the translucent terrain to Metal's pass; drawing it separately", t);
				MetalTerrain.dropAppended();
			}
		}
		flushOpaque("translucent terrain");
		return drawTranslucentTerrain();
	}

	/**
	 * Called when Sodium is about to draw the TRANSLUCENT pass, with {@link TerrainCamera} captured again.
	 * Only if Metal drew the opaque terrain this frame. OpenGL has drawn entities by now: its depth is copied
	 * for Metal, Metal draws the translucent sections far to near, and the blended layer and its depth are
	 * composited into the bound framebuffer.
	 *
	 * @return true if Metal drew the translucent terrain (Sodium must skip its translucent draw)
	 */
	public static boolean drawTranslucentTerrain() {
		boolean opaqueDrawn = opaqueDrawnThisFrame;
		opaqueDrawnThisFrame = false;
		// Fabulous graphics (after a mid-frame flush): the translucent terrain goes into Minecraft's translucent
		// layer target, which OpenGL has just cleared and given the main depth. Sodium has no OpenGL meshes to draw.
		RenderTarget fabulousTarget = Minecraft.useShaderTransparency()
				? Minecraft.getInstance().levelRenderer.getTranslucentTarget() : null;
		if (!opaqueDrawn || failed || mode != Mode.METAL || (Minecraft.useShaderTransparency() && fabulousTarget == null)) {
			return false;
		}
		RenderSystem.assertOnRenderThread();
		try {
			long t0 = System.nanoTime();
			MetalTerrain.prepareTranslucent(width, height);
			lastTranslucentDrawCount = MetalTerrain.drawCount();
			lastTranslucentQuadCount = MetalTerrain.quadCount();
			int rx = MetalTerrain.rectX(), ry = MetalTerrain.rectY();
			int rw = MetalTerrain.rectWidth(), rh = MetalTerrain.rectHeight();
			lastTranslucentCoverage = rw * (float) rh / ((float) width * height);
			if (MetalTerrain.drawCount() == 0 || rw == 0 || rh == 0) {
				// No translucent terrain in view: nothing to hand over at all (Sodium would draw nothing either).
				FrameTimings.translucent = FrameTimings.smooth(FrameTimings.translucent, FrameTimings.millisSince(t0));
				FrameTimings.translucentGpu = FrameTimings.smooth(FrameTimings.translucentGpu, 0);
				return true;
			}

			RenderTarget target = Minecraft.getInstance().getMainRenderTarget();
			depthCopy.copy(targetIndex, target.getDepthTextureId(), width, height, rx, ry, rw, rh);
			String error = MetalNative.nativeFrameDrawTranslucent(frame, targetIndex, syncMode.nativeValue,
					MetalTerrain.uniforms(), MetalTerrain.drawList(), MetalTerrain.drawCount(),
					rx, ry, rw, rh, NATIVE_TIMINGS);
			if (error != null) {
				throw new IllegalStateException(error);
			}
			// Metal rows go down, GL window rows go up.
			SCISSOR[0] = rx;
			SCISSOR[1] = height - ry - rh;
			SCISSOR[2] = rw;
			SCISSOR[3] = rh;
			int previousFramebuffer = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
			if (fabulousTarget != null) {
				// Sodium binds the layer target only when it draws (which it won't): bind it for the composite.
				GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, fabulousTarget.frameBufferId);
			}
			composite.draw(glTextures[targetIndex][TRANS_COLOR], glTextures[targetIndex][TRANS_DEPTH], 1.0f, SCISSOR,
					glTextures[targetIndex][TILE_MASK], false, true, fabulousTarget != null);
			if (fabulousTarget != null) {
				GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, previousFramebuffer);
			}
			FrameTimings.translucent = FrameTimings.smooth(FrameTimings.translucent, FrameTimings.millisSince(t0));
			FrameTimings.translucentGpu = FrameTimings.smooth(FrameTimings.translucentGpu, NATIVE_TIMINGS[2]);
			return true;
		} catch (Throwable t) {
			failed = true;
			lastDrawCount = 0;
			MetalMC.LOGGER.error("Metal translucent terrain failed; switching back to Sodium's OpenGL terrain for this session", t);
			requestOpenGlMeshes();
			return false;
		}
	}

	/** Triangles Metal submitted in the last frame (opaque + translucent), for the HUD. */
	public static long lastTriangleCount() {
		return (lastQuadCount + lastTranslucentQuadCount) * 2;
	}

	/** Fraction of the screen the translucent pass worked on in the last frame (0 = skipped). */
	public static float lastTranslucentCoverage() {
		return lastTranslucentCoverage;
	}

	/** Translucent draw calls Metal issued in the last frame, for the HUD. */
	public static int lastTranslucentDrawCount() {
		return lastTranslucentDrawCount;
	}

	/** Captured world draws (sky, ...) Metal replayed in the last frame, for the HUD. */
	public static int lastWorldDrawCount() {
		return lastWorldDrawCount;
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
			frame = MetalNative.nativeFrameCreate(MetalMC.device(),
					readResource("/metalmc/shaders/terrain.metal") + "\n" + readResource("/metalmc/shaders/world.metal")
							+ "\n" + readResource("/metalmc/shaders/fabulous.metal"));
			for (int[] textures : glTextures) {
				for (int i = 0; i < textures.length; i++) {
					textures[i] = GL11.glGenTextures();
				}
			}
			String fullscreenVertex = readResource("/metalmc/shaders/composite.vsh");
			composite = new GlComposite(fullscreenVertex, readResource("/metalmc/shaders/composite.fsh"));
			depthCopy = new GlDepthCopy(fullscreenVertex, readResource("/metalmc/shaders/depth_copy.fsh"));
			MetalMC.LOGGER.info("Metal terrain renderer created (terrain shader compiled, GL composite ready)");
		}
		if (w != width || h != height) {
			MetalNative.nativeFrameResize(frame, w, h);
			for (int i = 0; i < 2; i++) {
				int err = MetalNative.nativeFrameAttachGL(frame, i, glTextures[i]);
				if (err != 0) {
					throw new IllegalStateException("CGLTexImageIOSurface2D failed with error " + err + " (target " + i + ")");
				}
				depthCopy.attach(i, glTextures[i][GL_DEPTH_IN]);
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
