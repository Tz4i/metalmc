package dev.tz4i.metalmc.debug;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.GpuFence;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderSource;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.blaze3d.systems.RenderSystem;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.resources.Identifier;

import org.joml.Vector4f;
import org.joml.Vector4fc;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

import dev.tz4i.metalmc.MetalMC;
import dev.tz4i.metalmc.backend.MetalExtensions;

/**
 * Development self-test for render passes with many color targets (shader-pack groundwork). Runs once when the
 * title screen is up, only with `-Dmetalmc.selfTest=true` (`./gradlew runClient -PselfTest`). It goes through the
 * game's own path (GLSL -> SPIR-V -> backend pipeline -> render pass -> copyTextureToBuffer), so it works on any
 * backend, and logs one OK/FAIL line per target.
 *
 * 1. Eight targets in one pass, mixed formats, a different blend / write mask per target, one target loaded instead
 *    of cleared, and an unused slot (6) in the middle.
 * 2. Size limit probes: 8 x RGBA16_FLOAT (64 bytes per pixel) and 8 x RGBA32_FLOAT (128 bytes per pixel). These
 *    may be over the GPU's per-pixel limit: the expected result is "rendered" or a logged failure, never a crash.
 * 3. Depth read as a plain texture (shadow maps, depth-based effects): a depth texture of each depth format is cleared
 *    to 0.375, then sampled in a second pass with texture() (nearest sampler) and texelFetch() into an RGBA32_FLOAT
 *    target. Vanilla never samples a real depth texture, so this is the only check of that path.
 * 4. Comparison (shadow) sampling, Metal only: the same depth textures read with sampler2DShadow through
 *    MetalExtensions.createComparisonSampler (LESS_THAN_OR_EQUAL) with references 0.25 and 0.5 against the stored
 *    0.375: expected 1 and 0, with nearest and with linear filtering.
 * 5. 3-component formats (RGB16_FLOAT, RGB32_FLOAT, RGB8_UNORM; Metal stores them as RGBA): rendered into and
 *    uploaded with writeToTexture, then sampled; alpha must read 1. A read-back of such a texture must be refused
 *    (logged), not overrun the buffer.
 * 6. More than 16 samplers (Metal only, sampler table): 19 samplers, each REPEAT or CLAMP in an irregular pattern,
 *    read a 2x1 texture at u = 1.25 (REPEAT gives texel 0, CLAMP texel 1); the pattern comes back as bits. Sampler
 *    17 is a comparison sampler. A wrong table entry flips a bit or the comparison.
 */
public final class SelfTest {
	private static final int SIZE = 4;
	private static boolean done;

	private SelfTest() {
	}

	public static void register() {
		ClientTickEvents.END_CLIENT_TICK.register(mc -> {
			if (!done && mc.gui.overlay() == null && mc.gui.screen() instanceof TitleScreen) {
				done = true;
				try {
					run();
				} catch (Throwable t) {
					MetalMC.LOGGER.error("[selftest] crashed", t);
				}
			}
		});
	}

	// ---- shaders (Vulkan-style GLSL like the game's core shaders) ----

	private static final String VERTEX = """
			#version 330
			#extension GL_ARB_separate_shader_objects : require
			void main() {
			    vec2 uv = vec2((gl_VertexIndex << 1) & 2, gl_VertexIndex & 2);
			    gl_Position = vec4(uv * 2.0 - 1.0, 0.0, 1.0);
			}
			""";

	private static final String FRAGMENT_MIXED = """
			#version 330
			#extension GL_ARB_separate_shader_objects : require
			layout(location = 0) out vec4 o0;
			layout(location = 1) out vec4 o1;
			layout(location = 2) out vec4 o2;
			layout(location = 3) out vec4 o3;
			layout(location = 4) out vec4 o4;
			layout(location = 5) out vec4 o5;
			layout(location = 7) out vec4 o7;
			void main() {
			    o0 = vec4(0.25, 0.5, 0.75, 1.0);
			    o1 = vec4(0.25, 0.25, 0.25, 0.25);
			    o2 = vec4(1.5, 2.0, 0.5, 1.0);
			    o3 = vec4(3.25, 0.0, 0.0, 1.0);
			    o4 = vec4(0.5, 0.25, 0.0, 1.0);
			    o5 = vec4(1.0, 0.0, 1.0, 1.0 / 3.0);
			    o7 = vec4(1.0, 1.0, 1.0, 1.0);
			}
			""";

