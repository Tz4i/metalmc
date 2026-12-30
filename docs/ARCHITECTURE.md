# How the Metal backend works (branch `mc26.3`)

Minecraft 26.3 renders through "renderpearl", which has swappable graphics backends (OpenGL, Vulkan). MetalMC
adds a third one. The game's frontend (resource tracking, validation, pipelines described as data, shaders as
SPIR-V) stays Minecraft's; MetalMC implements the backend interfaces underneath it.

## Pieces
| Part | Where | Job |
|---|---|---|
| Entrypoint | `MetalMC.java` | Reads the config, checks for Iris, loads `libmetalmc.dylib`, creates the MTLDevice, registers the hologram. Every failure leaves Metal off (`offReason()` says why). |
| Config | `MetalMcConfig.java` | `config/metalmc.properties` (`enabled`), overridden by `-Dmetalmc.enabled` |
| Backend choice | `mixin/PreferredGraphicsApiMixin.java` | Puts `MetalBackend` first in the list of backends to try, only for Graphics API = Default and only when Metal is active |
| Backend | `backend/MetalBackend.java` | Creates the SDL window (`SDL_WINDOW_METAL`) and the device; throws `BackendCreationException` on any failure so Minecraft tries the next backend |
| Device | `backend/MetalDevice.java` | Buffers, textures, views, samplers, pipelines, query pools, the reported features and limits |
| Commands | `backend/MetalCommandEncoder.java` | Copies, clears, render passes, submit, fences |
| Render pass | `backend/MetalRenderPass.java` | Pipeline, uniforms, vertex/index buffers, scissor, draws |
| Shaders | `backend/MslTranslator.java` | SPIR-V to Metal Shading Language with SPIRV-Cross |
| Pipelines | `backend/MetalPipeline.java` | Translates both stages and hands the pipeline description to the native side |
| Extensions | `backend/MetalExtensions.java` | Metal features renderpearl's API lacks, for code that knows it runs on Metal: comparison (shadow) samplers |
| Window image | `backend/MetalSurface.java` | Acquire, blit into the drawable, present |
| Stats | `backend/MetalStats.java` | Per-frame counters and waits, 1 s snapshots for the hologram, a log line in dev |
| Hologram | `hud/Hologram.java` | Hold H: live stats drawn as a HUD element |
| Native | `src/main/native/backend.m` | The backend's Metal calls (Objective-C, JNI); `metalmc.m`: ABI version, device creation and info; `metalmc.h`: shared declarations |
| Metal shaders | `resources/metalmc/shaders/backend.metal` | The present blit and the partial-clear triangle |

Java and native code must agree on `MetalNative.ABI_VERSION` / `METALMC_ABI_VERSION`; loading fails cleanly
when they don't.

## Startup and fallbacks
1. Client init (before the backend is chosen): config off, Iris/Oculus loaded, not an Apple Silicon Mac, or the
   dylib/device failing: Metal stays off, the game runs as if MetalMC were absent.
2. Minecraft asks for the backends to try. With Graphics API = Default, Metal is first; with OpenGL or Vulkan
   chosen, Metal is skipped.
3. `MetalBackend` creates the window and device. Any failure throws `BackendCreationException`; Minecraft logs
   "Failed to create backend Metal (MetalMC)" and tries OpenGL. `-Dmetalmc.testFailBackend=true` simulates this.
4. Minecraft's own safety net: if a startup did not finish cleanly, the next start forces OpenGL and saves it
   in `options.txt`. This is vanilla behaviour, not ours.

## Shaders and resource slots
The frontend compiles GLSL to SPIR-V and renumbers every descriptor to set 0, binding = the uniform's index in
the pipeline. `MslTranslator.Slots` gives each resource kind its own counter, once per pipeline, in uniform order;
`MetalRenderPass.setUniform` looks the slot up in the bound pipeline's table (the frontend re-sends every uniform
after `setPipeline`, so the table always matches):

