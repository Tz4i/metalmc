package dev.tz4i.metalmc.render;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.vertex.VertexConsumer;

import dev.tz4i.metalmc.MetalMC;

import net.fabricmc.loader.api.FabricLoader;

import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.Resource;

import org.joml.Matrix4f;

/**
 * Debug hologram, shown while its key (H) is held: the MetalMC icon as a projected field of dots in the middle
 * of the screen, rings of shimmering dots, and three rings of live debug text circling it. Drawn with the GUI's
 * own batched quads and text (two flushes per frame, only while visible). Render thread only.
 */
public final class Hologram {
	private static final long OPEN_NANOS = 280_000_000L;
	private static final long CLOSE_NANOS = 160_000_000L;
	private static final long TEXT_REFRESH_NANOS = 250_000_000L;
	/** Sampling grid of the icon (cells per side). */
	private static final int LOGO_GRID = 40;
	private static final int CYAN = 0x7FE6FF;
	private static final int DEEP_BLUE = 0x2A6CFF;
	private static final String SEPARATOR = "  ·  ";

	private static KeyMapping key;
	private static boolean shown;
	private static long changeNanos;
	private static float openLevel;   // 0 closed .. 1 open, at the last state change
	private static long lastTextNanos;
	private static final String[] ringText = new String[3];

	/** Icon dots: x, y in -1..1, brightness 0..1, and the (brightened) color. Null until loaded, empty if missing. */
	private static float[] logoDots;
	private static int[] logoColors;
	private static String deviceName = "?";
	private static String deviceFamily = "?";
	private static boolean metal3;

	private Hologram() {
	}

	public static void setKey(KeyMapping hologramKey, String deviceInfo) {
		key = hologramKey;
		Matcher name = Pattern.compile("name=\"([^\"]*)\"").matcher(deviceInfo);
		if (name.find()) {
			deviceName = name.group(1);
		}
		Matcher family = Pattern.compile("family=(\\w+)").matcher(deviceInfo);
		if (family.find()) {
			deviceFamily = family.group(1);
		}
		metal3 = deviceInfo.contains("metal3=yes");
	}

	public static void render(GuiGraphics graphics) {
		Minecraft mc = Minecraft.getInstance();
		boolean held = key != null && key.isDown() && !mc.options.hideGui && mc.screen == null;
		long now = System.nanoTime();
		float level = level(now);
		if (held != shown) {
			openLevel = level;
			changeNanos = now;
			shown = held;
			if (held) {
				lastTextNanos = 0;
			}
		}
		level = level(now);
		if (level <= 0.0f) {
			return;
		}
		if (logoDots == null) {
			loadLogo(mc);
		}
		if (now - lastTextNanos > TEXT_REFRESH_NANOS) {
			lastTextNanos = now;
			refreshText(mc);
		}

		float ease = 1.0f - (1.0f - level) * (1.0f - level) * (1.0f - level);
		float alpha = ease;
		// Projector "switching on": flicker during the opening.
		if (shown && now - changeNanos < OPEN_NANOS * 3 / 2) {
			alpha *= 0.55f + 0.45f * hash((int) (now / 33_000_000L), 7);
		}
		float seconds = (now % 3_600_000_000_000L) / 1.0e9f;

		float cx = graphics.guiWidth() / 2.0f;
		float cy = graphics.guiHeight() / 2.0f;
		float radius = Math.min(graphics.guiWidth(), graphics.guiHeight()) * 0.44f * (0.7f + 0.3f * ease);

		graphics.pose().pushPose();
		graphics.pose().translate(0.0f, 0.0f, 400.0f);
		Matrix4f matrix = graphics.pose().last().pose();
		float a = alpha;
		graphics.drawManaged(() -> drawShapes(graphics.bufferSource().getBuffer(RenderType.guiOverlay()), matrix,
				cx, cy, radius, a, seconds));
		graphics.drawManaged(() -> drawText(graphics, mc.font, matrix, cx, cy, radius, a, seconds));
		graphics.pose().popPose();
	}

