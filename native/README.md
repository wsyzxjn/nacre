# Nacre Metal 技术说明

Nacre Metal 目标运行环境为 Apple Silicon、macOS 26 及以上、Minecraft 26.4、ARM64 Java 25 或更高版本、Fabric Loader 0.20.1 与 Sodium `0.9.4+mc26.4`。硬件与驱动需支持 Metal 4、渲染阶段光追、Mesh Shader、二级参数缓冲与驻留集合；启动时会检测设备能力并在不满足条件时报错。

## 渲染架构

- **Metal 4 后端**　`dev.nacre.metal.NacreBackend` 实现 RenderPearl 的设备接口。原版渲染与 Nacre 世界渲染共用编译器、命令缓冲、驻留集合和 GPU 完成时间线。显示队列可独立呈现 MetalFX 生成的中间帧。
- **近景地形与光追**　`MetalWorld.upload` 直接消费 Sodium `getVertexSegments()` 生成每区段批次记录。区段或可见性条件变化时，CPU 按 Sodium 位图筛选主视图列表，并按距区段中心从近到远提交实心与镂空层。逐列保留地形和透明层引用，只重建有变化的列。Object Shader 剔除视锥外和背向的批次，Mesh Shader 输出三角形。64 格以内的地形在网格阶段按顶点算好日照、阴影图坐标和空气透射，更远的面只传递顶点地址与打包后的状态，由片元按重心坐标读取。同一区段内颜色和光照相同的静水面合并成大矩形。日月阴影保留完整列表，透明层独立排序。光栅与光追共享地形网格来源，顶层/底层加速结构启用 `MTLAccelerationStructureUsagePreferFastIntersection`。所有缓冲上传在当前帧命令缓冲中编码，沿用帧槽时间线与资源屏障。
- **坐标原点**　世界坐标先减去随相机移动的整数锚点（`WorldAnchor`，每 12,288 格换一次）再转为单精度。加速结构使用区段局部坐标，由实例变换带入平移。
- **光照、阴影与水体**：渲染顺序依次为太阳/月光阴影图 → 实心与镂空近景 → 天空 → 内置远景合成 → 实体 → 光照追踪 → 透明区块与水体 → `MetalWorld.finishWorld` 后处理。水体通道的第一笔绘制把附加光照合成到另一组颜色与深度，折射直接读取合成前的画面。最终合成是界面通道的第一笔绘制，手持物、覆盖层和界面随后画在同一通道里。附加光照按画质档位缩放分辨率，支持蓝噪声旋转 PCSS 软阴影、原版贴图自动微法线与 LabPBR 1.3 材质、硬件光追水面（尖峰波谱、岸边泡沫、阴影色散焦散）、按粗糙度模糊的光泽反射、实体倒影与投影、24³ 方向八面体探针（带切比雪夫可见性）、片元 À-Trous 时空降噪、只派发受光块的方块光阴影、物理大气查找表、蓝噪声抖动体积雾、半分辨率真自阴影时域体积云、四分之一分辨率的四级泛光、查表实现的 AgX 色调映射、混合路径追踪与静帧累积。
- **方块光体积**　`LightVolume` 与 [field.hpp](field.hpp) 维护相机周围 160 × 96 × 160 格的方块、光色和光源。体积按区段跟随相机并环绕存放，相机离中心超过 9 格才移动，只读取和上传新进入或有变化的区段。`spreadLight` 让光色与每格最亮的三盏灯在空气中逐格传播，半砖和楼梯的完整面照原版挡光，灯影据此选择光源。相连的发光方块视为一整片光源，`partOfLight` 从最近的一格出发，沿朝向受光点的一面取样。方块改动由近到远每帧最多处理 64 个区段，通常当帧算完。刚进入范围的区段都在可见范围以外，分十几帧完成。探针和移动光源只用中间的 48³ 格。范围以外的灯光由 `commonLamp` 给出颜色，近景、64 格外的近景和远景共用。
- **画质与风格**：通过 Sodium 的 **Nacre Metal** 设置页或快捷键 `I` 进入[画质编辑器](../docs/visuals.md)。画质参数与高级特性掩码按需通过函数常量特化管线，风格微调不触发管线重编译。一次切换需要的管线并行编译，全部完成后一起生效。
- **单包交付**：最终打包为包含 `natives/libnacre.dylib` 的单个 Fabric JAR（原生库按内容哈希解压至实例 `.nacre/`），冲突模组见 [fabric.mod.json](game/fabric.mod.json) 的 `breaks` 字段。

### 跨帧复用