	private static final String FRAGMENT_ALL8 = """
			#version 330
			#extension GL_ARB_separate_shader_objects : require
			layout(location = 0) out vec4 o0;
			layout(location = 1) out vec4 o1;
			layout(location = 2) out vec4 o2;
			layout(location = 3) out vec4 o3;
			layout(location = 4) out vec4 o4;
			layout(location = 5) out vec4 o5;
			layout(location = 6) out vec4 o6;
			layout(location = 7) out vec4 o7;
			void main() {
			    o0 = vec4(0.5); o1 = vec4(1.0); o2 = vec4(1.5); o3 = vec4(2.0);
			    o4 = vec4(2.5); o5 = vec4(3.0); o6 = vec4(3.5); o7 = vec4(4.0);
			}
			""";

	private static final String FRAGMENT_DEPTH_READ = """
			#version 330
			#extension GL_ARB_separate_shader_objects : require
			uniform sampler2D DepthTex;
			layout(location = 0) out vec4 o0;
			void main() {
			    vec2 uv = gl_FragCoord.xy / vec2(textureSize(DepthTex, 0));
			    o0 = vec4(texture(DepthTex, uv).r, texelFetch(DepthTex, ivec2(gl_FragCoord.xy), 0).r, 0.0, 1.0);
			}
			""";

	private static final String FRAGMENT_SHADOW = """
			#version 330
			#extension GL_ARB_separate_shader_objects : require
			uniform sampler2DShadow ShadowTex;
			layout(location = 0) out vec4 o0;
			void main() {
			    vec2 uv = gl_FragCoord.xy / vec2(textureSize(ShadowTex, 0));
			    o0 = vec4(texture(ShadowTex, vec3(uv, 0.25)), texture(ShadowTex, vec3(uv, 0.5)), 0.0, 1.0);
			}
			""";

	private static final String FRAGMENT_CONST = """
			#version 330
			#extension GL_ARB_separate_shader_objects : require
			layout(location = 0) out vec4 o0;
			void main() {
			    o0 = vec4(0.25, 0.5, 0.75, 0.125);
			}
			""";

	private static final String FRAGMENT_COLOR_READ = """
			#version 330
			#extension GL_ARB_separate_shader_objects : require
			uniform sampler2D ColorTex;
			layout(location = 0) out vec4 o0;
			void main() {
			    o0 = texelFetch(ColorTex, ivec2(gl_FragCoord.xy), 0);
			}
			""";

	/** Case 6: CLAMP (true) or REPEAT per sampler; index 17 is the comparison sampler. Entries 16-19 differ from 0-3. */
	private static final boolean[] MANY_CLAMP = { true, false, true, true, false, false, true, false, true, true, false, true, false, true, true,
			false, false, false, false, false };
	private static final int MANY_SHADOW = 17;
	private static final String FRAGMENT_MANY = manySamplersShader();

	private static String manySamplersShader() {
		StringBuilder sb = new StringBuilder("#version 330\n#extension GL_ARB_separate_shader_objects : require\n");
		for (int i = 0; i < MANY_CLAMP.length; i++) {
			sb.append(i == MANY_SHADOW ? "uniform sampler2DShadow S" : "uniform sampler2D S").append(i).append(";\n");
		}
		sb.append("layout(location = 0) out vec4 o0;\nvoid main() {\n    float r = 0.0;\n    float g = 0.0;\n");
		for (int i = 0; i < MANY_CLAMP.length; i++) {
			if (i != MANY_SHADOW) {
				sb.append("    ").append(i < 10 ? "r" : "g").append(" += texture(S").append(i).append(", vec2(1.25, 0.5)).r * ")
						.append((float) (1 << (i % 10))).append(";\n");
			}
		}
		sb.append("    o0 = vec4(r, g, texture(S").append(MANY_SHADOW).append(", vec3(0.5, 0.5, 0.25)), 1.0);\n}\n");
		return sb.toString();
	}

	private static Identifier id(String path) {
		return Identifier.fromNamespaceAndPath(MetalMC.MOD_ID, path);
	}

	private static final class Source implements ShaderSource {
		@Override
		public @Nullable String getShader(Identifier shader, ShaderType type) {
			if (type == ShaderType.VERTEX) {
				return shader.getPath().equals("selftest/quad") ? VERTEX : null;
			}
			return switch (shader.getPath()) {
				case "selftest/mixed" -> FRAGMENT_MIXED;
				case "selftest/all8" -> FRAGMENT_ALL8;
				case "selftest/depth_read" -> FRAGMENT_DEPTH_READ;
				case "selftest/shadow" -> FRAGMENT_SHADOW;
				case "selftest/many_samplers" -> FRAGMENT_MANY;
				case "selftest/const" -> FRAGMENT_CONST;
				case "selftest/color_read" -> FRAGMENT_COLOR_READ;
				default -> null;
			};
		}

