package dev.tz4i.metalmc.render;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;

import dev.tz4i.metalmc.MetalMC;
import dev.tz4i.metalmc.MetalNative;

import net.minecraft.client.Minecraft;

import org.lwjgl.opengl.GL11;

/**
 * Milestone 2: each frame Metal renders a test triangle into a shared IOSurface, and OpenGL
 * blends that image over the world (before the hand and GUI are drawn).
 *
 * Runs on the render thread only. Any error turns the overlay off for the rest of the session
 * and the game carries on with plain OpenGL.
 */
public final class MetalOverlay {
	private static final long START_NANOS = System.nanoTime();

	private static long frame;
	private static int glTexture;
	private static GlComposite composite;
	private static int width;
	private static int height;
	private static boolean failed;

	private MetalOverlay() {
	}

	/** Called at the end of world rendering (Fabric WorldRenderEvents.LAST). */
	public static void renderFrame() {
		if (failed || !MetalMC.isMetalActive()) {
			return;
		}
		RenderSystem.assertOnRenderThread();
		try {
			RenderTarget target = Minecraft.getInstance().getMainRenderTarget();
			ensureResources(target.width, target.height);

			float time = (System.nanoTime() - START_NANOS) / 1.0e9f;
			String error = MetalNative.nativeFrameDrawTest(frame, time);
			if (error != null) {
				throw new IllegalStateException(error);
			}

			target.bindWrite(true);
			composite.draw(glTexture);
		} catch (Throwable t) {
			failed = true;
			MetalMC.LOGGER.error("Metal overlay failed; turning it off for this session (game continues on OpenGL)", t);
		}
	}

	private static void ensureResources(int w, int h) throws IOException {
		if (frame == 0) {
			frame = MetalNative.nativeFrameCreate(MetalMC.device(), readResource("/metalmc/shaders/test_triangle.metal"));
			glTexture = GL11.glGenTextures();
			composite = new GlComposite(
					readResource("/metalmc/shaders/composite.vsh"),
					readResource("/metalmc/shaders/composite.fsh"));
			MetalMC.LOGGER.info("Metal overlay created (test shader compiled, GL composite ready)");
		}
		if (w != width || h != height) {
			MetalNative.nativeFrameResize(frame, w, h);
			int err = MetalNative.nativeFrameAttachGL(frame, glTexture);
			if (err != 0) {
				throw new IllegalStateException("CGLTexImageIOSurface2D failed with error " + err);
			}
			width = w;
			height = h;
			MetalMC.LOGGER.info("Metal overlay IOSurface is now {}x{}", w, h);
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
