# MetalMC progress (branch `mc26.3`, Minecraft 26.3)

This page shows where the project stands now. The dated log of what was tried and found is `docs/NOTES.md`;
how the backend works is `docs/ARCHITECTURE.md`; released versions are in `CHANGELOG.md`.

Last updated: 2026-12-10 · version in `gradle.properties`: `0.2.0` · last release: `v0.2.0` (26.3, GitHub; Modrinth upload pending)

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
- Each multi-draw entry is one JNI call (a native loop would be faster).

## 0.2.0 release checklist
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
- Native multi-draw batching (one JNI call per multi-draw)
- Fold the Improved Transparency clear-only passes into the pass that first uses each target
- Indexed TRIANGLE_FAN, timestamp queries
- A Metal path for Iris (large; probably never; see GL translation below)

## Roadmap: OpenGL mods on Metal (after 0.2.0, decided 2026-12-10)
Goal: mods that call OpenGL directly (and maybe Iris) work while Metal is active, by bundling an existing
GL-to-Metal translator: **Mesa Zink (GL -> Vulkan) + MoltenVK (Vulkan -> Metal)**. Writing our own translator is
out of scope. ANGLE was considered but mainly does OpenGL ES, not desktop GL.
1. **Feasibility test, outside the mod:** build Zink + MoltenVK on the test Mac and run a small GL program
   through it. Compare FPS with macOS's native OpenGL. Stop here if it fails or is far too slow.
2. **GL context in MetalMC:** load the translator, give mods a current GL context, and have it draw into our Metal
   frame (shared color/depth images via IOSurface or MoltenVK's Metal-object extension).
3. **Sync on the GPU, not the CPU** (Metal shared events / Vulkan semaphores). CPU waits like `glFinish` at each
   switch between Metal and GL work would cost about 1-3 ms each (estimate).
4. Test with one simple GL mod (HUD, minimap or highlights).
5. Then try Iris.
Expectations (estimates, not measured):
- Input latency: none added if mod GL work lands in the same frame, synced on the GPU.
- Small mods: well under 1 ms overhead per frame.
- Iris would draw nearly everything through Zink+MoltenVK: probably about macOS OpenGL speed or slower, not the
  2x of the Metal backend.
- Metal has no geometry shaders, so some shader packs may never work.
- License check before shipping: Mesa is MIT, MoltenVK Apache-2.0 (add both to `NOTICE`). The bundled natives
  would add tens of MB to the jar.

## Minecraft 1.20.1 (branch `mc1.20.1` = `main`)
Released as 0.1.0 (`v0.1.0`). Fixes only. Hybrid design: Metal draws the world, composited into the OpenGL frame.