		@Override
		public ShaderSource.@Nullable CachedIncludeSource getInclude(Identifier include) {
			return null;
		}

		@Override
		public void close() {
		}
	}

	// ---- test cases ----

	/** One color target: its pipeline state, its clear value (null = loaded, pre-filled with `prefill`), and a check. */
	private record Target(@Nullable ColorTargetState state, @Nullable Vector4f clear, @Nullable Vector4f prefill, float[] expect, String what) {
		static Target unused() {
			return new Target(null, null, null, new float[0], "unused slot");
		}
	}

	private static void run() {
		GpuDevice device = RenderSystem.getDevice();
		String backend = device.getDeviceInfo().backendName();
		MetalMC.LOGGER.info("[selftest] multi-target render passes on {}", backend);

		List<Target> mixed = List.of(
				new Target(new ColorTargetState(Optional.empty(), GpuFormat.RGBA8_UNORM, 15), new Vector4f(0, 0, 0, 0), null,
						new float[] { 0.25f, 0.5f, 0.75f, 1f }, "RGBA8_UNORM, no blend"),
				new Target(new ColorTargetState(Optional.of(BlendFunction.ADDITIVE), GpuFormat.RGBA16_FLOAT, 15), null,
						new Vector4f(0.5f, 0.5f, 0.5f, 0.5f), new float[] { 0.75f, 0.75f, 0.75f, 0.75f }, "RGBA16_FLOAT, additive onto loaded 0.5"),
				new Target(new ColorTargetState(Optional.empty(), GpuFormat.RG11B10_FLOAT, 15), new Vector4f(0, 0, 0, 0), null,
						new float[] { 1.5f, 2.0f, 0.5f }, "RG11B10_FLOAT"),
				new Target(new ColorTargetState(Optional.empty(), GpuFormat.R32_FLOAT, 15), new Vector4f(0, 0, 0, 0), null,
						new float[] { 3.25f }, "R32_FLOAT"),
				new Target(new ColorTargetState(Optional.empty(), GpuFormat.RG16_UNORM, 15), new Vector4f(0, 0, 0, 0), null,
						new float[] { 0.5f, 0.25f }, "RG16_UNORM"),
				new Target(new ColorTargetState(Optional.empty(), GpuFormat.RGB10A2_UNORM, 15), new Vector4f(0, 0, 0, 0), null,
						new float[] { 1f, 0f, 1f, 1f / 3f }, "RGB10A2_UNORM"),
				Target.unused(),
				new Target(new ColorTargetState(Optional.empty(), GpuFormat.RGBA16_FLOAT, 1 | 8), new Vector4f(0.1f, 0.2f, 0.3f, 0.4f), null,
						new float[] { 1f, 0.2f, 0.3f, 1f }, "RGBA16_FLOAT, write mask R+A over clear"));
		boolean ok = runCase(device, "mixed", "selftest/mixed", mixed, true);

		List<Target> wide16 = new ArrayList<>();
		List<Target> wide32 = new ArrayList<>();
		for (int i = 0; i < 8; i++) {
			float v = 0.5f * (i + 1);
			float[] expect = { v, v, v, v };
			wide16.add(new Target(new ColorTargetState(Optional.empty(), GpuFormat.RGBA16_FLOAT, 15), new Vector4f(0, 0, 0, 0), null, expect,
					"RGBA16_FLOAT"));
			wide32.add(new Target(new ColorTargetState(Optional.empty(), GpuFormat.RGBA32_FLOAT, 15), new Vector4f(0, 0, 0, 0), null, expect,
					"RGBA32_FLOAT"));
		}
		runCase(device, "8 x RGBA16_FLOAT (64 B/pixel)", "selftest/all8", wide16, false);
		runCase(device, "8 x RGBA32_FLOAT (128 B/pixel)", "selftest/all8", wide32, false);
		boolean depthOk = depthSampling(device);
		boolean rgbActive = MetalExtensions.isActive();   // the game's OpenGL backend refuses RGB textures by design
		boolean rgbOk = !rgbActive || rgbFormats(device);
		timeUploads(device);
		MetalMC.LOGGER.info("[selftest] multi-target mixed pass: {}", ok ? "ALL OK" : "FAILED (see lines above)");
		MetalMC.LOGGER.info("[selftest] depth sampled as a texture: {}", depthOk ? "ALL OK" : "FAILED (see lines above)");
		MetalMC.LOGGER.info("[selftest] 3-component formats: {}", !rgbActive ? "skipped (OpenGL refuses them)" : rgbOk ? "ALL OK" : "FAILED (see lines above)");
		if (MetalExtensions.isActive()) {
			boolean shadowOk = shadowSampling(device);
			MetalMC.LOGGER.info("[selftest] comparison (shadow) sampling: {}", shadowOk ? "ALL OK" : "FAILED (see lines above)");
			boolean manyOk = manySamplers(device);
			MetalMC.LOGGER.info("[selftest] more than 16 samplers: {}", manyOk ? "ALL OK" : "FAILED (see lines above)");
		} else {
			MetalMC.LOGGER.info("[selftest] comparison (shadow) sampling: skipped (needs the Metal backend)");
			MetalMC.LOGGER.info("[selftest] more than 16 samplers: skipped (needs the Metal backend)");
		}
	}

