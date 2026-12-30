package dev.tz4i.metalmc.backend;

import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.spvc.Spv;
import org.lwjgl.util.spvc.Spvc;
import org.lwjgl.util.spvc.SpvcMslResourceBinding;

/**
 * Translates one of Minecraft's SPIR-V shader stages to Metal Shading Language with SPIRV-Cross (lwjgl-spvc,
 * shipped with the game).
 *
 * Resource slots (the frontend has already renumbered every descriptor to set 0, binding = index in the
 * pipeline's uniform list). Each resource kind has its own counter (Slots), so a pipeline with many uniforms
 * doesn't run into the push constants, the vertex buffers or Metal's per-stage limits:
 * - uniform buffer -> [[buffer(n)]], n = 0, 1, ... skipping PUSH_CONSTANTS_INDEX, below VERTEX_BUFFER_BASE
 * - texel buffer -> [[texture(n)]]; combined image sampler -> [[texture(n)]] + [[sampler(m)]] (m < MAX_SAMPLERS)
 * - more than MAX_SAMPLERS samplers (or -Dmetalmc.forceSamplerTable=true): a "sampler table". Textures stay in
 *   their slots; the samplers become entries of an array<sampler, n> at [[buffer(SAMPLER_TABLE_INDEX)]], filled with
 *   gpuResourceIDs at draw time (useSamplerTable rewrites SPIRV-Cross's entry point; uniform buffers skip that slot)
 * - push constants -> [[buffer(PUSH_CONSTANTS_INDEX)]]
 * - vertex buffer slot s -> [[buffer(VERTEX_BUFFER_BASE + s)]] (vertex descriptor, see the native side)
 *
 * FLIP_VERTEX_Y negates gl_Position.y so images are laid out like on renderpearl's GL and Vulkan backends (clip-space
 * "up" in the last row); the present shader turns the final image over, like Vulkan's present blit. Front faces are
 * clockwise, as on Vulkan. Depth is 0..1 in both.
 */
final class MslTranslator {
	static final int PUSH_CONSTANTS_INDEX = 14;
	static final int VERTEX_BUFFER_BASE = 16;
	static final int SAMPLER_TABLE_INDEX = 15;
	static final int MAX_SAMPLERS = 16;   // Metal's sampler argument table per stage
	static final int MAX_TABLE_SAMPLERS = 512;   // 4 KiB of IDs: setBytes' limit (MMC_MAX_TABLE_SAMPLERS)
	static final int MAX_TEXTURES = 128;   // Metal's texture argument table per stage on Apple GPUs
	private static final boolean FORCE_SAMPLER_TABLE = Boolean.getBoolean("metalmc.forceSamplerTable");   // development
	private static final int MSL_VERSION = 3_00_00;   // MSL 3.0 (spvc_msl_make_version)

	private MslTranslator() {
	}

	record Result(String source, String entryPoint) {
	}

	/** Metal slot of each uniform (by uniform index) for its resource kind; -1 where the kind doesn't apply. */
	record Slots(int[] buffer, int[] texture, int[] sampler, boolean samplerTable, int samplerCount) {
		static Slots assign(List<BindGroupLayout.UniformDescription> uniforms) throws Exception {
			int n = uniforms.size();
			int samplers = 0;
			for (BindGroupLayout.UniformDescription uniform : uniforms) {
				if (uniform.type() == com.mojang.renderpearl.api.pipeline.UniformType.COMBINED_IMAGE_SAMPLER) {
					samplers++;
				}
			}
			boolean table = samplers > MAX_SAMPLERS || (FORCE_SAMPLER_TABLE && samplers > 0);
			int samplerLimit = table ? MAX_TABLE_SAMPLERS : MAX_SAMPLERS;
			int[] buffer = new int[n];
			int[] texture = new int[n];
			int[] sampler = new int[n];
			int nextBuffer = 0;
			int nextTexture = 0;
			int nextSampler = 0;
			for (int i = 0; i < n; i++) {
				buffer[i] = texture[i] = sampler[i] = -1;
				BindGroupLayout.UniformDescription uniform = uniforms.get(i);
				switch (uniform.type()) {
					case UNIFORM_BUFFER -> {
						if (nextBuffer == PUSH_CONSTANTS_INDEX) {
							nextBuffer++;
						}
						if (table && nextBuffer == SAMPLER_TABLE_INDEX) {
							nextBuffer++;
						}
						if (nextBuffer >= VERTEX_BUFFER_BASE) {
							throw new Exception("too many uniform buffers (" + uniform.name() + "): Metal slots 0-" + (VERTEX_BUFFER_BASE - 1)
									+ " are used up");
						}
						buffer[i] = nextBuffer++;
					}
					case TEXEL_BUFFER -> texture[i] = nextTexture++;
					case COMBINED_IMAGE_SAMPLER -> {
						if (nextSampler >= samplerLimit) {
							throw new Exception("too many samplers (" + uniform.name() + "): at most " + samplerLimit);
						}
						texture[i] = nextTexture++;
						sampler[i] = nextSampler++;
					}
				}
			}
			if (nextTexture > MAX_TEXTURES) {
				throw new Exception("too many textures (" + nextTexture + "): Metal allows " + MAX_TEXTURES + " per stage");
			}
			return new Slots(buffer, texture, sampler, table, nextSampler);
		}

