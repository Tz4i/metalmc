package dev.tz4i.metalmc.render;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;

/**
 * Small performance overlay in the top-left corner, so FPS can be measured without the (expensive)
 * F3 screen. Toggled with K; hidden while F3 or F1 is active. Render thread only.
 */
public final class StatsHud {
	private static boolean visible = true;
	private static long lastFrameNanos;
	private static float frameMillis;

	private StatsHud() {
	}

	public static boolean toggle() {
		visible = !visible;
		return visible;
	}

	public static void render(GuiGraphics graphics) {
		// Frame time = time between consecutive HUD renders (one per frame), smoothed.
		long now = System.nanoTime();
		if (lastFrameNanos != 0) {
			frameMillis = FrameTimings.smooth(frameMillis, (now - lastFrameNanos) / 1.0e6f);
		}
		lastFrameNanos = now;

		Minecraft mc = Minecraft.getInstance();
		if (!visible || mc.options.renderDebug || mc.options.hideGui) {
			return;
		}

		boolean metal = MetalOverlay.mode() == MetalOverlay.Mode.METAL && !MetalOverlay.hasFailed();
		String[] lines = {
				String.format("FPS %d | frame %.2f ms", mc.getFps(), frameMillis),
				metal
						? String.format("Terrain: Metal | %d sections / %d draws | sync: %s",
								MetalOverlay.lastSectionCount(), MetalOverlay.lastDrawCount(),
								MetalOverlay.syncMode().label())
						: "Terrain: " + (MetalOverlay.hasFailed() ? "OpenGL (Metal FAILED, see log)" : MetalOverlay.mode().label()),
				metal ? FrameTimings.shortLine() : "",
		};

		Font font = mc.font;
		int width = 0;
		for (String line : lines) {
			width = Math.max(width, font.width(line));
		}
		int lineHeight = font.lineHeight + 1;
		graphics.fill(2, 2, 6 + width, 4 + lineHeight * lines.length, 0x90000000);
		for (int i = 0; i < lines.length; i++) {
			graphics.drawString(font, lines[i], 4, 4 + i * lineHeight, 0xFFFFFFFF, false);
		}
	}
}