- **按时间更新**　`Cadence`（[post.hpp](post.hpp)）让变化缓慢的图像最多每 1/60 秒重画一次，其间随视角旋转或按深度重投影。范围包括光照追踪与降噪、接触阴影、泛光。体积云为 1/40 秒，体积雾最多 40 毫秒，远景按画质为 1/20 到 1/30 秒，只转头时 0.1 秒。日月阴影图与实体加速结构分别为 0.1 秒和 1/60 秒，后者只在相机不动时沿用。画面四角偏移超过图像的 7%、相机移动超出各自的容许距离，或光源、天气、方块发生变化时，立即重画。80 格以外的地形变化只更新阴影图，不影响光照历史。方块光阴影只在变化处周围 16 格内重新开始累积。帧间隔达到 1/60 秒后，光照、接触阴影、泛光和水面基本恢复为逐帧更新，复用带来的收益随之减少。
- **行走时**　实体阴影和光泽反射每帧单独追踪，其余光照仍按上述周期。加载法线或高光贴图后，光泽反射在转头时也逐帧追踪，并保留原档位的采样密度。
- **水面分批着色**　水面按世界方向划分为约 32 像素的单元，最多分八帧轮流着色，其余单元重复上一帧同一位置的颜色。相机移动时，近处的水平水面改为在水面上划分方格，边长按距离取 2 的幂，走动和视野变化时同一处水面基本留在同一格里，很少漏掉轮次。移动时，水平水面的记录剥离水底、只保留倒影和高光，另用一张 16 位附件记录波浪坡度、水底附加光照强度与水底占比；重复单元直接按当前帧的不透明画面与深度重算折射并叠回水底，不再保留上一帧的不透明画面。计算都从投影中心出发，视角摇晃时它偏离眼睛最多约 0.1 格，贴近水面时不能忽略。相机周围的实体另画一张 1024² 的日照方向深度图，阴影内外直接查表，只有轮廓边缘和较远处回退光追；水面上实体投影内部可由重复单元直接叠加，仅轮廓边缘与水底阴影变化处逐帧着色。倒影的滞后一般不超过约 18 毫秒；贴水斜视倒影偏移较快时缩短轮次，瀑布等其他水面的滞后超过约 2.5 像素时重新着色。MetalFX 时域放大带抖动，此时逐帧着色。
- **远景与云留边**　两者的图像比屏幕略大，转头时按角速度提前朝向，减少提前重画。
- **静止画面**　主世界中，相机固定且未浸水时，短时保存天空与 64 格风动范围外的地形。附近没有雨滴动画时，还保存近处的静态批次。需要材质附件的画质只在 24 格内有活动区段时保存近处。靠近相机的风动批次、实体与水面仍逐帧绘制。相机、网格、配置或可见性变化会使缓存失效。静帧累积、MetalFX 光追降噪及局部光源范围超过 64 格时跳过这项缓存。
- **代价**　静止画面的两张缓存纹理在 2560 × 1440 下共约 28 MiB，近处的法线、材质与局部照明按配置再增加最多约 46 MiB。水面记录与 16 位水底参数、实体轮廓深度图、远景留边和四套轮换的大气图像等使同场景分配量再增加约 85 MiB。快速转向或光照突变时，局部细节可能短暂滞后。
- 内置 SVGF 降噪在最高档按每轴二分之一到三分之一的分辨率追踪附加光照，沿轮廓按全分辨率深度和法线重建。世界渲染高度在 960–1440 像素之间时保留约 480 行光照样本。静帧累积仍按世界渲染分辨率采样。

## 后端结构

Java 实现在 [dev.nacre.metal](../src/main/java/dev/nacre/metal/)，原生入口为 [backend.mm](metal/backend.mm)。构建时由 `javac` 生成 JNI 头文件。RenderPearl 提供的 SPIR-V 经 LWJGL 调用 SPIRV-Cross 转成 MSL。世界着色器和 [宿主着色器](metal/host.metal) 直接使用 Metal 4 编译器。[features.h](features.h) 由原生代码与世界着色器共用，定义画质特性位与光照体积标志，顺序须与 `VisualProfile.Feature` 一致。

| 组件 | 职责 |
| --- | --- |
| `Driver`、`Bridge`、`device.hpp`、`driver.hpp` | 设备、原生资源和编译器 |
| `Commands`、`Scratch`、`timeline.hpp`、`transfer.hpp` | 帧槽、依赖和时间戳，使用 RenderPearl 的临时内存分配器。相邻两帧的几何与片元工作可以重叠 |
| `Pipeline`、`Shader`、`Bindings`、`Pass` | 管线编译、绑定槽分配和增量提交，中断后重建子通道状态 |
| `pipelines.hpp`、`passes.hpp`、`world.h` | 原版和世界绘制、附件合并、局部清除。`Image` 把整张清除推迟到首次读写 |
| `WorldFrame`、`CameraHistory`、`effects.hpp`、`frames.hpp` | 渲染比例、场景运动矢量、手持物修正、MetalFX 超分与插帧 |
| `Display`、`Pacing`、`display.hpp` | SDL 窗口、独立呈现队列、帧节奏与 HDR |

配置文件位于实例的 `config/nacre/` 目录。显示设置使用 `display.properties`，首次修改时写入。画质预设和远景设置分别使用 `visuals.json` 和 `distant.json`。

## 内置远景地形

内置远景由 `src/main/java/dev/nacre/distant/` 与 `native/game/`、`native/distant.metal` 共同实现：

