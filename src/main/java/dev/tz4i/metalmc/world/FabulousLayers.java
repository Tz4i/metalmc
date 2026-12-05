package dev.tz4i.metalmc.world;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.GlStateManager;

import dev.tz4i.metalmc.mixin.world.LevelRendererFabulousAccessor;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.PostChain;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL30;

/**
 * Fabulous graphics (milestone 8.7). Minecraft draws the world into six framebuffers (main, translucent, item
 * entities, particles, weather, clouds) and merges them with its "transparency" post effect. While Metal takes
 * a Fabulous frame, draws are captured with the layer of the framebuffer they target, and OpenGL's own work on
 * those layers (clearing them, copying the main depth into them, the merge) is skipped: Metal draws and merges
 * the layers itself. If OpenGL has to draw part of the frame after all (a draw Metal can't take), Metal merges
 * what it has into the main image and the skipped clears/copies are replayed, so OpenGL can go on as usual.
 * Render thread only.
 */
public final class FabulousLayers {
	public static final int MAIN = 0;
	public static final int TRANSLUCENT = 1;
	public static final int ITEM_ENTITY = 2;
	public static final int PARTICLES = 3;
	public static final int WEATHER = 4;
	public static final int CLOUDS = 5;
	public static final int COUNT = 6;
	private static final String[] NAMES = { "main", "translucent", "items", "particles", "weather", "clouds" };

	/** Layers on-chip in the main pass (milestone 8.8) or in separate images (8.7); key I, for comparison. */
	private static boolean onChip = !"false".equals(System.getProperty("metalmc.fabulousOnChip"));

	public static boolean toggleOnChip() {
		onChip = !onChip;
		return onChip;
	}

	/** The native fabulousMode parameter: 0 = not Fabulous, 1 = layers in images, 2 = layers on-chip. */
	public static int nativeMode(boolean fabulous) {
		return !fabulous ? 0 : onChip ? 2 : 1;
	}

	/** This frame's Metal pass takes the Fabulous layers. */
	private static boolean active;
	/** Layers whose clear / depth copy OpenGL skipped this frame (bit per layer). */
	private static int skippedClears;
	private static int skippedDepthCopies;
	private static final int[] drawCounts = new int[COUNT];
	private static final int[] lastDrawCounts = new int[COUNT];
	private static boolean lastActive;

	private FabulousLayers() {
	}

	/**
	 * Metal starts a frame's pass. Returns true if the frame is a Fabulous one that Metal can take
	 * (Minecraft's transparency targets exist).
	 */
	public static boolean begin() {
		active = Minecraft.useShaderTransparency() && Minecraft.getInstance().levelRenderer.getTranslucentTarget() != null;
		skippedClears = 0;
		skippedDepthCopies = 0;
		java.util.Arrays.fill(drawCounts, 0);
		return active;
	}

	/** Metal's pass is drawn (or dropped): from now on OpenGL handles its layers itself again. */
	public static void end() {
		if (active) {
			System.arraycopy(drawCounts, 0, lastDrawCounts, 0, COUNT);
		}
		lastActive = active;
		active = false;
	}

	/** A frame that never reached its flush: forget its state without touching the HUD numbers. */
	public static void abandon() {
		active = false;
	}

	public static boolean isActive() {
		return active;
	}

	/** The layer the bound framebuffer belongs to (main is 0 even outside Fabulous frames), or -1. */
	public static int layerOfFramebuffer(int framebuffer) {
		if (framebuffer == Minecraft.getInstance().getMainRenderTarget().frameBufferId) {
			return MAIN;
		}
		if (active) {
			for (int layer = TRANSLUCENT; layer < COUNT; layer++) {
				RenderTarget target = target(layer);
				if (target != null && target.frameBufferId == framebuffer) {
					return layer;
				}
			}
		}
		return -1;
	}

	static void countDraw(int layer) {
		drawCounts[layer]++;
	}

	/** RenderTarget.clear: skipped for a layer target while Metal takes the frame. */
	public static boolean skipClear(RenderTarget target) {
		int layer = active ? layerOf(target) : -1;
		if (layer <= MAIN) {
			return false;
		}
		skippedClears |= 1 << layer;
		return true;
	}

	/** RenderTarget.copyDepthFrom(main): skipped for a layer target while Metal takes the frame. */
	public static boolean skipDepthCopy(RenderTarget target, RenderTarget from) {
		int layer = active && from == Minecraft.getInstance().getMainRenderTarget() ? layerOf(target) : -1;
		if (layer <= MAIN) {
			return false;
		}
		skippedDepthCopies |= 1 << layer;
		return true;
	}

	/** PostChain.process: Minecraft's layer merge is skipped while Metal takes the frame (Metal merges). */
	public static boolean skipMerge(PostChain chain) {
		return active && chain == ((LevelRendererFabulousAccessor) Minecraft.getInstance().levelRenderer).metalmc$getTransparencyChain();
	}

	/**
	 * After a mid-frame flush (Metal merged its layers into the main image, depth included): clear the layer
	 * targets and copy the main depth into them as OpenGL would have done, so OpenGL draws the rest of the
	 * frame's layers correctly. Keeps the framebuffer bindings and viewport.
	 */
	public static void replaySkipped(int clears, int depthCopies) {
		if ((clears | depthCopies) == 0) {
			return;
		}
		int drawFramebuffer = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
		int readFramebuffer = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
		GL11.glGetIntegerv(GL11.GL_VIEWPORT, VIEWPORT);
		RenderTarget main = Minecraft.getInstance().getMainRenderTarget();
		for (int layer = TRANSLUCENT; layer < COUNT; layer++) {
			RenderTarget target = target(layer);
			if (target == null) {
				continue;
			}
			if ((clears & (1 << layer)) != 0) {
				target.clear(Minecraft.ON_OSX);
			}
			if ((depthCopies & (1 << layer)) != 0) {
				target.copyDepthFrom(main);
			}
		}
		GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, drawFramebuffer);
		GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, readFramebuffer);
		GlStateManager._viewport(VIEWPORT[0], VIEWPORT[1], VIEWPORT[2], VIEWPORT[3]);
	}

	private static final int[] VIEWPORT = new int[4];

	public static int skippedClears() {
		return skippedClears;
	}

	public static int skippedDepthCopies() {
		return skippedDepthCopies;
	}

	/** For the HUD: the last Fabulous frame's draws per layer, or null if the last frame wasn't one. */
	public static String lastSummary() {
		if (!lastActive) {
			return null;
		}
		StringBuilder s = new StringBuilder(onChip ? "(I: on-chip) " : "(I: images) ");
		for (int layer = 0; layer < COUNT; layer++) {
			if (layer > 0) {
				s.append(' ');
			}
			s.append(NAMES[layer]).append(' ').append(lastDrawCounts[layer]);
		}
		return s.toString();
	}

	private static int layerOf(RenderTarget target) {
		for (int layer = TRANSLUCENT; layer < COUNT; layer++) {
			if (target(layer) == target) {
				return layer;
			}
		}
		return -1;
	}

	private static RenderTarget target(int layer) {
		LevelRenderer level = Minecraft.getInstance().levelRenderer;
		return switch (layer) {
			case TRANSLUCENT -> level.getTranslucentTarget();
			case ITEM_ENTITY -> level.getItemEntityTarget();
			case PARTICLES -> level.getParticlesTarget();
			case WEATHER -> level.getWeatherTarget();
			case CLOUDS -> level.getCloudsTarget();
			default -> null;
		};
	}
}
