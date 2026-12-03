package dev.tz4i.metalmc.terrain;

import org.joml.Matrix4f;
import org.joml.Matrix4fc;

/**
 * The camera Sodium used for this frame's terrain, captured from
 * {@code RenderSectionManager.renderLayer} so Metal draws with exactly the same transform.
 * Render thread only.
 */
public final class TerrainCamera {
	private static final Matrix4f PROJECTION = new Matrix4f();
	private static final Matrix4f MODEL_VIEW = new Matrix4f();
	private static double x;
	private static double y;
	private static double z;
	private static boolean valid;

	private TerrainCamera() {
	}

	public static void capture(Matrix4fc projection, Matrix4fc modelView, double cameraX, double cameraY, double cameraZ) {
		PROJECTION.set(projection);
		MODEL_VIEW.set(modelView);
		x = cameraX;
		y = cameraY;
		z = cameraZ;
		valid = true;
	}

	/** True if Sodium rendered terrain since the last {@link #consume()}. */
	public static boolean isValid() {
		return valid;
	}

	/** Marks this frame's capture as used, so a frame without Sodium terrain doesn't reuse stale matrices. */
	public static void consume() {
		valid = false;
	}

	public static Matrix4fc projection() {
		return PROJECTION;
	}

	public static Matrix4fc modelView() {
		return MODEL_VIEW;
	}

	public static double x() {
		return x;
	}

	public static double y() {
		return y;
	}

	public static double z() {
		return z;
	}
}
