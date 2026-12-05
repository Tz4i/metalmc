package dev.tz4i.metalmc.render;

/**
 * Smoothed per-frame timings of the Metal terrain path, for the stats HUD. Render thread only.
 * Each value is an exponential moving average (about the last 30 frames), in milliseconds.
 */
public final class FrameTimings {
	private static final float SMOOTHING = 1.0f / 30.0f;

	static float prep;
	static float sync;
	static float encode;
	/** Render-thread time of starting the pass early (sky encode, draw list copy); also part of encode. */
	static float begin;
	/** Worker-thread terrain encode time, and how long the flush had to wait for the worker. */
	static float worker;
	static float workerWait;
	static float waitGpu;
	static float composite;
	static float gpu;
	/** Whole translucent path on the CPU: GL depth copy + prepare + encode + wait + composite. */
	static float translucent;
	static float translucentGpu;

	private FrameTimings() {
	}

	static float smooth(float average, float sample) {
		return average + (sample - average) * SMOOTHING;
	}

	static float millisSince(long startNanos) {
		return (System.nanoTime() - startNanos) / 1.0e6f;
	}

	/** CPU-side costs of the Metal terrain path, then the GPU's own execution time. */
	public static String shortLine() {
		return String.format("cpu ms: prep %.2f sync %.2f enc %.2f wait %.2f comp %.2f trans %.2f | gpu %.2f + %.2f"
				+ " | worker %.2f (waited %.2f)",
				prep, sync, encode, waitGpu, composite, translucent, gpu, translucentGpu, worker, workerWait);
	}
}
