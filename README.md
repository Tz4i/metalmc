# MetalMC

A Fabric mod for Minecraft 1.20.1 that draws the world with Apple Metal on Apple Silicon Macs, on top of
Sodium. Terrain, sky, entities, block entities, particles, weather, clouds and block outlines/cracks are all
drawn by Metal in one pass per frame; only the hand and the GUI stay on Minecraft's OpenGL renderer.

**Status:** in development (see `docs/NOTES.md` for the progress log). Currently about 86% of Sodium's FPS on
an M4 at 2560x1440, with fewer stutters (lower 99th-percentile frame time).

## Requirements
- Minecraft 1.20.1, Fabric Loader, Fabric API 0.92.x, Sodium 0.5.13
- macOS on Apple Silicon (on anything else the mod does nothing and the game runs on OpenGL)

## Turning Metal off
Set `enabled=false` in `config/metalmc.properties`, or add the JVM flag `-Dmetalmc.enabled=false`.
In game, **O** switches between Metal and Sodium's OpenGL renderer.

## Keys
| Key | Action |
|---|---|
| O | Metal / OpenGL (Sodium) |
| K | stats HUD (FPS, frame time, CPU/GPU timings) |
| L | performance diagnostics (debug) |
| J | Metal sync mode (debug) |
| U | terrain encoding on a worker thread / render thread (debug) |
| I | Fabulous layers on-chip / in separate images (debug) |
| N | record a draw census to the log (debug) |

## Building
Needs a JDK and the Xcode Command Line Tools (`clang`). Metal shaders are compiled at runtime, so the
separate Metal toolchain is not needed.

```
./gradlew build        # also compiles the native bridge on macOS (build-native.sh)
./gradlew runClient
```

## License
Apache-2.0, see `LICENSE` and `NOTICE`.
