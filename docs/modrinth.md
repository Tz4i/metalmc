# Modrinth listing

## Project fields
| Field | Value |
|---|---|
| Name | MetalMC |
| URL / slug | `metalmc` (free as of 2026-12-05) |
| Summary | Draws the Minecraft world with Apple Metal on Apple Silicon Macs, on top of Sodium. Up to ~45% more FPS with Fabulous graphics. |
| Project type | Mod |
| Categories | Optimization (main); also Utility is fine |
| Client side | Required |
| Server side | Unsupported |
| License | Apache-2.0 |
| Source code | https://github.com/Tz4i/metalmc |
| Issue tracker | https://github.com/Tz4i/metalmc/issues |
| Icon | `src/main/resources/assets/metalmc/icon.png` |

## Version 0.1.0
| Field | Value |
|---|---|
| File | `metalmc-0.1.0.jar` (same file as the GitHub release v0.1.0) |
| Version number | 0.1.0 |
| Version title | MetalMC 0.1.0 |
| Channel | Release (or Beta if you want to signal "first version") |
| Loaders | Fabric |
| Game versions | 1.20.1 |
| Dependencies | Sodium (`sodium`) required, Fabric API (`fabric-api`) required |
| Changelog | "First release." plus the Performance list from the description below |

Gallery ideas: a hologram screenshot (hold H), and a HUD screenshot (K) of Metal next to OpenGL at the same spot.

## Description (paste into the Body field)

MetalMC draws the Minecraft world with **Apple Metal** on **Apple Silicon Macs**, on top of Sodium.

macOS only supports an old OpenGL version, translated to Metal by Apple. MetalMC skips that translation for the
world: terrain, sky, entities, block entities, particles, weather, clouds and block outlines/cracks are drawn by
Metal in a single pass per frame. Only the hand and the GUI stay on OpenGL.

### Performance
Measured on an M4 at 2560x1440 against plain Sodium:
- **Fabulous graphics:** about 45% more FPS (the transparency layers stay on the GPU chip instead of separate images)
- **Glowing mobs:** about 45% more FPS
- **Fast/Fancy graphics:** about 88-90% of Sodium's FPS (handing Metal's image to OpenGL each frame has a cost)
- **Fewer stutters** in all modes (lower 99th-percentile frame time)

### Requirements
- macOS on Apple Silicon (M1 or newer) with a native arm64 Java 17 (the official launcher and Prism use one)
- Minecraft 1.20.1 with Fabric Loader, [Fabric API](https://modrinth.com/mod/fabric-api) and
  [Sodium](https://modrinth.com/mod/sodium) 0.5.13

On Intel Macs, Windows and Linux the mod does nothing and the game runs normally on OpenGL.

### Compatibility
- **Iris:** when Iris is installed, MetalMC turns itself off so shader packs keep working.
- Mods that draw extra things into the world with plain OpenGL still work; Metal hands the frame over to
  OpenGL before such a draw, which costs some FPS.
- Mods that replace Sodium's or Minecraft's world renderer are not supported.

### Keys
| Key | Action |
|---|---|
| O | switch between Metal and Sodium's OpenGL renderer |
| K | stats HUD (FPS, frame time, CPU/GPU timings) |
| H (hold) | debug hologram: the MetalMC icon with live stats circling it |

### Turning it off
Set `enabled=false` in `config/metalmc.properties`, or add the JVM flag `-Dmetalmc.enabled=false`.

Source code and issues: [GitHub](https://github.com/Tz4i/metalmc). License: Apache-2.0.
