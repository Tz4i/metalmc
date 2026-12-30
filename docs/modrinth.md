# Modrinth listing

## Project fields
| Field | Value |
|---|---|
| Name | MetalMC |
| URL / slug | `metalmc` (free as of 2026-12-05) |
| Summary | Apple Metal rendering for Minecraft on Apple Silicon Macs. On 26.3 a full Metal graphics backend (up to ~2x FPS with Sodium); on 1.20.1 Metal world rendering on top of Sodium. |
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

## Version 0.2.1 (26.3), the first 26.3 version on Modrinth
0.2.0 was only released on GitHub, so this changelog includes everything from 0.2.0.

| Field | Value |
|---|---|
| File | `metalmc-0.2.1.jar` (same file as the GitHub release v0.2.1) |
| Version number | 0.2.1 |
| Version title | MetalMC 0.2.1 for 26.3 |
| Channel | Alpha |
| Loaders | Fabric |
| Game versions | 26.3 |
| Dependencies | Fabric API (`fabric-api`) required, Sodium (`sodium`) optional |
| Changelog | see below |

Changelog 0.2.1:
```
First version for Minecraft 26.3, rewritten as a full Metal graphics backend for the game's new renderer:
the world, GUI and menus all render with Metal, with no OpenGL hand-off.
- Works with Sodium 0.9 (tested with 0.9.4 and 0.9.2) or without it
- Improved Transparency, glowing outlines, clouds, weather, particles, Nether/End all render
- With Sodium at 2560x1440 on an M4: about 2x the FPS of OpenGL (173 -> 330-355), and 71 -> 93 FPS with
  Improved Transparency; steadier frame times
- Hold H for the debug hologram with live backend stats
- If Metal can't start, the game falls back to OpenGL by itself
- Turns itself off when Iris is installed (Iris needs OpenGL)
- Needs macOS 14+ and Java 25

Fixed since 0.2.0 (GitHub only):
- Black and purple screen in Lunar Client after its December 2026 update
- The debug hologram shows the chip name and GPU family again
```

## Version 0.2.0 (26.3), GitHub only (not uploaded to Modrinth)
| Field | Value |
|---|---|
| File | `metalmc-0.2.0.jar` (build from branch `mc26.3`) |
| Version number | 0.2.0 |
| Version title | MetalMC 0.2.0 for 26.3 |
| Channel | Alpha |
| Loaders | Fabric |
| Game versions | 26.3 |
| Dependencies | Fabric API (`fabric-api`) required, Sodium (`sodium`) optional |
| Changelog | see below |

Changelog 0.2.0:
```
First version for Minecraft 26.3, rewritten as a full Metal graphics backend for the game's new renderer:
the world, GUI and menus all render with Metal, with no OpenGL hand-off.
- Works with Sodium 0.9 (tested with 0.9.4 and 0.9.2) or without it
- Improved Transparency, glowing outlines, clouds, weather, particles, Nether/End all render
- With Sodium at 2560x1440 on an M4: about 2x the FPS of OpenGL (173 -> 330-355), and 71 -> 93 FPS with
  Improved Transparency; steadier frame times
- Hold H for the debug hologram with live backend stats
- If Metal can't start, the game falls back to OpenGL by itself
- Turns itself off when Iris is installed (Iris needs OpenGL)
- Needs macOS 14+ and Java 25
```

Gallery ideas: a hologram screenshot (hold H), and a HUD screenshot (K) of Metal next to OpenGL at the same spot.

## Description (paste into the Body field)

MetalMC renders Minecraft with **Apple Metal** on **Apple Silicon Macs**.

macOS only supports an old OpenGL version, and Apple runs it as a translation layer on top of Metal. MetalMC
talks to Metal directly.

### Minecraft 26.3 (MetalMC 0.2.x)
26.3 can switch between graphics backends (OpenGL, Vulkan). MetalMC adds **Metal** as another one, so the whole
game (world, GUI, menus) renders with Metal. Works with [Sodium](https://modrinth.com/mod/sodium) or without it.

Measured on an M4 at 2560x1440 with Sodium, against Sodium on OpenGL:
- **Improved Transparency off:** about **2x the FPS** (173 -> 330-355)
- **Improved Transparency on:** about **30% more FPS** (71 -> 93)
- **Steadier frame times:** the slowest frames are much faster

Requirements: Apple Silicon, **macOS 14+**, Minecraft 26.3, Fabric Loader, [Fabric API](https://modrinth.com/mod/fabric-api),
Java 25. Sodium is optional. Leave *Video Settings > Graphics API* on **Default**.

Turning it off: choose OpenGL or Vulkan as Graphics API, or set `enabled=false` in `config/metalmc.properties`.
If Metal can't start, the game uses OpenGL by itself. Note: if the game ever crashes before the title screen,
Minecraft switches Graphics API to OpenGL and keeps it; set it back to Default to use Metal again.

When Iris is installed, MetalMC turns itself off (Iris needs OpenGL). Other mods that call OpenGL directly are not supported on 26.3 yet.

**Keys:** hold **H** for the debug hologram (the MetalMC icon with live stats circling it).

### Minecraft 1.20.1 (MetalMC 0.1.x)

Draws the world with Metal on top of Sodium: terrain, sky, entities, block entities, particles, weather, clouds and block outlines/cracks are drawn by
Metal in a single pass per frame. Only the hand and the GUI stay on OpenGL.

#### Performance
Measured on an M4 at 2560x1440 against plain Sodium:
- **Fabulous graphics:** about 45% more FPS (the transparency layers stay on the GPU chip instead of separate images)
- **Glowing mobs:** about 45% more FPS
- **Fast/Fancy graphics:** about 88-90% of Sodium's FPS (handing Metal's image to OpenGL each frame has a cost)
- **Fewer stutters** in all modes (lower 99th-percentile frame time)

#### Requirements
- macOS on Apple Silicon (M1 or newer) with a native arm64 Java 17 (the official launcher and Prism use one)
- Minecraft 1.20.1 with Fabric Loader, [Fabric API](https://modrinth.com/mod/fabric-api) and
  [Sodium](https://modrinth.com/mod/sodium) 0.5.13

On Intel Macs, Windows and Linux the mod does nothing and the game runs normally on OpenGL.

#### Compatibility
- **Iris:** when Iris is installed, MetalMC turns itself off so shader packs keep working.
- Mods that draw extra things into the world with plain OpenGL still work; Metal hands the frame over to
  OpenGL before such a draw, which costs some FPS.
- Mods that replace Sodium's or Minecraft's world renderer are not supported.

#### Keys
| Key | Action |
|---|---|
| O | switch between Metal and Sodium's OpenGL renderer |
| K | stats HUD (FPS, frame time, CPU/GPU timings) |
| H (hold) | debug hologram: the MetalMC icon with live stats circling it |

#### Turning it off
Set `enabled=false` in `config/metalmc.properties`, or add the JVM flag `-Dmetalmc.enabled=false`.

Source code and issues: [GitHub](https://github.com/Tz4i/metalmc). License: Apache-2.0.