	/** Case 3: each depth format cleared to 0.375, then read back through texture() and texelFetch(). */
	private static boolean depthSampling(GpuDevice device) {
		final float depth = 0.375f;
		BindGroupLayout layout = BindGroupLayout.builder().withUniform("DepthTex", UniformType.COMBINED_IMAGE_SAMPLER).build();
		boolean ok = true;
		for (GpuFormat format : List.of(GpuFormat.D32_FLOAT, GpuFormat.D32_FLOAT_S8_UINT, GpuFormat.D24_UNORM_S8_UINT, GpuFormat.D16_UNORM)) {
			try (GpuTexture texture = device.createTexture("metalmc selftest depth " + format,
					GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST, format, SIZE, SIZE, 1, 1);
					GpuTextureView view = device.createTextureView(texture);
					GpuSampler sampler = device.createSampler(AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE, FilterMode.NEAREST,
							FilterMode.NEAREST, 1, OptionalDouble.empty())) {
				List<Target> target = List.of(new Target(new ColorTargetState(Optional.empty(), GpuFormat.RGBA32_FLOAT, 15),
						new Vector4f(0, 0, 0, 0), null, new float[] { depth, depth, 0f, 1f }, "texture() and texelFetch() of " + format));
				ok &= runCase(device, "depth read " + format, "selftest/depth_read", target, true, layout,
						encoder -> encoder.clearDepthTexture(texture, depth), pass -> pass.setUniform("DepthTex", view, sampler));
			} catch (Exception e) {
				MetalMC.LOGGER.warn("[selftest] depth read {}: FAIL ({})", format, e.toString());
				ok = false;
			}
		}
		return ok;
	}

	/** Case 4: sampler2DShadow, references 0.25 and 0.5 against a stored 0.375 with LESS_THAN_OR_EQUAL: 1 and 0. */
	private static boolean shadowSampling(GpuDevice device) {
		final float depth = 0.375f;
		BindGroupLayout layout = BindGroupLayout.builder().withUniform("ShadowTex", UniformType.COMBINED_IMAGE_SAMPLER).build();
		boolean ok = true;
		record Variant(GpuFormat format, FilterMode filter) {
		}
		List<Variant> variants = List.of(new Variant(GpuFormat.D32_FLOAT, FilterMode.NEAREST), new Variant(GpuFormat.D32_FLOAT_S8_UINT, FilterMode.NEAREST),
				new Variant(GpuFormat.D24_UNORM_S8_UINT, FilterMode.NEAREST), new Variant(GpuFormat.D16_UNORM, FilterMode.NEAREST),
				new Variant(GpuFormat.D32_FLOAT, FilterMode.LINEAR));
		for (Variant v : variants) {
			String what = v.format() + " " + v.filter();
			try (GpuTexture texture = device.createTexture("metalmc selftest shadow " + v.format(),
					GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST, v.format(), SIZE, SIZE, 1, 1);
					GpuTextureView view = device.createTextureView(texture);
					GpuSampler sampler = MetalExtensions.createComparisonSampler(AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE, v.filter(),
							v.filter(), CompareOp.LESS_THAN_OR_EQUAL)) {
				List<Target> target = List.of(new Target(new ColorTargetState(Optional.empty(), GpuFormat.RGBA32_FLOAT, 15),
						new Vector4f(0.5f, 0.5f, 0.5f, 0.5f), null, new float[] { 1f, 0f, 0f, 1f }, "ref 0.25 / 0.5 vs 0.375, " + what));
				ok &= runCase(device, "shadow " + what, "selftest/shadow", target, true, layout, encoder -> encoder.clearDepthTexture(texture, depth),
						pass -> pass.setUniform("ShadowTex", view, sampler));
			} catch (Exception e) {
				MetalMC.LOGGER.warn("[selftest] shadow {}: FAIL ({})", what, e.toString());
				ok = false;
			}
		}
		return ok;
	}

