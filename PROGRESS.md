# MetalMC progress (branch `mc26.3`, Minecraft 26.3)

This page shows where the project stands now. The dated log of what was tried and found is `docs/NOTES.md`;
how the backend works is `docs/ARCHITECTURE.md`; released versions are in `CHANGELOG.md`.

Last updated: 2026-12-10 · version in `gradle.properties`: `0.2.0-alpha.1` · last release: `v0.1.0` (1.20.1)

## Milestones
| | Milestone | Status | Details |
|---|---|---|---|
| 26.0 | Project on 26.3: builds with Java 25, loads with Sodium 0.9, dylib loads, Metal device logged | done | NOTES "26.0 done" |
| 26.1 | Metal backend registered: SDL window with a CAMetalLayer, surface presents, clear color | done | NOTES "26.1 done" |
| 26.2 | Resources: buffers, textures, samplers, copies, fences, render passes with clears | done | NOTES "26.2 done" |
| 26.3 | Pipelines (SPIR-V to MSL), vertex layouts, blend/depth/cull, uniforms, draws: title screen and menus | done | NOTES "26.3 done" |
| 26.4 | Vanilla world without Sodium | done | NOTES "26.4 done" |
| 26.5 | Sodium on Metal | done | NOTES "26.5 done" |
| 26.6 | Performance, then release 0.2.0 | in progress | NOTES "26.6 performance, step 1", "26.6 release prep" |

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
| Lunar Client 26.3, Iris on: MetalMC should stay off and the game start | **built, not run yet** |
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
- [ ] Lunar with Iris on: game starts, hologram shows `METAL IS OFF · IRIS IS INSTALLED (NEEDS OPENGL)`
- [ ] Optional: one run in a plain launcher (Modrinth app or Prism) with Sodium 0.9.4 from Modrinth
- [ ] Review `README.md` and `docs/modrinth.md`
- [ ] `version=0.2.0` in `gradle.properties`, build, commit, tag `v0.2.0`, push
- [ ] Upload `metalmc-0.2.0.jar` to Modrinth (game version 26.3, Alpha) and a GitHub release

## Cleanup (not urgent)
- `build-native.sh` still compiles the 1.20.1 native files `frame.m` and `world.m` (and links the OpenGL and
  IOSurface frameworks for them). The 26.3 backend only needs `backend.m` and `metalmc.m`.

## Later
- Native multi-draw batching (one JNI call per multi-draw)
- Fold the Improved Transparency clear-only passes into the pass that first uses each target
- Indexed TRIANGLE_FAN, timestamp queries
- A Metal path for Iris (large; probably never)

## Minecraft 1.20.1 (branch `mc1.20.1` = `main`)
Released as 0.1.0 (`v0.1.0`). Fixes only. Hybrid design: Metal draws the world, composited into the OpenGL frame.
