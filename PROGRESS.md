# MetalMC progress (branch `mc26.3`, Minecraft 26.3)

This page shows where the project stands now. The dated log of what was tried and found is `docs/NOTES.md`;
how the backend works is `docs/ARCHITECTURE.md`; released versions are in `CHANGELOG.md`.

Last updated: 2026-12-29 · version in `gradle.properties`: `0.2.1` · last release: `v0.2.1` (26.3, GitHub; on Modrinth after moderation)

## Milestones
| | Milestone | Status | Details |
|---|---|---|---|
| 26.0 | Project on 26.3: builds with Java 25, loads with Sodium 0.9, dylib loads, Metal device logged | done | NOTES "26.0 done" |
| 26.1 | Metal backend registered: SDL window with a CAMetalLayer, surface presents, clear color | done | NOTES "26.1 done" |
| 26.2 | Resources: buffers, textures, samplers, copies, fences, render passes with clears | done | NOTES "26.2 done" |
| 26.3 | Pipelines (SPIR-V to MSL), vertex layouts, blend/depth/cull, uniforms, draws: title screen and menus | done | NOTES "26.3 done" |
| 26.4 | Vanilla world without Sodium | done | NOTES "26.4 done" |
| 26.5 | Sodium on Metal | done | NOTES "26.5 done" |
| 26.6 | Performance, then release 0.2.0 | done (GitHub release 2026-12-10) | NOTES "26.6 performance, step 1", "26.6 release prep" |

## What renders (checked in game)
- Title screen, menus, Sodium's settings, world list, creative inventory item icons
- Terrain (vanilla and Sodium), water, leaves, sky, sun, moon, clouds (fast and fancy), weather, particles
- Hand, mobs, glowing outlines, enchant glint
- Improved Transparency
- Nether and End
- F2 screenshots, F3+S atlas dumps (read-backs)
- H debug hologram

## Test matrix
| Setup | Status |
|---|---|
| Dev run (`./gradlew runClient`) with Sodium 0.9.4 | verified |
| Dev run without Sodium (`-PnoSodium`) | verified |
| Metal off: `-Dmetalmc.enabled=false` -> OpenGL | verified (log) |
| Backend failure: `-Dmetalmc.testFailBackend=true` -> OpenGL | verified (log) |
| Lunar Client 26.3, Iris turned off (Lunar's Sodium 0.9.2, Ixeris, Lunar's own code) | verified, user report: runs very well |
| Lunar Client 26.3, Iris on: MetalMC stays off, the game starts | verified, user report: hologram shows Metal off |
| Lunar Client after its December 2026 update (0.2.0 showed a black and purple screen) | fixed in 0.2.1, user report: looks good |
| Apple M6 (dev run, Sodium) | verified 2026-12-29 |
| Modrinth app | not tested (install blocked by a DNS problem on the test Mac) |
| Prism / official launcher | not tested |

## Performance (M4, 2560x1440, Sodium, same spot, F3 open)
| Improved Transparency | Sodium on OpenGL | Sodium on Metal |
|---|---|---|
| off | 173 FPS | 355 FPS (windowed; 332 fullscreen before the late-drawable change) |
| on | 71 FPS | 93 FPS |

## Known limitations
- **Iris** (and Oculus): needs OpenGL. MetalMC turns itself off when it is installed.
- **Mods that call OpenGL directly** crash or draw nothing while Metal is active (there is no GL context).
- **Minecraft's own safety net:** after a crashed or killed startup, Minecraft sets Graphics API to OpenGL and
  saves it; Metal only comes back when the user sets it to Default again.
- Indexed TRIANGLE_FAN draws are skipped (logged once). Non-indexed fans (sky) work; nothing in vanilla has
  needed the indexed case so far.
- The interleaved multi-draw variants throw (the device does not report `multiDrawDirectInterleaved`, so the
  frontend should never call them).
- Timestamp queries and debug groups do nothing.

## 0.2.1 release checklist
- [x] CHANGELOG, `docs/modrinth.md` (first 26.3 version on Modrinth, full changelog), tag `v0.2.1`, GitHub release
- [ ] Upload `metalmc-0.2.1.jar` to Modrinth (game version 26.3, Alpha); 0.2.0 is skipped there. Submitted
  2026-12-29, waiting for Modrinth's moderation

