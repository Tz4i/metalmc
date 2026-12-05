package dev.tz4i.metalmc.render;

import java.util.Arrays;

import dev.tz4i.metalmc.terrain.MetalTerrain;
import dev.tz4i.metalmc.world.FabulousLayers;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;

/**
 * Small performance overlay in the top-left corner, so FPS can be measured without the (expensive)
 * F3 screen: text stats plus a frame-time graph for spotting stutters. Toggled with K; hidden while
 * F3 or F1 is active. Render thread only.
 */
public final class StatsHud {
	/** Frames kept for the worst/p99 stats (about 6 s at 300 FPS). */
	private static final int HISTORY = 2048;
	/** Frames shown in the graph, one GUI pixel each. */
	private static final int GRAPH_FRAMES = 300;
	private static final int GRAPH_HEIGHT = 50;
	/** Frame time at the top of the graph; taller frames are clipped. */
	private static final float GRAPH_MAX_MS = 25.0f;
	private static final float MS_120_FPS = 1000.0f / 120.0f;
	private static final float MS_60_FPS = 1000.0f / 60.0f;
	/** How often the p99 is recomputed (it sorts the history). */
	private static final long PERCENTILE_INTERVAL_NANOS = 500_000_000L;

	/** Shown at start only when testing (see MetalMC.debugKeys); otherwise K shows it. */
	private static boolean visible = dev.tz4i.metalmc.MetalMC.debugKeys();
	private static long lastFrameNanos;
	private static float frameMillis;

	private static final float[] history = new float[HISTORY];
	private static int historyHead;   // next slot to write
	private static int historyCount;
	private static final float[] sortScratch = new float[HISTORY];
	private static long lastPercentileNanos;
	private static float p99Millis;

	private static long swapStartNanos;
	private static float swapMillis;
	private static long blitStartNanos;
	private static float blitMillis;

	private StatsHud() {
	}

	/** Buffer swap timing (RenderSystem.flipFrame), measured in both Metal and OpenGL mode. */
	public static void swapBegin() {
		swapStartNanos = System.nanoTime();
	}

	public static void swapEnd() {
		if (swapStartNanos != 0) {
			swapMillis = FrameTimings.smooth(swapMillis, (System.nanoTime() - swapStartNanos) / 1.0e6f);
		}
	}

	/** Minecraft's main framebuffer -> window copy (RenderTarget.blitToScreen), both modes. */
	public static void blitBegin() {
		blitStartNanos = System.nanoTime();
	}

	public static void blitEnd() {
		if (blitStartNanos != 0) {
			blitMillis = FrameTimings.smooth(blitMillis, (System.nanoTime() - blitStartNanos) / 1.0e6f);
		}
	}

	public static float frameMillis() {
		return frameMillis;
	}

	public static float swapMillis() {
		return swapMillis;
	}

	public static float p99Millis() {
		return p99Millis;
	}

	public static boolean toggle() {
		visible = !visible;
		return visible;
	}

