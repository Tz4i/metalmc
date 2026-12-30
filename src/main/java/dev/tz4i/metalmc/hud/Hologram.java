package dev.tz4i.metalmc.hud;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;

import dev.tz4i.metalmc.MetalMC;
import dev.tz4i.metalmc.backend.MetalStats;

import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.loader.api.FabricLoader;

import net.minecraft.client.DeltaTracker;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;

import org.joml.Matrix3x2f;
import org.joml.Matrix3x2fc;
import org.jspecify.annotations.Nullable;

/**
 * Debug hologram, shown while its key (H) is held: the MetalMC icon as a field of halftone dots in the middle of the
 * screen, rings of shimmering dots, and three rings of live backend statistics circling it. The shapes are one GUI
 * element (colored quads through the GUI pipeline); the text is ordinary GUI text, one glyph per rotated pose.
 * Render thread only.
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

	/** Icon dots: x, y in -1..1 and brightness 0..1, plus the (brightened) color. Null until loaded, empty if missing. */
	private static float[] logoDots;
	private static int[] logoColors;
	private static String deviceName = "?";
	private static String deviceFamily = "?";
	private static boolean metal3;

	private Hologram() {
	}

	/** Registers the key (H, under MetalMC in the controls) and the HUD element. */
	public static void register() {
		KeyMapping.Category category = KeyMapping.Category.register(Identifier.fromNamespaceAndPath(MetalMC.MOD_ID, "main"));
		key = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.metalmc.hologram", InputConstants.Type.KEYBOARD, InputConstants.KEY_H, category));
		HudElementRegistry.addLast(Identifier.fromNamespaceAndPath(MetalMC.MOD_ID, "hologram"), Hologram::extract);
	}

	/** Not in register(): the key is registered before the Metal device exists. */
	private static void readDeviceInfo() {
		String info = MetalMC.deviceInfo();
		Matcher name = Pattern.compile("name=\"([^\"]*)\"").matcher(info);
		if (name.find()) {
			deviceName = name.group(1);
		}
		Matcher family = Pattern.compile("family=(\\w+)").matcher(info);
		if (family.find()) {
			deviceFamily = family.group(1);
		}
		metal3 = info.contains("metal3=yes");
	}

	private static void extract(GuiGraphicsExtractor graphics, DeltaTracker deltaTracker) {
		Minecraft mc = Minecraft.getInstance();
		boolean held = key != null && key.isDown() && mc.gui.screen() == null && !mc.gui.hud.isHidden();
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

		int width = graphics.guiWidth();
		int height = graphics.guiHeight();
		float cx = width / 2.0f;
		float cy = height / 2.0f;
		float radius = Math.min(width, height) * 0.44f * (0.7f + 0.3f * ease);

		graphics.nextStratum();   // above the rest of the HUD
		Quads quads = new Quads();
		drawShapes(quads, cx, cy, radius, alpha, seconds);
		graphics.guiRenderState.addGuiElement(new ShapesState(new Matrix3x2f(graphics.pose()), quads.positions(), quads.colors(),
				new ScreenRectangle(0, 0, width, height)));
		drawText(graphics, mc.font, cx, cy, radius, alpha, seconds);
	}

	/** 0..1, animated toward 1 while shown and toward 0 after release. */
	private static float level(long now) {
		if (shown) {
			return Math.min(1.0f, openLevel + (now - changeNanos) / (float) OPEN_NANOS);
		}
		return Math.max(0.0f, openLevel - (now - changeNanos) / (float) CLOSE_NANOS);
	}

	private static void drawShapes(Quads q, float cx, float cy, float r, float alpha, float t) {
		// Dim the world behind it, then a soft blue glow around the icon.
		disc(q, cx, cy, r * 1.12f, argb(0.55f * alpha, 0x02040A), argb(0.0f, 0x02040A), 72);
		disc(q, cx, cy, r * 0.52f, argb(0.22f * alpha, DEEP_BLUE), argb(0.0f, DEEP_BLUE), 72);

		// Radial dot field around the icon (aligned spokes, smaller and fainter outward, twinkling).
		int spokes = 120;
		float spin = t * 0.05f;
		for (int ring = 0; ring < 9; ring++) {
			float rr = r * (0.37f + ring * 0.016f);
			float size = r * (0.0085f - ring * 0.0006f);
			for (int i = 0; i < spokes; i++) {
				if (hash(i * 31 + ring, 3) < 0.18f) {
					continue;
				}
				float twinkle = 0.5f + 0.5f * (float) Math.sin(t * 2.3f + hash(i, ring) * 6.283f);
				float strength = (1.0f - ring / 9.0f) * (0.35f + 0.65f * twinkle);
				double angle = spin + i * (Math.PI * 2.0 / spokes);
				dot(q, cx + (float) Math.sin(angle) * rr, cy - (float) Math.cos(angle) * rr, size,
						argb(alpha * strength * 0.9f, ring < 3 ? CYAN : DEEP_BLUE));
			}
		}

		// Thin circles with tick marks between the text rings, and a dashed outer ring.
		circle(q, cx, cy, r * 0.535f, 0.6f, argb(0.55f * alpha, CYAN));
		circle(q, cx, cy, r * 0.715f, 0.6f, argb(0.45f * alpha, CYAN));
		circle(q, cx, cy, r * 0.885f, 0.6f, argb(0.35f * alpha, CYAN));
		ticks(q, cx, cy, r * 0.715f, 72, -t * 0.08f, r * 0.018f, argb(0.6f * alpha, CYAN));
		ticks(q, cx, cy, r * 0.885f, 120, t * 0.05f, r * 0.012f, argb(0.45f * alpha, CYAN));
		dashes(q, cx, cy, r * 1.0f, r * 0.012f, t * 0.12f, argb(0.7f * alpha, CYAN));
		dashes(q, cx, cy, r * 1.03f, r * 0.006f, -t * 0.07f, argb(0.4f * alpha, DEEP_BLUE));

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
				dot(q, cx + x * logoRadius, cy + y * logoRadius, size,
						argb(alpha * Math.min(1.0f, (0.55f + 0.45f * bright) * flicker + scan * 0.4f), color));
			}
		}
	}

	private static void drawText(GuiGraphicsExtractor graphics, Font font, float cx, float cy, float r, float alpha, float t) {
		float[] radii = { 0.625f, 0.80f, 0.955f };
		float[] speeds = { 0.16f, -0.11f, 0.075f };
		float[] strength = { 1.0f, 0.9f, 0.8f };
		for (int i = 0; i < 3; i++) {
			if (ringText[i] != null) {
				ringText(graphics, font, cx, cy, r * radii[i] - font.lineHeight / 2.0f, ringText[i], t * speeds[i], alpha * strength[i]);
			}
		}
	}

	/**
	 * Writes the text clockwise around a circle, upright along it, repeated (scaled to fit) so it closes the ring.
	 * `radius` is the text's baseline circle.
	 */
	private static void ringText(GuiGraphicsExtractor graphics, Font font, float cx, float cy, float radius, String text, float rotation,
			float alpha) {
		int color = argb(alpha, CYAN);
		if ((color >>> 24) < 5) {
			return;   // an almost-zero alpha counts as opaque for text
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
					graphics.pose().pushMatrix();
					graphics.pose().translate(cx, cy);
					graphics.pose().rotate((float) (angle + w / 2.0f / radius));
					graphics.pose().translate(0.0f, -radius);
					graphics.pose().scale(scale, scale);
					graphics.text(font, glyph, -font.width(glyph) / 2, -font.lineHeight + 1, color, false);
					graphics.pose().popMatrix();
				}
				angle += w / radius;
			}
		}
	}

	private static void refreshText(Minecraft mc) {
		String version = FabricLoader.getInstance().getModContainer(MetalMC.MOD_ID)
				.map(c -> c.getMetadata().getVersion().getFriendlyString()).orElse("?");
		String backend = RenderSystem.getDevice().getDeviceInfo().backendName();
		boolean metal = backend.startsWith("Metal");
		String sodium = FabricLoader.getInstance().getModContainer("sodium")
				.map(c -> "SODIUM " + c.getMetadata().getVersion().getFriendlyString().replaceAll("\\+.*", "")).orElse("NO SODIUM");
		if (deviceName.equals("?")) {
			readDeviceInfo();
		}
		ringText[0] = "METALMC " + version.toUpperCase() + SEPARATOR + deviceName.toUpperCase() + SEPARATOR + "FAMILY "
				+ deviceFamily.toUpperCase() + (metal3 ? SEPARATOR + "METAL 3" : "") + SEPARATOR + "BACKEND: " + backend.toUpperCase()
				+ SEPARATOR + sodium.toUpperCase();
		boolean improved = mc.options.improvedTransparency().get();
		if (metal) {
			MetalStats.Snapshot s = MetalStats.last();
			ringText[1] = String.format("FPS %d%sFRAME %.2f MS%sGPU %.2f MS%sFENCE WAIT %.2f MS%sDRAWABLE WAIT %.2f MS", mc.getFps(), SEPARATOR,
					s.frameMs(), SEPARATOR, s.gpuMs(), SEPARATOR, s.fenceWaitMs(), SEPARATOR, s.drawableWaitMs());
			ringText[2] = String.format("%d METAL PASSES%s%d RENDER PASSES%s%d PIPELINES%s%d DRAWS%s%d MULTI-DRAW ENTRIES%sIMPROVED TRANSPARENCY %s",
					s.renderEncoders(), SEPARATOR, s.passes(), SEPARATOR, s.pipelines(), SEPARATOR, s.draws(), SEPARATOR, s.multiDrawEntries(),
					SEPARATOR, improved ? "ON" : "OFF");
		} else {
			ringText[1] = String.format("FPS %d%sMETAL IS OFF%s%s", mc.getFps(), SEPARATOR, SEPARATOR, MetalMC.offReason());
			ringText[2] = "IMPROVED TRANSPARENCY " + (improved ? "ON" : "OFF");
		}
	}

	/** Samples the mod icon into halftone dots (skipping its dark background tile and outlines). */
	private static void loadLogo(Minecraft mc) {
		logoDots = new float[0];
		logoColors = new int[0];
		Optional<Resource> resource = mc.getResourceManager().getResource(Identifier.fromNamespaceAndPath(MetalMC.MOD_ID, "icon.png"));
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
					int argb = image.getPixel((int) ((gx + 0.5f) * w / LOGO_GRID), (int) ((gy + 0.5f) * h / LOGO_GRID));
					int alpha = argb >>> 24;
					int red = (argb >> 16) & 0xFF;
					int green = (argb >> 8) & 0xFF;
					int blue = argb & 0xFF;
					float luma = (0.299f * red + 0.587f * green + 0.114f * blue) / 255.0f;
					if (alpha < 128 || luma < 0.2f) {
						continue;
					}
					dots.add(new float[] { (gx + 0.5f) / LOGO_GRID * 2.0f - 1.0f, (gy + 0.5f) / LOGO_GRID * 2.0f - 1.0f, Math.min(1.0f, luma * 1.3f) });
					// Keep the icon's own hues, pushed toward the hologram's light blue and brightened.
					colors.add(mix(brighten(argb & 0xFFFFFF, 1.35f), CYAN, 0.3f));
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

	// --- shapes: colored quads (counter-clockwise on screen, like GuiGraphicsExtractor.fill) ---

	/** Growing list of quads: 4 vertices each, x/y per vertex and one color per vertex. */
	private static final class Quads {
		private float[] positions = new float[8 * 4096];
		private int[] colors = new int[4 * 4096];
		private int vertices;

		void vertex(float x, float y, int color) {
			if (vertices == colors.length) {
				positions = java.util.Arrays.copyOf(positions, positions.length * 2);
				colors = java.util.Arrays.copyOf(colors, colors.length * 2);
			}
			positions[vertices * 2] = x;
			positions[vertices * 2 + 1] = y;
			colors[vertices] = color;
			vertices++;
		}

		float[] positions() {
			return java.util.Arrays.copyOf(positions, vertices * 2);
		}

		int[] colors() {
			return java.util.Arrays.copyOf(colors, vertices);
		}
	}

	/** All hologram shapes as one GUI element (GUI pipeline: position + color quads, translucent). */
	private record ShapesState(Matrix3x2fc pose, float[] positions, int[] colors, ScreenRectangle bounds) implements GuiElementRenderState {
		@Override
		public void buildVertices(VertexConsumer vertexConsumer) {
			for (int i = 0; i < colors.length; i++) {
				vertexConsumer.addVertexWith2DPose(pose, positions[i * 2], positions[i * 2 + 1]).setColor(colors[i]);
			}
		}

		@Override
		public RenderPipeline pipeline() {
			return RenderPipelines.GUI;
		}

		@Override
		public TextureSetup textureSetup() {
			return TextureSetup.noTexture();
		}

		@Override
		public @Nullable ScreenRectangle scissorArea() {
			return null;
		}
	}

	private static void dot(Quads q, float x, float y, float size, int color) {
		float h = size / 2.0f;
		q.vertex(x - h, y - h, color);
		q.vertex(x - h, y + h, color);
		q.vertex(x + h, y + h, color);
		q.vertex(x + h, y - h, color);
	}

	/** Ring segment from angle a0 to a1 (clockwise from the top) between radii r0 < r1. */
	private static void segment(Quads q, float cx, float cy, float r0, float r1, double a0, double a1, int innerColor, int outerColor) {
		float s0 = (float) Math.sin(a0), c0 = (float) Math.cos(a0);
		float s1 = (float) Math.sin(a1), c1 = (float) Math.cos(a1);
		q.vertex(cx + s0 * r1, cy - c0 * r1, outerColor);
		q.vertex(cx + s0 * r0, cy - c0 * r0, innerColor);
		q.vertex(cx + s1 * r0, cy - c1 * r0, innerColor);
		q.vertex(cx + s1 * r1, cy - c1 * r1, outerColor);
	}

	/** Filled circle fading from centerColor to edgeColor. */
	private static void disc(Quads q, float cx, float cy, float r, int centerColor, int edgeColor, int segments) {
		for (int i = 0; i < segments; i++) {
			segment(q, cx, cy, 0.0f, r, i * Math.PI * 2.0 / segments, (i + 1) * Math.PI * 2.0 / segments, centerColor, edgeColor);
		}
	}

	private static void circle(Quads q, float cx, float cy, float r, float width, int color) {
		int segments = 128;
		for (int i = 0; i < segments; i++) {
			segment(q, cx, cy, r - width / 2.0f, r + width / 2.0f, i * Math.PI * 2.0 / segments, (i + 1) * Math.PI * 2.0 / segments, color, color);
		}
	}

	private static void ticks(Quads q, float cx, float cy, float r, int count, float rotation, float length, int color) {
		for (int i = 0; i < count; i++) {
			double a = rotation + i * Math.PI * 2.0 / count;
			float len = i % 6 == 0 ? length * 2.0f : length;
			double halfWidth = 0.35 / r;
			segment(q, cx, cy, r - len / 2.0f, r + len / 2.0f, a - halfWidth, a + halfWidth, color, color);
		}
	}

	/** Dashed ring: long and short arcs. */
	private static void dashes(Quads q, float cx, float cy, float r, float width, float rotation, int color) {
		int count = 24;
		for (int i = 0; i < count; i++) {
			double start = rotation + i * Math.PI * 2.0 / count;
			double length = (i % 3 == 0 ? 0.6 : 0.25) * Math.PI * 2.0 / count;
			int pieces = 6;
			for (int p = 0; p < pieces; p++) {
				segment(q, cx, cy, r - width / 2.0f, r + width / 2.0f, start + length * p / pieces, start + length * (p + 1) / pieces, color, color);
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