	/** 0..1, animated toward 1 while shown and toward 0 after release. */
	private static float level(long now) {
		if (shown) {
			return Math.min(1.0f, openLevel + (now - changeNanos) / (float) OPEN_NANOS);
		}
		return Math.max(0.0f, openLevel - (now - changeNanos) / (float) CLOSE_NANOS);
	}

	private static void drawShapes(VertexConsumer vc, Matrix4f m, float cx, float cy, float r, float alpha, float t) {
		// Dim the world behind it, then a soft blue glow around the icon.
		disc(vc, m, cx, cy, r * 1.12f, argb(0.55f * alpha, 0x02040A), argb(0.0f, 0x02040A), 72);
		disc(vc, m, cx, cy, r * 0.52f, argb(0.22f * alpha, DEEP_BLUE), argb(0.0f, DEEP_BLUE), 72);

		// Radial dot field around the icon (aligned spokes, smaller and fainter outward, twinkling).
		int spokes = 120;
		float spin = t * 0.05f;
		for (int ring = 0; ring < 9; ring++) {
			float rr = r * (0.37f + ring * 0.016f);
			float size = r * (0.0085f - ring * 0.0006f);
			for (int i = 0; i < spokes; i++) {
				float twinkle = 0.5f + 0.5f * (float) Math.sin(t * 2.3f + hash(i, ring) * 6.283f);
				float strength = (1.0f - ring / 9.0f) * (0.35f + 0.65f * twinkle);
				if (hash(i * 31 + ring, 3) < 0.18f) {
					continue;
				}
				double angle = spin + i * (Math.PI * 2.0 / spokes);
				dot(vc, m, cx + (float) Math.sin(angle) * rr, cy - (float) Math.cos(angle) * rr, size,
						argb(alpha * strength * 0.9f, ring < 3 ? CYAN : DEEP_BLUE));
			}
		}

		// Thin circles with tick marks between the text rings, and a dashed outer ring.
		circle(vc, m, cx, cy, r * 0.535f, 0.6f, argb(0.55f * alpha, CYAN));
		circle(vc, m, cx, cy, r * 0.715f, 0.6f, argb(0.45f * alpha, CYAN));
		circle(vc, m, cx, cy, r * 0.885f, 0.6f, argb(0.35f * alpha, CYAN));
		ticks(vc, m, cx, cy, r * 0.715f, 72, -t * 0.08f, r * 0.018f, argb(0.6f * alpha, CYAN));
		ticks(vc, m, cx, cy, r * 0.885f, 120, t * 0.05f, r * 0.012f, argb(0.45f * alpha, CYAN));
		dashes(vc, m, cx, cy, r * 1.0f, r * 0.012f, t * 0.12f, argb(0.7f * alpha, CYAN));
		dashes(vc, m, cx, cy, r * 1.03f, r * 0.006f, -t * 0.07f, argb(0.4f * alpha, DEEP_BLUE));

		// The icon as halftone dots, with a scan band sweeping down it.
		if (logoDots != null && logoDots.length > 0) {
			float logoRadius = r * 0.33f;
			float scanY = ((t / 2.4f) % 1.0f) * 2.6f - 1.3f;
			float cell = logoRadius * 2.0f / LOGO_GRID;
			for (int i = 0; i < logoColors.length; i++) {
				float x = logoDots[i * 3];
				float y = logoDots[i * 3 + 1];
				float bright = logoDots[i * 3 + 2];
				float scan = Math.max(0.0f, 1.0f - Math.abs(y - scanY) * 6.0f);
				float flicker = 0.85f + 0.15f * (float) Math.sin(t * 9.0f + hash(i, 11) * 6.283f);
				float size = cell * (0.22f + 0.30f * bright) * (1.0f + scan * 0.35f);
				int color = mix(logoColors[i], 0xFFFFFF, scan * 0.6f);
				dot(vc, m, cx + x * logoRadius, cy + y * logoRadius, size,
						argb(alpha * Math.min(1.0f, (0.55f + 0.45f * bright) * flicker + scan * 0.4f), color));
			}
		}
	}

