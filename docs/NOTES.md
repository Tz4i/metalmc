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
  Tested in-game 2026-12-02: logs "Metal is disabled", no native load, no overlay.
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
- FPS (fullscreen, VSync off, max framerate unlimited, render distance 12, M4, same spot):
  - Metal OFF: ~150-160 FPS
  - Metal ON (test overlay): ~120-130 FPS -> overlay costs ~1.5 ms/frame
  - Measure fullscreen only from now on (user preference).
- Known cost: `waitUntilCompleted` every frame stalls the CPU (most of the ~1.5 ms). Replace with
  proper sync once real terrain goes through Metal, and re-check against the 150-160 FPS baseline.

## Milestone 3 done (2026-12-02): Sodium chunk meshes copied into Metal buffers
- Hooks (mixins in `mixin/sodium/`, `remap = false`), all on the render thread:
  - `RenderRegionManager.uploadMeshes(CommandList, RenderRegion, Collection<ChunkBuildOutput>)` HEAD:
    per section and pass (solid/cutout/translucent), drop the old Metal mesh and copy the new one.
    The mesh NativeBuffers are still alive at HEAD; Sodium frees them after the upload.
  - `RenderRegion.removeSection(RenderSection)` HEAD: drop all passes for the section.
  - `RenderRegionManager.delete(CommandList)` HEAD: drop everything (world unload, F3+A, render distance).
- `terrain/MetalChunkStore`: `Long2ObjectOpenHashMap<SectionMesh>` per pass, keyed by `SectionPos.asLong`.
  `SectionMesh` = retained MTLBuffer (shared storage, one per section+pass), byte size, and 7 facing
  ranges (first vertex, count) for later face culling. Sodium types stay in `terrain/SodiumMeshBridge`.
- Vertex format (Sodium 0.5.13 `CompactChunkVertex`, verified in the jar): stride 20 bytes;
  position 2x u32 at 0 (20-bit per axis, POSITION_MAX_VALUE 2^20), color 4x u8 at 8,
  texture 2x u16 at 12 (TEXTURE_MAX_VALUE 2^15), light + material 4x u8 at 16. Quads, no index data.
- F3 left column (last line): `MetalMC terrain: X MiB in N meshes (S/C/T), uploads`.
  Sodium's `Geometry Pool: used/allocated` "used" must equal our MiB.
- Verified in-game: RD 12 -> Sodium 90 MiB, Metal 90 MiB (2361 meshes); after RD 12 -> 6 and F3+A,
  Sodium 55 MiB, Metal 55 MiB (1124 meshes). No leak.
- Memory cost: chunk geometry is held twice (GL arena + Metal). Goes away once Metal draws terrain
  and the GL upload can be skipped.
- Mixin remapping: Loom rewrites mixin targets inside the classes at remap time (no refmap file).
  Checked: the F3 mixin target becomes `class_340.method_1835` in the jar.
- Cosmetic: the end of the MetalMC F3 line is covered by the targeted-block tags on the right side.
- FPS after milestone 3 (test triangle still on, RD 12, F3 open): ~200. Not comparable with the earlier
  120-130 / 150-160 numbers, which were taken without a fixed spot/view and partly during chunk loading.

## Milestone 4 done (2026-12-02): terrain drawn by Metal
- 4a done: `terrain.metal` decodes Sodium's vertex format; Metal draws solid + cutout meshes from
  `MetalChunkStore` with a Depth32Float buffer, one draw per section, shared uint32 quad index buffer
  (0,1,2, 2,3,0). Camera: `RenderSectionManager.renderLayer` HEAD mixin captures Sodium's
  `ChunkRenderMatrices` + camera xyz (`TerrainCamera`). Per-section offset = section origin - camera,
  computed in double. Projection remapped from GL depth (-1..1) to Metal (0..1): z' = 0.5z + 0.5w.
  Note: with that remap, Metal depth values equal GL window depth (useful for milestone 5).
  Verified in-game: geometry locked to the GL terrain while moving, no near-plane clipping.
- 4b done: block atlas read back from GL (`glGetTexImage`, all mip levels; 1024x512, 5 levels at
  default settings) after every `TextureAtlas.upload` of the blocks atlas; lightmap copied from
  `LightTexture.lightPixels` (CPU-side NativeImage) every frame. Fragment: atlas sample with
  material mip bias (-4 if not mipped), alpha cutoff discard, tint * AO * lightmap. Texcoord shrink
  uses Sodium's own sub-texel bits (4 on macOS). Verified at 100%: textures, mipmaps, cutout leaves,
  night lighting all match.
- Two z-fighting bugs found in 4b and fixed (both: match Minecraft's terrain GL state exactly):
  - depth compare must be LessEqual (GL_LEQUAL): coplanar quads in one mesh (grass block side overlay
    over the dirt side) need the later quad to win.
  - back-face culling must be on (front = counter-clockwise, same as GL; Metal NDC is y-up like GL):
    plants are cross models made of coplanar front/back quad pairs that z-fight without culling.
- 4c done: `RenderSectionManagerMixin` (cancellable `renderLayer` HEAD): on SOLID, capture camera, draw
  solid + cutout in Metal, composite opaque into the bound framebuffer, cancel Sodium's draw; on CUTOUT,
  cancel if Metal drew. TRANSLUCENT stays on GL. If Metal fails, nothing is cancelled (GL fallback).
  `WorldRenderEvents.LAST` hook removed.
- Key `O` now switches opaque terrain live between Metal and OpenGL (Sodium) (`MetalOverlay.Mode`).
  F3 line (near the top of the left column) shows the mode.
- Verified in-game: Metal terrain looks correct; OpenGL mode identical.
- KNOWN BROKEN (milestone 5): GL depth has no terrain, so entities, water/translucent terrain,
  particles, block outline show through terrain (caves/mobs visible through the ground).
- FPS (fullscreen, F3 open, usual method): OpenGL 260-270, Metal ~126. Likely causes, biggest first:
  1. no culling: Metal draws every loaded section (~3000 meshes) each frame; Sodium draws only its
     visible render lists and skips faces pointing away (facing ranges).
  2. `waitUntilCompleted` every frame: CPU and GPU never overlap.
  3. one draw call per section; full-screen composite pass.
  Plan: after milestone 5, draw from Sodium's visible render lists (+ facing ranges) before going on.

## How to measure FPS (from 2026-12-02 on)
- Use the MetalMC stats HUD (top-left, K), with F3 CLOSED (F3 costs a lot of FPS). Compare Metal vs
  OpenGL at the same spot by pressing O. Fullscreen-sized window, RD 12, VSync off, max framerate unlimited.
- Same world, stand at about XYZ -12 / 76 / -21 facing east (the tree spot from the screenshots).
- Wait ~10 s after joining so chunk building finishes, then read the number.
- Baseline (Metal off) under this method: not measured yet.

## Milestone 5 done (2026-12-02): OpenGL objects are occluded by Metal terrain
- Metal terrain fragment has a second output: `[[position]].z` into an R32Float texture backed by a
  second IOSurface (pixel format 'L00f'), cleared to 1.0. Because of the z' = 0.5z + 0.5w remap this
  value IS OpenGL window depth (default glDepthRange 0..1), no conversion.
- GL side: the IOSurface is a `GL_TEXTURE_RECTANGLE` with `GL_R32F / GL_RED / GL_FLOAT`
  (checked standalone first: exact float round trip Metal -> GL). `composite.fsh` samples it on
  texture unit 1, discards where depth >= 1.0 (no terrain: GL color and depth untouched), otherwise
  writes `gl_FragDepth`. GL state for the pass: depth test on, func ALWAYS, depth mask on;
  previous depth func, unit-1 rectangle binding etc. restored afterwards.
- Verified in-game: no more caves/water/mobs through the ground; water vs shore correct; block
  outline and block-breaking cracks look normal.
- FPS note: Metal mode ~111 FPS with GPU at only 29% (F3) -> CPU-bound (per-frame
  waitUntilCompleted + ~2900 draw calls), not GPU-bound.
- Offline shader checks (scratch tools, not in the repo): compile the .metal file with
  newLibraryWithSource and compile+link the GLSL composite in a standalone CGL 3.2 core context
  before launching the game. Catches shader errors without a game restart.

## Performance step (2026-12-02): Metal terrain from ~48% to ~80-90% of OpenGL FPS
Measured with the stats HUD (F3 closed). Numbers are FPS at comparable views.
1. Draw only Sodium's visible sections: iterate `RenderSectionManager.getRenderLists()` (post frustum +
   occlusion culling, near to far) instead of every stored mesh, and skip face directions the camera
   can't see (per-facing vertex ranges, 2-block margin; UNASSIGNED always drawn). Contiguous visible
   facing ranges are merged into one draw. ~2900 meshes -> ~450 sections / ~1300-1500 draws.
   Metal ~126 -> ~163 FPS. No holes seen.
2. Stats HUD (top-left, K toggles, hidden with F3/F1): FPS, frame ms, sections/draws, sync mode,
   cpu ms (prep/sync/enc/wait/comp) and gpu ms. F3 itself costs a lot of FPS; don't measure with it.
   Frame graph under it (`StatsHud`): last 300 frames, 0-25 ms scale, green < 8.3 ms (120 FPS),
   yellow < 16.7 ms (60 FPS), red above; plus worst and p99 frame time over the last 2048 frames
   (p99 recomputed every 0.5 s). Verified in-game.
   First measurement: prep 0.04, sync 0.00, enc 0.21, comp 0.01, wait 2.40, gpu 1.88 ms ->
   CPU-side work is negligible; the cost is the GPU time plus waiting for it.