| Resource | Metal slot |
|---|---|
| uniform buffer | `[[buffer(n)]]`, n = 0, 1, ... skipping 14 (and 15 with a sampler table), up to 15 |
| sampled texture | `[[texture(n)]]` (n < 128) + `[[sampler(m)]]` (m < 16: Metal's per-stage limit, counted over the whole pipeline because both stages share the table) |
| more than 16 samplers | textures as above; samplers from a sampler table at `[[buffer(15)]]` (see below) |
| texel buffer (clouds) | `[[texture(n)]]` (a texture view over the buffer, made per bind) |
| push constants | `[[buffer(14)]]` |
| vertex buffer slot s | `[[buffer(16 + s)]]` |

A pipeline that needs more buffer or texture slots fails to build with a clear log line (draws skipped).

**Sampler table.** Metal has 16 sampler slots per stage but 128 texture slots, and sampler slots are fixed when
the shader is compiled while sampler objects only arrive at draw time. So a pipeline with more than 16 samplers
gets a sampler table: `MslTranslator.useSamplerTable` rewrites SPIRV-Cross's entry point, replacing each
`sampler X [[sampler(m)]]` parameter with `constant MMCSamplerTable& mmcSamplers [[buffer(15)]]` and a local
`sampler X = mmcSamplers.s[m];` (`struct MMCSamplerTable { array<sampler, n> s; }`). At bind time the texture goes
to its slot as usual and the sampler's `gpuResourceID` goes into the encoder's table, which is sent whole with
setBytes (up to 512 samplers). Sampler states are made with `supportArgumentBuffers` and cached by their settings,
never freed, because the table holds only raw IDs. Pipelines with 16 or fewer samplers (all of vanilla) are
unchanged. `-Dmetalmc.forceSamplerTable=true` uses the table for every pipeline with a sampler (dev check).
In dev (or with `-Dmetalmc.stats=true`) each pipeline's slot table is logged once, e.g. `Projection=b0 Sampler0=t0/s0`.

Options: MSL 3.0, macOS, native texture buffers, and `FLIP_VERTEX_Y` on vertex shaders. Pipeline state objects
are built per attachment-format combination on first use and cached in the native pipeline. A pipeline that
fails to translate or compile is logged and its draws are skipped (no crash).

## Formats Metal doesn't have
- **D24_UNORM_S8_UINT** is stored as Depth32Float_Stencil8 (Apple GPUs have no 24-bit depth).
- **3-component colour formats** (RGB8/16/32, unorm, snorm, int, float) are stored as their RGBA version, with
  alpha kept at 1 like OpenGL and Vulkan read it: pipelines don't write alpha to them, clears use alpha 1, and
  `writeToTexture` pads each pixel on the CPU (`MetalFormats`). Not done yet: `copyTextureToBuffer` and
  `copyBufferToTexture` on them are skipped with one warning (the frontend sizes those buffers for 3
  components). Texel buffers in these formats stay refused. The game's own OpenGL backend refuses RGB textures
  altogether, so vanilla never makes them; this is for shader packs.
- Pipelines with no depth state use an explicit "always pass, no write" depth-stencil state (Metal's debug layer
  rejects nil).

## Orientation
Renderpearl's GL backend (with its clip-control setting) and its Vulkan backend both lay out images with
clip-space "up" in the last row. Metal does the same thanks to `FLIP_VERTEX_Y`, so render targets, read-backs
and screenshots match the other backends. The present shader flips the final image once when it writes the
drawable, like Vulkan's present blit. Front faces are clockwise, as on Vulkan.

## A frame
- **Command buffer:** one per submit. Blit and render encoders are opened on it as needed.
- **Frame pacing:** after a submit, the CPU waits until at most 2 earlier submits are still on the GPU
  (`FRAMES_IN_FLIGHT` = 3).
- **Transient memory:** bump allocation from 4 MiB shared buffers, one set per frame slot.
- **Buffers:** shared storage, so the CPU writes straight in. `writeToBuffer` puts the data in a staging buffer
  and copies it on the GPU timeline, so it lands in order with the frame's other work.
- **Fences:** complete when their command buffer completes. Waiting on one commits the pending work first.
- **Pass merging:** an ended render pass keeps its encoder open ("parked"). If the next pass has the same
  attachments (texture and mip level) and loads all of them, it continues in that encoder instead of opening a
  new one. Clears and partial clears park too. Blits, other targets, submits and fence waits end it. This
  matters most with Improved Transparency, which has many passes over large targets.
- **Multi-draw:** one JNI call per multi-draw; the native side reads the offsets and counts straight from
  Java's direct buffers (per-entry calls only as a fallback). Measured: about 0.06 ms per frame for ~2000 entries.
- **Partial clears:** a scissored triangle from `backend.metal` writes the clear color and depth.
- **Triangle fans:** Metal has no fans. Non-indexed fans use a shared 0,i,i+1 index buffer; indexed fans are
  skipped.
- **Window image (late acquire):** `acquireNextTexture` only checks the layer size. The drawable is taken in the
  final blit, at the end of the frame, and its present is scheduled on that frame's command buffer, so the CPU
  doesn't block early on the compositor.

## Sodium
Sodium 0.9 picks its OpenGL draw path for any device that is not Vulkan and draws through the normal render-pass
API (multi-draw with index-buffer byte offsets). The Metal backend runs it without any Sodium-specific code.

## Features reported to the frontend
Wireframe, multi-draw (separate arrays), multi-draw indirect, draw indirect, non-zero first instance, persistent
mapping: yes. Shader draw parameters and interleaved multi-draw: no. Vanilla terrain uses multi-draw indirect
because of these flags; reporting draw indirect without multi-draw indirect made vanilla crash on world load
("drawCount must be one ...").

## Debugging
| Flag | Effect |
|---|---|
| `-Dmetalmc.enabled=false` | Metal off (same as `enabled=false` in the config) |
| `-Dmetalmc.testFailBackend=true` | Backend creation fails: tests the fallback to OpenGL |
| `-Dmetalmc.testIris=true` | Acts as if Iris were installed: Metal stays off, the one-time notice shows (reset with `irisNoticeShown` in the config) |
| `-Dmetalmc.forceSamplerTable=true` | Every pipeline with a sampler uses the sampler table (checks that path with the game's own shaders) |
| `-Dmetalmc.dumpMsl=<text>` | Writes the translated MSL of pipelines whose name contains the text to `run/metalmc-msl/` |
| `-Dmetalmc.stats=true` | `[stats]` log line every 5 s (always on in dev runs) |
| `-Dmetalmc.trace=true` | With stats: logs one frame's Metal passes and blits |
| `./gradlew runClient -PnoSodium` | Dev run without Sodium |
| `./gradlew runClient -PmetalTrace` | Dev run with the trace |
| `./gradlew runClient -PjvmFlags="-Dx=y ..."` | Extra JVM flags for the dev run |

Other tools: F3+S dumps all atlases to `run/screenshots/debug` (a read-back test). Hold H for live numbers.

## Logs outside dev
- Normal launchers: `<instance>/logs/latest.log`, `<instance>/crash-reports/`
- Lunar Client: `~/.lunarclient/profiles/<profile>/logs/latest.log`. JVM fatal errors (for example "No context
  is current") appear only in the `session-*.jsonl` files next to it. The launcher log is
  `~/.lunarclient/logs/launcher/main.log`.
