# MetalMC: Metal world renderer for Minecraft 1.20.1

## Branches
- `mc1.20.1` (= `main` for now): the released 1.20.1 version (0.1.x). Hybrid design: Metal draws the world
  and it is composited into Minecraft's OpenGL frame. Fixes only.
- `mc26.3`: the port to **Minecraft 26.3** (0.2.x), decided 2026-12-05. **This file describes this branch.**

## Goal (mc26.3)
A Fabric mod for **Minecraft 26.3** that adds a complete **Apple Metal graphics backend** on Apple Silicon Macs,
with **Sodium** support.
- 26.3's renderer ("renderpearl", `com.mojang.renderpearl`) has swappable backends (OpenGL, Vulkan). MetalMC adds
  a third one: it is put first in `PreferredGraphicsApi.getBackendsToTry`, so the whole game (world and GUI)
  renders with Metal; no OpenGL hand-off at all.
- Backend API to implement: `com.mojang.renderpearl.backend.api` (GpuDeviceBackend, CommandEncoderBackend,
  RenderPassBackend, GpuSurfaceBackend, BackendRenderPipeline) plus `api.device.GpuBackend`.
- Shaders: Minecraft compiles its GLSL to SPIR-V itself (shaderc) and gives the backend SPIR-V modules. We
  translate SPIR-V to Metal Shading Language with SPIRV-Cross (`lwjgl-spvc`, already shipped with the game).
- Sodium 0.9 draws through renderpearl with its own GL or Vulkan draw path (`DrawBackend`); MetalMC makes it
  work on the Metal backend.

This is an original project. It is not a port or rewrite of any other mod. Ciderlight is also a Metal
backend for 26.3 (without Sodium); learn from it, adapt small pieces only with attribution (rules below).

## Tech stack (mc26.3)
- Minecraft 26.3 (not obfuscated: no mappings), Fabric Loader, Fabric API `0.169.x+26.3`
- **Java 25**. Native code stays **JNI** (shared style with the 1.20.1 branch).
- **Sodium `mc26.3-0.9.4-beta.3`** from the Modrinth maven (`maven.modrinth:sodium:mc26.3-0.9.4-beta.3-fabric`)
- Native side: Objective-C (`.m`) compiled into a `.dylib` with `clang` (Xcode Command Line Tools)
- Our own Metal shaders (if any) are `.metal` source in resources, compiled at runtime with `newLibraryWithSource:`;
  the game's shaders come from SPIRV-Cross as MSL source and are compiled the same way.

## Folder layout
```
./                  the mod (Gradle project, git repo)
src/main/java/      Java + mixins
src/main/native/    Objective-C bridge (JNI)
src/main/resources/ fabric.mod.json, mixins json, .metal shaders
build/native/       built libmetalmc.dylib (Gradle bundles it into the jar at natives/)
references/         other projects to learn from (NOT part of the mod, ignored by git)
                    sodium-26.3 = Sodium source at tag mc26.3-0.9.4-beta.3 (read only)
docs/NOTES.md       progress log (dated): update at the end of every session
docs/ARCHITECTURE.md  how the Metal backend works (slots, orientation, frame flow, fallbacks, debug flags)
docs/modrinth.md    Modrinth listing text
PROGRESS.md         current status: milestones, test matrix, known limitations, release checklist
CHANGELOG.md        released versions
```

## Rules for references/ (important)
| Folder | License | Allowed |
|---|---|---|
| `references/sodium-1.20.1`, `references/sodium-26.3` | PolyForm Shield 1.0.0 | Read it and depend on it. **Do not copy its code into this mod.** |
| `references/ciderlight` | Apache-2.0 | May copy/adapt code. Keep the copyright header, add "Modified" note, and list it in `NOTICE` |
| `references/mcopt` | Apache-2.0 | Same as Ciderlight |
| Minecraft source (from `./gradlew genSources`) | Mojang EULA | Read only, never copy into the mod |

- Ciderlight and mcopt target Minecraft **26.3**, the same version as this branch: their backend code is directly
  relevant. Still write our own; copy only small, clearly attributed pieces.
- Never add MetalRender (webblepebbles/MetalRender) or the Voxy Metal fork as references. Their owners don't allow it.

## Commands
- Build: `./gradlew build`
- Run the game: `./gradlew runClient`
- Generate Minecraft source to read: `./gradlew genSources`
- Game log: `run/logs/latest.log`  ·  Crash reports: `run/crash-reports/`
- Native build: `./build-native.sh` (Gradle runs it automatically on macOS via task `buildNative`)

## How we work
- I (the user) test in-game and tell you what I see, or send screenshots. Rendering bugs often have no error. Ask me exactly what to look at.
- Make small changes, then build, then I test. Don't stack many untested changes.
- Always keep a way to turn Metal off (config option or `-Dmetalmc.enabled=false`) so the game still runs on OpenGL.
  On 26.3 the backend is chosen at startup: if the Metal backend fails to start, the game must fall back to
  OpenGL/Vulkan by itself (BackendCreationException), never crash.
- At the end of each session, update `docs/NOTES.md`: what works, what's broken, next step. Keep `PROGRESS.md`
  (status, test matrix) and `CHANGELOG.md` in step when those change.

## Milestones (mc26.3)
26.0 Project on 26.3: builds with Java 25, loads with Sodium 0.9, the .dylib loads and the Metal device is logged.
26.1 Metal backend registered: creates the window (SDL, CAMetalLayer), a surface that presents, and clears the
     screen to a color. Everything else still missing, so the game may stop after that; fallback must work.
26.2 Resources: buffers, textures, samplers, copies, fences; render passes with clears.
26.3 Pipelines: SPIR-V -> MSL (SPIRV-Cross), vertex layouts, blend/depth/cull, uniforms (UBOs, push constants),
     draws. Goal: title screen and menus render correctly.
26.4 The world in vanilla rendering (test without Sodium first): terrain, entities, sky, particles, post effects.
26.5 Sodium on Metal: its draw path (multiDrawIndexed etc.) on the Metal render pass.
26.6 Performance vs Sodium on OpenGL/Vulkan; then release 0.2.0.
