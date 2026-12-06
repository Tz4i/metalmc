package dev.tz4i.metalmc.backend;

import dev.tz4i.metalmc.MetalMC;

import net.fabricmc.loader.api.FabricLoader;

/**
 * Development-only frame statistics, logged every 5 seconds (dev environment or -Dmetalmc.stats=true): where a frame's
 * time goes on the render thread and how many backend calls it makes.
 */
final class MetalStats {
	static final boolean ENABLED = Boolean.getBoolean("metalmc.stats") || FabricLoader.getInstance().isDevelopmentEnvironment();

	static long submitWaitNanos;
	static long fenceWaitNanos;
	static long acquireNanos;
	static long presentNanos;
	static int submits;
	static int draws;
	static int multiDrawEntries;
	static int pipelines;
	static int uniforms;
	static int passes;

	private static int frames;
	private static long windowStart = System.nanoTime();

	private MetalStats() {
	}

	/** Called once per presented frame. */
	static void frame() {
		frames++;
		long now = System.nanoTime();
		long elapsed = now - windowStart;
		if (elapsed < 5_000_000_000L) {
			return;
		}
		double perFrameMs = elapsed / 1e6 / frames;
		double gpuMs = dev.tz4i.metalmc.MetalNative.nativeStatsTake(false) / 1e6 / frames;
		long encoders = dev.tz4i.metalmc.MetalNative.nativeStatsTake(true) / frames;
		MetalMC.LOGGER.info(String.format(
				"[stats] %.0f FPS, frame %.2f ms, GPU %.2f ms, %d render encoders: submit wait %.2f ms, fence wait %.2f ms, drawable wait %.2f ms, present %.2f ms | per frame: %d submits, %d passes, "
						+ "%d pipelines, %d uniforms, %d draws, %d multi-draw entries",
				frames * 1e9 / elapsed, perFrameMs, gpuMs, encoders, submitWaitNanos / 1e6 / frames, fenceWaitNanos / 1e6 / frames, acquireNanos / 1e6 / frames, presentNanos / 1e6 / frames,
				submits / frames, passes / frames, pipelines / frames, uniforms / frames, draws / frames, multiDrawEntries / frames));
		String trace = dev.tz4i.metalmc.MetalNative.nativeTraceTake();
		if (trace != null && Boolean.getBoolean("metalmc.trace")) {
			MetalMC.LOGGER.info("[trace] one frame:\n{}", trace);
		}
		frames = 0;
		windowStart = now;
		submitWaitNanos = fenceWaitNanos = acquireNanos = presentNanos = 0;
		submits = draws = multiDrawEntries = pipelines = uniforms = passes = 0;
	}
}
