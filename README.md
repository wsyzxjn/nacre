<div align="center">

<img src="docs/assets/logo.png" alt="Nacre Metal" width="180">

# Nacre Metal

适用于 Apple Silicon Mac 的 Minecraft Java 版渲染模组

简体中文 | [English](README.en.md)

</div>

Nacre 通过原生 Metal 4 后端对接 RenderPearl，使用 Sodium 构建地形网格。光照、反射、水体、天气和多级远景均由模组内置，无需单独安装光影包或远景模组。项目目前处于 Beta 阶段，主要在单人模式下验证，多人联机、第三方资源包及更多硬件型号的兼容性仍在完善中，详见[已知限制](native/README.md#已知限制)。

## 画面预览

| ![日间河谷与远景地形](docs/assets/preview-day.webp) | ![夕阳下的水面与远山](docs/assets/preview-sunset.webp) |
| :---: | :---: |
| **超极致** · 河谷远景与多层云 | **超极致** · 水面反射与大气散射 |
| ![栈桥灯光与方块投影](docs/assets/preview-night-shadows.webp) | ![下界岩浆与热雾](docs/assets/preview-nether.webp) |
| **路径追踪** · 栈桥灯光与方块投影 | **超极致** · 下界岩浆与热雾 |

## 与 Iris 光影方案对比

以下以 macOS 上的 Iris + Mellow 为例。其他光影包的功能和表现会有所不同。

| 功能 | Iris + Mellow | Nacre Metal |
| --- | --- | --- |
| 渲染后端 | Vulkan（经 MoltenVK 转译） | 直接使用 Metal 4 |
| 光照与反射 | 阴影贴图、屏幕空间反射 | 硬件光追、实体倒影、方块光阴影与多次反弹间接光 |
| 远景地形 | 需另装远景模组 | 内置五级远景，可从单人存档导入已探索地形 |
| 画面重建 | 由光影包提供抗锯齿与缩放选项 | MetalFX 空间与时间超分、光追降噪和插帧 |
| 画质设置 | 在 Iris 中选择和配置光影包 | 实时预览、预设导入导出、路径追踪与静帧累积 |

## 环境要求与安装

- Apple Silicon Mac，macOS 26 或更高版本。设备需支持 Metal 4、渲染阶段光线追踪、Mesh Shader 与二级参数缓冲，详见[技术说明](native/README.md)。
- Minecraft Java 版 26.4，ARM64 Java 25 或更高版本。
- Fabric Loader 0.20.1 和 Sodium `0.9.4+mc26.4`。

从 [GitHub Releases](https://github.com/wsyzxjn/nacre/releases) 下载对应版本的 JAR（附带 `.sha256` 校验文件），放入实例的 `mods` 目录即可。如需体验 `main` 分支最新开发构建，可登录 GitHub 后在 [GitHub Actions](https://github.com/wsyzxjn/nacre/actions/workflows/ci.yml) 下载并解压 `nacre-jar`；也可以[从源码构建](#构建)。

请勿同时启用 Iris、Pure Metal、Voxy、Nvidium、Distant Horizons 或其他渲染后端。具体冲突项见[模组元数据](native/game/fabric.mod.json)。

## 使用说明

- 在世界内按 `I` 打开 **画质与风格** 面板，或从 **视频设置 → Nacre Metal** 进入。
- 默认使用 **均衡** 档位和 **原初** 风格。选择 **超极致** 可启用更完整的光照、水体和天气效果；拍摄静态画面时，可选择 **路径追踪** 并在 **高级** 页中开启 **静帧累积**。
- **远景地形（实验性）** 默认关闭；开启后默认视距为 128 区块，可在视频设置中调整 **远景细节**、**半宽高重投影缓存** 和 **单人存档后台导入**。
- **分辨率** 与 **性能与显示** 分组提供渲染比例、MetalFX 空间/时间超分、**MetalFX 插帧** 和 **HDR 高光** 等选项。插帧默认关闭，开启后会增加约一帧延迟，建议在全屏或高负载场景按需开启。
- 开启 **物理材质** 后可读取资源包中的 LabPBR 1.3 法线与高光贴图。配置文件与预设保存在实例的 `config/nacre/` 目录。

更多选项见[画质设置指南](docs/visuals.md)、[技术说明](native/README.md)与[已知限制](native/README.md#已知限制)。

## 构建

在 Apple Silicon Mac 上安装 JDK 25 与包含 macOS 26 SDK 的 Xcode，在项目根目录执行以下命令。

```sh
./gradlew build
```

该命令会编译原生库与着色器，并执行包含实机 GPU 读回和着色器编译校验在内的单元测试（需要支持 Metal 4 的 Mac）。构建产物位于 `build/libs/nacre-<version>.jar`。Gradle 默认从 Modrinth Maven 获取 Sodium，离线或使用本地依赖时请参阅[构建说明](native/README.md#构建)。

## 致谢与许可

本项目包含来自 imCinq 的 [Pure Metal](https://github.com/imCinq/pure-metal) 的部分代码；部分水体与大气光照算法改编自 TheCMK 的 [Mellow](https://codeberg.org/TheCMK/mellow-shader)（MIT）。水面、云层和蓝噪声纹理由[项目脚本](tools/generate_noise.py)生成。

本项目采用 [Apache-2.0](LICENSE) 许可。第三方署名见 [NOTICE](NOTICE) 和[着色器声明](src/main/resources/META-INF/licenses/nacre/NOTICE)。
