# Progress notes

## Milestone 1 done (2026-12-02)
- Renamed the template: **MetalMC**, mod id `metalmc`, package `dev.tz4i.metalmc`, license Apache-2.0.
- Client-only mod with one source set (`src/main/java`); the split client/main template layout and example mixins were removed.
- Sodium `mc1.20.1-0.5.13-fabric` comes from the Modrinth maven and is a required dependency in `fabric.mod.json`.
- Native bridge `src/main/native/metalmc.m` (JNI, ARC) is built by `build-native.sh` into `build/native/libmetalmc.dylib`.
  Gradle task `buildNative` runs it on macOS and packs the dylib into the jar at `natives/`.
- `MetalNative.load()` extracts the dylib to a temp dir, runs `System.load` on it, and checks the ABI version
  (`METALMC_ABI_VERSION` in C must equal `MetalNative.ABI_VERSION`).
- Verified with `./gradlew runClient` on an M4 / macOS 27.3:
  ```
  (metalmc) MetalMC starting (Sodium 0.5.13+mc1.20.1)
  (metalmc) Loaded native library libmetalmc.dylib (ABI 1)
  (metalmc) Metal device: name="Apple M4", family=Apple9, metal3=yes, unifiedMemory=yes, ...
  ```
- Off switch: `config/metalmc.properties` → `enabled=false`, or `-Dmetalmc.enabled=false` (the flag wins).
  Any failure in Metal init is caught and logged, and the game continues on OpenGL.
- In-game check (user, 2026-12-02): world loads and terrain looks like normal Sodium (nothing renders through Metal yet).

## Gotchas
- Dev only: on Apple Silicon, Loom swaps in LWJGL 3.3.2-snapshot and Sodium refuses to start
  ("LWJGL version is not compatible"). `build.gradle` sets `-Dsodium.checks.issue2561=false` for runClient only.
- The Modrinth maven version string has a `-fabric` suffix: `mc1.20.1-0.5.13-fabric`.
- CI (`.github/workflows/build.yml`) now runs on `macos-latest` so the jar includes the dylib.
- LWJGL prints "[ThreadLocalUtil] Unsupported JNI version detected" in dev: the dev client runs on JDK 25,
  newer than LWJGL 3.3.2 knows about. Harmless so far.

## Milestone 2 done (2026-12-02): Metal image composited over the OpenGL frame
- `src/main/native/frame.m` (`MMCFrame`): one IOSurface (BGRA8) wrapped as an `MTLTexture`
  (`newTextureWithDescriptor:iosurface:plane:`) and attached to a GL `GL_TEXTURE_RECTANGLE`
  with `CGLTexImageIOSurface2D` (rectangle is the only target macOS allows for IOSurfaces in GL).
- Each frame (`render/MetalOverlay`, on Fabric `WorldRenderEvents.LAST`): Metal clears to transparent,
  draws the test triangle (`resources/metalmc/shaders/test_triangle.metal`, compiled at runtime),
  then `waitUntilCompleted`. `render/GlComposite` then blends the rectangle texture over the main
  render target with a full-screen triangle (premultiplied alpha; framebuffer alpha kept).
- Y flip happens in `composite.fsh` (Metal row 0 = top, GL row 0 = bottom).
- GL state: everything touched is set via `GlStateManager` or saved/restored raw (program, VAO,
  active texture, rectangle binding, blend/depth/cull/depth mask) so Minecraft/Sodium caches stay valid.
- IOSurface is recreated when the main render target size changes.
- Any error turns the overlay off for the session and logs it; the game continues on OpenGL.
- Verified in-game by user: red corner on top (orientation correct), hand/hotbar/crosshair draw over it,
  world visible through it, pulses every frame, survives window resize (854x480 -> 2560x1382).
- FPS with the overlay: ~90-110 (M4, default settings). No baseline without Metal measured yet.
- Known cost: `waitUntilCompleted` every frame stalls the CPU. Fine for now; replace later.

## Not checked yet
- The `-Dmetalmc.enabled=false` / `enabled=false` path hasn't been launched. Doing it also gives the FPS baseline.

## Next step
- Measure baseline FPS with `enabled=false` (same spot, same settings).
- Milestone 3: hook Sodium's chunk mesh uploads and copy chunk vertex data into Metal buffers.
