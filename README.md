# MetalMC

A Fabric mod that adds an **Apple Metal graphics backend** to Minecraft on Apple Silicon Macs. It works with
Sodium or without it.

This branch (`mc26.3`, versions 0.2.x) is for **Minecraft 26.3**. 26.3 can switch between graphics backends
(OpenGL, Vulkan); MetalMC adds Metal as a third one, so the whole game (world, GUI, menus) renders with Metal.
macOS's own OpenGL is old and runs as a translation layer on top of Metal; MetalMC skips that layer.
The 1.20.1 version (0.1.x) is on the `mc1.20.1` branch.

**Status:** 0.2.0, alpha. Everything renders, including Improved Transparency, glowing outlines, clouds, weather,
particles, the Nether and the End, and Sodium's terrain. Measured on an M4 at 2560x1440 with Sodium, against
Sodium on OpenGL:

| Improved Transparency | OpenGL | Metal |
|---|---|---|
| off | 173 FPS | about 330-355 FPS (roughly 2x) |
| on | 71 FPS | 93 FPS (about 30% more) |

Frame times are steadier too: the slowest frames are much faster than on OpenGL.

Current status, test results and known limitations: [`PROGRESS.md`](PROGRESS.md). Version history:
[`CHANGELOG.md`](CHANGELOG.md). How it works: [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md).

## Requirements
- A Mac with Apple Silicon (M1 or newer), **macOS 14** or newer
- Minecraft **26.3**, Fabric Loader 0.20.1+, [Fabric API](https://modrinth.com/mod/fabric-api), Java 25
- Optional: [Sodium](https://modrinth.com/mod/sodium) 0.9 for 26.3 (tested with 0.9.4 and 0.9.2)

On other systems, or if Metal can't start, the game uses OpenGL/Vulkan as usual.

## Installing
Put `metalmc-<version>.jar` in the `mods` folder with Fabric API (and Sodium if you use it). Leave
**Video Settings > Graphics API** on **Default**. Hold **H** in game: the hologram shows `BACKEND: METAL (METALMC)`
when Metal is in use.

## Turning Metal off
Any one of these turns it off:
- **Video Settings > Graphics API:** choose OpenGL or Vulkan (Default uses Metal)
- `enabled=false` in `config/metalmc.properties`
- the JVM flag `-Dmetalmc.enabled=false`

If the game crashes or is closed before the title screen appears, Minecraft itself switches Graphics API to
OpenGL and keeps that setting. To use Metal again, set Graphics API back to **Default**.

## Keys
| Key | Action |
|---|---|
| H (hold) | debug hologram: the MetalMC icon with live stats (backend, chip, frame and GPU time, draw counts) circling it |

## Compatibility
- **Iris:** when Iris is installed, MetalMC turns itself off (Iris needs OpenGL) and says so once at the title screen. Lunar Client includes Iris; turn it off in Lunar's mod list to use Metal.
- Mods that call OpenGL directly will not work while Metal is active. Mods that draw through Minecraft's
  renderer work.

## Building
Needs JDK 25 and the Xcode Command Line Tools (`clang`). Metal shaders are compiled at runtime, so the separate
Metal toolchain is not needed.

```
./gradlew build        # also compiles the native bridge on macOS (build-native.sh)
./gradlew runClient
./gradlew runClient -PnoSodium   # without Sodium
```

## License
Apache-2.0, see `LICENSE` and `NOTICE`.
