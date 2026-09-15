---
goal: Add a persistent, self-contained BC5 normal-map cache to GraphicsLib
version: 1.0
date_created: 2026-09-14
last_updated: 2026-09-14
owner: GraphicsLib maintainers
status: 'Planned'
tags: [feature, graphics, bc5, cache, native, compatibility]
---

# Introduction

![Status: Planned](https://img.shields.io/badge/status-Planned-blue)

Add an optional BC5 cache for auto-generated normal maps. GraphicsLib will pass its in-memory normal-map pixels directly to a bundled native encoder, persist the resulting BC5 mip chain, and upload it directly to OpenGL on later runs. The design does not create an intermediate PNG, launch an executable, patch Starsector classes, or require users to install software.

## 1. Requirements & Constraints

- **REQ-001**: Add `normalCacheFormat` to `src/GRAPHICS_OPTIONS.ini` and LunaLib configuration with accepted values `PNG`, `BC5`, and `AUTO`. Use `AUTO` as the release default so supported systems use BC5 and unsupported systems safely fall back to PNG.
- **REQ-002**: In `BC5` mode, compress the in-memory auto-generated normal-map buffer directly to BC5 without writing an intermediate PNG.
- **REQ-003**: Persist BC5 payloads under `cache/bc5/` and reuse valid payloads on subsequent launches.
- **REQ-004**: Invalidate one cache entry only when its source fingerprint, GraphicsLib cache schema, normal-generation algorithm version, encoder version, dimensions, or mip policy changes.
- **REQ-005**: Require no user-installed executable, runtime, package, native compiler, environment variable, or manual cache-generation step.
- **REQ-006**: Fall back to the existing PNG path when BC5 or the bundled native library is unavailable. A fallback must emit one actionable warning per launch and must not disable GraphicsLib lighting.
- **REQ-007**: Preserve alpha masking even though BC5 contains only the X and Y normal channels.
- **REQ-008**: Keep mod-provided normal maps unchanged. Apply BC5 only to GraphicsLib auto-generated normal maps.
- **REQ-009**: Maintain independent texture ownership so GraphicsLib does not replace or intercept Starsector, Fast Rendering, or VRAM Optimizer texture-loading behavior.
- **REQ-010**: Keep compatibility with Starsector Prepatcher by using only public Starsector APIs, public LWJGL/OpenGL APIs, and stable JNI entry points.
- **REQ-011**: Run on Java 21, 27, and 28 without `--enable-preview`, Foreign Function and Memory API flags, JDK-internal APIs, or runtime bytecode transformation.
- **REQ-012**: Produce separate Windows x86-64 and Linux x86-64 release archives from the same source commit. Each archive must contain only its target platform's native library; Java classes, shaders, configuration, and other assets must be identical.
- **SEC-001**: Validate all native inputs and cache headers before allocating memory or calling OpenGL. Reject negative, overflowing, truncated, oversized, or unsupported dimensions and mip counts.
- **SEC-002**: Load only the platform library shipped inside the GraphicsLib mod directory by absolute canonical path. Never search `PATH`, the current directory, or user-controlled library paths.
- **CON-001**: Do not implement BC5 block compression in Java.
- **CON-002**: Do not launch Compressonator, `texconv`, or another child process.
- **CON-003**: Ship native binaries for Windows x86-64 and Linux x86-64. Other operating systems and architectures use PNG fallback.
- **CON-004**: Require OpenGL RGTC support through OpenGL 3.0 or `GL_ARB_texture_compression_rgtc`; otherwise use PNG fallback.
- **CON-005**: BC5 uses 16-byte blocks for each 4-by-4 texel region and does not store alpha or the Z normal component.
- **GUD-001**: Use the MIT-licensed `ispc_texcomp` `CompressBlocksBC5` implementation behind a minimal GraphicsLib-owned JNI wrapper.
- **GUD-002**: Limit initial cache generation to one bounded native worker so gameplay and other mods retain CPU capacity.
- **GUD-003**: Keep the existing PNG implementation intact as an independently testable fallback.
- **PAT-001**: Write cache entries to a sibling `.part` file, flush and validate them, then atomically move them to the final `.bc5` path.
- **PAT-002**: Store raw BC5 mip levels in a private `GLB5` container rather than registering DDS files with Starsector's global texture loader.

## 2. Implementation Steps

### Implementation Phase 1

- **GOAL-001**: Add configuration, capability selection, and format-neutral texture ownership.

| Task | Description | Completed | Date |
|------|-------------|-----------|------|
| TASK-001 | Add `normalCacheFormat` to `src/GRAPHICS_OPTIONS.ini`, `src/data/config/LunaSettings.csv`, and `src/org/dark/shaders/util/GraphicsLibSettings.java`. Parse case-insensitively into a new `NormalCacheFormat` enum with `PNG`, `BC5`, and `AUTO`. Reject unknown values with an error and select PNG. Include the value in `GraphicsLibSettings.SettingsSnapshot` so runtime changes refresh auto-generated texture entries. | Yes | 2026-09-14 |
| TASK-002 | Add `src/org/dark/shaders/util/BC5Capabilities.java`. Select BC5 only when the OS/architecture has a packaged native library, `GLContext.getCapabilities()` exposes core/ARB RGTC support, native loading succeeds, and a one-block self-test succeeds. `AUTO` selects BC5 when all checks pass; `BC5` follows the same checks and warns before falling back; `PNG` performs no native load. | Yes | 2026-09-14 |
| TASK-003 | Extend `src/org/dark/shaders/util/TextureEntry.java` with explicit `textureId`, `TextureStorage storage`, `ownedTexture`, width, height, mip count, and exact VRAM byte count. Preserve `SpriteAPI sprite` for PNG and geometry state. Add one deletion method that calls `GL11.glDeleteTextures` only for GraphicsLib-owned raw textures. | Yes | 2026-09-14 |
| TASK-004 | Replace raw normal-map `SpriteAPI.renderAtCenter` calls in `src/org/dark/shaders/light/LightShader.java` with a private rendering helper. For PNG entries, retain the current render path. For BC5 entries, bind the BC5 texture, bind the original diffuse sprite on a second texture unit for alpha, and render geometry through the existing sprite's no-bind operation. Do not register the BC5 texture with `Global.getSettings()` and do not replace a Starsector sprite texture ID. | Yes | 2026-09-14 |

### Implementation Phase 2

- **GOAL-002**: Add direct in-process native BC5 encoding with no executable or intermediate image.

| Task | Description | Completed | Date |
|------|-------------|-----------|------|
| TASK-005 | Vendor the required `ispc_texcomp` BC5 source and license under `native/third_party/ispc_texcomp/`. Exclude unrelated codecs from the compiled library. Record the upstream revision in `native/third_party/ispc_texcomp/UPSTREAM.txt`. | Yes | 2026-09-14 |
| TASK-006 | Add `native/graphicslib_bc5/graphicslib_bc5_jni.cpp` and `native/graphicslib_bc5/CMakeLists.txt`. Export a JNI method that accepts a direct RGBA8 buffer, width, height, stride, mip policy, and destination direct buffer. Validate arithmetic before access, generate an alpha-weighted and renormalized XY mip chain in native code, pad edge texels to four-pixel block boundaries, and call `CompressBlocksBC5` for each mip. Return structured status codes rather than throwing C++ exceptions across JNI. | Yes | 2026-09-14 |
| TASK-007 | Add reproducible CI jobs that build `graphicslib_bc5.dll` for Windows x86-64 and `libgraphicslib_bc5.so` for Linux x86-64. Package them at `src/native/windows-x86_64/graphicslib_bc5.dll` and `src/native/linux-x86_64/libgraphicslib_bc5.so`. Generate a checked-in SHA-256 manifest and include the MIT license in the release package. End users receive binaries and do not compile or run tools. | | |
| TASK-008 | Add `src/org/dark/shaders/util/BC5Encoder.java` with a stable JNI boundary using `ByteBuffer.allocateDirect`. Load the native library by canonical absolute path obtained from GraphicsLib's `ModSpecAPI`. Verify the packaged SHA-256 before `System.load`. Keep Java responsible only for orchestration, cache I/O, and status translation; native code performs mip generation and BC5 block encoding. | Yes | 2026-09-14 |
| TASK-009 | Refactor `TextureData.heightMapToNormalMap` and `TextureData.autoGenNormalMap` so one in-memory RGBA8 normal buffer feeds either the existing PNG writer or `BC5Encoder`. In BC5 mode, never instantiate `BufferedImage`, invoke `ImageIO.write`, or create a `.png` cache path. | Yes | 2026-09-14 |

### Implementation Phase 3

- **GOAL-003**: Persist, validate, reuse, and upload BC5 cache entries.

| Task | Description | Completed | Date |
|------|-------------|-----------|------|
| TASK-010 | Add `src/org/dark/shaders/util/BC5Cache.java`. Define a little-endian `GLB5` header containing magic, schema version, encoder ABI version, width, height, mip count, source fingerprint, generation-settings fingerprint, payload length, and payload SHA-256. Follow the header with contiguous BC5 mip payloads ordered largest to smallest. | Yes | 2026-09-14 |
| TASK-011 | Replace `TextureData.filePathForCache` with a format-aware path builder. Keep current PNG names under `cache/`; write BC5 entries under `cache/bc5/<sanitized-key>___<type><frame>_normal.bc5`. Never overwrite PNG entries when switching formats so rollback is immediate. | Yes | 2026-09-14 |
| TASK-012 | Replace global all-or-nothing cache invalidation for generated normals with `cache/bc5/index.json`. For each entry store source mod ID/version, source path, size, modification time, optional content SHA-256, schema version, encoder ABI version, normal-generation version, dimensions, and mip policy. Recompute source SHA-256 only when cheap metadata changes. Retain valid entries across unchanged game launches and remove stale `.part` files on startup. | Yes | 2026-09-14 |
| TASK-013 | Add `BC5Cache.load` to memory-map or stream one validated cache entry into a direct buffer. Upload every mip with `GL13.glCompressedTexImage2D` and internal format `GL_COMPRESSED_RG_RGTC2`. Set base/max mip levels and existing filter/wrap behavior. On any parse or OpenGL error, delete the partial texture, quarantine the cache entry by renaming it `.invalid`, and generate/fall back once. | Yes | 2026-09-14 |
| TASK-014 | Update `TextureData.unloadAndPreloadTextures`, lazy-load handling, cache regeneration, and VRAM accounting to support raw BC5 entries. Calculate BC5 memory as the exact sum of `ceil(width/4) * ceil(height/4) * 16` for every mip. Ensure every owned texture is deleted exactly once during settings reload, cache invalidation, shader teardown, and mod shutdown. | Yes | 2026-09-14 |

### Implementation Phase 4

- **GOAL-004**: Preserve normal reconstruction, alpha masking, and mod interoperability.

| Task | Description | Completed | Date |
|------|-------------|-----------|------|
| TASK-015 | Modify `src/data/shaders/lights/2dtangent.frag` to add `uniform bool bc5Normal` and `uniform sampler2D alphaTex`. For BC5, decode XY from RG, reconstruct `z = sqrt(max(0.0, 1.0 - dot(xy, xy)))`, and obtain alpha from the original diffuse sprite. For PNG, preserve current RGB and alpha behavior byte-for-byte. | Yes | 2026-09-14 |
| TASK-016 | Update `LightShader` uniform setup so `bc5Normal` changes only when storage format changes and `alphaTex` uses a dedicated texture unit restored after each normal pass. Preserve current stencil, blend, UV, angle, flip, flatness, animation-frame, and sprite-size behavior. | Yes | 2026-09-14 |
| TASK-017 | Add a compatibility boundary document in existing GraphicsLib documentation stating that BC5 files are private cache artifacts: they are not sprite replacements, are not passed to Starsector's loader, are not candidates for VRAM Optimizer conversion, and do not alter Prepatcher or Fast Rendering hooks. | Yes | 2026-09-14 |
| TASK-018 | Update `build.xml` packaging targets to produce `GraphicsLib-<version>-windows.zip` containing only `graphicslib_bc5.dll` and `GraphicsLib-<version>-linux.zip` containing only `libgraphicslib_bc5.so`. Include the matching SHA-256 manifest and third-party license in each archive. Do not add native compilation to the end-user Ant build; native binaries are produced only by release CI. Assert that all non-native files are byte-identical between packages. | Yes | 2026-09-14 |

### Implementation Phase 5

- **GOAL-005**: Validate correctness, persistence, compatibility, and Java runtime support.

| Task | Description | Completed | Date |
|------|-------------|-----------|------|
| TASK-019 | Add unit tests for GLB5 headers, overflow rejection, truncated payloads, mip byte-size calculations, fingerprints, atomic replacement, stale `.part` cleanup, and PNG fallback. Use fixed native test vectors and compare decoded BC5 normals against source normals with declared angular-error thresholds. | Yes | 2026-09-14 |
| TASK-020 | Add a headless native test that encodes non-multiple-of-four dimensions, transparent borders, uniform normals, sharp gradients, and all mip levels on Windows and Linux. Run with guard pages or sanitizers in CI to detect native out-of-bounds access. | | |
| TASK-021 | Add an OpenGL integration test that uploads every generated mip, verifies `GL_TEXTURE_COMPRESSED`, reads `GL_TEXTURE_COMPRESSED_IMAGE_SIZE`, renders alpha-masked sprites, and compares PNG/BC5 output images within an approved perceptual threshold. | Yes | 2026-09-14 |
| TASK-022 | Run unchanged-launch persistence tests: first launch creates `.bc5`; second launch performs zero encodes and leaves file timestamps unchanged; changing one source regenerates only its entry; changing formats preserves the other format's cache; interrupted writes leave the last valid entry usable. | Yes | 2026-09-14 |
| TASK-023 | Test GraphicsLib alone and with Fast Rendering, VRAM Optimizer, and Starsector Prepatcher in pairwise and all-enabled configurations. Assert no duplicate texture ownership, no loader interception, no OpenGL errors, correct teardown/reload, and equivalent visual masking. Record exact tested mod versions in release notes. | | |
| TASK-024 | Compile Java sources with `javac --release 17`, run unit/native/OpenGL tests on JDK 21, 27, and 28, and run `jdeps --jdk-internals` with zero findings. Launch the Starsector integration suite under its supported JDK 28 runtime. | | |
| TASK-025 | Benchmark cache generation wall time, peak Java heap, native resident memory, gameplay frame time, cache disk size, texture upload time, and VRAM use for PNG and BC5. Accept BC5 only if steady-state frame time does not regress beyond measurement noise and native generation uses the single configured worker. | | |

## 3. Alternatives

- **ALT-001**: A pure-Java BC5 encoder was rejected because it would add compression CPU cost to the JVM, duplicate a specialized codec, and increase maintenance and quality risk.
- **ALT-002**: Compressonator CLI and `texconv` were rejected because they require child processes, platform-specific executables, temporary input files, and more failure surfaces.
- **ALT-003**: OpenGL driver-side compression and `glGetCompressedTexImage` were rejected because output quality and reproducibility vary by driver and hardware.
- **ALT-004**: Foreign Function and Memory API bindings were rejected because their runtime requirements differ across Java releases and would weaken Java 21/27/28 compatibility.
- **ALT-005**: Passing DDS files through Starsector's global loader was rejected because it would overlap with VRAM Optimizer's loader patching and obscure texture ownership.

## 4. Dependencies

- **DEP-001**: `ispc_texcomp` BC5 source and MIT license, pinned to a reviewed upstream revision.
- **DEP-002**: A release-CI C++ toolchain capable of producing Windows x86-64 DLL and Linux x86-64 shared-library artifacts.
- **DEP-003**: LWJGL 2 OpenGL bindings already supplied by Starsector, including `GL13.glCompressedTexImage2D` and `GLContext` capability detection.
- **DEP-004**: GPUs/drivers exposing RGTC through OpenGL 3.0 or `GL_ARB_texture_compression_rgtc`; systems without it retain PNG behavior.

## 5. Files

- **FILE-001**: `src/GRAPHICS_OPTIONS.ini` — cache format option and user-facing behavior.
- **FILE-002**: `src/data/config/LunaSettings.csv` — LunaLib cache format control.
- **FILE-003**: `src/org/dark/shaders/util/GraphicsLibSettings.java` — format parsing and runtime reload.
- **FILE-004**: `src/org/dark/shaders/util/TextureData.java` — generation, cache selection, load, unload, and preload integration.
- **FILE-005**: `src/org/dark/shaders/util/TextureEntry.java` — PNG/BC5 storage and ownership metadata.
- **FILE-006**: `src/org/dark/shaders/util/BC5Capabilities.java` — platform, native, and OpenGL capability selection.
- **FILE-007**: `src/org/dark/shaders/util/BC5Encoder.java` — JNI lifecycle and direct-buffer calls.
- **FILE-008**: `src/org/dark/shaders/util/BC5Cache.java` — GLB5 persistence, validation, and upload.
- **FILE-009**: `src/org/dark/shaders/light/LightShader.java` — BC5 binding and diffuse-alpha binding.
- **FILE-010**: `src/data/shaders/lights/2dtangent.frag` — XY decode, Z reconstruction, and alpha sampling.
- **FILE-011**: `native/graphicslib_bc5/graphicslib_bc5_jni.cpp` — checked JNI wrapper and native mip generation.
- **FILE-012**: `native/graphicslib_bc5/CMakeLists.txt` — reproducible native build.
- **FILE-013**: `native/third_party/ispc_texcomp/` — pinned BC5 codec source, license, and upstream metadata.
- **FILE-014**: `src/native/windows-x86_64/graphicslib_bc5.dll` — packaged Windows encoder.
- **FILE-015**: `src/native/linux-x86_64/libgraphicslib_bc5.so` — packaged Linux encoder.
- **FILE-016**: `src/native/checksums.sha256` — packaged native integrity manifest.
- **FILE-017**: `build.xml` — complete-mod packaging of native artifacts and licenses.
- **FILE-018**: Release CI workflow — native compilation, platform-specific archive assembly, checksum generation, and cross-package identity verification.

## 6. Testing

- **TEST-001**: GLB5 parser and cache lifecycle unit suite.
- **TEST-002**: Native BC5 correctness, edge-dimension, mip, and memory-safety suite.
- **TEST-003**: OpenGL compressed-upload and visual-equivalence suite.
- **TEST-004**: Cache persistence and selective-invalidation suite.
- **TEST-005**: Fast Rendering, VRAM Optimizer, and Starsector Prepatcher interoperability matrix.
- **TEST-006**: Java 21, 27, and 28 compile/runtime compatibility matrix.
- **TEST-007**: PNG fallback suite covering unsupported GPU, unsupported OS/architecture, invalid native checksum, native load failure, encode failure, corrupt cache, and OpenGL upload failure.
- **TEST-008**: Performance and resource benchmark comparing PNG and BC5 first-run and steady-state behavior.

## 7. Risks & Assumptions

- **RISK-001**: BC5 discards Z and alpha. Incorrect Z reconstruction or failure to sample diffuse alpha will create lighting artifacts or rectangular sprite masks.
- **RISK-002**: JNI defects can crash the game process. The native boundary must remain minimal, bounds-checked, fuzzed, and sanitizer-tested.
- **RISK-003**: First-run cache generation still consumes CPU because compression must occur somewhere. Native SIMD and one bounded worker reduce JVM impact but do not eliminate system CPU work.
- **RISK-004**: Shipping two native binaries increases release size and requires a trusted reproducible native release pipeline.
- **RISK-005**: Fast Rendering was not present in the inspected local mod installation, so its compatibility must be proven with the exact target version before release rather than assumed.
- **RISK-006**: Java 27 was not installed in the inspected environment. CI must provide the missing runtime for compatibility verification.
- **ASSUMPTION-001**: Starsector on supported Windows and Linux installations runs an x86-64 JVM capable of loading a same-architecture JNI library.
- **ASSUMPTION-002**: The original diffuse sprite is available during GraphicsLib's normal pass and provides the correct alpha and UV mapping for each auto-generated normal map.
- **ASSUMPTION-003**: Fast Rendering, VRAM Optimizer, and Starsector Prepatcher remain compatible when GraphicsLib neither patches their classes nor routes private BC5 cache files through the global Starsector texture loader.

## 8. Related Specifications / Further Reading

[Intel ISPC Texture Compressor BC5 API and MIT license header](https://github.com/GameTechDev/ISPCTextureCompressor/blob/master/ispc_texcomp/ispc_texcomp.h)

[OpenGL ARB texture compression RGTC specification](https://registry.khronos.org/OpenGL/extensions/ARB/ARB_texture_compression_rgtc.txt)

[JNI specification](https://docs.oracle.com/en/java/javase/21/docs/specs/jni/)
