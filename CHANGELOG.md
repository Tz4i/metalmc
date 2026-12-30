# Changelog

## Next version (not released yet)
- Multi-draws are sent to Metal in one call each instead of one call per entry (small speed-up, about 1%)
- Shaders can use more than 16 samplers on Metal (sampler table), for shader packs
- 3-component (RGB) texture formats work on Metal (stored as RGBA), for shader packs
- Fixed: item icons in the GUI (e.g. the creative menu when scrolling) could show parts of other items (since 0.2.0)
- Fixed: draws without a depth test passed a nil depth state to Metal (Metal's debug layer stopped the game)
- When Iris is installed, a one-time notice at the title screen explains that Metal is off and how to turn it back on

## 0.2.1 for Minecraft 26.3 (2026-12-29)
- Fixes the black and purple screen in Lunar Client after its December 2026 update
- The debug hologram shows the chip name and GPU family again (it said "FAMILY ?")

## 0.2.0 for Minecraft 26.3 (2026-12-10)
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

## 0.1.0 for Minecraft 1.20.1 (2026-12-05)
First release. Draws the world with Metal on top of Sodium 0.5.13; the hand and the GUI stay on OpenGL.
- Fabulous graphics: about 45% more FPS than plain Sodium
- Glowing mobs: about 45% more FPS
- Fast/Fancy graphics: about 88-90% of Sodium's FPS
- Fewer stutters in all modes
- Keys: O (Metal / OpenGL), K (stats HUD), H (hold: debug hologram)
- Turns itself off when Iris is installed