	/** Case 6: 19 samplers plus a comparison sampler in one shader (sampler table on Metal). */
	private static boolean manySamplers(GpuDevice device) {
		BindGroupLayout.Builder builder = BindGroupLayout.builder();
		for (int i = 0; i < MANY_CLAMP.length; i++) {
			builder.withUniform("S" + i, UniformType.COMBINED_IMAGE_SAMPLER);
		}
		BindGroupLayout layout = builder.build();
		float r = 0;
		float g = 0;
		for (int i = 0; i < MANY_CLAMP.length; i++) {
			if (i != MANY_SHADOW && MANY_CLAMP[i]) {
				if (i < 10) {
					r += 1 << i;
				} else {
					g += 1 << (i - 10);
				}
			}
		}
		int usage = GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST;
		try (GpuTexture strip = device.createTexture("metalmc selftest 2x1", usage, GpuFormat.RGBA32_FLOAT, 2, 1, 1, 1);
				GpuTextureView stripView = device.createTextureView(strip);
				GpuTexture depth = device.createTexture("metalmc selftest many depth", usage | GpuTexture.USAGE_RENDER_ATTACHMENT, GpuFormat.D32_FLOAT, SIZE,
						SIZE, 1, 1);
				GpuTextureView depthView = device.createTextureView(depth);
				GpuSampler repeat = device.createSampler(AddressMode.REPEAT, AddressMode.REPEAT, FilterMode.NEAREST, FilterMode.NEAREST, 1,
						OptionalDouble.empty());
				GpuSampler clamp = device.createSampler(AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE, FilterMode.NEAREST, FilterMode.NEAREST, 1,
						OptionalDouble.empty());
				GpuSampler compare = MetalExtensions.createComparisonSampler(AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE, FilterMode.NEAREST,
						FilterMode.NEAREST, CompareOp.LESS_THAN_OR_EQUAL)) {
			ByteBuffer texels = MemoryUtil.memAlloc(2 * 16).order(ByteOrder.LITTLE_ENDIAN);
			try {
				texels.putFloat(0).putFloat(0).putFloat(0).putFloat(1).putFloat(1).putFloat(0).putFloat(0).putFloat(1).flip();
				List<Target> target = List.of(new Target(new ColorTargetState(Optional.empty(), GpuFormat.RGBA32_FLOAT, 15), new Vector4f(0, 0, 0, 0), null,
						new float[] { r, g, 1f, 1f }, "clamp/repeat pattern as bits, comparison at 17"));
				return runCase(device, "many samplers", "selftest/many_samplers", target, true, layout, encoder -> {
					encoder.writeToTexture(strip, texels, 0, 0, 0, 0, 2, 1);
					encoder.clearDepthTexture(depth, 0.375);
				}, pass -> {
					for (int i = 0; i < MANY_CLAMP.length; i++) {
						if (i == MANY_SHADOW) {
							pass.setUniform("S" + i, depthView, compare);
						} else {
							pass.setUniform("S" + i, stripView, MANY_CLAMP[i] ? clamp : repeat);
						}
					}
				});
			} finally {
				MemoryUtil.memFree(texels);
			}
		} catch (Exception e) {
			MetalMC.LOGGER.warn("[selftest] many samplers: FAIL ({})", e.toString());
			return false;
		}
	}

