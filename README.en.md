<div align="center">

<img src="docs/assets/logo.png" alt="Nacre Metal" width="180">

# Nacre Metal

A native Metal 4 renderer mod for Minecraft: Java Edition on Apple Silicon Macs

[简体中文](README.md) | English

</div>

Nacre connects to RenderPearl through a native Metal 4 backend and uses Sodium for terrain meshing. Lighting, reflections, water, weather, and multi-level distant terrain are all built into the mod, with no separate shader pack or LOD mod required. The project is currently in beta and primarily tested in singleplayer; multiplayer, third-party resource packs, and broader Apple Silicon coverage are still being refined—see [Known Limitations](native/README.md#已知限制) (Chinese).

## Previews

| ![Daytime river valley and distant terrain](docs/assets/preview-day.webp) | ![Sunset water reflections and distant mountains](docs/assets/preview-sunset.webp) |
| :---: | :---: |
| **Extreme** · River valley, distant terrain & layered clouds | **Extreme** · Water reflections & atmospheric scattering |
| ![Pier lighting and block light shadows](docs/assets/preview-night-shadows.webp) | ![Nether lava and heat haze](docs/assets/preview-nether.webp) |
| **Path traced** · Pier lighting & block light shadows | **Extreme** · Nether lava & rising heat haze |

## Comparison with Iris Shaders

Using Iris + Mellow on macOS as an example. Other shader packs vary in features and performance.

| Feature | Iris + Mellow | Nacre Metal |
| --- | --- | --- |
| Rendering backend | Vulkan (via MoltenVK) | Native Metal 4 |
| Lighting & reflections | Shadow maps, screen-space reflections | Hardware ray tracing, entity reflections, block light shadows & multi-bounce GI |
| Distant terrain | Requires a separate LOD mod | Built-in 5-level LOD terrain with singleplayer region auto-import |
| Image reconstruction | Shader-provided AA & scaling options | MetalFX Spatial & Temporal upscaling, RT denoising & frame generation |
| Graphics configuration | Select and configure shader packs in Iris | Live preview, preset import/export, path tracing & photo accumulation |

## Requirements & Installation

- Apple Silicon Mac running macOS 26 or later with support for Metal 4, render-stage ray tracing, mesh shaders, and Tier 2 argument buffers (see [Technical Overview](native/README.md), Chinese).
- Minecraft: Java Edition `26.4` and ARM64 Java 25 or later.
- Fabric Loader `0.20.1` and Sodium `0.9.4+mc26.4`.

Download the release JAR (and optional `.sha256` checksum) from [GitHub Releases](https://github.com/wsyzxjn/nacre/releases) and place it in your instance's `mods` directory. To try the latest `main` development build, sign in to GitHub and download and extract `nacre-jar` from [GitHub Actions](https://github.com/wsyzxjn/nacre/actions/workflows/ci.yml), or [build from source](#building).

Do not enable Iris, Pure Metal, Voxy, Nvidium, Distant Horizons, or other rendering backends alongside Nacre. See [fabric.mod.json](native/game/fabric.mod.json) for the full conflict list.

## Usage

- Press `I` in-world to open the **Graphics & style** editor, or open **Video Settings → Nacre Metal**.
- Defaults to the **Balanced** quality tier and **Original** style. Switch to **Extreme** for the full lighting, water, and weather suite; for still screenshots, pick **Path traced** and enable **Photo accumulation** under **Extra**.
- **Distant Terrain (Experimental)** is disabled by default; when enabled, it defaults to 128 chunks, and you can adjust **Distant Detail**, **Half-Resolution Cache**, and **Auto-Import Singleplayer Regions** in Video Settings.
- The **Resolution** and **Performance and display** groups provide render scale, MetalFX Spatial/Temporal upscaling, **MetalFX frame generation**, and **HDR highlights**. Frame generation is off by default and adds roughly one frame of latency; it works best in fullscreen or GPU-bound scenes.
- Enabling **PBR materials** reads LabPBR 1.3 normal and specular maps from resource packs. Configuration files and presets are stored in `<instance>/config/nacre/`.

For more details, see the [Visuals Guide](docs/visuals.md), [Technical Overview](native/README.md), and [Known Limitations](native/README.md#已知限制) (currently in Chinese).

## Building

On an Apple Silicon Mac with JDK 25 and Xcode (including the macOS 26 SDK), run the following from the repository root:

```sh
./gradlew build
```

This compiles the native library and shaders and runs the unit test suite (including shader compilation checks and live GPU readback tests, so a Metal 4-capable Mac is required). The packaged mod is written to `build/libs/nacre-<version>.jar`. Gradle fetches Sodium from Modrinth Maven by default; for offline or local dependencies, see [Build Notes](native/README.md#构建) (Chinese).

## Acknowledgements & License

This project includes software developed by imCinq ([Pure Metal](https://github.com/imCinq/pure-metal)). Portions of the water and atmospheric lighting algorithms are adapted from [Mellow](https://codeberg.org/TheCMK/mellow-shader) by TheCMK (MIT). Water, cloud, and blue-noise textures are procedurally generated by [tools/generate_noise.py](tools/generate_noise.py).

Licensed under [Apache-2.0](LICENSE). See [NOTICE](NOTICE) and [shader notices](src/main/resources/META-INF/licenses/nacre/NOTICE) for third-party attributions.
