package dev.tz4i.metalmc.census;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;

import dev.tz4i.metalmc.MetalMC;

import net.minecraft.client.renderer.ShaderInstance;

/**
 * Milestone 8.0: records every OpenGL draw that goes through Minecraft's VertexBuffer (which includes all
 * immediate-mode drawing via BufferUploader) for a number of frames, grouped by phase, render type, shader,
 * vertex format and primitive mode, and writes the table to the log. This is the porting list for moving
 * the rest of the world to Metal. Sodium's terrain is not included (it draws with its own GL calls).
 * Render thread only; costs one boolean check per draw when not recording.
 */
public final class DrawCensus {
	/** Where in the frame a draw happens. */
	public enum Phase { WORLD, HAND, GUI_OTHER }

	private static final int FRAMES = 600;

	private static boolean recording;
	private static int framesLeft;
	private static int framesRecorded;
	private static Phase phase = Phase.GUI_OTHER;
	private static String renderType;
	private static final Map<String, Entry> entries = new HashMap<>();
	private static Map<VertexFormat, String> formatNames;

	private static final class Entry {
		final Phase phase;
		final String renderType;
		final String shader;
		final String format;
		final String mode;
		final String usage;
		long draws;
		long vertices;
		final Set<Integer> textures = new HashSet<>();

		Entry(Phase phase, String renderType, String shader, String format, String mode, String usage) {
			this.phase = phase;
			this.renderType = renderType;
			this.shader = shader;
			this.format = format;
			this.mode = mode;
			this.usage = usage;
		}
	}

	private DrawCensus() {
	}

	public static boolean isRecording() {
		return recording;
	}

	/** Starts recording the next frames (key N). */
	public static void start() {
		entries.clear();
		framesLeft = FRAMES;
		framesRecorded = 0;
		recording = true;
		MetalMC.LOGGER.info("Draw census: recording the next {} frames", FRAMES);
	}

	public static void setPhase(Phase newPhase) {
		phase = newPhase;
	}

	public static void setRenderType(String name) {
		renderType = name;
	}

	/** Called at the end of every world render. */
	public static void endFrame() {
		if (!recording) {
			return;
		}
		framesRecorded++;
		if (--framesLeft <= 0) {
			recording = false;
			dump();
		}
	}

	public static void record(VertexFormat format, VertexFormat.Mode mode, int vertexCount, String usage, ShaderInstance shader) {
		if (!recording) {
			return;
		}
		String shaderName = shader != null ? shader.getName() : "(none)";
		String formatName = formatName(format);
		String rt = renderType != null ? renderType : "-";
		String key = phase + "|" + rt + "|" + shaderName + "|" + formatName + "|" + mode + "|" + usage;
		Entry entry = entries.computeIfAbsent(key, k -> new Entry(phase, rt, shaderName, formatName, String.valueOf(mode), usage));
		entry.draws++;
		entry.vertices += vertexCount;
		entry.textures.add(RenderSystem.getShaderTexture(0));
	}

	private static String formatName(VertexFormat format) {
		if (format == null) {
			return "?";
		}
		if (formatNames == null) {
			formatNames = new IdentityHashMap<>();
			for (Field field : DefaultVertexFormat.class.getFields()) {
				if (Modifier.isStatic(field.getModifiers()) && field.getType() == VertexFormat.class) {
					try {
						formatNames.put((VertexFormat) field.get(null), field.getName());
					} catch (IllegalAccessException ignored) {
						// keep the fallback name
					}
				}
			}
		}
		String name = formatNames.get(format);
		return name != null ? name : format.toString();
	}

	private static void dump() {
		List<Entry> list = new ArrayList<>(entries.values());
		list.sort((a, b) -> a.phase != b.phase ? a.phase.compareTo(b.phase) : Long.compare(b.draws, a.draws));
		float frames = Math.max(1, framesRecorded);
		StringBuilder out = new StringBuilder();
		out.append(String.format("Draw census over %d frames (per frame averages):%n", framesRecorded));
		out.append(String.format("%-9s %-34s %-38s %-28s %-15s %-7s %8s %9s %5s%n",
				"phase", "render type", "shader", "vertex format", "mode", "buffer", "draws/f", "verts/f", "tex"));
		Map<Phase, long[]> totals = new HashMap<>();
		for (Entry e : list) {
			out.append(String.format("%-9s %-34s %-38s %-28s %-15s %-7s %8.1f %9.0f %5d%n",
					e.phase, shorten(e.renderType, 34), shorten(e.shader, 38), shorten(e.format, 28), e.mode, e.usage,
					e.draws / frames, e.vertices / frames, e.textures.size()));
			long[] t = totals.computeIfAbsent(e.phase, p -> new long[2]);
			t[0] += e.draws;
			t[1] += e.vertices;
		}
		for (Map.Entry<Phase, long[]> t : totals.entrySet()) {
			out.append(String.format("total %-9s %8.1f draws/f %9.0f verts/f%n", t.getKey(), t.getValue()[0] / frames, t.getValue()[1] / frames));
		}
		Set<String> shaders = new HashSet<>();
		for (Entry e : list) {
			if (e.phase == Phase.WORLD) {
				shaders.add(e.shader);
			}
		}
		out.append("distinct WORLD shaders (").append(shaders.size()).append("): ").append(String.join(", ", new java.util.TreeSet<>(shaders)));
		MetalMC.LOGGER.info("{}", out);
	}

	private static String shorten(String s, int max) {
		return s.length() <= max ? s : s.substring(0, max - 2) + "..";
	}
}