	public static void render(GuiGraphics graphics) {
		// Frame time = time between consecutive HUD renders (one per frame).
		long now = System.nanoTime();
		if (lastFrameNanos != 0) {
			float sample = (now - lastFrameNanos) / 1.0e6f;
			frameMillis = FrameTimings.smooth(frameMillis, sample);
			history[historyHead] = sample;
			historyHead = (historyHead + 1) % HISTORY;
			historyCount = Math.min(historyCount + 1, HISTORY);
		}
		lastFrameNanos = now;

		if (now - lastPercentileNanos > PERCENTILE_INTERVAL_NANOS) {
			lastPercentileNanos = now;
			p99Millis = percentile(0.99f);
		}

		Minecraft mc = Minecraft.getInstance();
		if (!visible || mc.options.renderDebug || mc.options.hideGui) {
			return;
		}

		boolean metal = MetalOverlay.mode() == MetalOverlay.Mode.METAL && !MetalOverlay.hasFailed();
		String[] lines = {
				String.format("FPS %d | frame %.2f ms | swap %.2f ms | cpu %.2f ms | blit %.2f ms | gl gpu (world) %.2f ms",
						mc.getFps(), frameMillis, swapMillis, Math.max(0.0f, frameMillis - swapMillis), blitMillis,
						GlGpuTimer.millis()),
				String.format("last %d frames: worst %.1f ms | p99 %.1f ms", historyCount, worst(), p99Millis),
				metal
						? String.format("Terrain: Metal | %d sections / %d + %d draws | anim %d/s | sync: %s | enc (U): %s",
								MetalOverlay.lastSectionCount(), MetalOverlay.lastDrawCount(),
								MetalOverlay.lastTranslucentDrawCount(),
								MetalOverlay.animatedRegionsPerSecond(), MetalOverlay.syncMode().label(),
								MetalOverlay.earlyTerrain() ? "worker" : "render thread")
						: "Terrain: " + (MetalOverlay.hasFailed() ? "OpenGL (Metal FAILED, see log)" : MetalOverlay.mode().label()),
				metal ? FrameTimings.shortLine() : "",
				metal ? String.format("triangles %.2fM | translucent %s | debug (L): %s",
						MetalOverlay.lastTriangleCount() / 1.0e6,
						MetalOverlay.lastTranslucentMerged() ? "in main pass"
								: "separate, area " + Math.round(MetalOverlay.lastTranslucentCoverage() * 100) + "%",
						MetalTerrain.debugMode().label()) : "",
				metal ? String.format("world: %d draws in Metal | OpenGL from: %s",
						MetalOverlay.lastWorldDrawCount(), MetalOverlay.lastFlushReason()) : "",
				metal && FabulousLayers.lastSummary() != null ? "fabulous layers: " + FabulousLayers.lastSummary() : "",
		};

		Font font = mc.font;
		int maxWidth = GRAPH_FRAMES;
		for (String line : lines) {
			maxWidth = Math.max(maxWidth, font.width(line));
		}
		final int width = maxWidth;
		int lineHeight = font.lineHeight + 1;
		int graphTop = 4 + lineHeight * lines.length + 2;
		int graphBottom = graphTop + GRAPH_HEIGHT;

		// drawManaged batches everything into one flush; otherwise 1.20.1 issues a separate GL draw for every
		// fill() call, and the ~300 graph bars alone cost ~300 draws per frame (found by the draw census).
		graphics.drawManaged(() -> {
			graphics.fill(2, 2, 6 + width, graphBottom + 2, 0x90000000);
			for (int i = 0; i < lines.length; i++) {
				graphics.drawString(font, lines[i], 4, 4 + i * lineHeight, 0xFFFFFFFF, false);
			}
			drawGraph(graphics, 4, graphBottom);
		});
	}

	/** Newest frame on the right. Green: faster than 120 FPS, yellow: 60-120 FPS, red: slower than 60 FPS. */
	private static void drawGraph(GuiGraphics graphics, int left, int bottom) {
		int frames = Math.min(GRAPH_FRAMES, historyCount);
		for (int i = 0; i < frames; i++) {
			float ms = history[(historyHead - 1 - i + HISTORY) % HISTORY];
			int height = Math.max(1, Math.min(GRAPH_HEIGHT, Math.round(ms / GRAPH_MAX_MS * GRAPH_HEIGHT)));
			int color = ms <= MS_120_FPS ? 0xFF55FF55 : ms <= MS_60_FPS ? 0xFFFFFF55 : 0xFFFF5555;
			int x = left + GRAPH_FRAMES - 1 - i;
			graphics.fill(x, bottom - height, x + 1, bottom, color);
		}
		// Reference lines at 120 FPS and 60 FPS.
		for (float ms : new float[] { MS_120_FPS, MS_60_FPS }) {
			int y = bottom - Math.round(ms / GRAPH_MAX_MS * GRAPH_HEIGHT);
			graphics.fill(left, y, left + GRAPH_FRAMES, y + 1, 0x60FFFFFF);
		}
	}

	private static float worst() {
		float max = 0;
		for (int i = 0; i < historyCount; i++) {
			max = Math.max(max, history[i]);
		}
		return max;
	}

	private static float percentile(float fraction) {
		if (historyCount == 0) {
			return 0;
		}
		System.arraycopy(history, 0, sortScratch, 0, historyCount);
		Arrays.sort(sortScratch, 0, historyCount);
		return sortScratch[Math.min(historyCount - 1, (int) (fraction * historyCount))];
	}
}