		/** e.g. "Projection=b0 Sampler0=t0/s0 CloudFaces=t1", for the log. */
		String describe(List<BindGroupLayout.UniformDescription> uniforms) {
			StringBuilder sb = new StringBuilder();
			for (int i = 0; i < uniforms.size(); i++) {
				sb.append(i == 0 ? "" : " ").append(uniforms.get(i).name()).append('=');
				if (buffer[i] >= 0) {
					sb.append('b').append(buffer[i]);
				} else {
					sb.append('t').append(texture[i]);
					if (sampler[i] >= 0) {
						sb.append("/s").append(sampler[i]);
					}
				}
			}
			if (samplerTable) {
				sb.append(" (sampler table of ").append(samplerCount).append(" at b").append(SAMPLER_TABLE_INDEX).append(')');
			}
			return sb.toString();
		}
	}

	static Result translate(BackendRenderPipeline.CreateInfo.Shader shader, List<BindGroupLayout.UniformDescription> uniforms,
			Slots slots) throws Exception {
		ShaderType type = shader.module().type();
		int executionModel = type == ShaderType.VERTEX ? Spv.SpvExecutionModelVertex : Spv.SpvExecutionModelFragment;
		IntBuffer spirv = shader.module().spv().asIntBuffer();
		long context = 0;
		try (MemoryStack stack = MemoryStack.stackPush()) {
			PointerBuffer out = stack.callocPointer(1);
			check(Spvc.spvc_context_create(out), 0, "create context");
			context = out.get(0);
			check(Spvc.spvc_context_parse_spirv(context, spirv, spirv.remaining(), out), context, "parse SPIR-V");
			long ir = out.get(0);
			check(Spvc.spvc_context_create_compiler(context, Spvc.SPVC_BACKEND_MSL, ir, Spvc.SPVC_CAPTURE_MODE_TAKE_OWNERSHIP, out), context,
					"create MSL compiler");
			long compiler = out.get(0);

			check(Spvc.spvc_compiler_create_compiler_options(compiler, out), context, "create options");
			long options = out.get(0);
			Spvc.spvc_compiler_options_set_uint(options, Spvc.SPVC_COMPILER_OPTION_MSL_VERSION, MSL_VERSION);
			Spvc.spvc_compiler_options_set_uint(options, Spvc.SPVC_COMPILER_OPTION_MSL_PLATFORM, Spvc.SPVC_MSL_PLATFORM_MACOS);
			Spvc.spvc_compiler_options_set_bool(options, Spvc.SPVC_COMPILER_OPTION_MSL_TEXTURE_BUFFER_NATIVE, true);
			if (type == ShaderType.VERTEX) {
				Spvc.spvc_compiler_options_set_bool(options, Spvc.SPVC_COMPILER_OPTION_FLIP_VERTEX_Y, true);
			}

			SpvcMslResourceBinding binding = SpvcMslResourceBinding.calloc(stack);
			for (int i = 0; i < uniforms.size(); i++) {
				Spvc.spvc_msl_resource_binding_init(binding);
				binding.stage(executionModel).desc_set(0).binding(i).msl_buffer(Math.max(slots.buffer()[i], 0))
						.msl_texture(Math.max(slots.texture()[i], 0)).msl_sampler(Math.max(slots.sampler()[i], 0));
				check(Spvc.spvc_compiler_msl_add_resource_binding(compiler, binding), context, "bind uniform " + uniforms.get(i).name());
			}
			Spvc.spvc_msl_resource_binding_init(binding);
			binding.stage(executionModel).desc_set(Spvc.SPVC_MSL_PUSH_CONSTANT_DESC_SET).binding(Spvc.SPVC_MSL_PUSH_CONSTANT_BINDING)
					.msl_buffer(PUSH_CONSTANTS_INDEX);
			check(Spvc.spvc_compiler_msl_add_resource_binding(compiler, binding), context, "bind push constants");

			check(Spvc.spvc_compiler_set_entry_point(compiler, shader.entryPoint(), executionModel), context, "set entry point");
			check(Spvc.spvc_compiler_install_compiler_options(compiler, options), context, "install options");
			check(Spvc.spvc_compiler_compile(compiler, out), context, "compile");
			String source = MemoryUtil.memUTF8(out.get(0));
			String entry = Spvc.spvc_compiler_get_cleansed_entry_point_name(compiler, shader.entryPoint(), executionModel);
			if (slots.samplerTable()) {
				source = useSamplerTable(source, entry, slots.samplerCount());
			}
			return new Result(source, entry);
		} finally {
			if (context != 0) {
				Spvc.spvc_context_destroy(context);
			}
		}
	}