	/** Case 5: RGB formats rendered into, uploaded, sampled (alpha 1), and a refused read-back. */
	private static boolean rgbFormats(GpuDevice device) {
		BindGroupLayout layout = BindGroupLayout.builder().withUniform("ColorTex", UniformType.COMBINED_IMAGE_SAMPLER).build();
		float[] want = { 0.25f, 0.5f, 0.75f, 1f };
		boolean ok = true;
		for (GpuFormat format : List.of(GpuFormat.RGB16_FLOAT, GpuFormat.RGB32_FLOAT, GpuFormat.RGB8_UNORM)) {
			CompiledRenderPipeline fill;
			try (Source source = new Source()) {
				fill = device.compilePipeline(RenderPipeline.builder().withLocation(id("pipeline/selftest_const_" + format.name().toLowerCase()))
						.withVertexShader(id("selftest/quad")).withFragmentShader(id("selftest/const")).withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
						.withCull(false).withColorTargetState(0, new ColorTargetState(Optional.empty(), format, 15)).build(), source, Runnable::run)
						.join().finishCompile();
			}
			if (fill == null) {
				MetalMC.LOGGER.warn("[selftest] rgb {}: FAIL (fill pipeline did not compile)", format);
				ok = false;
				continue;
			}
			int usage = GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_COPY_SRC;
			try (GpuTexture drawn = device.createTexture("metalmc selftest rgb drawn " + format, usage, format, SIZE, SIZE, 1, 1);
					GpuTextureView drawnView = device.createTextureView(drawn);
					GpuTexture uploaded = device.createTexture("metalmc selftest rgb uploaded " + format, usage, format, SIZE, SIZE, 1, 1);
					GpuTextureView uploadedView = device.createTextureView(uploaded);
					GpuSampler sampler = device.createSampler(AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE, FilterMode.NEAREST,
							FilterMode.NEAREST, 1, OptionalDouble.empty())) {
				List<Target> target = List.of(new Target(new ColorTargetState(Optional.empty(), GpuFormat.RGBA32_FLOAT, 15), new Vector4f(0, 0, 0, 0),
						null, want, "drawn (0.25, 0.5, 0.75, 0.125) into " + format));
				ok &= runCase(device, "rgb drawn " + format, "selftest/color_read", target, true, layout, encoder -> {
					try (RenderPass pass = encoder.createRenderPass(RenderPassDescriptor.builder(() -> "metalmc selftest rgb fill")
							.withRenderArea(new RenderPass.RenderArea(0, 0, SIZE, SIZE))
							.withColorAttachment(drawnView, Optional.<Vector4fc>of(new Vector4f(0, 0, 0, 0))).build())) {
						pass.setPipeline(fill);
						pass.draw(3, 1, 0, 0);
					}
				}, pass -> pass.setUniform("ColorTex", drawnView, sampler));

				ByteBuffer data = MemoryUtil.memAlloc(SIZE * SIZE * format.blockSize()).order(ByteOrder.LITTLE_ENDIAN);
				try {
					for (int i = 0; i < SIZE * SIZE; i++) {
						for (float v : new float[] { 0.25f, 0.5f, 0.75f }) {
							switch (format) {
								case RGB16_FLOAT -> data.putShort(Float.floatToFloat16(v));
								case RGB32_FLOAT -> data.putFloat(v);
								default -> data.put((byte) Math.round(v * 255f));
							}
						}
					}
					data.flip();
					List<Target> target2 = List.of(new Target(new ColorTargetState(Optional.empty(), GpuFormat.RGBA32_FLOAT, 15),
							new Vector4f(0, 0, 0, 0), null, want, "uploaded (0.25, 0.5, 0.75) into " + format));
					ok &= runCase(device, "rgb uploaded " + format, "selftest/color_read", target2, true, layout,
							encoder -> encoder.writeToTexture(uploaded, data, 0, 0, 0, 0, SIZE, SIZE), pass -> pass.setUniform("ColorTex", uploadedView, sampler));
				} finally {
					MemoryUtil.memFree(data);
				}

				try (GpuBuffer readback = device.createBuffer(() -> "metalmc selftest rgb readback", GpuBuffer.USAGE_MAP_READ | GpuBuffer.USAGE_COPY_DST,
						(long) SIZE * SIZE * format.blockSize())) {
					CommandEncoder encoder = device.createCommandEncoder();
					encoder.copyTextureToBuffer(drawn, readback, 0, () -> {
					}, 0);
					GpuFence fence = encoder.createFence();
					encoder.submit();
					fence.awaitCompletion(TimeUnit.SECONDS.toNanos(5));
					fence.close();
					MetalMC.LOGGER.info("[selftest] rgb read-back {}: no crash (on Metal it is refused, see the warning above)", format);
				}
			} catch (Exception e) {
				MetalMC.LOGGER.warn("[selftest] rgb {}: FAIL ({})", format, e.toString());
				ok = false;
			} finally {
				fill.close();
			}
		}
		return ok;
	}