	private static void drawText(GuiGraphics graphics, Font font, Matrix4f m, float cx, float cy, float r, float alpha,
			float t) {
		MultiBufferSource buffers = graphics.bufferSource();
		float[] radii = { 0.625f, 0.80f, 0.955f };
		float[] speeds = { 0.16f, -0.11f, 0.075f };
		float[] strength = { 1.0f, 0.9f, 0.8f };
		for (int i = 0; i < 3; i++) {
			if (ringText[i] != null) {
				ringText(font, buffers, m, cx, cy, r * radii[i] - font.lineHeight / 2.0f, ringText[i], t * speeds[i],
						alpha * strength[i]);
			}
		}
	}

	/**
	 * Writes the text clockwise around a circle, upright along it, repeated (scaled to fit) so it closes the ring.
	 * `radius` is the text's baseline circle.
	 */
	private static void ringText(Font font, MultiBufferSource buffers, Matrix4f m, float cx, float cy, float radius,
			String text, float rotation, float alpha) {
		int color = argb(alpha, CYAN);
		if ((color >>> 24) < 5) {
			return;   // Font treats an almost-zero alpha as opaque
		}
		String unit = text + SEPARATOR;
		float unitWidth = font.width(unit);
		float circumference = (float) (Math.PI * 2.0 * radius);
		int copies = Math.max(1, Math.round(circumference / unitWidth));
		float scale = Math.max(0.7f, Math.min(1.25f, circumference / (copies * unitWidth)));
		if (copies * unitWidth * scale > circumference) {
			copies = Math.max(1, (int) (circumference / (unitWidth * scale)));
		}
		float slot = (float) (Math.PI * 2.0 / copies);
		for (int copy = 0; copy < copies; copy++) {
			double angle = rotation + copy * slot;
			for (int i = 0; i < unit.length(); i++) {
				String glyph = String.valueOf(unit.charAt(i));
				float w = font.width(glyph) * scale;
				if (unit.charAt(i) != ' ') {
					Matrix4f glyphMatrix = new Matrix4f(m)
							.translate(cx, cy, 0.0f)
							.rotateZ((float) (angle + w / 2.0f / radius))
							.translate(0.0f, -radius, 0.0f)
							.scale(scale, scale, 1.0f);
					font.drawInBatch(glyph, -font.width(glyph) / 2.0f, -font.lineHeight + 1.0f, color, false,
							glyphMatrix, buffers, Font.DisplayMode.NORMAL, 0, LightTexture.FULL_BRIGHT);
				}
				angle += w / radius;
			}
		}
	}

	private static void refreshText(Minecraft mc) {
		String version = FabricLoader.getInstance().getModContainer(MetalMC.MOD_ID)
				.map(c -> c.getMetadata().getVersion().getFriendlyString()).orElse("?");
		boolean metal = MetalOverlay.mode() == MetalOverlay.Mode.METAL && !MetalOverlay.hasFailed();
		String renderer = MetalOverlay.hasFailed() ? "METAL FAILED, OPENGL" : metal ? "RENDERING: METAL" : "RENDERING: OPENGL";
		ringText[0] = "METALMC " + version + SEPARATOR + deviceName.toUpperCase() + SEPARATOR + "FAMILY "
				+ deviceFamily.toUpperCase() + (metal3 ? SEPARATOR + "METAL 3" : "") + SEPARATOR + renderer + SEPARATOR
				+ "GRAPHICS: " + mc.options.graphicsMode().get().name();
		ringText[1] = String.format("FPS %d%sFRAME %.2f MS%sCPU %.2f MS%sSWAP %.2f MS%sP99 %.1f MS%s%s",
				mc.getFps(), SEPARATOR, StatsHud.frameMillis(), SEPARATOR,
				Math.max(0.0f, StatsHud.frameMillis() - StatsHud.swapMillis()), SEPARATOR, StatsHud.swapMillis(),
				SEPARATOR, StatsHud.p99Millis(), SEPARATOR,
				metal ? String.format("METAL GPU %.2f MS", FrameTimings.gpu + FrameTimings.translucentGpu)
						: String.format("GL GPU %.2f MS", GlGpuTimer.millis()));
		ringText[2] = metal
				? String.format("%d SECTIONS%s%d + %d TERRAIN DRAWS%s%.2fM TRIANGLES%s%d WORLD DRAWS%sOPENGL FROM: %s",
						MetalOverlay.lastSectionCount(), SEPARATOR, MetalOverlay.lastDrawCount(),
						MetalOverlay.lastTranslucentDrawCount(), SEPARATOR, MetalOverlay.lastTriangleCount() / 1.0e6,
						SEPARATOR, MetalOverlay.lastWorldDrawCount(), SEPARATOR,
						MetalOverlay.lastFlushReason().toUpperCase())
				: "TERRAIN: SODIUM (OPENGL)" + SEPARATOR + "PRESS O FOR METAL";
	}