	private static final Pattern SAMPLER_PARAM = Pattern.compile("sampler (\\w+) \\[\\[sampler\\((\\d+)\\)\\]\\]");

	/**
	 * Rewrites SPIRV-Cross's entry point so its samplers come from the sampler table: each `sampler X [[sampler(n)]]`
	 * parameter is removed and becomes a local `sampler X = mmcSamplers.s[n];` (helper functions still get X by
	 * name). Throws if a sampler slot is left, so the pipeline is refused rather than drawn wrong.
	 */
	static String useSamplerTable(String msl, String entry, int size) throws Exception {
		Matcher head = Pattern.compile("(?m)^(vertex|fragment) [^\\n(]* " + Pattern.quote(entry) + "\\(").matcher(msl);
		if (!head.find()) {
			throw new Exception("sampler table: entry point " + entry + " not found in the MSL");
		}
		int open = head.end() - 1;
		int close = -1;
		int depth = 0;
		for (int i = open; i < msl.length() && close < 0; i++) {
			char c = msl.charAt(i);
			if (c == '(') {
				depth++;
			} else if (c == ')' && --depth == 0) {
				close = i;
			}
		}
		int brace = close < 0 ? -1 : msl.indexOf('{', close);
		if (brace < 0) {
			throw new Exception("sampler table: could not parse the entry point of " + entry);
		}
		List<String> kept = new ArrayList<>();
		StringBuilder locals = new StringBuilder();
		for (String param : splitParams(msl.substring(open + 1, close))) {
			Matcher m = SAMPLER_PARAM.matcher(param);
			if (m.matches()) {
				locals.append("    sampler ").append(m.group(1)).append(" = mmcSamplers.s[").append(m.group(2)).append("];\n");
			} else {
				kept.add(param);
			}
		}
		String result = msl;
		if (!locals.isEmpty()) {   // a stage without samplers stays as it is
			kept.add("constant MMCSamplerTable& mmcSamplers [[buffer(" + SAMPLER_TABLE_INDEX + ")]]");
			result = msl.substring(0, head.start()) + "struct MMCSamplerTable\n{\n    array<sampler, " + size + "> s;\n};\n\n"
					+ msl.substring(head.start(), open + 1) + String.join(", ", kept) + msl.substring(close, brace + 1) + "\n" + locals
					+ msl.substring(brace + 1);
		}
		if (result.contains("[[sampler(")) {
			throw new Exception("sampler table: a sampler slot is left in " + entry + " (sampler arrays aren't supported)");
		}
		return result;
	}

	/** Splits a parameter list at top-level commas (attributes like [[sampler(0)]] and templates contain none). */
	private static List<String> splitParams(String params) {
		List<String> out = new ArrayList<>();
		int depth = 0;
		int start = 0;
		for (int i = 0; i < params.length(); i++) {
			char c = params.charAt(i);
			if (c == '(' || c == '[' || c == '<') {
				depth++;
			} else if (c == ')' || c == ']' || c == '>') {
				depth--;
			} else if (c == ',' && depth == 0) {
				out.add(params.substring(start, i).trim());
				start = i + 1;
			}
		}
		if (!params.isBlank()) {
			out.add(params.substring(start).trim());
		}
		return out;
	}

	private static void check(int result, long context, String step) throws Exception {
		if (result != Spvc.SPVC_SUCCESS) {
			String detail = context != 0 ? Spvc.spvc_context_get_last_error_string(context) : "";
			throw new Exception("SPIRV-Cross: " + step + " failed (" + result + ") " + detail);
		}
	}
}
