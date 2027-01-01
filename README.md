# GraphicsLib-BC5-Edition

> **Fork notice:** This is an unofficial fork of GraphicsLib, originally created by
> **DarkRevenant**. The original mod and its authorship are credited to DarkRevenant;
> this fork adds the BC5 normal-map cache changes documented below.

Source code and assets for GraphicsLib, a graphics and shader library for Starsector.

## 1.12.4 installation

Extract the Windows or Linux x86-64 package into Starsector's mods directory. Back up the old folder outside mods
and keep only one GraphicsLib installation enabled. Preserve custom settings and the existing
BC5 cache if desired. This fork does not register with the upstream version checker.

The first BC5 pass inventories sprite providers. Later launches reuse entries whose ordered
providers are unchanged. Changes to provider versions, paths, overrides or load order can trigger
selective validation. When editing sprites in place, bump the mod version or clear the BC5 cache
with Starsector closed. Core weapon and missile shader maps are preloaded even with general
map preloading disabled.

The default cache format is `AUTO`. GraphicsLib tries BC5 when supported and falls back to PNG.
The 64-bit auxiliary buffer is off by default. Existing settings files without the cache options
load with automatic format selection and no BC5 disk limit.

## Build requirements

- JDK 21
- Apache Ant 1.10+
- Starsector 0.98.5a libraries
- LazyLib 3.0.0
- LunaLib 2.0.5

Templars is optional at runtime and is not required to compile GraphicsLib.

## Build

1. Copy `nbproject/private.properties.example` to `nbproject/private/private.properties`.
2. Replace the example paths with local Starsector, LazyLib, LunaLib, and JDK paths.
3. Run:

   ```text
   ant clean jar
   ```

The compiled library is written to `dist/Graphics.jar`. To test a local build, copy it to
`src/jars/Graphics.jar` and use `src/` as the mod root. For BC5, also place the native
library in `src/native/windows-x86_64/` or `src/native/linux-x86_64/` for your platform.
The Java build alone can use PNG caching.

The self-hosted Windows release runner uses the classpaths in `nbproject/ci.properties`.
Both the Java matrix and packaging pass the selected JDK home explicitly.

Release CI builds the native encoder and then runs `ant clean jar package-release` on the
configured release runner. This produces `dist/GraphicsLib-<version>-windows.zip` and
`dist/GraphicsLib-<version>-linux.zip`. Packaging fails if either native library, its
SHA-256 manifest entry, or the third-party license is missing. Each archive contains
only its platform's native library, while the build verifies that every non-native
file is byte-identical between the two archives. Windows releases statically link
the Microsoft C/C++ runtime, so users do not need the Visual C++ Redistributable.
The manifest is a release-build integrity check only; runtime loading permits
locally rebuilt or relocated native libraries.

## BC5 compatibility boundary

Files under `cache/bc5/` are private GraphicsLib cache artifacts. They do not replace
sprites, are never passed to Starsector's texture loader, and are not candidates for
VRAM Optimizer conversion. GraphicsLib owns their OpenGL texture IDs directly and
does not alter Prepatcher or Fast Rendering hooks.

Set `normalCacheMaxSizeMB` in `GRAPHICS_OPTIONS.ini` or LunaLib to cap BC5 cache disk
usage; `0` leaves it unlimited. Entries beyond the limit use PNG so active cache
files are never evicted from under unloaded textures. Completed generation passes
remove stale, orphaned, and quarantined entries. Integrations can clear and
immediately regenerate BC5 artifacts with `TextureData.clearGeneratedBC5Cache()`.

## BC5 validation

`ant phase5-test` compiles production and test sources with `--release 17` and
runs the cache/security/persistence tests. `ant phase5-opengl-test
-Dstarsector.native.dir=<LWJGL-native-directory>` runs the headless RGTC upload
and rendered-alpha comparison. `ant phase5-native-normal-test
-Dbc5.native.library=<native-library>` compares native normal generation against
the Java fallback.

Run the texture lifecycle tests with the native library and the LWJGL native directory
for your platform. They use a temporary cache, mock game settings and a real OpenGL context.

```text
ant phase5-texture-test -Dbc5.native.library=<native-library> -Dstarsector.native.dir=<LWJGL-native-directory>
```

Add `-Dtexture.benchmark.entries=16000` to run the synthetic warm-cache benchmark instead.
It generates a cold cache of small mock hulls and times three reloads with deferred uploads.
Each reload must reuse sprites without decoding them or rewriting the unchanged index.
The results measure cache processing only, excluding actual game startup and combat.

Native tests are registered with CTest:

```text
cmake -S native/graphicslib_bc5 -B native-build -DBUILD_TESTING=ON
cmake --build native-build --config Release
ctest --test-dir native-build -C Release --output-on-failure
```

The native CI matrix runs the test with AddressSanitizer on Windows and
AddressSanitizer plus UndefinedBehaviorSanitizer on Linux. The Java CI matrix
uses JDK 21, 27, and 28 EA, compiles with `--release 17`, and requires an empty
`jdeps --jdk-internals` report.

### Compatibility matrix status

`tools/Test-CompatibilityMatrix.ps1` inventories exact installed versions and
generates every required combination. It reports `NOT_RUN` unless an integration
command is supplied, and `SKIPPED` when a mod is unavailable; inventory is never
reported as a compatibility pass.

Local inventory on 2026-09-14:

| Component | Available version | Integration result |
|---|---:|---|
| GraphicsLib | 1.12.1 installed during the original compatibility run | Not run in Starsector |
| Fast Rendering | Unavailable | Not run |
| VRAM Optimizer | 1.0.43 folder (`mod_info.json` has no parseable version) | Not run |
| Starsector Prepatcher | 0.18.4 | Not run |

No pairwise or all-enabled compatibility result is claimed.

### Performance harness

`ant phase5-benchmark` writes `build/benchmark/java-cache-results.json` with PNG
encode, BC5 DDS read/write, Java heap, disk, and calculated VRAM metrics.
Configure native CMake with `-DGRAPHICSLIB_BUILD_BENCHMARKS=ON` for native encode
wall time, single-thread versus bounded multicore performance, peak resident
memory, output size, and bit-identical output verification.
Acceptance remains incomplete until a controlled Starsector run supplies texture
upload and gameplay frame-time results and confirms that steady-state frame time
does not regress beyond measurement noise.

## License

GraphicsLib is licensed under [CC BY 4.0](LICENSE).
