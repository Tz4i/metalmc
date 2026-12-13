# metalmc: which Minecraft versions to support next

Written Dec 12, 2026, from the `mc1.20.1` (0.1.0) and `mc26.3` (0.2.0) branches of Tz4i/metalmc and the sources listed at the end. Research only: nothing was pushed or changed in the repo.

## The short answer

Support 26.4 next, then 26.2, then 1.21.1, and 1.21.11 last.

The main dividing line is that only 26.2 and later let a mod add a whole new graphics backend, which is how the 26.3 version works. Older versions would need the 1.20.1 setup, where the mod hooks into Sodium's own code.

## The order

1. **26.4:** small to medium effort. It isn't out yet, and snapshot 9 (Nov 17, 2026) makes Vulkan the default. So the mixin that picks the backend, plus any changes to Mojang's rendering code, need checking. Fabric players mostly download the newest version.
2. **26.2:** small to medium effort. The backend interfaces are the same, but they're named under `com.mojang.blaze3d` instead of `renderpearl`, and the newer transparency pipelines aren't there. About 9% of players. See [port-26.2.md](port-26.2.md) for the full port plan.
3. **1.21.1:** medium to large effort. It has a big modded audience (about 15% of Fabric downloads). But it's older than Mojang's GpuDevice API, so this would be a port of the 1.20.1 version to Java 21 and a newer Sodium.
4. **1.21.11:** large effort. It has GpuDevice but only supports OpenGL and gives mods no backend slot. The mod would have to replace the device and translate the GLSL shaders itself. About 13% of Fabric downloads.

Skip 1.20.2 to 1.20.6, 1.21.2 to 1.21.10, and 26.1. Each of them has a small share of players and would take about as much work as the version next to it.

## How the two existing branches differ

- **mc1.20.1 (0.1.0):** hybrid. Java 17, JNI, depends on Sodium ~0.5.13, mixins into Sodium internals (RenderRegionManager, RenderSectionManager, CloudRenderer) and vanilla OpenGL classes (BufferUploader, VertexBuffer, ShaderInstance, PostChain and others). The Metal image is composited into the OpenGL frame through an IOSurface.
- **mc26.3 (0.2.0):** a full backend for renderpearl with one mixin (PreferredGraphicsApiMixin). SPIR-V goes to MSL through SPIRV-Cross (lwjgl-spvc ships with the game). Sodium 0.9 works without any Sodium-specific code.

## What changed in Minecraft's rendering between them

- **1.21.5:** GpuDevice, CommandEncoder, RenderPass and RenderPipeline introduced. Up to 1.21.11 only the OpenGL backend implements GpuDevice.
- **26.1 (Mar 2026):** first unobfuscated release, Java 25, expected to be the last OpenGL-only release.
- **26.2 (released Jun 16, 2026):** backend split into GpuBackend, GpuDeviceBackend, GpuSurfaceBackend, CommandEncoderBackend and RenderPassBackend under `com.mojang.blaze3d`; experimental Vulkan; GLSL compiled to SPIR-V; PreferredGraphicsApi; BindGroupLayout; reversed depth. OpenGL is still the default.
- **26.3:** render API moved to `com.mojang.renderpearl` (api, backend, frontend); GpuDevice became FrontendGpuDevice; OIT pipelines; required and optional pipelines; push constants.
- **26.4 (not released, no date):** snapshot 9 (Nov 17, 2026) makes Vulkan the default.

## What wasn't checked

- **Player numbers (unverified):** they come from one site's summary of Modrinth and bStats data from late October 2026 (Fabric downloads of the top 500 mods, Oct 17-24: 26.3 22.1%, 1.20.1 16.2%, 1.21.1 14.9%, 1.21.11 13.0%; 26.2 about 9%). Modrinth's own data was blocked from where this was researched.
- Which Sodium release each older version needs, and its internals.
- Whether 1.21.x ships lwjgl-spvc or shaderc.
- How GpuDevice changed across 1.21.6 to 1.21.11.

## Sources

- https://docs.neoforged.net/primer/docs/26.2/
- https://docs.neoforged.net/primer/docs/26.3/
- https://docs.neoforged.net/primer/docs/1.21.5
- https://minecraft.wiki/w/Java_Edition_26.2
- https://fabricmc.net/2026/03/14/261.html
- https://www.ofzenandcomputing.com/minecraft-26-4-snapshot-9-adds-vulkan/
- https://gbti.network/articles/what-is-the-most-used-version-of-minecraft-java/
