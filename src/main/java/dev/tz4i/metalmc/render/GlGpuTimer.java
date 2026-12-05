package dev.tz4i.metalmc.render;

import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL33;

/**
 * GPU time OpenGL spends on the level (LevelRenderer.renderLevel plus Metal's end-of-frame composite), measured
 * with GL timer queries (results read a few frames later, never waited for). In OpenGL mode this is the whole
 * world's GPU time, to compare with Metal's; in Metal mode it is only what OpenGL still does there.
 * Render thread only.
 */
public final class GlGpuTimer {
	private static final int SLOTS = 4;
	private static int[] queries;
	private static final boolean[] pending = new boolean[SLOTS];
	private static int next;
	private static boolean running;
	private static float millis;

	private GlGpuTimer() {
	}

	public static void begin() {
		if (running) {
			return;
		}
		if (queries == null) {
			queries = new int[SLOTS];
			GL15.glGenQueries(queries);
		}
		for (int i = 0; i < SLOTS; i++) {
			if (pending[i] && GL15.glGetQueryObjecti(queries[i], GL15.GL_QUERY_RESULT_AVAILABLE) != 0) {
				long nanos = GL33.glGetQueryObjecti64(queries[i], GL15.GL_QUERY_RESULT);
				millis = FrameTimings.smooth(millis, nanos / 1.0e6f);
				pending[i] = false;
			}
		}
		if (pending[next]) {
			return;   // the GPU is far behind: skip this frame rather than wait
		}
		GL15.glBeginQuery(GL33.GL_TIME_ELAPSED, queries[next]);
		running = true;
	}

	public static void end() {
		if (!running) {
			return;
		}
		GL15.glEndQuery(GL33.GL_TIME_ELAPSED);
		pending[next] = true;
		next = (next + 1) % SLOTS;
		running = false;
	}

	public static float millis() {
		return millis;
	}
}
