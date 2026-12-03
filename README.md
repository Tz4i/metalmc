# MetalMC

A Fabric mod for Minecraft 1.20.1 that renders terrain with Apple Metal on Apple Silicon Macs,
on top of Sodium. Everything else stays on Minecraft's OpenGL renderer.

**Status:** early development (see `docs/NOTES.md`).

## Requirements
- Minecraft 1.20.1, Fabric Loader, Fabric API, Sodium 0.5.13
- macOS on Apple Silicon (on anything else the mod does nothing and the game runs on OpenGL)

## Turning Metal off
Set `enabled=false` in `config/metalmc.properties`, or add the JVM flag `-Dmetalmc.enabled=false`.

## Building
Needs a JDK and the Xcode Command Line Tools (`clang`).

```
./gradlew build        # also compiles the native bridge on macOS (build-native.sh)
./gradlew runClient
```

## License
Apache-2.0, see `LICENSE` and `NOTICE`.
