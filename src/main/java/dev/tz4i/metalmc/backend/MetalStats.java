package dev.tz4i.metalmc.backend;

import dev.tz4i.metalmc.MetalMC;
import dev.tz4i.metalmc.MetalNative;

import net.fabricmc.loader.api.FabricLoader;

/**
 * Frame statistics of the Metal backend: where a frame's time goes on the render thread and how many backend calls it
 * makes. Averaged over windows of about a second; the last window is readable (debug hologram). Logged every 5 seconds
 * in the dev environment or with -Dmetalmc.stats=true. Render thread only.
 */
public final class MetalStats {
	static final boolean LOG = Boolean.getBoolean("metalmc.stats") || FabricLoader.getInstance().isDevelopmentEnvironment();
	private static final boolean TRACE = Boolean.getBoolean("metalmc.trace");
	private static final long WINDOW_NANOS = 1_000_000_000L;
	private static final int LOG_EVERY_WINDOWS = 5;

	static long submitWaitNanos;
	static long fenceWaitNanos;
	static long acquireNanos;
	static long presentNanos;
	/** Render-thread time inside multiDrawIndexed. */
	static long multiDrawNanos;
	static int submits;
	static int draws;
	static int multiDrawEntries;
	static int pipelines;
	static int uniforms;
	static int passes;

	private static int frames;
	private static int windows;
	private static long windowStart = System.nanoTime();

	/** The last completed window (per-frame averages). */
	public record Snapshot(double fps, double frameMs, double gpuMs, double fenceWaitMs, double drawableWaitMs, int renderEncoders,
			int passes, int pipelines, int uniforms, int draws, int multiDrawEntries) {
	}

	private static Snapshot last = new Snapshot(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);

	private MetalStats() {
	}

	public static Snapshot last() {
		return last;
	}

	/** Called once per presented frame. */
	static void frame() {
		frames++;
		long now = System.nanoTime();
		long elapsed = now - windowStart;
		if (elapsed < WINDOW_NANOS) {
			return;
		}
		double n = frames;
		last = new Snapshot(frames * 1e9 / elapsed, elapsed / 1e6 / n, MetalNative.nativeStatsTake(false) / 1e6 / n, fenceWaitNanos / 1e6 / n,
				acquireNanos / 1e6 / n, (int) Math.round(MetalNative.nativeStatsTake(true) / n), (int) Math.round(passes / n),
				(int) Math.round(pipelines / n), (int) Math.round(uniforms / n), (int) Math.round(draws / n), (int) Math.round(multiDrawEntries / n));
		if (LOG && ++windows % LOG_EVERY_WINDOWS == 0) {
			Snapshot s = last;
			MetalMC.LOGGER.info(String.format(
					"[stats] %.0f FPS, frame %.2f ms, GPU %.2f ms, %d render encoders: submit wait %.2f ms, fence wait %.2f ms, drawable wait %.2f ms"
							+ " | per frame: %d passes, %d pipelines, %d uniforms, %d draws, %d multi-draw entries",
					s.fps(), s.frameMs(), s.gpuMs(), s.renderEncoders(), submitWaitNanos / 1e6 / n, s.fenceWaitMs(), s.drawableWaitMs(), s.passes(),
					s.pipelines(), s.uniforms(), s.draws(), s.multiDrawEntries())
					+ String.format(" | multi-draw %.3f ms/frame", multiDrawNanos / 1e6 / n));
			if (TRACE) {
				String trace = MetalNative.nativeTraceTake();   // also arms the trace of the next frame
				if (trace != null) {
					MetalMC.LOGGER.info("[trace] one frame:\n{}", trace);
				}
			}
		}
		frames = 0;
		windowStart = now;
		submitWaitNanos = fenceWaitNanos = acquireNanos = presentNanos = multiDrawNanos = 0;
		submits = draws = multiDrawEntries = pipelines = uniforms = passes = 0;
	}
}
