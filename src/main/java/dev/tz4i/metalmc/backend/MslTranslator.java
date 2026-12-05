package dev.tz4i.metalmc.backend;

import java.nio.IntBuffer;
import java.util.List;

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
 * pipeline's uniform list):
 * - uniform/texel buffer i -> [[buffer(i)]] / [[texture(i)]]; combined image sampler i -> [[texture(i)]] + [[sampler(i)]]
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
	private static final int MSL_VERSION = 3_00_00;   // MSL 3.0 (spvc_msl_make_version)

	private MslTranslator() {
	}

	record Result(String source, String entryPoint) {
	}

	static Result translate(BackendRenderPipeline.CreateInfo.Shader shader, List<BindGroupLayout.UniformDescription> uniforms)
			throws Exception {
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
				binding.stage(executionModel).desc_set(0).binding(i).msl_buffer(i).msl_texture(i).msl_sampler(i);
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
			return new Result(source, entry);
		} finally {
			if (context != 0) {
				Spvc.spvc_context_destroy(context);
			}
		}
	}

	private static void check(int result, long context, String step) throws Exception {
		if (result != Spvc.SPVC_SUCCESS) {
			String detail = context != 0 ? Spvc.spvc_context_get_last_error_string(context) : "";
			throw new Exception("SPIRV-Cross: " + step + " failed (" + result + ") " + detail);
		}
	}
}
