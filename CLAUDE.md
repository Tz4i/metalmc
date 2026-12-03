# Metal terrain renderer for Minecraft 1.20.1

## Goal
A Fabric mod for **Minecraft 1.20.1** that draws **terrain (chunks) with Apple Metal** on Apple Silicon Macs.
Everything else (GUI, entities, particles, sky, etc.) stays on Minecraft's normal OpenGL renderer.
The Metal image is combined with the OpenGL frame each frame (shared IOSurface / texture).

This is an original project. It is not a port or rewrite of any other mod.

## Tech stack
- Minecraft 1.20.1, Fabric Loader, Fabric API `0.92.x+1.20.1`
- **Java 17** (1.20.1 requires it), so use **JNI** for native code (no FFM API in Java 17)
- **Sodium `mc1.20.1-0.5.13`** as a dependency: hook into Sodium's chunk renderer instead of vanilla's
  - Add it via the Modrinth maven: `https://api.modrinth.com/maven`, artifact `maven.modrinth:sodium:mc1.20.1-0.5.13-fabric`
- Native side: Objective-C (`.m`) compiled into a `.dylib` with `clang` (Xcode Command Line Tools)
- Metal shaders: keep them as `.metal` source files in resources and compile them at runtime with
  `newLibraryWithSource:` so the build doesn't need the separate Metal toolchain

## Folder layout
```
./                  the mod (Gradle project, git repo)
src/main/java/      Java + mixins
src/main/native/    Objective-C bridge (JNI)
src/main/resources/ fabric.mod.json, mixins json, .metal shaders
build/native/       built libmetalmc.dylib (Gradle bundles it into the jar at natives/)
references/         other projects to learn from (NOT part of the mod, ignored by git)
docs/NOTES.md       progress log: update at the end of every session
```

## Rules for references/ (important)
| Folder | License | Allowed |
|---|---|---|
| `references/sodium-1.20.1` | PolyForm Shield 1.0.0 | Read it and depend on it. **Do not copy its code into this mod.** |
| `references/ciderlight` | Apache-2.0 | May copy/adapt code. Keep the copyright header, add "Modified" note, and list it in `NOTICE` |
| `references/mcopt` | Apache-2.0 | Same as Ciderlight |
| Minecraft source (from `./gradlew genSources`) | Mojang EULA | Read only, never copy into the mod |

- Ciderlight and mcopt target Minecraft **26.3**. Their Java/Minecraft hooks will NOT match 1.20.1; mostly useful for the Metal / Objective-C side.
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
- At the end of each session, update `docs/NOTES.md`: what works, what's broken, next step.

## Milestones
1. Rename the template (mod id `modid`, package `com.example`, `ExampleMod`) to this mod's real name; ask me for the name and license first. Add Sodium. Then: mod loads on 1.20.1, JNI `.dylib` loads, and the Metal device is detected and logged.
2. Metal renders a test triangle/color to an IOSurface and it shows up composited over the OpenGL frame.
3. Hook Sodium's chunk mesh uploads; send chunk vertex data to Metal buffers.
4. Draw terrain in Metal with the correct camera matrices and the block atlas texture.
5. Depth: OpenGL entities/particles must sort correctly against Metal terrain (share/copy depth).
6. Fog, lighting, translucent blocks (water, glass), animated textures.
7. Performance: culling, buffer reuse, measure FPS vs plain Sodium.