3. Solid and cutout as separate pipeline variants (function constant `kAlphaTest`): the solid pass has
   no `discard`, so Apple's hidden surface removal works. Draws sorted: all solid, then all cutout
   (`MMCDraw.pass`). gpu ~1.88 -> ~1.57 ms (different views, roughly). Leaves still cut out.
4. Double-buffered shared images (two `MMCTarget`s: color + depth IOSurfaces + lightmap, alternating
   per frame) and `waitUntilScheduled` instead of `waitUntilCompleted` (key J toggles; SCHEDULED is
   the default). GPU time/errors now come from a completion handler. Same spot:
   completed 268 FPS / 3.88 ms (wait 2.22), scheduled 308 FPS / 3.27 ms (wait 0.15), gpu ~1.75 ms.
   Tested: no flicker, no trailing behind hand/mobs when spinning. Caveat: correctness relies on the
   driver ordering IOSurface accesses between Metal and GL (not documented as guaranteed) and on the
   GPU being < 2 frames behind (lightmap/target reuse). If artifacts appear: press J (completed).
- OpenGL (Sodium) at similar views: ~345-400 FPS. Remaining gap is GPU-side (~1.8 ms of Metal GPU time):
  likely per-draw overhead of ~1500 small draws and uncompressed IOSurface render targets.
  Ideas for milestone 7: one big vertex arena + far fewer draws (indirect / multi-draw), render to
  private compressed textures and copy to the IOSurfaces only if that is cheaper overall.

## Milestone 6 done (2026-12-02): fog, animated textures, translucent terrain
- 6.1 fog done (2026-12-02): `FrameUniforms` is now 28 floats: + fogStart/End (RenderSystem.getShaderFogStart/End),
  fogColor (getShaderFogColor, alpha = weight), fogShape (getShaderFogShape().getIndex(), uint).
  Vertex shader: fog distance (sphere = length, cylinder = max(length(xz), |y|)); fragment: smoothstep
  blend from start to end, same formula as vanilla/Sodium. Values are read when the SOLID pass is drawn,
  where Minecraft has already set up terrain fog. Verified: overworld distance fog, Nether fog.
  GPU cost not measurable (gpu ~1.79 ms before and after).
- 6.2 animated textures done (2026-12-02): every animated sprite frame (plain and interpolated, incl.
  Sodium's overwritten interpolation, which still ends in it) goes through
  `SpriteContents.upload(x, y, frameX, frameY, NativeImage[])`. Mixin at HEAD (only while
  `TextureAtlas.cycleAnimationFrames` runs for the block atlas) queues the same rectangle per mip level,
  reading the NativeImage memory directly (`NativeImageAccessor.pixels`). Native copies the pixels into a
  pending queue; the next terrain command buffer starts with a blit encoder that copies them into the
  atlas, so updates are ordered with in-flight GPU work (no CPU writes into a texture the GPU may read).
  Fallbacks to a full atlas copy: queue > 64 MB, non-RGBA image, or switching back from OpenGL mode (O)
  (nothing is queued while OpenGL draws the terrain). Sodium's "animate only visible textures" stays in
  effect. HUD shows animated regions per second (per-frame count is ~always 0: animations tick at 20 Hz).
  Verified: lava etc. animate like OpenGL.

- 6.3 translucent terrain done (2026-12-02), works but costs ~0.9 ms/frame:
  - At `renderLayer(TRANSLUCENT)` (after OpenGL drew entities), if Metal drew the opaque terrain this
    frame and Fabulous graphics is off (`Minecraft.useShaderTransparency()`):
    1. `GlDepthCopy`: full-screen GL draw of the main target's depth texture into an R32F IOSurface
       (`glDepthIn`, per target), Y-flipped (GL writes row 0 = bottom, Metal reads row 0 = top;
       verified standalone), then `glFlush`.
    2. Metal translucent command buffer: `depth_load_fragment` writes glDepthIn into the depth buffer
       ([[depth(any)]], depth func always), then translucent sections far to near (reverse of the opaque
       visible list), pipeline variant `kTranslucent` = premultiplied output, blending ONE /
       ONE_MINUS_SRC_ALPHA, depth LEQUAL + write (vanilla semantics). Outputs transColor + transDepth.
    3. `GlComposite` blends transColor over the frame and writes transDepth via gl_FragDepth.
  - Each target now has 5 shared images: color, depth, glDepthIn, transColor, transDepth (ABI 13).
  - Verified: water/glass identical to OpenGL, mob standing in water, underwater view of the surface.
  - Same spot: OpenGL 326 FPS / 2.70 ms; Metal scheduled 226 FPS / 4.19 ms; Metal completed 166 FPS /
    6.71 ms. Real GPU time (completed mode): opaque 1.73 ms, translucent 1.14 ms. In scheduled mode the
    translucent "gpu" number (3.11) includes waiting for GL's depth copy, so it's inflated.

## Milestone 7 (in progress): performance
- 7.0 diagnostics (2026-12-02): key L cycles normal / no face culling / no draws; HUD shows triangles.
  Lake spot, sync completed (real GPU times), opaque + translucent GPU ms:
  - normal:          1408 + 209 draws, 0.61M tris -> 1.71 + 1.13
  - no face culling:  770 + 207 draws, 0.85M tris -> 1.77 + 1.16   (half the draws: no change)
  - no draws:           0 +   0 draws               -> 0.75 + 0.90   (fixed overhead!)
  => Draw-call count is NOT the bottleneck (shelved the "one arena + few draws" refactor).
  => 1.65 ms of 2.84 ms GPU is fixed per-frame overhead.
- Standalone benchmark (scratch `rtbench.m`, 2560x1440, clear + store 2 attachments per pass):
  IOSurface BGRA8 + R32F 0.55-0.59 ms; private (compressed) 0.02 ms; private + blit into the IOSurfaces
  0.525 ms. IOSurface textures are linear and uncompressed: the cost is writing ~30 MB per full-screen
  pass, no matter how (render store or blit). Only lever: write fewer bytes into IOSurfaces.
- 7.1 done (2026-12-02): cheaper translucent pass.
  - Opaque pass stores its (private, compressed) depth; the translucent pass loads it instead of a
    full-screen GL depth-load draw. Entities: each translucent fragment is discarded if GL's depth at that
    pixel (glDepthIn) is nearer (tolerance 2^-20).
  - Translucent renders into private textures; a compute kernel (`translucent_tile_copy`, 16x16
    threadgroups) copies only tiles with translucent pixels (depth < 1) into transColor/transDepth and
    writes a tile mask (R32F IOSurface, one texel per tile, rewritten every frame). GL composite
    (`UseTileMask`) discards pixels in unmarked tiles, so stale IOSurface data is never read.
    Kernel verified standalone (scratch tiletest.m): exact tile marking, partial edge tiles, whole tile copied.
  - CPU also computes a screen rectangle of visible translucent sections (near-plane clipped box
    projection) used as Metal scissor and to limit the GL depth copy; skip everything when no
    translucent draws. On its own the rectangle did not help (water sections spread over the view,
    union = whole screen); the tiles are what help.
  - Results: translucent GPU ~1.2 -> ~0.95 ms (completed sync). Same night lake spot, scheduled:
    Metal 259 FPS / 3.97 ms vs OpenGL 361 FPS / 2.64 ms (~72% of GL; before 7.1 ~69%).
    No square artifacts. Remaining gap (~1.3 ms) is mostly structural: opaque color+depth IOSurface
    writes (~0.55 ms at 1440p) and GPU bubbles from two mid-frame GL<->Metal hand-offs.

- 7.2 done (2026-12-02): no more duplicate OpenGL chunk meshes in Metal mode.
  - `RenderRegionManagerMixin.uploadMeshes` HEAD is cancellable: after copying to Metal,
    `SodiumMeshBridge.onMeshesUploaded` returns true while Metal draws the terrain and Sodium's GL upload
    is skipped. Sodium's render lists come from section flags (setInfo after the upload), not from the
    GL data, so culling still works; Sodium's GL draws are cancelled in Metal mode anyway.
  - OpenGL needs its meshes back whenever it draws: O switch and any Metal failure call
    `MetalOverlay.requestOpenGlMeshes()`, which runs `levelRenderer.allChanged()` (= F3+A) on the next
    client tick (never during rendering).
  - Verified: F3 "Geometry Pool: 0/0 MiB" in Metal mode (MetalMC 171 MiB, 5077 meshes): ~170 MB of GPU
    memory saved at RD 12. O -> OpenGL reloads and the whole world comes back; O -> Metal reloads again.
    Flying into new chunks in Metal mode: worst 23.1 ms, p99 10.0 ms.

- 7.4 done (2026-12-02): release jar works in a real launcher (Modrinth App, instance "Fabric 1.20.1":
  Fabric Loader 0.20.1, LWJGL 3.3.1 (no Sodium LWJGL workaround needed), Sodium mc1.20.1-0.5.13-fabric,
  Fabric API 0.92.12+1.20.1). Before installing, checked the jar: all Minecraft mixin targets remapped
  to intermediary (class_340.method_1835, field_4988, ...), no named net/minecraft refs left, Java 17
  class files, dylib + shaders inside. In game: Metal terrain renders (~230 FPS at a beach view), log has
  no MetalMC warnings/errors (only vanilla ones: hw.cpufrequency, goat horn sounds, Sampler2).
  Production log format has no logger names: grep for "MetalMC"/"Metal " text, not "(metalmc)".
  Log: ~/Library/Application Support/ModrinthApp/profiles/Fabric 1.20.1/logs/latest.log
- Cosmetic TODO: mod icon is still the template's "Mod ID" placeholder (assets/metalmc/icon.png).
- Lesson: never run `./gradlew clean` while the dev client runs (it deletes the build dir it uses).

## Milestone 8 (started 2026-12-03): whole world in Metal
- Decision (user, 2026-12-03): go for milestone 8; CLAUDE.md goal + milestone plan updated.
- 8.0 draw census (key N, `census/DrawCensus` + `mixin/census/*`): hooks VertexBuffer.drawWithShader /
  draw (every Minecraft draw incl. BufferUploader immediate draws ends there), RenderType.end (render type
  name), LevelRenderer.renderLevel / GameRenderer.renderItemInHand (phase). Records 600 frames, logs a table.
  Daytime overworld with mobs, no chests/signs, per frame:
  | WORLD | clouds (POSITION_COLOR QUADS, 2 passes) | 2 draws | ~38k verts |
  |       | entity_cutout_no_cull / eyes / entity_translucent_cull / entity_cutout / entity_shadow (NEW_ENTITY) | ~25 | ~8.4k |
  |       | position: stars (QUADS, STATIC 4680 v) + sky plane (TRIANGLE_FAN 10 v) | 2 | ~4.7k |
  |       | position_tex: sun + moon | 2 | 12 |
  |       | particle (PARTICLE) | 2 | ~1.2k |
  |       | rendertype_lines (POSITION_COLOR_NORMAL, LINES): block outline | 1 | ~70 |
  WORLD total ~33 draws, ~52k verts, 10 shaders. Not seen yet (need another census): sunrise fan
  (position_color), rain/snow, block entities (chest/sign text), item entities, glint, block breaking.
  HAND: 1 draw (entity_cutout). GUI: ~320 draws.
- Census found a HUD bug: the frame graph issued ~300 GL draws per frame (one per GuiGraphics.fill in
  1.20.1). Fixed by wrapping the HUD in GuiGraphics.drawManaged (one flush).

- 8.1 sky in Metal done (2026-12-03), user-verified: day, sunset glow, night (moon/stars), rain, underwater.
  - Generic capture machinery (`world/`, `mixin/world/`, native `world.m` + `world.h`, shaders `world.metal`):
    - `WorldCapture`: inside LevelRenderer.renderSky (only when Metal draws this frame), each draw becomes a
      256-byte MMCWorldDraw record: program (vanilla core shader by identity), vertex format, mode, vertex
      data (per-frame staging copy, or a mirrored static buffer), modelView, projection (GL->Metal depth
      remap), RenderSystem shader color, fog (start/end/color/shape), Sampler0 texture mirror, and the actual
      GL state via glGet (blend enable + 4 factors, depth test/func/mask, cull, color mask). The GL draw is
      cancelled (BufferUploader.drawWithShader: also release() the RenderedBuffer; VertexBuffer.drawWithShader).
    - Replayed at the start of the opaque terrain pass in the same encoder, before the terrain.
    - `StaticBufferMirror`: STATIC VertexBuffers mirrored on upload, freed on close. The sky's buffers are built
      in the LevelRenderer constructor before Metal exists, so they are rebuilt once via invoker
      (createStars/createLightSky/createDarkSky; stars use a fixed seed -> identical).
    - `TextureMirror`: GL texture read back on first use, dropped on TextureUtil.prepareImage/releaseTextureId.
    - Native `MMCWorldRenderer`: pipeline cache keyed by program/format/blend/masks, depth-state cache, 4
      samplers, triangle-fan index buffer; missing attributes (color, uv) come from a constant-step defaults
      buffer (only declared when used: Metal rejects unused layouts). Verified offline (scratch worldtest.m).
    - Programs ported (own MSL, same behaviour as 1.20.1): position, position_color, position_tex, position_tex_color.
  - All-or-nothing: if every sky draw is captured, Metal clears to FogRenderer's fogRed/Green/Blue (= GL's clear
    color) with alpha 1 and the opaque composite REPLACES the background (`Replace` uniform); otherwise old
    behaviour (alpha 0 clear, blend over GL).
  - Gotchas: Sodium cancels renderSky at HEAD underwater, skipping RETURN hooks -> sky phase also ended at
    renderLayer(SOLID) and at renderLevel RETURN. Census now counts at VertexBuffer.draw() so captured
    (cancelled) draws are not counted.
  - Census also showed `rendertype_end_portal` (POSITION) in the world: an end portal/gateway near the player.