## 0.2.0 release checklist (done except the Modrinth upload, replaced by 0.2.1)
- [x] Lunar with Iris on: game starts, hologram shows `METAL IS OFF · IRIS IS INSTALLED (NEEDS OPENGL)`
- [ ] Optional: one run in a plain launcher (Modrinth app or Prism) with Sodium 0.9.4 from Modrinth
- [x] Review `README.md` and `docs/modrinth.md`
- [x] `version=0.2.0` in `gradle.properties`, build, commit, tag `v0.2.0`, push
- [ ] Upload `metalmc-0.2.0.jar` to Modrinth (game version 26.3, Alpha)
- [x] GitHub release `v0.2.0`

## Cleanup (not urgent)
- `build-native.sh` still compiles the 1.20.1 native files `frame.m` and `world.m` (and links the OpenGL and
  IOSurface frameworks for them). The 26.3 backend only needs `backend.m` and `metalmc.m`.

## Later
- Fold the Improved Transparency clear-only passes into the pass that first uses each target
- Indexed TRIANGLE_FAN, timestamp queries

## Roadmap: shader packs on Metal (next, decided 2026-12-13)
Full plan: `docs/plans/shader-packs.md`. Iris 1.12.3+ has its own backend interface (`RenderBackend`) with a
Vulkan path that already hands over SPIR-V, so packs can reach Metal through SPIRV-Cross like the rest of MetalMC,
with no OpenGL translator. Until then MetalMC stays off when Iris is installed.
0. **Groundwork in MetalMC (small):**
   - ~~Own Metal slot counter per resource kind~~ done 2026-12-12 (`MslTranslator.Slots`, checked in game with
     and without Sodium). ~~More than 16 samplers~~ done 2026-12-29: a sampler table
     (`array<sampler, n>` of gpuResourceIDs at buffer 15) for pipelines that need it. Self-test case 6 (20 samplers
     incl. a comparison sampler) and the whole game with `-Dmetalmc.forceSamplerTable=true`, right on the M6.
   - ~~Multi-target passes and float render targets~~ checked 2026-12-12 (no code change needed; dev self-test
     `./gradlew runClient -PselfTest`, `debug/SelfTest`): 8 targets with mixed formats, per-target blend and
     write mask, load vs clear, an unused slot, and 8 x RGBA32_FLOAT (128 B/pixel) all right on the M4. Older
     chips (M1/M2) not checked.
   - ~~3-component formats~~ done 2026-12-29: RGB8/16/32 textures are stored as RGBA with alpha 1 (render, clear,
     upload). Self-test case 5 on the M6, also with `MTL_DEBUG_LAYER=1`. Still open: buffer copies to and from
     them (skipped with a warning).
   - ~~Depth sampled as a plain texture~~ checked 2026-12-29 (no code change needed): D32_FLOAT, D32_FLOAT_S8_UINT,
     D24_UNORM_S8_UINT and D16_UNORM read back right through texture() and texelFetch() (self-test case 3, M6).
   - ~~Comparison samplers (shadow maps)~~ done 2026-12-29: renderpearl's createSampler has no compare option, so
     `MetalExtensions.createComparisonSampler(..., CompareOp)` makes them (native compareFunction, ABI 27). Self-test
     case 4: sampler2DShadow on all four depth formats, nearest and linear, right on the M6.
   - ~~Better message when Iris is installed~~ done 2026-12-29: a toast at the title screen, once ever
     (`irisNoticeShown` in config/metalmc.properties), plus clearer log and hologram text.
1. **Test ReShader (days):** Pumice, then BSL and Complementary Reimagined. Fix MetalMC gaps, compare FPS with
   Vulkan.
2. **Iris on Metal (weeks to months):** ask the Iris team for an extension point first; prototype with a mixin
   only; then a Metal `RenderBackend` (graphics shaders and passes, mipmaps and depth mips, images and storage
   buffers, compute).
