# Slim Mesa for MetalMC (experimental)

Zink (OpenGL on Vulkan) + KosmicKrisp (Vulkan on Metal), EGL surfaceless only, no LLVM at runtime. Goal: let mods
that call OpenGL draw into MetalMC's Metal frame (roadmap in `PROGRESS.md`). Not shipped yet.

- `build.sh`: downloads Mesa (checksum checked), applies `patches/` as git commits, builds in `spikes/mesa/`
  (ignored by git): stage 1 build-time tools with LLVM, stage 2 the drivers without LLVM.
- `env.sh`: build environment (Apple clang, bison/flex/llvm tools on PATH).
- `patches/`: changes to Mesa, made with `git format-patch` in `spikes/mesa/mesa-<version>`:
  - 0001: upstream KosmicKrisp commit 8372b9c3 (Robin Kertels, MR 45226, not in 26.3.2): no ShaderWrite usage
    for TRANSFER_DST, so MetalMC's render targets (no ShaderWrite) can be imported.
  - 0002: KosmicKrisp imports MTLTextures (VK_EXTERNAL_MEMORY_HANDLE_TYPE_MTLTEXTURE_BIT_EXT).
  - 0003: Zink + DRI + EGL: `eglCreateImage(EGL_METAL_TEXTURE_ANGLE)` wraps an MTLTexture for GL; the format comes
    from `EGL_LINUX_DRM_FOURCC_EXT` (color) or `EGL_TEXTURE_INTERNAL_FORMAT_ANGLE` (color or depth/stencil).
- `tests/`: `vk_import_test.m` (Vulkan only) and `egl_import_test.m` (GL through Zink, `METALMC_USAGE=1` uses
  MetalMC's exact texture usage, `INTERNAL_FORMAT=1` names the format by GL_RGBA8) and `egl_depth_test.m`
  (`d32`, `d32s8` or `d16`: depth and stencil both ways, depth sampling).

Mesa is MIT licensed (see `docs/license.rst` in the Mesa source). Patches here are under Mesa's license.

Mesa's AI policy (`AGENTS.md` in the Mesa source) applies to `patches/`: commits written by an AI carry the
trailer `Generated-by: LLM`, the AI adds no code comments or commit-message prose there, and nothing is posted
to Mesa's GitLab by an AI. Any text that goes upstream has to be written by a person.
