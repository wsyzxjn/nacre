<div align="center">

<img src="docs/assets/logo.png" alt="Nacre Metal" width="180">

# Nacre Metal

A native Metal 4 renderer mod for Minecraft: Java Edition on Apple Silicon Macs

[简体中文](README.md) | English

</div>

Nacre connects to RenderPearl through a native Metal 4 backend and uses Sodium for terrain meshing. Lighting, reflections, water, weather, and multi-level distant terrain are all built into the mod, with no separate shader pack or LOD mod required. The project is currently in beta and primarily tested in singleplayer; multiplayer, third-party resource packs, and broader Apple Silicon coverage are still being refined—see [Known Limitations](native/README.md#已知限制) (Chinese).

## Previews

The Original style follows natural daylight. Shadows pick up the cool color of the sky, backlit leaves glow softly, and you can see the riverbed in the shallows. Cinematic adds a little more contrast between warm sunlight and cool shade, with slightly stronger light shafts and less bloom.

| ![Daytime river valley and distant terrain](docs/assets/preview-day.webp) | ![Sunset water reflections and distant mountains](docs/assets/preview-sunset.webp) |
| :---: | :---: |
| **Extreme** · River valley, distant terrain & layered clouds | **Extreme** · Water reflections & atmospheric scattering |
| ![Pier lighting and block light shadows](docs/assets/preview-night-shadows.webp) | ![Nether lava and heat haze](docs/assets/preview-nether.webp) |
| **Path traced** · Pier lighting & block light shadows | **Extreme** · Nether lava & rising heat haze |

On a Mac with the preview assets installed, run `./tools/preview/record` to reshoot the film and update the benchmark results. Add `--before <previous.jar>` to export a 12-second comparison with a previous build.

For a separate 32-second comparison of daylight, weather, moving lights in the mine and water, use `--lighting-only <previous.jar>`. Use `--water-only <previous.jar>` to record ripples and reflections at 2× magnification. See the [recording guide (Chinese)](tools/preview/README.md).

## Apple M4 performance

Nacre `0.1.0-beta.1+mc26.4` averaged **199.0 FPS** across three scenes at native **2560 × 1440** in fullscreen on a Mac mini (Apple M4, 10-core GPU, 16 GB unified memory, macOS 27.4).

The test instance included Sodium, Lithium, C2ME and other optimization mods. We used **Extreme** quality and [Cinematic style with 21 advanced effects](tools/preview/cinematic.json), a 16-chunk render distance, a 10-chunk simulation distance and a 58° field of view. Distant terrain, VSync, upscaling and frame generation were off.

| Singleplayer scene | Average FPS | 1% low FPS |
| --- | ---: | ---: |
| Sunset on the lake | 135.7 | 76.0 |
| Daylight river | 194.9 | 108.8 |
| Cherry grove | 266.3 | 119.5 |
| **Overall** | **199.0** | **82.6** |

RenderBench recorded 9,556 frames over four runs of [these three camera paths](tools/preview/views.json). Each scene had a 4-second warmup and about 4 seconds of measurement per run. The table covers these three paths on build `b57844e2711f` (SHA-256 prefix). Each preview shows independent measurements taken when it was recorded. The 1% low uses the mean frame time of the slowest 1% of frames. Rendered FPS can exceed the display’s 120 Hz refresh rate.

## Comparison with Iris Shaders

Using Iris + Mellow on macOS as an example. Other shader packs vary in features and performance.

| Feature | Iris + Mellow | Nacre Metal |
| --- | --- | --- |
| Rendering backend | Vulkan (via MoltenVK) | Native Metal 4 |
| Lighting & reflections | Shadow maps, screen-space reflections | Hardware ray tracing, entity reflections, block light shadows & multi-bounce GI |
| Distant terrain | Requires a separate LOD mod | Nine LOD levels, singleplayer region import and seed-based terrain estimates |
| Image reconstruction | Shader-provided AA & scaling options | MetalFX Spatial & Temporal upscaling, RT denoising & frame generation |
| Graphics configuration | Select and configure shader packs in Iris | Live preview, preset import/export, path tracing & photo accumulation |

## Requirements & Installation

- Apple Silicon Mac running macOS 26 or later with support for Metal 4, render-stage ray tracing, mesh shaders, and Tier 2 argument buffers (see [Technical Overview](native/README.md), Chinese).
- Minecraft: Java Edition `26.4` and ARM64 Java 25 or later.
- Fabric Loader `0.20.1` and Sodium `0.9.4+mc26.4`.

Place the Nacre JAR in your instance's `mods` directory.

- **Development builds** — Sign in to GitHub, open the latest successful [CI run](https://github.com/wsyzxjn/nacre/actions/workflows/ci.yml) on `main`, then download and extract `nacre-jar`. Artifacts expire after 14 days. You can also [build from source](#building).
- **Tagged releases** — When available, download the JAR and matching `.sha256` file from [GitHub Releases](https://github.com/wsyzxjn/nacre/releases). Run `shasum -a 256 -c <filename>.jar.sha256` in the download directory to verify the JAR.

Do not enable Iris, Pure Metal, Voxy, Nvidium, Distant Horizons, or other rendering backends alongside Nacre. See [fabric.mod.json](native/game/fabric.mod.json) for the full conflict list.

## Usage

- Press `I` in-world to open the **Graphics & style** editor, or open **Video Settings → Nacre Metal**.
- Defaults to the **Balanced** quality tier and **Original** style. Switch to **Extreme** for the full lighting, water, and weather suite; for still screenshots, pick **Path traced** and enable **Photo accumulation** under **Extra**.
- **Distant Terrain (Experimental)** is off by default. Once enabled, the radius defaults to 256 chunks and can range from 32 to 2048. In supported singleplayer worlds, **GPU Seed Generation** estimates unexplored terrain. Structures and player edits appear once the actual chunks load or are imported.
- The **Resolution** and **Performance and display** groups provide render scale, MetalFX Spatial/Temporal upscaling, **MetalFX frame generation**, and **HDR highlights**. Frame generation is off by default and adds roughly one frame of latency; it works best in fullscreen or GPU-bound scenes.
- Enabling **PBR materials** reads LabPBR 1.3 normal and specular maps from resource packs. Configuration files and presets are stored in `<instance>/config/nacre/`.

For more details, see the [Visuals Guide](docs/visuals.md), [Technical Overview](native/README.md), and [Known Limitations](native/README.md#已知限制) (currently in Chinese).

## Building

On an Apple Silicon Mac with JDK 25 and Xcode (including the macOS 26 SDK), run the following from the repository root:

```sh
./gradlew build
```

This builds the native library, packages the shaders and runs the test suite. CI skips GPU tests when no compatible device is available. Run the full suite on a Metal 4-capable Mac to verify shader compilation and GPU readback. The packaged mod is written to `build/libs/nacre-<version>.jar`. Gradle fetches Sodium from Modrinth Maven by default; for offline or local dependencies, see [Build Notes](native/README.md#构建) (Chinese).

## Acknowledgements & License

This project includes software developed by imCinq ([Pure Metal](https://github.com/imCinq/pure-metal)). Portions of the water and atmospheric lighting algorithms are adapted from [Mellow](https://codeberg.org/TheCMK/mellow-shader) by TheCMK (MIT). Water, cloud, and blue-noise textures are procedurally generated by [tools/generate_noise.py](tools/generate_noise.py).

Licensed under [Apache-2.0](LICENSE). See [NOTICE](NOTICE) and [shader notices](src/main/resources/META-INF/licenses/nacre/NOTICE) for third-party attributions.