- 8.2a deferred opaque pass (2026-12-03), user-verified (looks identical, glowing outlines OK):
  - At Sodium SOLID Metal only prepares (texture sync, draw list); `MetalOverlay.flushOpaque(reason)` draws and
    composites later: right before the first draw that still reaches OpenGL (hook at VertexBuffer.draw HEAD,
    after Minecraft set its GL state: GlComposite now also restores blend func + array buffer, and the flush
    binds the main framebuffer and restores the previous one, e.g. the entity-outline target), at
    renderLayer(TRANSLUCENT), or at renderLevel RETURN. Metal draws a *prefix* of the frame, so order and
    depth stay right whatever is ported. Fabulous: flushes immediately (it blits depth around).
  - World draws: records [0, beforeTerrain) (sky) are drawn before the terrain, the rest after (ABI 17).
  - HUD line: `world: N draws in Metal | OpenGL from: <shader that caused the flush>`.
- 8.2b entities in Metal (2026-12-03), user-verified (mobs, hurt flash, light, items, chests, signs, shadows, eyes):
  - Programs (own MSL in world.metal, behaviour of the 1.20.1 shaders): entity overlay family (cutout,
    cutout_no_cull(_z_offset), smooth_cutout, translucent; solid without alpha test), lit family
    (translucent_cull, item_entity_translucent_cull; no_outline), shadow, eyes (fog fade), text.
    Offline harness scratch `entitytest.m` checks lighting/overlay/lightmap/eyes colors.
  - Record grew to 384 bytes (ABI 18): light directions, inverse view rotation (fog distance uses it),
    overlay + lightmap textures, polygon offset (-> setDepthBias), and Minecraft's own sorted index buffers
    (translucent/sorted RenderTypes: drawn indexed from staging).
  - Shader JSON blend: ShaderInstance.apply() applies its BlendMode right before drawing, so capture calls
    `blend.apply()` itself before reading GL state (same effect as vanilla).
  - Textures: block atlas -> the terrain's Metal atlas (level 0, entity types turn mipmaps off); lightmap ->
    this frame's Metal lightmap copy; others mirrored on first use; invalidated on prepareImage,
    releaseTextureId, DynamicTexture.upload (maps, overlay) and FontTexture.add (new glyphs).
  - Census after 8.2b near spawn: entity draws reaching OpenGL 21 -> ~1 per frame. Still OpenGL: an end
    portal/gateway nearby (`rendertype_end_portal` triggers the flush, so block-entity draws after it go to GL
    too), block outline (lines), translucent entity batches ended after translucent terrain, particles, clouds.
  - Gotcha: bumped native ABI without the Java side once -> MetalMC falls back to OpenGL (log says so).

- 8.2c translucent terrain in the main pass + end portal + block outline (2026-12-05), user-verified
  (water/glass, mobs behind water, end portal looks like vanilla, outline same width; O comparison OK):
  - If Metal's pass is still pending at Sodium's renderLayer(TRANSLUCENT), the translucent draws are appended to
    the same draw list as pass 3 (`MetalTerrain.appendTranslucent`) and drawn in the same render pass: no GL depth
    copy, no second Metal command buffer, no second composite. Pipeline variant 3 = translucent without the
    glDepth test (function constant 2 `kGlDepthTest`). Order in the pass: world [0, beforeTerrain) (sky),
    opaque terrain, world [.., beforeTranslucent), translucent terrain, world [beforeTranslucent, ..) (ABI 19).
    If OpenGL drew something before (pass flushed early), the old separate translucent pass still runs.
    HUD: `translucent in main pass` vs `translucent separate, area N%`.
  - End portal / gateway (programs 11/12, POSITION format): own MSL, screen-space layers, game time in the
    record at 236 (was padding); texture 1 now also bound to the fragment stage.
  - rendertype_lines (program 13, POSITION_COLOR_NORMAL, format 6): Mode.LINES is 4 vertices per segment
    (BufferBuilder duplicates each end point) drawn with quad indices; the vertex function widens by vertex_id
    parity. Line width at record 356; screen size = frame size, bound at vertex buffer 4.
    The block outline was the draw that ended Metal's pass early (it comes before translucent terrain).
  - Gotcha: the terrain state is re-set after world draws, including depth bias (a polygon-offset draw could
    leave it on).

- 8.3a particles, rain/snow, clouds (2026-12-05), user-verified; HUD now shows `OpenGL from: end of frame`:
  the whole world is ONE Metal pass and one composite per frame (only hand + GUI stay in OpenGL).
  - Particles + weather: program 14 (text-like: color x lightmap, alpha test 0.1; fog from the plain position),
    PARTICLE format (POSITION_TEX_COLOR_LIGHTMAP). Rain/snow use the particle shader, so they came for free.
  - Clouds: Sodium replaces vanilla's (its CloudRenderer, own "clouds" shader, POSITION_COLOR, DYNAMIC buffer
    rebuilt only when the cloud cells change). `CloudRendererMixin` (remap=false) makes uploads during its render
    get mirrored; the shader is recognized by name ("clouds"); program 16 = own MSL with the same look (30% fog
    tint, alpha fade over 4x the fog band by horizontal distance). Depth prepass + EQUAL color pass works in Metal
    (same vertex function in both pipelines). Vanilla position_tex_color_normal clouds also ported (program 15,
    unused while Sodium is installed).
  - BUG found + fixed: the composite ran with whatever GL color mask the flushing draw had set (clouds' depth
    prepass sets colorMask false) -> the world vanished. GlComposite now forces color mask on + blend equation
    ADD and restores both. Lesson: the composite can land in the middle of any draw's state setup.
  - Pipeline cache key: program moved to bits 32+ (more than 16 programs now).

