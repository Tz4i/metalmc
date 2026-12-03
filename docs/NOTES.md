# Progress notes

## Status (2026-12-02): Milestone 1 done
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

## Gotchas
- Dev only: on Apple Silicon, Loom swaps in LWJGL 3.3.2-snapshot and Sodium refuses to start
  ("LWJGL version is not compatible"). `build.gradle` sets `-Dsodium.checks.issue2561=false` for runClient only.
- The Modrinth maven version string has a `-fabric` suffix: `mc1.20.1-0.5.13-fabric`.
- CI (`.github/workflows/build.yml`) now runs on `macos-latest` so the jar includes the dylib.

## Not checked yet
- In-game rendering hasn't been looked at (nothing renders through Metal yet).
- The `-Dmetalmc.enabled=false` path compiles but hasn't been launched.

## Next step
- Milestone 2: render a test color/triangle in Metal into an IOSurface-backed texture, wrap the same IOSurface
  as a GL texture (`CGLTexImageIOSurface2D`, GL_TEXTURE_RECTANGLE), and composite it over the OpenGL frame.