	/**
	 * Render thread time of full-screen RGBA8 uploads, one per submit: what an overlay drawn on the CPU costs each
	 * update (Lunar Client's UI does this on any backend that isn't OpenGL).
	 */
	private static void timeUploads(GpuDevice device) {
		int width = 2560;
		int height = 1440;
		int count = 120;
		ByteBuffer pixels = MemoryUtil.memCalloc(width * height * 4);
		long[] nanos = new long[count];
		try (GpuTexture texture = device.createTexture("metalmc selftest upload", GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING,
				GpuFormat.RGBA8_UNORM, width, height, 1, 1)) {
			CommandEncoder encoder = device.createCommandEncoder();
			for (int i = 0; i < count; i++) {
				long start = System.nanoTime();
				encoder.writeToTexture(texture, pixels, 0, 0, 0, 0, width, height);
				nanos[i] = System.nanoTime() - start;
				GpuFence fence = encoder.createFence();
				encoder.submit();
				fence.awaitCompletion(TimeUnit.SECONDS.toNanos(5));
				fence.close();
			}
		} finally {
			MemoryUtil.memFree(pixels);
		}
		Arrays.sort(nanos);
		MetalMC.LOGGER.info(String.format("[selftest] upload %dx%d RGBA8: median %.2f ms, p95 %.2f ms", width, height, nanos[count / 2] / 1e6,
				nanos[count * 95 / 100] / 1e6));
	}

	private static boolean runCase(GpuDevice device, String name, String fragment, List<Target> targets, boolean strict) {
		return runCase(device, name, fragment, targets, strict, null, null, null);
	}

	/**
	 * Returns true when every target matched. `strict`: a target that wasn't drawn counts as a failure. Optional:
	 * `layout` (the pipeline's uniforms), `prepare` (recorded on the same encoder before the pass), `bind` (sets the
	 * uniforms after the pipeline).
	 */
	private static boolean runCase(GpuDevice device, String name, String fragment, List<Target> targets, boolean strict,
			@Nullable BindGroupLayout layout, @Nullable Consumer<CommandEncoder> prepare, @Nullable Consumer<RenderPass> bind) {
		RenderPipeline.Builder builder = RenderPipeline.builder()
				.withLocation(id("pipeline/selftest_" + fragment.substring(fragment.indexOf('/') + 1)))
				.withVertexShader(id("selftest/quad"))
				.withFragmentShader(id(fragment))
				.withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
				.withCull(false);
		if (layout != null) {
			builder.withBindGroupLayout(layout);
		}
		for (int i = 0; i < targets.size(); i++) {
			ColorTargetState state = targets.get(i).state();
			if (state == null) {
				builder.withUnusedColorTargetState(i);
			} else {
				builder.withColorTargetState(i, state);
			}
		}
		CompiledRenderPipeline pipeline;
		try (Source source = new Source()) {
			pipeline = device.compilePipeline(builder.build(), source, Runnable::run).join().finishCompile();
		}
		if (pipeline == null) {
			MetalMC.LOGGER.warn("[selftest] {}: pipeline did not compile", name);
			return false;
		}

		List<GpuTexture> textures = new ArrayList<>();
		List<GpuTextureView> views = new ArrayList<>();
		List<GpuBuffer> buffers = new ArrayList<>();
		boolean ok = true;
		try {
			CommandEncoder encoder = device.createCommandEncoder();
			RenderPassDescriptor.Builder pass = RenderPassDescriptor.builder(() -> "metalmc selftest " + name)
					.withRenderArea(new RenderPass.RenderArea(0, 0, SIZE, SIZE));
			for (Target t : targets) {
				if (t.state() == null) {
					textures.add(null);
					views.add(null);
					buffers.add(null);
					pass.withUnusedColorAttachment();
					continue;
				}
				GpuFormat format = t.state().format();
				GpuTexture texture = device.createTexture("metalmc selftest " + format,
						GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_COPY_SRC | GpuTexture.USAGE_COPY_DST, format, SIZE, SIZE, 1, 1);
				GpuTextureView view = device.createTextureView(texture);
				textures.add(texture);
				views.add(view);
				buffers.add(device.createBuffer(() -> "metalmc selftest readback", GpuBuffer.USAGE_MAP_READ | GpuBuffer.USAGE_COPY_DST,
						(long) SIZE * SIZE * format.blockSize()));
				if (t.prefill() != null) {
					encoder.clearColorTexture(texture, t.prefill());
				}
				pass.withColorAttachment(view, t.clear() != null ? Optional.<Vector4fc>of(t.clear()) : Optional.<Vector4fc>empty());
			}
			if (prepare != null) {
				prepare.accept(encoder);
			}
			try (RenderPass renderPass = encoder.createRenderPass(pass.build())) {
				renderPass.setPipeline(pipeline);
				if (bind != null) {
					bind.accept(renderPass);
				}
				renderPass.draw(3, 1, 0, 0);
			}
			for (int i = 0; i < targets.size(); i++) {
				if (textures.get(i) != null) {
					encoder.copyTextureToBuffer(textures.get(i), buffers.get(i), 0, () -> {
					}, 0);
				}
			}
			GpuFence fence = encoder.createFence();
			encoder.submit();
			if (!fence.awaitCompletion(TimeUnit.SECONDS.toNanos(5))) {
				MetalMC.LOGGER.warn("[selftest] {}: GPU did not finish in 5 s", name);
				fence.close();
				return false;
			}
			fence.close();

			int drawn = 0;
			for (int i = 0; i < targets.size(); i++) {
				Target t = targets.get(i);
				if (t.state() == null) {
					continue;
				}
				float[] got;
				try (GpuBufferSlice.MappedView mapped = buffers.get(i).map(true, false)) {
					ByteBuffer data = mapped.data().order(ByteOrder.LITTLE_ENDIAN);
					data.position((SIZE * 1 + 1) * t.state().format().blockSize());   // pixel (1, 1), rows packed
					got = decode(t.state().format(), data);
				}
				boolean match = matches(got, t.expect());
				boolean untouched = t.clear() != null && matches(got, clearOf(t));
				if (!untouched) {
					drawn++;
				}
				ok &= match;
				MetalMC.LOGGER.info("[selftest] {} target {} {}: {} got {} want {}", name, i, t.what(), match ? "OK  " : "FAIL",
						fmt(got), fmt(t.expect()));
			}
			if (!strict) {
				MetalMC.LOGGER.info("[selftest] {}: {}", name, drawn > 0 ? "rendered (" + (ok ? "values right" : "values WRONG") + ")"
						: "not rendered (pipeline state refused, see the Metal backend lines above; no crash)");
			}
		} finally {
			for (GpuTextureView v : views) {
				if (v != null) {
					v.close();
				}
			}
			for (GpuTexture t : textures) {
				if (t != null) {
					t.close();
				}
			}
			for (GpuBuffer b : buffers) {
				if (b != null) {
					b.close();
				}
			}
			pipeline.close();
		}
		return ok;
	}