- 8.3b block breaking (2026-12-05), user-verified (cracks look like OpenGL; HUD stays `end of frame` and
  `translucent in main pass` while mining): rendertype_crumbling = program 17 (world_vertex +
  position_tex_color fragment, same math), BLOCK format 9. Its blend (DST_COLOR/SRC_COLOR from the render type)
  and polygon offset come through the usual GL state capture.

- World border: already Metal without changes (position_tex + POSITION_TEX like the sky; polygon offset and blend
  through the GL state capture). User-verified 2026-12-05: HUD stays `end of frame` next to a border.

- FPS after 8.3 (2026-12-05, fullscreen 2560x1440, F3 closed, scheduled sync, RD 12, M4; rainy evening at the
  lake spot, same view for both): Metal 268 FPS / 3.72 ms vs OpenGL (Sodium) 330 FPS / 3.32 ms = ~81% of GL
  (milestone 7: ~72%). Metal HUD: cpu prep 0.06, enc 0.42, wait 0.23, comp 0.05 ms; GPU 2.38 ms; one composite
  per frame (`end of frame`). Metal p99 8.7 ms vs GL 11.1 ms (GL worst 45.7 ms right after the O switch reload).

- 8.4 final pass without depth (2026-12-05): the end-of-frame flush moved from LevelRenderer.renderLevel RETURN to
  GameRenderer right after that call returns (`GameRendererWorldMixin`), so mods' end-of-level hooks (Fabric
  WorldRenderEvents.END) still go through the normal path. Minecraft clears depth before the hand and the GUI
  doesn't use it, so that final pass keeps depth on-chip: attachment 1 goes to a memoryless R32F scratch, depth
  store DontCare, and the GL composite is color only (`NoDepth`: no depth read/test/write; skips alpha-0 pixels
  when not replacing). Mid-frame flushes still send depth. `-Dmetalmc.finalPass=false` = old behaviour. ABI 20.
  Same lake spot, user-verified looks (hand, outline): Metal 288 FPS / 3.45 ms (gpu 2.23, enc 0.36, wait 0.19,
  comp 0.04) vs OpenGL 341 FPS / 2.92 ms = ~84% (before: 268 vs 330, ~81%). Metal p99 8.1 ms vs GL 8.0 ms.