	/** Samples the mod icon into halftone dots (skipping its dark background tile and outlines). */
	private static void loadLogo(Minecraft mc) {
		logoDots = new float[0];
		logoColors = new int[0];
		Optional<Resource> resource = mc.getResourceManager().getResource(new ResourceLocation(MetalMC.MOD_ID, "icon.png"));
		if (resource.isEmpty()) {
			return;
		}
		try (InputStream in = resource.get().open(); NativeImage image = NativeImage.read(in)) {
			List<float[]> dots = new ArrayList<>();
			List<Integer> colors = new ArrayList<>();
			int w = image.getWidth();
			int h = image.getHeight();
			for (int gy = 0; gy < LOGO_GRID; gy++) {
				for (int gx = 0; gx < LOGO_GRID; gx++) {
					int px = (int) ((gx + 0.5f) * w / LOGO_GRID);
					int py = (int) ((gy + 0.5f) * h / LOGO_GRID);
					int abgr = image.getPixelRGBA(px, py);
					int red = abgr & 0xFF;
					int green = (abgr >> 8) & 0xFF;
					int blue = (abgr >> 16) & 0xFF;
					int alpha = abgr >>> 24;
					float luma = (0.299f * red + 0.587f * green + 0.114f * blue) / 255.0f;
					if (alpha < 128 || luma < 0.2f) {
						continue;
					}
					dots.add(new float[] { (gx + 0.5f) / LOGO_GRID * 2.0f - 1.0f, (gy + 0.5f) / LOGO_GRID * 2.0f - 1.0f,
							Math.min(1.0f, luma * 1.3f) });
					// Keep the icon's own hues, pushed toward the hologram's light blue and brightened.
					int rgb = (red << 16) | (green << 8) | blue;
					colors.add(mix(brighten(rgb, 1.35f), CYAN, 0.3f));
				}
			}
			logoDots = new float[dots.size() * 3];
			logoColors = new int[colors.size()];
			for (int i = 0; i < dots.size(); i++) {
				System.arraycopy(dots.get(i), 0, logoDots, i * 3, 3);
				logoColors[i] = colors.get(i);
			}
		} catch (Exception e) {
			MetalMC.LOGGER.warn("Hologram: could not load the icon", e);
		}
	}

	// --- shapes (GUI overlay quads: counter-clockwise on screen, like GuiGraphics.fill) ---

	private static void dot(VertexConsumer vc, Matrix4f m, float x, float y, float size, int color) {
		float h = size / 2.0f;
		vc.vertex(m, x - h, y - h, 0.0f).color(color).endVertex();
		vc.vertex(m, x - h, y + h, 0.0f).color(color).endVertex();
		vc.vertex(m, x + h, y + h, 0.0f).color(color).endVertex();
		vc.vertex(m, x + h, y - h, 0.0f).color(color).endVertex();
	}