	private static float[] clearOf(Target t) {
		Vector4f c = t.clear();
		return new float[] { c.x, c.y, c.z, c.w };
	}

	private static boolean matches(float[] got, float[] want) {
		for (int i = 0; i < Math.min(got.length, want.length); i++) {
			if (Math.abs(got[i] - want[i]) > 0.01f) {
				return false;
			}
		}
		return true;
	}

	private static String fmt(float[] v) {
		StringBuilder sb = new StringBuilder("(");
		for (int i = 0; i < v.length; i++) {
			sb.append(i == 0 ? "" : ", ").append(String.format("%.3f", v[i]));
		}
		return sb.append(')').toString();
	}

	private static float[] decode(GpuFormat format, ByteBuffer d) {
		return switch (format) {
			case RGBA8_UNORM -> new float[] { (d.get() & 0xFF) / 255f, (d.get() & 0xFF) / 255f, (d.get() & 0xFF) / 255f, (d.get() & 0xFF) / 255f };
			case RGBA16_FLOAT -> new float[] { Float.float16ToFloat(d.getShort()), Float.float16ToFloat(d.getShort()),
					Float.float16ToFloat(d.getShort()), Float.float16ToFloat(d.getShort()) };
			case RGBA32_FLOAT -> new float[] { d.getFloat(), d.getFloat(), d.getFloat(), d.getFloat() };
			case R32_FLOAT -> new float[] { d.getFloat() };
			case RG16_UNORM -> new float[] { (d.getShort() & 0xFFFF) / 65535f, (d.getShort() & 0xFFFF) / 65535f };
			case RGB10A2_UNORM -> {
				int v = d.getInt();
				yield new float[] { (v & 0x3FF) / 1023f, ((v >>> 10) & 0x3FF) / 1023f, ((v >>> 20) & 0x3FF) / 1023f, ((v >>> 30) & 0x3) / 3f };
			}
			case RG11B10_FLOAT -> {
				int v = d.getInt();
				yield new float[] { smallFloat(v & 0x7FF, 6), smallFloat((v >>> 11) & 0x7FF, 6), smallFloat((v >>> 22) & 0x3FF, 5) };
			}
			default -> new float[0];
		};
	}

	/** Unsigned small float (5-bit exponent, `mantissaBits` mantissa), as in RG11B10_FLOAT. */
	private static float smallFloat(int bits, int mantissaBits) {
		int exponent = bits >>> mantissaBits;
		int mantissa = bits & ((1 << mantissaBits) - 1);
		float m = mantissa / (float) (1 << mantissaBits);
		return exponent == 0 ? m * (float) Math.pow(2, -14) : (float) Math.pow(2, exponent - 15) * (1 + m);
	}
}