- **五级 LOD 砖块与缓存**：按 32³ 单元组织 LOD 0–4 砖块；单人缓存写入 `<world>/nacre-lod/<dimension>/`（格式版本 4，含 `.nlod`、`palette.dat`、`imported.dat`），多人缓存在实例 `nacre-lod/servers/<host>/<dimension>/`。单人模式下 `DistantRegionScanner` 通过只读前后双检快照后台导入已有 `.mca` 区域。
- **会话与调度**　`DistantWorld` 负责渲染线程上的绘制与上传，`DistantSession` 管理砖块、磁盘缓存和网格队列，`DistantImporter` 导入单人存档。首次构建的网格分给后台线程池，反复更新的网格合并后单线程构建。
- **样式表与图集**：`DistantAppearance` 与 `DistantStyleTable` 从方块碰撞箱、游戏纹理与群系探针自动烘焙独立的 5 级线性空间 Mipmap 远景图集，在样式变化时经 Metal 4 compute blit 上传至 `MTLStorageModePrivate` 纹理。
- **绘制与缓存复用**　按屏幕空间焦距与细节档位划分 LOD。粗级网格保留砖块边界的实心方块面，避免相邻网格细分时露出空隙。近景遮罩按区段高度分层，结合已上传的网格与当帧可见性进行裁剪。交界处保留 3 格重叠带，由深度测试决定遮挡。砖块边界的方块或光照变化时，同步更新受影响的相邻网格。半宽高模式仅在投影、覆盖范围和缓存时效均满足要求时复用远景。配置保存在 `config/nacre/distant.json`。

## 构建

在项目根目录执行，需安装含 macOS 26 / Metal 4 SDK 的 Xcode 与 JDK 25。默认自动从 Modrinth Maven 拉取 Sodium 依赖；离线构建可将 `sodium-fabric-0.9.4+mc26.4.jar` 放入 `libs/`，或通过 `-PtargetMods=<mods目录>` / `NACRE_MODS_DIR` / `local.properties`（`targetMods=...`）指定本地路径：

```sh
./gradlew build
make -f native/Makefile game
```

- `./gradlew build`：编译、运行单元测试（含宿主和世界着色器编译校验及实机 GPU 读回测试）并输出完整主包至 `build/libs/`（原生中间文件在 `build/metal/`）。
- `make -f native/Makefile game`：构建主包并复制到 `OUT`（默认 `build/native`）。

## JVM 调试参数

| JVM 参数 | 说明 |
| --- | --- |
| `-Dnacre.metal.post=false` | 关闭世界后处理合成（云、TAA、AO、光柱、锐化与泛光），默认开启 |
| `-Dnacre.prewarmMovingBlocks=false` | 关闭移动方块特征的首次预热，默认开启 |
| `-Dnacre.distant.enabled=true` | 覆盖配置开关内置远景地形（实验性），默认关闭并按 `config/nacre/distant.json` 读取 |
| `-Dnacre.distant.half=false` | 切换为全分辨率直绘远景，默认开启半宽高重投影缓存 |
| `-Dnacre.distant.range=128` | 覆盖远景视距（32–256 区块，步长 8）；另支持 `detail` 与 `autoImport` |
| `-Dnacre.frameInterpolation=true` | 强制开启 MetalFX 插帧。显式设置此参数后，游戏内开关只读。 |
| `-Dnacre.hdrHighlights=true` | 在支持 HDR 的显示器上启用高光。节能模式下暂停。 |
| `-Dnacre.profile=true` | 输出渲染帧、呈现帧和插帧统计 |
| `-Dnacre.debug=true` | 额外输出绘制调用、缓冲池和纹理统计 |
| `-Dnacre.capture=<帧号>` | 将指定帧保存为实例目录下的 `nacre-capture.png` |

启用插帧后，可以用 `-Dnacre.captureInterp=true` 开启插帧抓图。将系统属性 `nacre.captureInterpNow` 设为 `1` 后，下一组可用的前帧、中间帧、当前帧与世界画面会保存为 `nacre-interp-*.png`。用 `-Dnacre.captureInterpDir=<目录>` 指定输出目录，默认输出到实例目录。

运行时可在日志与标准错误输出中查看 `Using graphics backend Metal`、`NACRE_METAL_OPEN`、`NACRE_DISTANT_OPEN` 与 `NACRE_VISUALS` 等状态诊断行。

## 已知限制

- 地形光追常驻范围为 128 格，水面反射射线最长 96 格，屏外生物补充范围为 48 格；第一人称身体不进入倒影，草、蕨和花跳过静态光照遮挡。
- 水下光学、叠层玻璃、屏幕边缘与超出追踪范围的反射仍为近似；世界时域抗锯齿基于相机运动，骨骼、粒子与水波尚无独立运动矢量。
- MetalFX 插帧会增加约 1 渲染帧延迟，打开界面时自动停用并清空历史；窗口模式下受系统合成制约，建议在独占全屏或高负载场景按需开启。
- 半宽高远景依赖单层深度重投影，在快速移动或刚露出的边缘可能出现短暂误差；共享顶点堆、底层加速结构堆与远景网格堆按 128 MiB / 256 MiB / 64 MiB 起步并在高密度场景下按需追加扩容块，空闲后延迟回收。
- 当前主要在单人环境下验证，多人联机、第三方资源包与更多 Apple Silicon 型号的兼容性仍在持续完善中。
