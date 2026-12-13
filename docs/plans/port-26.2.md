# metalmc: port plan for Minecraft 26.2

Written Dec 12, 2026, from the `mc26.3` branch of Tz4i/metalmc (commit 4df7af3, version 0.2.0) and the sources listed at the end. Planning only: nothing was pushed or changed in the repo.

## The short version

The 26.2 port is more than a package rename. Three things change for real:

1. **The window.** 26.2 still uses GLFW. SDL3 only arrived in 26.3 (snapshot 4, July 2026). metalmc's window and surface code is built on SDL, so it needs a GLFW version that puts a CAMetalLayer on the macOS window.
2. **Shaders.** On 26.3 the game hands the backend ready SPIR-V plus a full `BackendRenderPipeline.CreateInfo` (uniform list, vertex attribute bindings). On 26.2 that class, `SpvModule` and `PipelineBuilder` don't exist yet. The backend gets the pipeline and GLSL source and has to produce SPIR-V and the binding layout itself, like vanilla's Vulkan backend does with its `GlslCompiler`.
3. **Smaller API differences everywhere.** No push constants, no `TextureViewAndSampler`, `GpuBuffer`/`GpuTexture` are classes instead of interfaces, a different `GpuBackend` and `GpuDeviceBackend`, and the old package names.

About 80 to 90 percent of the native Objective-C side (buffers, textures, render passes, draws, present) and `MslTranslator` should carry over. The new work is the window, the pipeline/shader front end and the type changes. This estimate is my reading of the code, not something I could build.

**Recommendation:** a new `mc26.2` branch cut from `mc26.3`, with Claude Code first generating the 26.2 sources on your Mac and writing down the exact API before changing code. I couldn't download the 26.2 game jar from here, so every exact method signature below needs that check.

## How the repo should hold 26.2

**Recommended: a separate branch, `mc26.2`, cut from `mc26.3`.**

- It matches what you already do (`mc1.20.1` and `mc26.3` are separate branches, each with its own CLAUDE.md).
- The differences touch nearly every backend file (window, pipeline creation, every resource class). A shared-source setup would fill those files with version switches, which makes Claude Code's work and your testing harder.
- Your GitHub Actions workflow runs on every push to any branch, so `mc26.2` gets its own build and jar automatically with no workflow change.
- Fixes in the native code can be cherry-picked between `mc26.2` and `mc26.3`.

Other options I looked at:

- **One codebase with Stonecutter (or similar multi-version tooling).** Good when versions differ by a few lines. Here 26.2 and 26.3 differ in packages, class vs interface types and the shader front end, so it would be a lot of conditional code. Worth revisiting only if you end up keeping three or more 26.x versions.
- **Gradle subprojects (`common` + `mc26.2` + `mc26.3`).** Would let the native code and the Metal shader live once. Possible later; more setup than the port needs now.

## Every change the port needs

Sources are in brackets: \[26.3 primer\], \[26.2 primer\], \[code\] = the metalmc repo, \[GoL\] = GamingOnLinux, \[Fabric\] = Fabric's 26.2 post, \[Modrinth\]. "Unsure" means I couldn't confirm it and Claude Code must check it in the generated 26.2 sources.

### 1. Build files and metadata