	/** Ring segment from angle a0 to a1 (clockwise from the top) between radii r0 < r1. */
	private static void segment(VertexConsumer vc, Matrix4f m, float cx, float cy, float r0, float r1, double a0,
			double a1, int innerColor, int outerColor) {
		float s0 = (float) Math.sin(a0), c0 = (float) Math.cos(a0);
		float s1 = (float) Math.sin(a1), c1 = (float) Math.cos(a1);
		vc.vertex(m, cx + s0 * r1, cy - c0 * r1, 0.0f).color(outerColor).endVertex();
		vc.vertex(m, cx + s0 * r0, cy - c0 * r0, 0.0f).color(innerColor).endVertex();
		vc.vertex(m, cx + s1 * r0, cy - c1 * r0, 0.0f).color(innerColor).endVertex();
		vc.vertex(m, cx + s1 * r1, cy - c1 * r1, 0.0f).color(outerColor).endVertex();
	}

	/** Filled circle fading from centerColor to edgeColor. */
	private static void disc(VertexConsumer vc, Matrix4f m, float cx, float cy, float r, int centerColor, int edgeColor,
			int segments) {
		for (int i = 0; i < segments; i++) {
			segment(vc, m, cx, cy, 0.0f, r, i * Math.PI * 2.0 / segments, (i + 1) * Math.PI * 2.0 / segments,
					centerColor, edgeColor);
		}
	}

	private static void circle(VertexConsumer vc, Matrix4f m, float cx, float cy, float r, float width, int color) {
		int segments = 128;
		for (int i = 0; i < segments; i++) {
			segment(vc, m, cx, cy, r - width / 2.0f, r + width / 2.0f, i * Math.PI * 2.0 / segments,
					(i + 1) * Math.PI * 2.0 / segments, color, color);
		}
	}

	private static void ticks(VertexConsumer vc, Matrix4f m, float cx, float cy, float r, int count, float rotation,
			float length, int color) {
		for (int i = 0; i < count; i++) {
			double a = rotation + i * Math.PI * 2.0 / count;
			float len = i % 6 == 0 ? length * 2.0f : length;
			double halfWidth = 0.35 / r;
			segment(vc, m, cx, cy, r - len / 2.0f, r + len / 2.0f, a - halfWidth, a + halfWidth, color, color);
		}
	}

	/** Dashed ring: long and short arcs. */
	private static void dashes(VertexConsumer vc, Matrix4f m, float cx, float cy, float r, float width, float rotation,
			int color) {
		int count = 24;
		for (int i = 0; i < count; i++) {
			double start = rotation + i * Math.PI * 2.0 / count;
			double length = (i % 3 == 0 ? 0.6 : 0.25) * Math.PI * 2.0 / count;
			int pieces = 6;
			for (int p = 0; p < pieces; p++) {
				segment(vc, m, cx, cy, r - width / 2.0f, r + width / 2.0f, start + length * p / pieces,
						start + length * (p + 1) / pieces, color, color);
			}
		}
	}

	// --- colors ---

	private static int argb(float alpha, int rgb) {
		int a = Math.max(0, Math.min(255, Math.round(alpha * 255.0f)));
		return (a << 24) | (rgb & 0xFFFFFF);
	}

	private static int mix(int rgb0, int rgb1, float t) {
		int r = Math.round(((rgb0 >> 16) & 0xFF) * (1 - t) + ((rgb1 >> 16) & 0xFF) * t);
		int g = Math.round(((rgb0 >> 8) & 0xFF) * (1 - t) + ((rgb1 >> 8) & 0xFF) * t);
		int b = Math.round((rgb0 & 0xFF) * (1 - t) + (rgb1 & 0xFF) * t);
		return (r << 16) | (g << 8) | b;
	}

	private static int brighten(int rgb, float factor) {
		int r = Math.min(255, Math.round(((rgb >> 16) & 0xFF) * factor));
		int g = Math.min(255, Math.round(((rgb >> 8) & 0xFF) * factor));
		int b = Math.min(255, Math.round((rgb & 0xFF) * factor));
		return (r << 16) | (g << 8) | b;
	}

	/** Stable pseudo-random 0..1 for a pair of ints. */
	private static float hash(int a, int b) {
		int h = a * 0x27D4EB2D ^ b * 0x165667B1;
		h ^= h >>> 15;
		h *= 0x2C1B3C6D;
		h ^= h >>> 12;
		return (h & 0xFFFFFF) / (float) 0x1000000;
	}
}
