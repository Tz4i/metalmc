# metalmc: shader pack support plan

Written Dec 13, 2026.

Planning only. Nothing in the repo was changed. Read from: Tz4i/metalmc branch mc26.3 at 4df7af3, Iris branch 26.3-new (version 1.12.3), ReShader-Vulkan at d95c5ae, plus the project pages linked under Sources. Anything marked (unverified) was not tested on a Mac.

## The short answer

- **1.20.1: no.** Keep turning Metal off when Iris is installed. That branch is fixes only, and shader packs there would mean writing a whole shader pack renderer in Metal.
- **26.3: yes, and it is closer than the roadmap assumed.** Since Iris 1.12.3, Iris itself has a second rendering path for Minecraft's Vulkan backend, behind an interface called RenderBackend. GLSL already reaches the backend as SPIR-V, which metalmc already turns into Metal with SPIRV-Cross. So shader packs can run on metalmc without a GL translator.
- **Best route:** first a cheap test with ReShader (an independent pack loader that drives packs only through Minecraft's own renderpearl API), then the real goal: a Metal RenderBackend for Iris, ideally through an extension point that the Iris team accepts.
- **Drop "then try Iris" from the Zink roadmap.** On 26.x, Iris's OpenGL path calls renderpearl's own OpenGL backend classes, so it can't run inside metalmc's backend even with a Zink GL context. Zink stays useful for small mods that call OpenGL.

## What I found

### Iris 1.12.3 on 26.3

- Iris now has `net.irisshaders.iris.backend.RenderBackend` with two implementations: `GlRenderBackend` and `VulkanRenderBackend`. The interface covers render passes, mipmaps, depth mips, clears, pack resources, graphics shaders, compute pipelines, images (including storage images), storage buffers and compilation.
- `GraphicsBackend.fromName` reads `DeviceInfo.backendName()` and throws for anything but "OpenGL" or "Vulkan". `Iris.initializeRenderBackend` picks GL or Vulkan. metalmc reports "Metal (MetalMC)", so Iris would fail today even if metalmc stayed on.
- The Vulkan path is about 25 files of raw Vulkan through LWJGL (descriptor heaps, pipeline libraries, render pass cache, barriers). It compiles Iris's patched GLSL with shaderc to SPIR-V 1.5 for Vulkan 1.2.
- Iris has 11 mixins into Minecraft's Vulkan backend classes (device creation, feature sets, texture usage for storage images, query pools, command encoder). A Metal backend would need metalmc to offer the same things itself.
- Iris's code already works around MoltenVK on macOS: it strips SPIR-V names because pack identifiers collide with Metal built-ins, and it avoids push descriptors so MoltenVK uses argument buffers. MoltenVK uses SPIRV-Cross inside, so Iris's Vulkan-style GLSL is already known to survive SPIR-V to Metal Shading Language. That's the strongest sign that a Metal path is realistic.
- Iris is LGPL-3.0. metalmc is Apache-2.0. Depending on Iris and implementing its interface is fine; copying Iris code into metalmc is not.

### ReShader (alpha)

- Independent shader pack loader for 26.3+, LGPL-3.0, tags up to v0.1.0-alpha.7, about 40 packs checked by its author (Complementary, BSL, Photon, Bliss).
- It builds every pack program through `RenderSystem.getDevice().compilePipeline(...)`, the game's own pipeline API. On metalmc that SPIR-V would land in `MslTranslator` like any vanilla shader.
- Its Vulkan-only code is small: a feature check for independent blending (it falls back to "yes" when no Vulkan device is known), and mixins on Vulkan surface, instance and render pass classes, which never run when Metal is the backend. On a non-Vulkan backend it only logs a warning.
- Its own limits: no compute shaders, storage images, storage buffers, geometry or tessellation shaders, because renderpearl doesn't expose them. Packs that require those are refused.
- (unverified) Whether it really runs on metalmc. That's what phase 1 tests.

### Other Mac projects

- Cadence (26.3, Apache-2.0, alpha) replaces Sodium and Iris with its own Metal renderer and its own pack loader (GLSL to SPIR-V to Metal, with a disk cache). It shows the GLSL path works on Metal, but it's a whole renderer, not something metalmc can plug into. Its loader is said to come from a project called minecraft-metal-renderer: check who owns that before anyone reads it, because metalmc's CLAUDE.md bans MetalRender as a reference.
- The iris-vulkan fork for 26.3 is archived; official Iris replaced it.

### What in metalmc needs work for any route

- **Resource slots.** `MslTranslator` maps uniform number i to `buffer(i)`, `texture(i)` and `sampler(i)`, with push constants at buffer 14 and vertex buffers from 16. A pack program easily has 20 or more textures, so numbers collide with push constants and vertex buffers, and samplers go past Metal's 16 per shader stage. Each resource kind needs its own counter, and samplers need sharing (packs reuse a few sampler settings) or argument buffers.
- **Up to 8 colour targets per pass** with their own blend state. Per-target blend already exists in `MetalPipeline`; multi-target passes need a test.
- **Formats packs use:** RGBA16F, RGBA32F, R11G11B10F, RG16 and friends as render targets, and which of them can blend.
- **Depth and mip handling:** depth textures sampled as plain textures and with comparison samplers (shadows), mip generation on colour targets.
- **Storage images, storage buffers and compute** are only needed for the Iris route. Metal has all three; metalmc doesn't expose them yet.
- **Geometry shaders:** Metal has none, so packs that need them won't work on any Metal route. Tessellation works very differently on Metal; treat it as unsupported too.

## 1.20.1 versus 26.3

|  | 1.20.1 (0.1.x) | 26.3 (0.2.x) |
| --- | --- | --- |
| How metalmc draws | Metal draws the world, composited into Minecraft's OpenGL frame | Whole game on metalmc's backend, no OpenGL |
| How shaders arrive | GLSL straight to Apple's OpenGL | Game compiles GLSL to SPIR-V; metalmc turns it into MSL |
| Iris | 1.6/1.7 series, OpenGL only, takes over Sodium's terrain path | 1.12.3 with a backend interface and a Vulkan path |
| Shader packs on Metal | Would need a full Metal pack renderer: not worth it on a fixes-only branch | Realistic through Iris's backend interface, or ReShader |
| Recommendation | Keep the Iris guard | Phases below |

## Plan for 26.3

### Phase 0: groundwork (small)

1. Give each resource kind its own Metal slot counter in `MslTranslator` and the native binding code, so programs with many textures work. Share samplers with the same settings. Test with vanilla first, nothing should change.
2. Check multi-target passes (2 to 8 colour targets, each with its own blend) and the float render-target formats, with a small test pipeline.
3. Improve the message when Iris is installed: say that shader packs work with Graphics API set to Vulkan (Iris 1.12.3+), and that Metal is off for that reason. (unverified: Vulkan on macOS through MoltenVK in 26.3; Iris's own code expects it.)

### Phase 1: test ReShader on metalmc (days)

1. Run ReShader with metalmc on, its bundled light pack Pumice first, then BSL and Complementary Reimagined.
2. Log every pipeline that fails to translate or compile, and every draw that's skipped. Fix metalmc gaps, not ReShader.
3. Measure FPS against the same pack on the Vulkan backend.
4. Outcome: either shader packs on Metal with no loader code of your own, or a list of exactly what metalmc is missing. Either is useful for phase 2.

### Phase 2: Iris on Metal (weeks to months)

1. **Talk to the Iris team first.** Ask whether they'd accept a small extension point, so another mod can supply a RenderBackend for a backend name Iris doesn't know. That keeps metalmc out of Iris's internals and survives Iris updates. Iris doesn't support forks, so a fork is the worst option.
2. Until then, a prototype can redirect `GraphicsBackend.fromName` and `Iris.initializeRenderBackend` with a mixin, as an experiment only.
3. Build `MetalIrisBackend` (in metalmc or a small add-on) implementing Iris's RenderBackend: shaderc with the same options Iris uses, then metalmc's SPIRV-Cross, then native pipelines. Order: graphics shaders and render passes, then mipmaps and depth mips, then images and storage buffers, then compute.
4. Add what Iris gets from its Vulkan mixins to metalmc's own backend: storage usage on textures, timestamps, query pools.
5. Remove "iris" from the mods that turn metalmc off only once this works. Refuse packs that need geometry or tessellation shaders, with a clear message.

### Not recommended

- **Your own pack loader (like Cadence).** It means re-doing pack parsing, the options screen, hundreds of uniforms and all of Iris's GLSL fixes. Only worth it if both other routes fail.
- **Iris through Zink and KosmicKrisp.** On 26.x it would mean running the whole game on the OpenGL backend over Zink. Your own benchmark measured Zink about 1.8 times slower than Apple's OpenGL at Iris-sized draw counts, and it gives GL 2.1 without overrides.

## Main risks

- **Iris's backend interface is two months old** (Vulkan work started in October 2026) and may change with each release, including 26.4 (Iris 1.12.4 supports 26.4).
- **Metal limits:** 16 sampler slots (MetalMC uses a sampler table past that, done 2026-12-29) and 31 buffer slots per stage, no geometry shaders. Some popular packs use geometry shaders for voxel lighting.
- **ReShader is an early alpha** from one developer, built for Vulkan. Phase 1 is a test, not something to ship on.
- **Performance:** packs draw the scene several times (shadow pass). Multi-draw batching is done (2026-12-29); it measured only about 1% in vanilla because the GPU, not call overhead, is the limit, so pack performance will mostly be a GPU question.
- **Minecraft 26.4** makes Vulkan the default (snapshot news, not yet released), so many Mac players will try Iris on Vulkan anyway. metalmc's value then is speed over MoltenVK, which phase 1 and 2 should measure.
- **Licenses:** Iris and ReShader are LGPL-3.0. Depend on them, never copy code into metalmc.

## Brief for Claude Code

Paste this into Claude Code in the metalmc folder on the mc26.3 branch:

```
We're adding shader pack support to MetalMC on branch mc26.3. Read docs/ARCHITECTURE.md, PROGRESS.md and CLAUDE.md first, and follow CLAUDE.md's rules (small changes, I test in game, update NOTES/PROGRESS at the end). Work on a new branch called shaders from mc26.3.

Step 1, resource slots: MslTranslator maps uniform index i to buffer(i), texture(i) and sampler(i), with push constants at buffer(14) and vertex buffers from buffer(16). Shader packs have 20+ textures per program, which collides and goes past Metal's 16 samplers per stage. Change it so buffers, textures and samplers each get their own counter (buffers stay below 14), and samplers with identical settings share one Metal sampler slot. Update the native binding code in backend.m to match. Vanilla and Sodium must look exactly the same afterwards: tell me what to check in game.

Step 2, a test pipeline: add a dev-only test (behind a -Dmetalmc flag) that draws into 4 colour targets of different formats (RGBA8, RGBA16F, R11G11B10F, RGBA32F) with a different blend on each, then reads them back and logs the values. Report which formats can't be render targets or can't blend on Metal.

Step 3, ReShader experiment: add ReShader (github.com/LachieLab/ReShader-Vulkan, LGPL-3.0, depend on its release jar only, never copy its code) as a dev runtime mod, with Sodium. Do not change MetalMC's Iris guard. Run with its bundled Pumice pack, then BSL. For every pack program, log whether SPIR-V to MSL translation and Metal compilation worked, and count skipped draws. Write the results in docs/NOTES.md under "Shader packs: ReShader test" and stop there so we can decide what to fix.

Don't add Iris yet, don't touch the Zink/Mesa work, and don't change the 1.20.1 branch.
```

## Sources

- Iris source, branch 26.3-new: github.com/IrisShaders/Iris (RenderBackend, GraphicsBackend, vulkan package)
- ReShader: github.com/LachieLab/ReShader-Vulkan
- iris-vulkan fork (archived): github.com/laurensanp/iris-vulkan
- Cadence: moddex.gg/mod/cadence-metal-shaders
- Minecraft's Vulkan announcement: minecraft.net, "Another step towards Vibrant Visuals for Java Edition"
- metalmc mc26.3: PROGRESS.md, docs/NOTES.md (Zink feasibility test), docs/ARCHITECTURE.md, MslTranslator.java, MetalMC.java
