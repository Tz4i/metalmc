# MetalMC

A Fabric mod for Minecraft 1.20.1 that draws the world with Apple Metal on Apple Silicon Macs, on top of
Sodium. Terrain, sky, entities, block entities, particles, weather, clouds and block outlines/cracks are all
drawn by Metal in one pass per frame; only the hand and the GUI stay on Minecraft's OpenGL renderer.

**Status:** first release (0.1.0). Measured on an M4 at 2560x1440 against plain Sodium:
- Fabulous graphics: about 45% more FPS
- glowing mobs (entity outlines): about 45% more FPS
- Fast/Fancy graphics: about 88-90% of Sodium's FPS; the remaining gap is the cost of handing Metal's image to
  OpenGL each frame (see `docs/NOTES.md`, 8.9)
- fewer stutters in all modes (lower 99th-percentile frame time)

## Requirements
- macOS on Apple Silicon (M1 or newer), with a native arm64 Java 17 (the official launcher and Prism use one).
  On anything else the mod does nothing and the game runs on OpenGL.
- Minecraft 1.20.1, Fabric Loader, Fabric API 0.92.x, Sodium 0.5.13

## Installing
Put `metalmc-<version>.jar` in the `mods` folder next to Sodium and Fabric API. The log shows
`Metal device: ...` when Metal is in use.

## Compatibility
- **Iris:** when Iris is installed, MetalMC turns itself off (shader packs need OpenGL).
- Mods that draw their own things into the world with plain OpenGL still work: Metal hands the frame to OpenGL
  before such a draw, which costs some FPS.
- Mods that replace Sodium's or Minecraft's world renderer are not supported.

## Turning Metal off
Set `enabled=false` in `config/metalmc.properties`, or add the JVM flag `-Dmetalmc.enabled=false`.
In game, **O** switches between Metal and Sodium's OpenGL renderer.

## Keys
| Key | Action |
|---|---|
| O | Metal / OpenGL (Sodium) |
| K | stats HUD (FPS, frame time, CPU/GPU timings) |
| H (hold) | debug hologram: the MetalMC icon with live stats circling it |

Testing keys, only with the JVM flag `-Dmetalmc.debug=true` (or in a development run):

| Key | Action |
|---|---|
| L | performance diagnostics |
| J | Metal sync mode |
| U | terrain encoding on a worker thread / render thread |
| I | Fabulous layers on-chip / in separate images |
| N | record a draw census to the log |

## Building
Needs a JDK and the Xcode Command Line Tools (`clang`). Metal shaders are compiled at runtime, so the
separate Metal toolchain is not needed.

```
./gradlew build        # also compiles the native bridge on macOS (build-native.sh)
./gradlew runClient
```

## License
Apache-2.0, see `LICENSE` and `NOTICE`.