Limits: no geometry shaders on Metal, tessellation treated as unsupported. Iris and ReShader are LGPL-3.0:
depend on them, never copy their code.

## Roadmap: OpenGL mods on Metal (paused after step 3, 2026-12-13)
Paused: Iris dropped out of this roadmap (it now has its own path, see shader packs above), so Zink only helps
small mods that call OpenGL directly, and on 26.x those already break on Vulkan, which 26.4 makes the default.
Pick it back up when there is a specific GL-calling mod to make work (step 4 can start with a CPU wait).
Goal: mods that call OpenGL directly work while Metal is active, by bundling an existing
GL-to-Metal translator: **Mesa Zink (GL -> Vulkan) + KosmicKrisp (Mesa's Vulkan -> Metal driver)**. Writing our
own translator is out of scope. ANGLE was considered but mainly does OpenGL ES, not desktop GL. MoltenVK was the
first plan but Zink refuses it (no `nullDescriptor`).
1. ~~**Feasibility test, outside the mod**~~ done 2026-12-10 (`spikes/zink/`, NOTES "Zink feasibility test"):
   Zink + KosmicKrisp draws correctly on the M4; few draws cost the same as Apple OpenGL, many draws ~1.8x more.
2. ~~**Own Mesa build**~~ done 2026-12-10 (`mesa/build.sh`): zink + kosmickrisp + EGL, no LLVM, 34 MB.
   Still to do: link SPIRV-Tools statically, load KosmicKrisp directly (no Vulkan loader), load from the jar.
3. ~~**Shared images**~~ done 2026-12-10 (`mesa/patches/`, tests in `mesa/tests/`): KosmicKrisp imports
   MTLTextures, Zink/EGL wrap them as `EGL_METAL_TEXTURE_ANGLE` images (format by DRM fourcc or by
   `EGL_TEXTURE_INTERNAL_FORMAT_ANGLE`). Color (RGBA8), depth (Depth32Float, Depth32Float_Stencil8, Depth16) and
   stencil are shared both ways, depth can be sampled, with MetalMC's real texture usage (CPU waits only so far). Orientation still to check in game.
4. **Sync on the GPU, not the CPU.** Zink only has fd-based semaphores (`GL_EXT_semaphore_fd`), not Metal shared
   events; also a patch, or a CPU wait to start with.
5. GL context in MetalMC (EGL surfaceless works, no X11 needed), test with one simple GL mod.
6. ~~Then try Iris~~ dropped 2026-12-13: on 26.x Iris's GL path calls renderpearl's own OpenGL backend classes,
   so it can't run inside MetalMC's backend even with a Zink context. Shader packs go through Iris's backend
   interface instead (roadmap above).
Limits found:
- **GL 2.1 without tricks.** KosmicKrisp has no transform feedback (GL 3.0), no geometry shaders (GL 3.2, Metal
  has none) and no 64-bit floats (GL 4.0). With `MESA_GL_VERSION_OVERRIDE` it gives 3.3-4.6 contexts that draw
  fine as long as a mod doesn't use those features (they would fail).
- **macOS 26+ only** (KosmicKrisp needs Metal 4); the rest of MetalMC supports macOS 14+.
Measured (M4, offscreen 2560x1440, ms per frame, Apple OpenGL vs Zink+KosmicKrisp):
200 draws 0.53 vs 0.64 · 1000 draws 1.05 vs 0.92 · 5000 draws 2.98 vs 4.80 · 20000 draws 10.5 vs 18.4 ·
GPU-bound fill 18.7 vs 18.8. Context creation 70 vs 133 ms.
- Small mods (hundreds of draws): about the same cost as Apple's OpenGL.
- Tens of thousands of draws: about 1.8x slower than Apple's OpenGL in CPU cost (small mods don't reach that).
- License check before shipping: Mesa is MIT (add to `NOTICE`). A slim build should be well under the 100+ MB of
  Homebrew's LLVM-linked one; measure it.

## Minecraft 1.20.1 (branch `mc1.20.1` = `main`)
Released as 0.1.0 (`v0.1.0`). Fixes only. Hybrid design: Metal draws the world, composited into the OpenGL frame.