- 8.5 profiling + early terrain encoding (2026-12-05):
  - Tried "deferred" sync (wait for Metal's scheduling only right before the buffer swap): the wait disappeared
    from the HUD but FPS didn't change (wait 0.21 -> 0.00, 284 vs 279 FPS). Removed again. The OpenGL driver
    seems to pay for the Metal->GL hand-off itself (see blitToScreen below).
  - HUD now shows `swap` (time in RenderSystem.flipFrame) and `cpu` (frame - swap). Swap is the same in both
    modes (0.47 vs 0.42 ms): the frame is CPU-bound, not GPU-bound.
  - JFR profile of the render thread (jcmd JFR.start, 1 ms sampling, scripts were in the session scratchpad),
    per frame Metal vs OpenGL: nativeFrameDrawTerrain +0.36 ms (Sodium's own GL terrain submission costs 0.31 ms
    in OpenGL mode), RenderTarget.blitToScreen (glBlitFramebuffer) 0.58 vs 0.35 ms (+0.23), swap +0.08,
    MetalTerrain.prepare 0.07. Captured draws already skip the GL upload (BufferUploader cancelled at HEAD).
  - Early terrain: `nativeFrameBeginTerrain` at Sodium's SOLID pass opens a MTLParallelRenderCommandEncoder:
    sub-encoder 1 = sky (render thread, right away), sub-encoder 2 = opaque terrain (encoded on a GCD worker
    queue from a copy of the draw list; vertex buffers retained until encoded), sub-encoder 3 = the rest at the
    flush (world draws since, merged translucent terrain). Store actions of depthOut/depth are Unknown and set at
    the flush (DontCare for the final pass). Key U toggles it (also -Dmetalmc.earlyTerrain=false). ABI 21.
    Result (same spot, dusk, no rain): worker 0.22 ms off-thread, flush waits 0.01 ms for it; render-thread enc
    0.37 -> 0.26; frame 3.19 -> 3.06 ms (~4%). OpenGL 2.62 ms (but the sky had turned to day by then):
    Metal ~86% of Sodium. Metal p99 6.5-6.7 ms vs OpenGL 7.6 ms.
  - Remaining CPU gap ~0.45 ms: Metal->GL hand-off (wait 0.22 + extra blitToScreen ~0.2), enc 0.26 (begin:
    draw-list copy + sky + atlas updates; flush: ~330 translucent draws + world draws + commit), comp 0.04.

- 8.6 pipelined final pass (2026-12-05, J cycles scheduled / pipelined / completed): the end-of-frame Metal pass
  is committed without waiting and OpenGL composites the previous frame's image (1 frame of latency). No visible
  lag or glitches, but no gain either (same spot, daylight): pipelined frame 3.13 ms / swap 0.62 / cpu 2.51 /
  wait 0.16 (waiting for the previous frame to *complete*), scheduled 3.15 / 0.65 / 2.50 / 0.21, OpenGL
  2.63 / 0.51 / 2.12. With "deferred" (8.5) this is the second time removing the wait didn't speed up the frame:
  the Metal->GL hand-off is not a simple CPU wait; the GPU (Metal 1.74 ms + OpenGL's composite/hand/GUI/blit)
  and the GL driver's own cost at blitToScreen seem to be what's left. Metal = ~84% of Sodium by frame time.
  Removed again (not committed in code; only this note).

- 8.7 Fabulous graphics in Metal (2026-12-05), user-verified ("looks good"):
  - Minecraft 1.20.1 Fabulous: six framebuffers (main, translucent, itemEntity [also lines], particles, weather
    [+ world border, lightning], clouds), merged by the "transparency" post effect (per pixel: layers sorted far to
    near by their depth, premultiplied "over"). Translucent/itemEntity/particles get a copy of the main depth;
    weather/clouds start with empty depth.
  - Captured draws record their layer (MMCWorldDraw byte 360) from the bound draw framebuffer
    (`world/FabulousLayers`). While Metal takes the frame, OpenGL's layer clears, depth copies and the merge
    (PostChain.process of LevelRenderer.transparencyChain) are skipped (`RenderTargetFabulousMixin`,
    `PostChainFabulousMixin`). Native: main pass = MAIN draws only (translucent terrain not merged into it), then
    one pass per non-empty layer (BGRA8 + Depth32 private images, depth blitted from main for the first three),
    then `fabulous_fragment` (fabulous.metal, reads the main color via framebuffer fetch) merges into the target.
  - Fallback (an uncaptured draw mid-frame): Metal merges what it has into the main image + depth, then the
    skipped clears/depth copies are replayed, and OpenGL draws and merges the rest itself.
  - FPS (lake spot, day, Fabulous): Metal 220 FPS / 4.55 ms vs OpenGL 176 FPS / 5.64 ms -> Metal ~25% FASTER.
    Metal GPU 4.23 ms (was 1.74 without Fabulous): the layer images cost memory bandwidth (5 x color+depth at
    2560x1440 = ~150 MB of textures, allocated on the first Fabulous frame). ABI 22.

- 8.8 Fabulous layers on-chip (2026-12-05): the whole Fabulous frame is ONE render pass. Fabulous passes get 6
  more color attachments (2..7, RG32Uint, memoryless: never in memory) = slots for the main layer and layers
  1..5 as (packed RGBA8, depth bits); 4+4+6*8 = 56 bytes/pixel (Apple GPU limit 64). After the main draws:
  `fabulous_stash` (full-screen, framebuffer fetch) saves attachments 0/1 into the layer's slot (pipeline write
  mask picks the slot) and resets them + the depth buffer ([[depth(any)]]) to black and main depth (or empty
  depth for weather/clouds); the layer's draws use normal fixed-function blending/depth; the last stash restores
  the main depth (attachment 1 = OpenGL's depth on a mid-frame flush) and `fabulous_slots_merge` merges.
  All pipelines used in such a pass declare the slot attachments: world pipelines get a cache-key bit
  (`slotLayout`), terrain has 4 more variants. Native fabulousMode 0/1/2, ABI 23. Key I (or
  -Dmetalmc.fabulousOnChip=false) switches back to 8.7's separate images for comparison.
  - Lake spot, day, Fabulous: on-chip 254 FPS / 4.00 ms / GPU 2.41 ms; images 213 / 4.70 / GPU 4.17;
    OpenGL 175 / 5.58. On-chip Metal is ~45% faster than OpenGL Fabulous; GPU time 4.17 -> 2.41 ms.
  - Fix: after a mid-frame flush in Fabulous (e.g. glowing outlines), translucent terrain was drawn by nobody
    (Sodium has no OpenGL meshes) -> water vanished. Now Metal's separate translucent pass also runs in Fabulous,
    composited into Minecraft's translucent layer target (bound explicitly; alpha blended so the layer merge sees
    it). Glowing mobs (259): Metal 109 FPS / 9.07 ms vs OpenGL 135 / 7.50 -> outlines should not flush (next).
- Glowing outlines without a flush (2026-12-05): outline draws (rendertype_outline: no depth test, into the
  entity outline target) and the entity_outline post effect (only its own "final"/"swap" targets) never touch
  the main framebuffer, and doEntityOutline blends the target onto the screen after renderLevel (after Metal's
  final flush). So VertexBuffer.draw no longer flushes for them (`world/OutlineDraws`): OpenGL draws them on the
  side, Metal keeps the whole world. Glowing mobs (267): Metal 182 FPS / 5.44 ms vs OpenGL 125 / 7.87.

- 8.9 Fast-graphics gap analysis (2026-12-05, night at the lake spot, Fast):
  - New diagnostics: HUD `blit` (RenderTarget.blitToScreen(II), CPU), `gl gpu (world)` (GL timer query around
    LevelRenderer.renderLevel + Metal's end-of-frame composite; an upper bound, includes GPU idle gaps), and
    L debug mode "no composite" (Metal draws, OpenGL never reads its image; world missing on screen).
  - blit is NOT more expensive in Metal mode (0.44 vs 0.56 ms): the 8.5 JFR finding no longer holds.
  - No composite: cpu 2.04 -> 1.85 ms (OpenGL: 1.80) but swap 1.23 -> 1.37: frame 3.27 -> 3.21 only. CPU is at
    parity; the gap is in the swap = waiting for the GPU.
  - Tried "early submit" (sky + opaque terrain in their own command buffer, committed by the worker right after
    encoding, rest in a second pass that loads color + depth): wait 0.22 -> 0.08 but Metal GPU 1.24 -> 2.48 ms
    (store + reload of color/depth) and frame 3.38 -> 3.52 ms. Removed again (code not kept).
  - GPU comparison: Metal mode = Metal 1.19 ms + OpenGL 0.20 ms (composite) vs OpenGL mode world 0.74 ms (at
    most). Frame 3.58 vs 3.07 ms. Most of the extra GPU time is the IOSurface round trip: Metal stores the
    finished image uncompressed into the IOSurface (~0.27 ms, milestone 7 measurement) and OpenGL reads it back
    in the composite (0.20 ms); plain OpenGL renders straight into its own compressed framebuffer.

  - Conclusion: Fast stays at ~88-90% of Sodium. The only remaining lever found is rendering straight into an
    IOSurface-backed main framebuffer (saves the 0.20 ms composite, minus slower uncompressed GUI/blit), but it
    needs the whole world flipped vertically in Metal plus workarounds for screenshots / post effects; judged
    not worth it (~3-4%). Not done.

## Release prep (2026-12-05), version 0.1.0
- New original icon (steel block with grass top; generated with a PIL script, not checked in).
- Iris installed -> MetalMC stays off (shader packs need OpenGL), logged at startup.
- Testing keys (L, J, U, I, N) are only registered in the dev environment or with -Dmetalmc.debug=true; a
  normal install has O (Metal/OpenGL), K (stats HUD, hidden by default outside dev) and H.
- H (hold): debug hologram (render/Hologram.java): the icon as halftone dots, rotating dot rings, three rings
  of live debug text (device/modes, timings, terrain/world counts). GUI overlay quads + text, two flushes per
  frame and only while held.
- README rewritten for users (requirements, install, compatibility, keys); NOTICE placeholder removed.
- Checked the release jar: mixin targets remapped to intermediary in the class files (no refmap needed with
  this Loom), the dylib links only system frameworks, ad-hoc signed, minos 12.0 (only tested on macOS 27).

## Port to Minecraft 26.3 (branch mc26.3, started 2026-12-05)
Decided: full Metal graphics backend (not the 1.20.1 hybrid), branch per Minecraft version (`mc1.20.1` keeps
0.1.x). Plan and milestones in CLAUDE.md on this branch.

Findings before starting:
- 26.3's renderer is "renderpearl" (`com.mojang.renderpearl`): a WebGPU-like API with OpenGL and Vulkan backends.
  Backend interfaces are small (~350 lines: GpuDeviceBackend, CommandEncoderBackend, RenderPassBackend,
  GpuSurfaceBackend, BackendRenderPipeline, GpuBackend); each existing backend is ~5000 lines.
- Backends are tried in the order of `PreferredGraphicsApi.getBackendsToTry()` (GL then Vulkan by default);
  a failing backend (BackendCreationException) falls through to the next one. Each backend creates the window.
- Shaders reach the backend as SPIR-V (the frontend compiles GLSL with shaderc). The game ships `lwjgl-spvc`
  (SPIRV-Cross; its GL backend uses it to make GLSL), which can also emit MSL.
- Sodium 0.9.4 draws through renderpearl (RenderPass.multiDrawIndexed etc.) with `DrawBackend` OPENGL or
  VK_* (chosen by `instanceof VulkanDevice`); chunk vertex data is still on the CPU before upload
  (RenderRegionManager.uploadResults). Ciderlight (Metal backend for 26.3) declares `breaks: sodium`.

### 26.0 done (2026-12-05)
- Build: plugin `net.fabricmc.fabric-loom` (no remap, no mappings), Java 25 toolchain, Fabric API 0.169.0+26.3,
  Sodium mc26.3-0.9.4-beta.3 from the Modrinth maven, `--enable-native-access=ALL-UNNAMED` in dev runs.
- All 1.20.1 Java code removed from this branch (it lives on mc1.20.1); kept: entrypoint, config, native
  loading. The Objective-C and .metal files are still there (unused for now, to reuse).
- Game starts: Sodium 0.9.4 loads, libmetalmc.dylib loads, `Metal device: Apple M4 ...` logged; the game runs on
  OpenGL ("4.1 Metal" = Apple's GL). Our client init runs before the backend is chosen.

### 26.1 done (2026-12-05): the Metal backend is used
- `PreferredGraphicsApiMixin` puts `MetalBackend` first when the graphics API option is Default (OpenGL/Vulkan
  chosen explicitly, or Minecraft forcing OpenGL after a crashed startup, skip it). Log:
  `Using graphics backend Metal (MetalMC)`.
- Window: SDL_CreateWindow with SDL_WINDOW_METAL; surface = SDL_Metal_CreateView + its CAMetalLayer.
- Tested: solid teal window (the test clear color), game runs its frame loop behind it.
- Dev note: run/options.txt had fullscreen:true (from FPS measuring), so there was no close button and
  nothing visible; set to false while the GUI does not render. F11 leaves fullscreen.

### 26.2 done (2026-12-05): resources, copies, render passes
- Native `backend.m`: shared-storage MTLBuffers (CPU writes straight in; `writeToBuffer` stages and copies on
  the GPU timeline), private MTLTextures (GpuFormat name -> MTLPixelFormat; D24S8 becomes D32F_S8; no 3-component
  formats), views, samplers (mip filter always linear like the GL backend), one command buffer per submit
  (blit / render encoders opened as needed), frame pacing (submit waits until the GPU is <= 2 submits behind),
  fences on command buffer completion (a waiting fence commits the work first), read-backs via
  RenderSystem.queueFencedTask like the GL backend.
- Transient memory: bump allocation from 4 MiB shared buffers per frame slot (3 slots).
- Window: the main target is drawn into the drawable (`backend.metal` present shader).
- Renderpearl conventions on every backend: texture origin top-left, depth 0..1 (GL uses glClipControl), so
  Metal needs no flips.
- Tested: black window (Minecraft's clear color), stays correct on resize, closes instantly.
- Not done: partial clears (skipped with a warning; none happened at the title screen).

### 26.3 done (2026-12-05): pipelines and draws, title screen and menus render
- `MslTranslator`: SPIR-V -> MSL 3.0 with SPIRV-Cross (lwjgl-spvc from the game). Uniform i of a pipeline (the
  frontend renumbers every descriptor to set 0, binding i) -> [[buffer(i)]] / [[texture(i)]] + [[sampler(i)]];
  push constants -> buffer 14; vertex buffer slot s -> buffer 16+s.
- Orientation: FLIP_VERTEX_Y in the vertex shaders, so images are laid out like on renderpearl's GL (glClipControl
  LOWER_LEFT) and Vulkan backends: clip-space "up" in the last row. The present shader turns the final image over,
  like Vulkan's present blit. Front faces clockwise (as on Vulkan). First try without the present flip = upside down.
- Native `MMCPipeline`: compiled functions + vertex descriptor + blend/write mask; MTLRenderPipelineState built per
  pass attachment-format combination on first use; depth-stencil state, cull, wireframe, depth bias.
- Pass: viewport/scissor from the render area, scissor clipped to it; draw, drawIndexed, multiDraw (loop),
  indirect. Pipelines that fail are logged and their draws skipped.
- minimum macOS raised to 14 on this branch.
- Not done: texel buffers (clouds' CloudFaces), TRIANGLE_FAN, partial clears, timestamps, multiDrawDirectSeparate
  feature flag still off.
- Tested: title screen, Sodium video settings, world list all correct.

### 26.4 done (2026-12-05): the vanilla world
- Sodium is now `recommends` (not required) on this branch: the backend draws vanilla by itself.
  `./gradlew runClient -PnoSodium` runs the dev game without it.
- Crash on world load: vanilla terrain uses multi-draw-indirect whenever drawIndirect is reported; now reporting
  multiDrawIndirect and multiDrawDirectSeparate (native loops over the draws).
- TRIANGLE_FAN (sky disc, sunrise): drawn as triangles through a shared 0,i,i+1 index buffer (indexed fans: not yet).
  Symptom before: a darker wedge in the sky.
- Texel buffers (clouds' CloudFaces, R8_SINT): a texture-buffer view over the MTLBuffer bytes per bind.
  Symptom before: a striped white/grey square straight overhead (clouds reading a stale texture).
  Debug lesson: F3+S dumps all atlases to run/screenshots/debug (uses our read-back path; it works).
- Partial clears (GUI item atlas slots): a render pass with load actions, viewport + scissor on the region, one
  triangle from backend.metal (clear_vertex/clear_fragment) writing color and depth (vertex z). Symptom before:
  creative-inventory icons drawn over each other (see-through glass showed the previous item).
- Tested OK: world loads, terrain, sky, sun, moon, clouds (fast + fancy), hand, mobs, water, leaves, Improved
  Transparency, glowing outlines, weather, particles, Nether, End, enchant glint, F2 screenshots, item icons.
- FPS (no Sodium, windowed, not the FPS method): 60-70. Every draw is one JNI call, multi-draws are loops: for 26.6.

### 26.5 done (2026-12-05): Sodium on Metal
- No Sodium-specific code needed: Sodium 0.9.4 picks DrawBackend.OPENGL for any non-Vulkan device and draws through
  renderpearl's RenderPass.multiDrawIndexed (our native loop). Terrain, water, leaves correct; F3 shows Sodium.
- Dev tools: `[stats]` line every 5 s in the dev environment (or -Dmetalmc.stats=true): FPS, frame time, GPU time
  (overlapping submits, so it reads high), render encoders, submit/fence/drawable waits, calls per frame.
  `./gradlew runClient -PmetalTrace` also logs one frame's Metal passes and blits.

### First FPS comparison (2026-12-05), Sodium, fullscreen 2560x1440, F3 open, same spot, M4
| Improved Transparency | OpenGL | Metal |
|---|---|---|
| on  | 71 (p99.5 9)   | 85 (p99.5 30) |
| off | 173 (p99.5 44) | 276 (p50 335, p99.5 74) |
- With Improved Transparency the GPU is the limit (render thread waits 8 ms on the uniform ring-buffer fence and
  3 ms on the drawable): 26 render encoders per frame, each loading/storing full-size targets (OIT uses one
  RGBA32F + three RGBA16F 2560x1440 images). Ideas: merge consecutive passes with identical attachments and no
  work in between; fold a clear-only pass into the next pass's load action.

### 26.6 performance, step 1 (2026-12-05): pass merging + late drawable
- Pass merging: an ended render pass keeps its MTLRenderCommandEncoder open ("parked"); the next pass continues in
  it when it has the same attachments (texture + level) and loads them all. Clear-only and partial-clear passes
  park too, so "clear, then draw" is one encoder. Blits, other targets, submit, fence flushes end it.
- Late drawable: acquireNextTexture no longer calls nextDrawable (that blocked the frame's CPU work until the
  GPU/compositor freed a drawable); nativeSurfaceBlit takes it at the end of the frame and presentDrawable is
  scheduled on the frame's own command buffer.
- FPS (Sodium, 2560x1440, F3 open, same spot):
  | Improved Transparency | OpenGL | Metal before | Metal now |
  |---|---|---|---|
  | on  | 71 (p99.5 9)   | 85 (p99.5 30)  | 93 (p99.5 60) [pass merging only] |
  | off | 173 (p99.5 44) | 276 (p99.5 74) | 355 (p98 244, p99.5 214) |
- Leftover ideas: fold the four OIT clear-only passes into their first use (needs pending-clear tracking that is
  safe when the texture is sampled first); OIT clouds passes use their own depth (can't merge).
- Dev note: on macOS F11 is "Show Desktop" unless fn is held; fn+F11 or Video Settings toggles fullscreen.

### 26.6 release prep (2026-12-05): fallbacks verified, hologram ported
- Fallbacks tested from the log (`./gradlew runClient -PjvmFlags="..."` passes JVM flags):
  -Dmetalmc.enabled=false -> OpenGL; -Dmetalmc.testFailBackend=true (test hook, createDevice throws
  BackendCreationException) -> "Failed to create backend Metal (MetalMC)" -> OpenGL, option stays Default;
  normal -> Metal.
- Vanilla safety net: if the game dies before the title screen, Minecraft sets Graphics API to OpenGL and saves it
  (and turns fullscreen off). Killing the dev game early triggers it; set preferredGraphicsBackend back to
  "default" in run/options.txt. Worth a line in the README.
- H hologram on 26.3 (`hud/Hologram.java`): Fabric HudElementRegistry element + KeyMappingHelper key; shapes are one
  custom GuiElementRenderState (GUI pipeline quads), text is per-glyph GUI text on a rotated Matrix3x2f pose.
  Rings show backend/chip/Sodium, FPS/frame/GPU/fence/drawable waits, passes/pipelines/draws (MetalStats snapshot,
  1 s windows). Tested OK.

### 0.2.0 jar tested outside dev (2026-12-06): Lunar Client 26.3
- Lunar's 26.3 profile ships Iris 1.11.7: Iris calls glGetInteger in RenderSystem.initRenderer
  (Iris.duringRenderSystemInit) -> "No context is current" -> JVM abort with Metal. Fix: MetalMC stays off when
  iris/oculus is loaded (like 1.20.1); hologram shows the reason (MetalMC.offReason()).
- With Iris turned off in Lunar's mod list, Metal runs well in Lunar (its own Sodium 0.9.2, Ixeris, Lunar mixins).
- Lunar logs: ~/.lunarclient/profiles/26/logs/ (latest.log; stderr incl. JVM fatal errors only in session-*.jsonl);
  launcher: ~/.lunarclient/logs/launcher/main.log.
- Removed the unused 1.20.1 shaders (fabulous/terrain/world.metal) from resources. README rewritten for 26.3,
  docs/modrinth.md has the 0.2.0 version + a description covering both versions.

### 0.2.0 released on GitHub (2026-12-10)
- Lunar with Iris on: game starts, hologram says Metal is off because of Iris (user report).
- version=0.2.0, tag v0.2.0, GitHub release with metalmc-0.2.0.jar. Modrinth upload still to do.

### Zink feasibility test (2026-12-10)
- Setup: Homebrew `mesa` 26.3.1 (+ `vulkan-loader`, `vulkan-tools`), test programs in `spikes/zink/` (ignored by
  git): `probe.c` (context + GL version), `glext.c` (extensions), `bench.c` + `run.sh` (Apple CGL vs Zink).
- EGL with `EGL_PLATFORM_SURFACELESS_MESA` gives desktop GL contexts with no X11/XQuartz. Pick Zink with
  `GALLIUM_DRIVER=zink` (`MESA_LOADER_DRIVER_OVERRIDE=zink` silently gives llvmpipe) and the Vulkan driver with
  `VK_DRIVER_FILES`; the program needs the vulkan-loader lib dir in its rpath ("failed to load libvulkan.1.dylib").
- Zink on MoltenVK 1.4.2: refused, "Zink requires the nullDescriptor feature of KHR/EXT robustness2".
- Zink on KosmicKrisp (Mesa's Vulkan-on-Metal, Vulkan 1.4, macOS 26+): works on the GPU, but reports GL 2.1:
  no VK_EXT_transform_feedback, geometryShader=false, shaderFloat64=false. MESA_GL_VERSION_OVERRIDE=3.3..4.6 works.
- Interop: KosmicKrisp has VK_EXT_external_memory_metal + timeline semaphores, but Zink's GL has no
  GL_EXT_memory_object, only GL_EXT_semaphore(_fd). No ready path into our Metal frame: needs a Zink patch.
- Homebrew's libgallium links libLLVM (llvmpipe/rusticl): a shipped build must be our own (zink + kosmickrisp).
- Benchmark (offscreen 2560x1440, GL 3.3 core, ms/frame Apple vs Zink): 200 draws 0.53/0.64, 1000 1.05/0.92,
  5000 2.98/4.80, 20000 10.5/18.4, GPU-bound fill 18.7/18.8. Output images identical (max diff 1/255).
- Verdict: feasible for mods with modest GL use; the real work is the shared-image + sync patch to Zink.

### Own slim Mesa build (2026-12-10)
- Mesa 26.3.2 (checksum checked against Homebrew's formula), script `spikes/mesa/build.sh` (+ `env.sh`).
- Two stages, because KosmicKrisp needs LLVM at build time (mesa_clc for its internal kernels):
  1. `build-tools`: -Dllvm=enabled -Dmesa-clc=enabled -Dinstall-mesa-clc=true -Dprecomp-compiler=enabled
     -Dinstall-precomp-compiler=true, vulkan-drivers=kosmickrisp -> tools/bin: mesa_clc, vtn_bindgen2, kk_clc.
  2. `build`: -Dllvm=disabled -Dmesa-clc=system -Dprecomp-compiler=system -Dplatforms=macos -Degl=enabled
     -Dgallium-drivers=zink -Dvulkan-drivers=kosmickrisp, no glx/gles/gbm.
- Gotchas: Zink's macOS build requires -Dmoltenvk-dir (headers only, nothing linked); -Dplatforms= (empty)
  fails in Zink (PFN_vkCreateMetalSurfaceEXT unknown), use -Dplatforms=macos; with llvm in PATH meson picked
  Homebrew clang as the ObjC compiler, so env.sh puts llvm last and sets CC/CXX/OBJC to Apple clang.
- Result: libgallium 19.6 MB + libvulkan_kosmickrisp 14.5 MB + libEGL 1 MB = 34 MB, no LLVM. Only outside
  dependency left: Homebrew libSPIRV-Tools.dylib (link statically later). No libGL without GLX: all GL functions
  come from eglGetProcAddress (fine for LWJGL). The benchmark now loads them that way (`gl_loader.h`).
- Benchmark on it: same as Homebrew's Mesa (5000 draws 4.5-4.7 ms/frame, fill 18.9 ms), images identical to
  Apple OpenGL. Context creation 127 ms (1.5 s on the very first run: cold shader cache).

### Mesa patches: GL draws into Metal textures (2026-12-10)
- Mesa main and open MRs had no MTLTexture import (checked on GitLab, read only). KosmicKrisp only did MTLHEAP.
- MTLCopyAllDevices() and MTLCreateSystemDefaultDevice() return the same id<MTLDevice> object: textures can be
  shared between MetalMC and KosmicKrisp.
- Patches in `mesa/patches/` (tracked; `mesa/build.sh` applies them with git am), tests in `mesa/tests/`:
  - 0001: upstream backport, see below.
  - 0002 kk: VK_EXTERNAL_MEMORY_HANDLE_TYPE_MTLTEXTURE_BIT_EXT import (dedicated only): the texture becomes the
    image's plane texture, is added to the residency set, is checked at bind (type, format, size, layers, mips,
    samples, usage) and can be exported again. Zink's color images have INPUT_ATTACHMENT usage, so KK wants a
    2D array: a plain 2D texture gets a 2D-array view of the same memory.
  - 0003 zink + dri + egl: `eglCreateImage(dpy, EGL_NO_CONTEXT, EGL_METAL_TEXTURE_ANGLE, id<MTLTexture>,
    {EGL_WIDTH, EGL_HEIGHT, EGL_LINUX_DRM_FOURCC_EXT})` -> new WINSYS_HANDLE_TYPE_METAL_TEXTURE -> Zink imports
    it with VK_EXT_external_memory_metal. Then glEGLImageTargetTexStorageEXT + FBO.
- Gotchas: EGL's attribute parser only takes width/height/fourcc with dma-buf import (Linux), so the Metal path
  reads them itself; the image code must not sit inside `#ifdef HAVE_LIBDRM` (off on macOS).
- Tests: `vk_import_test` (Vulkan only: clear both ways, wrong format refused) and `egl_import_test` (GL clear,
  scissor clear, shader triangle -> Metal reads; Metal clear -> glReadPixels): all OK. CPU waits only.
- Orientation: GL row 0 (bottom-left) is the texture's first row in memory. ARCHITECTURE.md says MetalMC's
  targets already use that row order (flip only at present), so GL output likely lines up: check in game.
- MetalMC's real targets (ShaderRead | PixelFormatView | RenderTarget, no ShaderWrite) were refused: KK 26.3.2
  asks ShaderWrite for TRANSFER_DST. Backported upstream commit 8372b9c3 (MR 45226) as patch 0001: now OK.
- Depth works too: instead of a fourcc, pass ANGLE's `EGL_TEXTURE_INTERNAL_FORMAT_ANGLE` with a GL sized format.
  Tested (MetalMC's usage): GL_RGBA8 (`INTERNAL_FORMAT=1 egl_import_test`), GL_DEPTH_COMPONENT32F,
  GL_DEPTH32F_STENCIL8, GL_DEPTH_COMPONENT16 (`egl_depth_test d32|d32s8|d16`): Metal depth -> GL depth test,
  GL depth writes -> Metal reads, GL stencil clear -> Metal reads, GL samples the depth texture: all OK.
  Mapped but untested: GL_SRGB8_ALPHA8, GL_RGBA16F, GL_RGBA32F. A wrong format for the texture is refused (EGL
  error, no crash).
- Wiring rule for later: pick the GL format from the texture's MTLPixelFormat, not renderpearl's format name.
  backend.m stores D24_UNORM_S8_UINT as Depth32Float_Stencil8, so it must be imported as GL_DEPTH32F_STENCIL8.
- Mesa's AGENTS.md policy: AI-made commits carry `Generated-by: LLM`, no AI code comments or commit prose in
  Mesa code, nothing posted to Mesa's GitLab by an AI (noted in mesa/README.md).

### Roadmap change (2026-12-13)
- Pulled `docs/plans/` (version support, 26.2 port, shader packs) from `main` into mc26.3.
- Following `docs/plans/shader-packs.md`: Iris left the Zink roadmap (its 26.x GL path calls renderpearl's own
  OpenGL backend, so Zink can't host it; Iris 1.12.3+ has a backend interface with a SPIR-V path instead).
  Zink is paused after step 3; shader packs are the next roadmap.

### Shader packs phase 0: slot counters (2026-12-12)
- Before: uniform i used Metal slot i for its buffer, texture and sampler alike, so uniform 14 would hit the
  push constants, 16+ the vertex buffers, and a 17th uniform would pass Metal's 16 samplers.
- Now `MslTranslator.Slots.assign` gives each kind its own counter once per pipeline (buffers 0.. skipping 14,
  < 16; textures; samplers < 16), `translate` uses it for SPIRV-Cross, and `MetalRenderPass.setUniform` looks
  the slot up in the bound pipeline's table. The frontend re-sends all uniforms after `setPipeline`
  (FrontendRenderPass), so the table always matches. `nativePassSetTexture` takes separate texture and sampler
  slots (ABI 25). Too many buffers/samplers -> pipeline fails with a clear log line (draws skipped).
- In dev (or `-Dmetalmc.stats=true`) each pipeline logs its table once, e.g.
  `sodium:pipeline/solid_terrain slots: u_Globals=b0 u_SectionTimeInfo=t0 u_LightTex=t1/s0 u_BlockTex=t2/s1`.
- Tested in game: vanilla (195 pipelines, max 12 uniforms in `oit_accumulate_*`) and with Sodium (209
  pipelines; Sodium terrain mixes a texel buffer with textures, so texture and sampler slots differ): looks right,
  no pipeline failures.
- Open: more than 16 samplers needs argument buffers (sampler slots are fixed at compile time, sampler objects
  only arrive at draw time, so they can't be shared per setting here).

### Shader packs phase 0: multi-target passes (2026-12-12)
- Reading the code first: the native side already sizes everything for 8 targets (`passColorFormats[8]`,
  `beginPass`, pass merging, the pipeline-state key), Java and native handle null attachments and a clear or load
  per attachment, `MetalDevice` reports `maxColorAttachments` = 8, and the format table covers every `GpuFormat`
  except the 3-component ones. Vanilla already uses 2 targets (Improved Transparency's `oit_transmittance`,
  RGBA16_FLOAT additive) and RGBA32_FLOAT with MAX blend.
- New dev self-test `debug/SelfTest` (`./gradlew runClient -PselfTest`, i.e. `-Dmetalmc.selfTest=true`): runs once
  at the title screen through the game's own path (own `ShaderSource` with inline GLSL -> `compilePipeline` ->
  render pass -> `copyTextureToBuffer` -> fence -> map) and logs OK/FAIL per target. Works on any backend.
- Results on the M4 (Metal): all OK.
  - Mixed pass: RGBA8_UNORM; RGBA16_FLOAT additive onto loaded 0.5; RG11B10_FLOAT; R32_FLOAT; RG16_UNORM;
    RGB10A2_UNORM; an unused slot 6; RGBA16_FLOAT with write mask R+A over a clear.
  - 8 x RGBA16_FLOAT (64 B/pixel) and 8 x RGBA32_FLOAT (128 B/pixel) both render with the right values: no
    per-pixel size problem on Apple9. Older chips (M1 = Apple7, M2 = Apple8) not checked.
- Left for ReShader phase 1: 3-component formats (RGB8, RGB16, RGB16_FLOAT, RGB32_FLOAT) have no Metal render
  target format. Padding to RGBA is fine for GPU-only textures; CPU uploads/readbacks would need conversion.
  Decide once real packs show which formats they ask for.

### Lunar Client update: black and purple screen (2026-12-16)
- Report: after a Lunar update the whole window showed the missing texture (black/purple) once the game loaded.
- Cause: Lunar's `bridge$allocate` and font atlas code now cast textures to the game's `BaseGpuTexture` and read its
  `width`/`height` fields. `MetalTexture` only implemented the `GpuTexture` interface -> ClassCastException. Lunar's
  2560x1440 UI texture then stayed the 16x16 missing texture, drawn over the whole screen, with a failed upload
  ("Dest texture (16x16) is not large enough") every frame.
- Fix: `MetalTexture`, `MetalTextureView` and `MetalBuffer` extend `BaseGpuTexture`, `BaseGpuTextureView` and
  `BaseGpuBuffer`, like the GL and Vulkan backends. The frontend's own draw validation also casts buffers to
  `BaseGpuBuffer`, so that was a hidden crash too.
- Dev run with the self-test: all OK. Lunar itself: user report, looks good (performance maybe lower, being checked). 0.2.0 (released) has the bug.
- Performance question (user: "might be down" in Lunar, no numbers yet):
  - Lunar's log: its new UI "renders on the GPU" with OpenGL but "renders on the CPU" with Metal (2560x1440). In the
    broken session it uploaded the whole view about 30 times a second.
  - The self-test now times that upload on our side: median 1.0 ms, p95 1.2-1.3 ms, so about 3% of the render thread
    at 30 a second. Each one gets a new 14.7 MB staging buffer (over the 2 MiB pool limit); reusing them could only
    save part of that 1 ms, so not done.
  - World test (Lunar, hologram, 2560x1440, RD 32, taiga): 144 FPS, frame 6.95 ms, GPU 6.22 ms, drawable wait 2.46 ms.
    The display is 144 Hz, VSync is off and max FPS is 260, so macOS is probably pacing the drawables. Likely reason,
    not proven: the Alcove notch overlay sits on top of the game, so macOS has to composite it. Test: quit Alcove.
  - Not comparable with the older 330-355 FPS (RD 12). Open: FPS without the overlay, Metal vs OpenGL at the same spot.
- Hologram said "FAMILY ?" with no chip name: it read the device info before the Metal device was created. Now read
  when the text is built.

### New laptop (2026-12-29): Apple M6, macOS 27.4
- Setup: Xcode/clang were there; Java was not. `brew install openjdk@25` (keg-only, no password) and
  `JAVA_HOME=/opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home` for ./gradlew. Fresh run/ folder.
- Builds and runs on Metal first try: `Metal device: name="Apple M6", family=Apple9, metal3=yes`.
- Hologram fix verified: shows APPLE M6 / FAMILY APPLE9 (was "FAMILY ?").
- First look (windowed, new world, Sodium, Improved Transparency off, not the FPS method): 339 FPS, frame 2.79 ms,
  6 Metal passes, 19 pipelines, 76 draws, 1933 multi-draw entries per frame.
- The family check in metalmc.m stops at Apple9; the M6 may support a newer family (label only).

### Multi-draw batching (2026-12-29), Apple M6
- `nativePassMultiDrawIndexed` / `nativePassMultiDraw` (ABI 26): one JNI call per multi-draw, reading Java's
  direct buffers by address; the per-entry loop stays as the fallback (heap buffers, short buffers).
  Non-indexed draws share `drawNonIndexed` (fans included).
- A/B in one run: `-Dmetalmc.abMultiDraw=true` alternates per-entry and batched every logged window; `[stats]`
  now ends with `multi-draw X ms/frame (path)`. Visual check: no flicker or holes while switching (user).
- Result (in world, ~2000 entries/frame, ~400 FPS): per entry 0.092 ms/frame, batched 0.062 ms/frame. Only two
  in-world windows, but the bound is clear: all multi-draw work is under 0.1 ms of a 2.5 ms frame, so batching saves
  about 0.03 ms (~1%). My 0.2-0.5 ms estimate was ~5x too high: a JNI call costs ~15 ns here, and most of the
  remaining time is Metal's own draw encoding.
- Where the frame goes instead: fence wait 1.1-1.2 ms (the CPU waits for the GPU; GPU time 3.8 ms over overlapping
  frames). At this FPS the GPU side is the limit, not call overhead.
- Kept the batched path (correct, slightly faster); removed the A/B switch afterwards. The multi-draw timing stays
  in the dev `[stats]` line. Ships with the next release, not on its own.

### Shader packs phase 0: depth sampled as a texture (2026-12-29), Apple M6
- Vanilla 26.3 never samples a real depth texture (`DepthBoundsSampler` in the OIT shaders is a color target), so
  this path had never run. Self-test case 3 (`-PselfTest`): each depth format cleared to 0.375 (needs
  USAGE_COPY_DST for the clear), then read with texture() (nearest sampler) and texelFetch() into RGBA32_FLOAT.
  D32_FLOAT, D32_FLOAT_S8_UINT, D24_UNORM_S8_UINT (stored as D32F_S8) and D16_UNORM: all 0.375. No backend change.
- runCase gained optional hooks: a BindGroupLayout, work recorded before the pass, and uniform binding.
- Comparison samplers: renderpearl's createSampler(address, address, min, mag, anisotropy, maxLod) has no compare
  option (checked with javap) and vanilla doesn't need one. nativeSamplerNew never sets compareFunction (Metal's
  default is Never, so sample_compare would return 0 = always shadowed). Plan: a MetalMC-side factory with a
  CompareOp (ABI bump), Metal-only self-test case with sampler2DShadow, references below/above the stored depth.

### Shader packs phase 0: comparison samplers (2026-12-29), Apple M6
- `MetalExtensions` (public, backend package): `isActive()` and `createComparisonSampler(u, v, min, mag, CompareOp)`,
  for code that knows it runs on Metal (self-test now, a shader-pack backend later). MetalSampler carries an
  optional CompareOp; nativeSamplerNew takes a compare ordinal (-1 = none) and sets compareFunction (ABI 27).
- The frontend passes sampler objects through untouched (checked with javap), so the sampler binds with the normal
  RenderPass.setUniform.
- Self-test case 4 (Metal only): sampler2DShadow, references 0.25 / 0.5 against a stored 0.375, LESS_THAN_OR_EQUAL:
  (1, 0) for D32, D32S8, D24S8, D16 with nearest, and D32 with linear filtering. (1, 0) can't come from a missing
  compare function (Never gives 0, 0), so the compare really applies.
- Not covered yet: real PCF across depth edges (the test texture is one depth value), cube shadow maps.

### Clearer notice when Iris is installed (2026-12-29)
- Iris/Oculus installed: a SystemToast at the title screen ("MetalMC: Metal is off" / "<mod> (shader packs) needs
  OpenGL, so the game runs on OpenGL. Remove <mod> to use Metal."), 12 s, shown once ever: `irisNoticeShown=true`
  is written to config/metalmc.properties (`MetalMcConfig.set` keeps the other keys). Log and hologram text say
  the same. Text in the lang file. Lunar players with Iris see it once.
- Test hook `-Dmetalmc.testIris=true` acts as if Iris were installed (dev runs have none). User: toast and hologram
  look good. The first try showed the toast while the title screen was still fading in; it was seen on the rerun.

### Shader packs phase 0: 3-component formats (2026-12-29)
- Metal has no RGB pixel formats. `storageFormatFor` (backend.m) maps RGB8/16/32 (unorm, snorm, int, float) to
  the RGBA version, for textures and render pipelines only (texel buffers stay refused: stride). Alpha stays 1:
  the pipeline write mask drops alpha for those targets, clears use alpha 1, `writeToTexture` pads each pixel on
  the CPU with 1 in the format's encoding (`MetalFormats`). `copyTextureToBuffer` / `copyBufferToTexture` on them
  are skipped with one warning (the frontend sizes those buffers for 3 components; a real copy would overrun).
- The game's OpenGL backend refuses RGB textures (GlDevice: "format cannot be used to create textures"), so
  vanilla never makes them; the self-test case is skipped on OpenGL.
- Self-test case 5 (M6): draw (0.25, 0.5, 0.75, 0.125) into RGB16F/RGB32F/RGB8 -> sampled (0.25, 0.5, 0.75, 1);
  upload 3-component data -> same; read-back refused without a crash. All OK, also with `MTL_DEBUG_LAYER=1`.
- `MTL_DEBUG_LAYER=1` found an old bug: pipelines without depth called `setDepthStencilState:nil`, which the debug
  layer rejects (abort at startup). Now an explicit always-pass/no-write state (`noDepthState`). That crash made
  the game force OpenGL in run/options.txt; set back to "default" (and fullscreen back on).
- Seen once: with the game forced to OpenGL, the self-test's "multi-target mixed pass" case failed on OpenGL.
  It passes on Metal; not looked into (OpenGL is the game's own backend).

### Fix: mixed-up item icons in the creative menu (2026-12-29)
- Seen by the user: in the creative menu (Building Blocks, after scrolling) block icons showed faces of other
  blocks. Present since 0.2.0 (checked HEAD and v0.2.0 in a worktree); right on OpenGL.
- Cause: GuiItemAtlas clears a reused slot with a region clear (color + depth 0.0) before drawing the next icon.
  Our partial clear draws a triangle in the open (merged) render encoder, which still had the last icon
  pipeline's back-face culling; the clear triangle is counter-clockwise (front faces are clockwise), so it was
  culled and the slot kept the old icon's depth and colour. Fix: the partial clear sets cull none, fill and no
  depth bias. User: icons right.

### Shader packs phase 0: more than 16 samplers (2026-12-29)
- Metal: 16 sampler slots per stage, 128 texture slots. Only samplers needed a way out. Design (advisor): not
  SPIRV-Cross argument buffers (would move textures too and give per-stage layouts), but a sampler table: the
  entry point's `sampler X [[sampler(m)]]` params become locals read from `constant MMCSamplerTable& [[buffer(15)]]`
  (`array<sampler, n>`), filled with `gpuResourceID`s via setBytes at bind time (whole table each bind; the
  frontend re-sends every uniform after setPipeline). Only for pipelines with more than 16 samplers.
- Samplers: `supportArgumentBuffers = YES`, cached natively by settings and never freed (a raw ID doesn't keep the
  state alive). ABI 28.
- Self-test case 6: 19 samplers REPEAT/CLAMP in an irregular pattern on a 2x1 texture at u = 1.25, result as
  bits (845, 26), plus a comparison sampler at 17: OK, also with `MTL_DEBUG_LAYER=1`. All cases also OK with
  `-Dmetalmc.forceSamplerTable=true` (179 pipelines through the table); user checked the game that way: right.
- Dev flags: `-Dmetalmc.forceSamplerTable=true`, `-Dmetalmc.dumpMsl=<part of pipeline name>`.

## Next step
- mc26.3: 0.2.1 released on GitHub 2026-12-29, waiting for Modrinth's moderation. 26.6 leftover: folding the OIT
  clear passes (GPU side, only with Improved Transparency). Multi-draw batching is done (about 1%).
- Shader packs on Metal: phase 0 is done except buffer copies of RGB textures (wait until a pack needs them).
  Next: phase 1, trying a real pack (see docs/plans/shader-packs.md).
- OpenGL mods on Metal (Zink): paused after step 3 until there is a specific GL-calling mod to make work. Then
  step 4 (GPU sync, CPU wait first). Iris was dropped from this roadmap.
- mc1.20.1: fixes only.