| File | 26.3 value | 26.2 value | Source |
| --- | --- | --- | --- |
| gradle.properties `minecraft_version` | 26.3 | 26.2 |  |
| gradle.properties `fabric_api_version` | 0.169.0+26.3 | 0.154.0+26.2 (newest I found, July 1 2026; check for a newer 26.2 build) | \[Modrinth\] |
| gradle.properties `sodium_version` | mc26.3-0.9.4-beta.3-fabric | Sodium 0.9.1 for 26.2 (release, July 8 2026); maven string probably `mc26.2-0.9.1-fabric`, unsure | \[Modrinth\] |
| gradle.properties `loader_version` | 0.20.1 | keep 0.20.1 (Loader isn't tied to a game version) |  |
| gradle.properties `loom_version` | 1.19-SNAPSHOT | Fabric's 26.2 post names Loom 1.17; 1.19 will probably also work, unsure | \[Fabric\] |
| gradle.properties `version` | 0.2.0 | I suggest `0.2.0-mc26.2` so the Modrinth versions don't clash |  |
| Java | 25 | 25 (26.2 needs Java 25) | minecraft.wiki |
| fabric.mod.json `depends.minecraft` | "26.3" | "26.2" |  |
| CLAUDE.md, README, docs/ARCHITECTURE.md, PROGRESS.md, CHANGELOG.md, docs/modrinth.md | describe 26.3 | describe 26.2 |  |

The build workflow (`.github/workflows/build.yml`) needs no change.

### 2. Package renames (renderpearl back to blaze3d)

26.3 moved the render API from `com.mojang.blaze3d` into `com.mojang.renderpearl` \[26.3 primer\]. Going back, the classes metalmc uses map like this:

| 26.3 (what metalmc imports now) | 26.2 |
| --- | --- |
| `renderpearl.api.GpuFormat` | `blaze3d.textures.GpuFormat` |
| `renderpearl.api.buffers.GpuBuffer`, `GpuBufferSlice` | `blaze3d.buffers.*` |
| `renderpearl.api.buffers.TransientMemory` | `blaze3d.systems.TransientMemory` |
| `renderpearl.api.commands.GpuFence` | `blaze3d.GpuFence` |
| `renderpearl.api.commands.GpuQueryPool`, `RenderPass`, `RenderPassDescriptor` | `blaze3d.systems.*` |
| `renderpearl.api.device.*` (GpuBackend, GpuDevice, GpuSurface, DeviceInfo, DeviceLimits, DeviceFeatures, DeviceType, HintsAndWorkarounds, BackendCreationException, SurfaceException) | `blaze3d.systems.*` |
| `renderpearl.api.device.GpuDebugOptions` | `blaze3d.shaders.GpuDebugOptions` |
| `renderpearl.api.pipeline.IndexType` | `blaze3d.IndexType` |
| `renderpearl.api.pipeline.BindGroupLayout`, `BlendFunction`, `DepthStencilState`, `RenderPipeline`, `ColorTargetState` | `blaze3d.pipeline.*` |
| `renderpearl.api.pipeline.PolygonMode` | `blaze3d.platform.PolygonMode` |
| `renderpearl.api.pipeline.ShaderType`, `UniformType` | `blaze3d.shaders.*` |
| `renderpearl.api.textures.*` (GpuTexture, GpuTextureView, GpuSampler, AddressMode, FilterMode) | `blaze3d.textures.*` |
| `renderpearl.backend.api.GpuDeviceBackend`, `CommandEncoderBackend`, `RenderPassBackend`, `GpuSurfaceBackend` | `blaze3d.systems.*` |
| `renderpearl.frontend.FrontendGpuDevice` | `blaze3d.systems.GpuDevice` (a class in 26.2) |
| `renderpearl.backend.api.BackendRenderPipeline` | no direct match; nearest is `blaze3d.pipeline.CompiledRenderPipeline` (unsure) |
| `renderpearl.util.TextureViewAndSampler` | doesn't exist in 26.2 |

The 26.2 side of this table comes from reversing the 26.3 primer's move list and the 26.2 primer's package list. `ShaderType`'s and `PolygonMode`'s exact 26.2 packages are unsure.

### 3. Window and surface (biggest change)

- **26.2 uses GLFW, not SDL** \[GoL, July 16 2026: SDL3 replaced GLFW in 26.3 snapshot 4; 26.3 primer: `GLFWErrorCapture`, `GLFWErrorScope` and `platform.GLX` removed in 26.3\].
- `GpuBackend` in 26.2 has `setWindowHints` and `handleWindowCreationErrors`, and no `loadLibrary`, `unloadLibrary` or `createWindow` \[26.3 primer\]. So `MetalBackend.createWindow` (SDL\_CreateWindow with SDL\_WINDOW\_METAL) goes away. Instead, `setWindowHints` sets `GLFW_CLIENT_API = GLFW_NO_API` (no OpenGL context), like the Vulkan backend.
- The Metal-active check in `loadLibrary` moves into `createDevice` (or the mixin, which already checks it).
- `MetalSurface` uses `SDL_Metal_CreateView` / `SDL_Metal_GetLayer`. On 26.2 it needs: LWJGL's `GLFWNativeCocoa.glfwGetCocoaWindow(window)` to get the NSWindow, then a new native function that sets `contentView.wantsLayer = YES`, attaches a `CAMetalLayer`, sets `contentsScale` to the window's `backingScaleFactor`, and passes that layer to the existing `nativeSurfaceCreate`. Must run on the main thread (GLFW on macOS already does).
- `GpuDeviceBackend.createSurface` in 26.2 has no `BooleanSupplier isIconified` \[26.3 primer\]. The surface can ask GLFW instead (`glfwGetWindowAttrib(window, GLFW_ICONIFIED)`).
- Retina sizing: the CAMetalLayer's drawable size must follow the framebuffer size (`configure` already gets width and height; check that they are framebuffer pixels on 26.2). Unsure.

### 4. Shaders and pipelines (second biggest change)

What 26.3 does: `GpuDeviceBackend.compilePipeline(BackendRenderPipeline.CreateInfo)` gives metalmc the SPIR-V for each stage, the flattened uniform list, the vertex attribute bindings and the vertex buffer layouts. `MetalPipeline.create` and `MslTranslator` are built on that \[code\].

What 26.2 has instead \[26.2 and 26.3 primers\]:

- `GpuDeviceBackend.precompilePipeline` (renamed `compilePipeline` in 26.3), returning a `CompiledRenderPipeline`. Its exact parameters are unsure; likely the `RenderPipeline` plus a `ShaderSource`.
- GLSL to SPIR-V lives inside the Vulkan backend: `com.mojang.blaze3d.vulkan.glsl.GlslCompiler`, `IntermediaryShaderModule`, `SpvcUtil`, `SpvSampler`, `SpvUniformBuffer`, `SpvVariable`. All of these were removed or reworked in 26.3.
- Shader source still uses `#moj_import`, and `in`/`out` variables don't need explicit `layout(location = N)` yet (both changed in 26.3).
- `RenderPipeline` has `getVertexShader` / `getFragmentShader` and `getColorTargetState`, and no push constant size.
- `BindGroupLayout` still has `getSamplers`, `getUniforms`, `flattenSamplers` and `flattenUniforms`.

Plan for metalmc's `precompilePipeline`:

1. Get GLSL for both stages from the `ShaderSource` (preprocessed with `#moj_import` resolved, the way vanilla does).
2. Compile GLSL to SPIR-V. First choice: call vanilla's `GlslCompiler` if it can run without a Vulkan device (unsure). Fallback: call shaderc through LWJGL directly with auto-mapped locations and bindings, targeting Vulkan (so depth is 0..1, matching Metal).
3. Build the binding table ourselves: set 0, binding i = position in the pipeline's flattened uniform and sampler list, same numbering the 26.3 frontend did. Reflect the SPIR-V with SPIRV-Cross to match each block or sampler name to its index.
4. Map vertex attributes: match the vertex shader's input names (reflected) to the pipeline's `VertexFormat` elements to get location, slot and offset. In 26.3 this came ready in `attribBindings`.
5. Feed the result into the existing `MslTranslator` and native pipeline code unchanged.

Unsure: whether `lwjgl-shaderc` and `lwjgl-spvc` ship with 26.2. The `SpvcUtil` class name strongly suggests spvc does. Claude Code should check the 26.2 library list.

### 5. Resource and pass classes

- **GpuBuffer, GpuTexture, GpuTextureView, GpuSampler** are classes in 26.2. 26.3 turned them into interfaces and added `isClosed` \[26.3 primer\]. `MetalBuffer`, `MetalTexture`, `MetalTextureView`, `MetalSampler` change from `implements` to `extends`, call the super constructor and drop overrides the class already has.
- **Push constants** don't exist in 26.2. Remove `MetalRenderPass.pushConstants`. The `[[buffer(14)]]` slot just stays unused.
- **`RenderPassBackend.setUniform`** is not one merged call taking an `Object` in 26.2 \[26.3 primer\]. The 26.2 versions (probably separate calls for buffers and for texture + sampler, possibly by name) are unsure. `TextureViewAndSampler` doesn't exist, so that branch of `setUniform` becomes its own method.
- **`drawMultipleIndexed`** is on `RenderPassBackend` in 26.2 (moved to the frontend in 26.3) \[26.3 primer\]. metalmc must implement it; it can loop over the existing `drawIndexed`.
- **`setPipeline`** takes the 26.2 compiled-pipeline type instead of `BackendRenderPipeline`.
- **`RenderPassDescriptor`** isn't a record in 26.2 (`create` instead of `builder`), so its accessors may differ.
- **`GpuQueryPool`** doesn't use `UncheckedAutoCloseable` in 26.2; check `close()`.
- **`GpuDeviceBackend`**: add `clearPipelineCache` and `getTimestampNow`; remove `getTimestampCalibrationOffset` \[26.3 primer\].
- **Device records**: 26.3 added fields, so the 26.2 constructors are shorter. Drop `wireframeFillMode` from `DeviceFeatures`, `maxDrawIndirectDrawCount` from `DeviceLimits`, and `isExplicitDepthRequired` plus `multiDrawIndirectHasKnownIssues` from `HintsAndWorkarounds` \[26.3 primer\]. Check the exact field order in `DeviceInfo` too.
- **Device creation**: `GpuBackend.createDevice` in 26.2 takes a `Runnable` for the critical startup shaders \[26.2 primer\], and `MetalBackend` returns `new GpuDevice(metalDevice, thatRunnable)` (or whatever the 26.2 constructor wants) instead of `new FrontendGpuDevice(...)`. Exact parameters unsure.
- **Depth**: 26.2 already uses reversed depth (`GREATER_THAN_OR_EQUAL`) \[26.2 primer\], same as 26.3, so the native depth code shouldn't change.

### 6. Other code

- `PreferredGraphicsApiMixin`: `PreferredGraphicsApi` exists in 26.2 \[26.2 primer\]. That `getBackendsToTry` exists with the same shape is unsure. If it doesn't, the mixin must find the 26.2 spot where the backend list is built.
- `Hologram` (debug HUD): uses `GuiGraphicsExtractor`, `GuiElementRenderState`, `RenderPipelines.GUI` and Fabric's `HudElementRegistry`. `GuiGraphicsExtractor` exists in 26.2 \[26.2 primer\]; the rest should, but check that it compiles.
- OIT (improved transparency) pipelines are new in 26.3 \[26.3 primer\]. metalmc has no OIT-specific code \[code\], so nothing to remove.

### 7. Sodium on 26.2

- Sodium 0.9.0 for 26.2 (June 16, 2026) moved all its rendering onto Mojang's Blaze3D API and added experimental Vulkan; 0.9.1 (July 8) is the newest 26.2 release I found \[Modrinth\].
- On 26.3, Sodium picks its OpenGL draw path for any device that isn't Vulkan and draws only through the render-pass API \[code: docs/ARCHITECTURE.md\]. That this holds for Sodium 0.9.1 on 26.2 is unsure. If its 26.2 OpenGL path still makes raw OpenGL calls anywhere, those break on Metal. Claude Code should read Sodium's 26.2 source (read only, PolyForm Shield, no copying) before the Sodium step.

## Risky parts

1. **Shader front end.** If vanilla's 26.2 `GlslCompiler` can't be used without a Vulkan device, metalmc needs its own GLSL preprocessing and shaderc call, plus correct binding and attribute matching. Mistakes here show up as black or garbled screens with no error.
2. **GLFW + CAMetalLayer.** New native code; Retina scale and resize handling need testing on your Mac.
3. **Sodium's 26.2 draw path** may not be as backend-neutral as on 26.3.
4. **Unconfirmed signatures.** I couldn't read the 26.2 game classes from here, so the exact methods above are from the primers. Step 1 of the brief fixes that.
5. **Fallback.** If the Metal backend fails at startup, 26.2 must fall back to OpenGL by itself, same rule as your CLAUDE.md. The GLFW window hint (`NO_API`) must not stop the OpenGL fallback from creating its window. Unsure how 26.2 recreates the window between backends.

## Brief for Claude Code

Paste this into Claude Code in your metalmc folder.

> We're porting metalmc to Minecraft 26.2 on a new branch. Work in small steps; after each step build, then stop and tell me exactly what to test in-game.
>
> **Step 0: Branch.** From `mc26.3`, create branch `mc26.2`. Don't change `mc26.3`.
>
> **Step 1: Read 26.2 before changing code.** Change `gradle.properties` to `minecraft_version=26.2`, `fabric_api_version=0.154.0+26.2` (use a newer 26.2 build if one exists), Sodium to the newest 26.2 build on the Modrinth maven (0.9.1 or later), and `fabric.mod.json` to `"minecraft": "26.2"`. Run `./gradlew genSources`. Then write `docs/API-26.2.md` with the exact 26.2 signatures of: `GpuBackend`, `GpuDevice` (constructor), `GpuDeviceBackend`, `GpuSurfaceBackend`, `CommandEncoderBackend`, `RenderPassBackend`, `CompiledRenderPipeline`, `GpuBuffer`, `GpuTexture`, `GpuTextureView`, `GpuSampler`, `GpuQueryPool`, `TransientMemory`, `RenderPassDescriptor`, `DeviceInfo`, `DeviceLimits`, `DeviceFeatures`, `HintsAndWorkarounds`, `BindGroupLayout`, `RenderPipeline`, `ShaderSource`, `PreferredGraphicsApi`, and how the Vulkan backend creates its window (`setWindowHints`) and compiles pipelines (`GlslCompiler`, `IntermediaryShaderModule`). Also list whether `lwjgl-shaderc` and `lwjgl-spvc` are in 26.2's libraries. Compare each with what our 26.3 backend implements and list every difference. Minecraft source is read only; never copy it into the mod. Show me the list before step 2.
>
> **Step 2: Compile.** Fix imports (`com.mojang.renderpearl.*` back to the 26.2 `com.mojang.blaze3d.*` packages), switch resource classes from interfaces to subclasses where 26.2 uses classes, remove push constants and `TextureViewAndSampler`, adjust device records, add `clearPipelineCache`, `getTimestampNow`, `drawMultipleIndexed`. Stub `precompilePipeline` so it returns a pipeline whose draws are skipped. Goal: `./gradlew build` passes. Keep `-Dmetalmc.enabled=false` working.
>
> **Step 3: Window.** Replace the SDL window and view with GLFW: set `GLFW_CLIENT_API=GLFW_NO_API` in `setWindowHints`, and add a native function that attaches a `CAMetalLayer` to the NSWindow from `glfwGetCocoaWindow` (contentsScale = backingScaleFactor). Get iconified state from GLFW. Goal: the window opens with Metal and clears to a color; `-Dmetalmc.testFailBackend=true` still falls back to OpenGL without a crash.
>
> **Step 4: Shaders.** Implement `precompilePipeline`: GLSL from `ShaderSource` -> SPIR-V (vanilla `GlslCompiler` if usable without Vulkan, else LWJGL shaderc with auto-mapped locations, Vulkan target) -> binding table (set 0, binding = index in the flattened uniform/sampler list, matched by SPIRV-Cross reflection) -> vertex attributes matched by name to the `VertexFormat` -> existing `MslTranslator` and native pipeline code. Log failed pipelines once and skip their draws. Goal: title screen and menus look right.
>
> **Step 5: Uniforms and draws.** Wire the 26.2 `setUniform` / texture binding calls into the existing native slots. Goal: world renders in vanilla (run with `-PnoSodium`): terrain, entities, sky, particles, post effects.
>
> **Step 6: Sodium.** Read Sodium 0.9.x for 26.2 (read only, don't copy: PolyForm Shield) and check which draw path it picks on a non-Vulkan device and whether it calls OpenGL directly anywhere. Then test with Sodium.
>
> **Step 7: Release prep.** Version `0.2.0-mc26.2` (or what I choose), update CLAUDE.md for this branch, README, docs/ARCHITECTURE.md, PROGRESS.md, CHANGELOG.md, docs/modrinth.md and docs/NOTES.md. Don't push or publish until I say so.

## Sources

- metalmc repo, branch `mc26.3`: https://github.com/Tz4i/metalmc
- NeoForged primer 26.3 (renderpearl move, backend interface changes, push constants, OIT): https://docs.neoforged.net/primer/docs/26.3/
- NeoForged primer 26.2 (backend split, Vulkan, GlslCompiler, GpuBackend.createDevice, reversed depth): https://docs.neoforged.net/primer/docs/26.2/
- GamingOnLinux, July 16 2026 (SDL3 replaced GLFW in 26.3 snapshot 4): https://gamingonlinux.com/2026/07/minecraft-26-3-snapshot-4-brings-sdl3-and-prefers-wayland-on-linux
- Fabric's 26.2 post (Loom 1.17, experimental Vulkan, OpenGL default): https://fabricmc.net/2026/06/15/262.html
- Fabric API 0.154.0+26.2: https://modrinth.com/mod/fabric-api/version/0.154.0+26.2
- Sodium 0.9.0 for 26.2: https://modrinth.com/mod/sodium/version/mc26.2-0.9.0-fabric
- Sodium 0.9.1 for 26.2: https://modrinth.com/mod/sodium/version/mc26.2-0.9.1-fabric

Not checked: the 26.2 game jar itself (Mojang's download server and the Modrinth maven were blocked from where I worked), so all exact 26.2 signatures need step 1 of the brief.
