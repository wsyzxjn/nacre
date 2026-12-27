"""Keep full-width, lossless RGB references, observed poses and the unmodified timing reports."""

import csv
import io
import math
import re
import subprocess as sp
import zipfile

import numpy as np
from plans import BEND, FPS, GROVE_OUT, HERE, SHADERS, SIZE, VIEWS, WIPE_HALF_PERIOD, WIPE_TRAVEL, read, write


def rgb_png(path, index):
    length = SIZE[0] * SIZE[1] * 4
    with path.open("rb") as f:
        f.seek(index * length)
        raw = f.read(length)
    assert len(raw) == length
    encoded = sp.check_output(
        [
            "ffmpeg",
            "-v",
            "error",
            "-f",
            "rawvideo",
            "-pix_fmt",
            "rgba",
            "-video_size",
            "2560x1440",
            "-i",
            "-",
            "-vf",
            "vflip,format=rgb24",
            "-frames:v",
            "1",
            "-threads",
            "4",
            "-c:v",
            "png",
            "-compression_level",
            "5",
            "-f",
            "image2pipe",
            "-",
        ],
        input=raw,
    )
    decoded = sp.check_output(
        [
            "ffmpeg",
            "-v",
            "error",
            "-i",
            "-",
            "-vf",
            "vflip",
            "-frames:v",
            "1",
            "-pix_fmt",
            "rgba",
            "-f",
            "rawvideo",
            "-",
        ],
        input=encoded,
    )
    assert all(raw[ch::4] == decoded[ch::4] for ch in range(3))
    return encoded


def panel_samples(work, clip, regions, *, crops=None, zoom=1, bottom=855, sources=None):
    """Check encoded panels against their own source frames and both adjacent frames."""
    hits = []
    if crops is None:
        crops = {s["id"]: (0, 0) for s in VIEWS["scenes"]}
    for k, (name, (left, top)) in enumerate(crops.items()):
        suffix, start = (sources or {}).get(name, ("", 0))
        for frame in [76, 103, 133, 157]:
            time = 4 * k + frame / FPS
            out = sp.check_output(
                [
                    "ffmpeg",
                    "-v",
                    "error",
                    "-threads",
                    "4",
                    "-ss",
                    f"{time:.8f}",
                    "-i",
                    work / "edit" / f"{clip}.mp4",
                    "-vf",
                    "scale=in_color_matrix=bt709,format=rgb24",
                    "-f",
                    "rawvideo",
                    "-frames:v",
                    "1",
                    "-",
                ]
            )
            rgb = np.frombuffer(out, "u1").reshape((1440, 2560, 3))
            bands = regions(time) if callable(regions) else regions
            for shader, x, source_x, width in bands:
                take = work / "takes" / (shader + suffix)
                raw = np.memmap(
                    take / (name + ".rgba"),
                    dtype="u1",
                    mode="r",
                    shape=(int((take / (name + ".done")).read_text()), 1440, 2560, 4),
                )
                # Exclude the typography and separators.
                sample = rgb[64:bottom:3, x : x + width : 3, :].astype("f")
                rows = top + np.arange(64, bottom, 3) // zoom
                cols = left + (source_x + np.arange(0, width, 3)) // zoom
                error = []
                for i in (frame - 1, frame, frame + 1):
                    original = raw[start + i, ::-1][rows[:, None], cols, :3]
                    error.append(float(np.abs(sample - original).mean()))
                hits.append(
                    {
                        "clip": clip,
                        "shader": shader + suffix,
                        "scene": name,
                        "frame": start + frame,
                        "region": [x, 64, x + width, bottom],
                        "meanAbsRGB": error[1],
                        "previous": error[0],
                        "following": error[2],
                        "matched": error[1] == min(error),
                    }
                )
    return hits


def wipe_regions(time):
    # Checking just the outer strips can compare almost static sky. Use all
    # visible scenery on each side, leaving a margin for the antialiased seam.
    split = round(SIZE[0] * (0.5 + WIPE_TRAVEL * math.sin(math.pi * time / WIPE_HALF_PERIOD)))
    return [("before", 8, 8, split - 16), ("nacre", split + 8, split + 8, SIZE[0] - split - 16)]


def panels(work):
    hits = panel_samples(work, "comparison", [(key, 854 * i + 8, 862, 836) for i, key in enumerate(SHADERS)])
    if (work / "takes/before").is_dir():
        hits += panel_samples(work, "revision", wipe_regions, bottom=SIZE[1] - 168)
    write(work / "edit/alignment.json", hits)
    assert all(row["matched"] for row in hits), "Check comparison synchronization"
    print(len(hits), "panel samples matched", flush=True)


def comparison(work, z, results):
    takes = work / "takes"
    z.write(HERE / "views.json", "views.json")
    for file in ("alignment.json", "results.json"):
        z.write(work / "edit" / file, file)
    env = read(work / results["nacre"]["runs"][0]["report"] / "report.json")["environment"]
    peer = read(work / results["photon"]["runs"][0]["report"] / "report.json")["environment"]
    times = "、".join(str(s["timeOfDay"]) for s in VIEWS["scenes"])
    note = f"""Nacre Metal   /   同场光影对比

00:22 至 00:34 依次飞过落日湖面、日间河谷、樱林。画面从左到右是 Complementary Unbound、Nacre Metal、Photon。
选片时在同一存档与日照下试拍了 Unbound、BSL、Photon、Solas、Bliss，按水面反射、云层、逆光与树影选取两组参照。
风格接近是选片判断。三者的采样、雾、光照算法及曝光各有差异。这里比较本机整套渲染方案，不能单独归因于 Metal 或光影算法。
Photon 作者未承诺 Apple GPU 支持，本次结果只适用于上述实测环境。

{env["gpuName"]}，macOS {env["osVersion"]}，Java {env["javaVersion"]}，Minecraft {env["minecraftVersion"]}。
Sodium {env["keyMods"]["sodium"]}，RenderBench {env["keyMods"]["renderbench"]}。
Nacre {env["rendererVersion"]} 使用 Metal 4。两组社区光影均使用 Iris {peer["rendererVersion"]} 与 {peer["gpuDriver"]}。
独占全屏 2560×1440，视距 16 区块，模拟距离 10，视场角 58°。原生分辨率，远景、垂直同步与插帧关闭，不限帧。
标准存档种子 -8831126519299173769，晴天。三个场景的日照分别固定为 {times} 刻。两轮顺序相反。
每段等待区块稳定后预热 4 秒，再沿 GLIDE 路径计时约 4 秒。独立计时客户端不装录制模组，不截图。
FPS = 两轮三场景总渲染帧数 ÷ 对应 frametimes.csv 所有帧时之和（秒）。显示器刷新率为 {env["monitorRefreshHz"]:g} Hz。
画面统一按 60 帧每秒回放。实测渲染吞吐量不代表显示器每秒实际显示的帧数。

录制使用与计时相同的 views.json，按影片时间驱动世界着色时钟和 Iris frameTimeCounter。三路机位、太阳角和着色时间逐帧核对。
三段各 240 个正式机位，前两段各多录 20 帧用于转场。云海、樱林交接和过场帧不参加性能测试。
并排时每栏取原图正中 852 像素，入场和退场时两侧滑开。没有给任一光影单独调色。
frames 含每组每段第 2 秒的全幅无损原图，逐通道核过 RGB。alignment.json 对照合成后各栏与源帧及其相邻帧。
各 bench 目录含原始报告、帧时与全屏窗口采样。展示镜头使用额外美术设置，不参加跑分。

"""
    if (takes / "before").is_dir():
        for scene in VIEWS["scenes"]:
            name = scene["id"]
            z.writestr(f"frames/{name}/before.png", rgb_png(takes / f"before/{name}.rgba", 2 * FPS),
                       compress_type=zipfile.ZIP_STORED)
        note += "Nacre-Before-After.mp4 左侧为传入的旧包，右侧为本轮构建。两侧的机位、日照和着色时钟相同。两个包的 SHA-256 见 build.json。旧包只用于画面对照。\n\n"
    summary = io.StringIO()
    writer = csv.writer(summary)
    writer.writerow(["shader", "run", "scene", "frames", "seconds", "rendered_fps", "one_percent_low_fps"])
    for shader, label in SHADERS.items():
        info = results[shader]
        source = takes / shader
        if shader == "nacre":
            look = "超极致 / 电影"
        else:
            pin = read(source / "shader.json")
            look = f"{pin['version']} High · 0 项自定义"
            z.write(source / "shader.json", f"camera/{shader}/shader.json")
        note += f"{label}   {look}    {info['fps']:.1f} FPS\n"
        for shot in VIEWS["scenes"]:
            name = shot["id"]
            z.writestr(
                f"frames/{name}/{shader}.png",
                rgb_png(source / (name + ".rgba"), 120),
                compress_type=zipfile.ZIP_STORED,
            )
        for run in info["runs"]:
            folder = work / run["report"]
            job = folder.parent.parent
            for row in run["metrics"]:
                writer.writerow(
                    [
                        label,
                        job.name,
                        row["scene"],
                        row["frames"],
                        round(row["seconds"], 7),
                        round(row["fps"], 3),
                        row["low"],
                    ]
                )
            writer.writerow(
                [label, job.name, "TOTAL", run["frames"], round(run["seconds"], 7), round(run["fps"], 3), ""]
            )
            for file in ["report.md", "report.json", "frametimes.csv"]:
                z.write(folder / file, job.name + "/" + file)
            z.write(job / "windows.jsonl", job.name + "/windows.jsonl")
            excerpt = [
                line
                for line in (job / "game.log").read_text(errors="replace").splitlines()
                if re.search(
                    r"RENDERBENCH_(?:START|SCENE)|NACRE_DISPLAY |NACRE_METAL_TARGET |Using shaderpack:|Profile:(?:high|HIGH)|Using graphics backend",
                    line,
                )
            ]
            z.writestr(job.name + "/render.txt", "\n".join(excerpt) + "\n")
        writer.writerow(
            [
                label,
                "both",
                "TOTAL",
                sum(r["frames"] for r in info["runs"]),
                round(sum(r["seconds"] for r in info["runs"]), 7),
                round(info["fps"], 3),
                "",
            ]
        )
    z.writestr("measurements.csv", summary.getvalue())
    for key in ["unbound", "photon"]:
        pin = read(takes / key / "shader.json")
        note += f"\nhttps://modrinth.com/shader/{pin['slug']}/version/{pin['id']}"
    return note


def archive(work, results):
    if results:
        panels(work)
    takes = work / "takes"
    dest = work / "output" / ("Nacre-RenderBench.zip" if results else "Nacre-Mine-Capture.zip")
    with zipfile.ZipFile(dest, "w", zipfile.ZIP_DEFLATED, compresslevel=6) as z:
        z.write(work / "build.json", "build.json")
        z.write(work / "edit/validation.json", "validation.json")
        z.write(work / "edit/continuity.json", "continuity.json")
        note = comparison(work, z, results) if results else ""
        for folder in sorted(takes.iterdir()):
            root = folder.name if folder.name.startswith("bench-") else "camera/" + folder.name
            for pattern in [
                "*.path",
                "*.lamp",
                "*.csv",
                "plan.json",
                "checks.json",
                "progress.json",
                "settings/*",
                "iris.properties",
            ]:
                for file in folder.glob(pattern):
                    z.write(file, root + "/" + str(file.relative_to(folder)))
        for seconds in [5.4, 6.8, 8.5, 9.55, 10.4, 13.7, 16.8, 19.95]:
            index = round(seconds * FPS)
            clip, frame = ("mine", index + GROVE_OUT) if index < BEND else ("rail", index - BEND)
            z.writestr(
                f"mine/{index:04d}.png",
                rgb_png(takes / f"mine/{clip}.rgba", frame),
                compress_type=zipfile.ZIP_STORED,
            )
        z.writestr(
            "README.txt",
            note
            + """

第一人称矿道与多色光
20 秒独立片段对应正片第 34–54 秒。拍摄器在隔离世界中用原版方块搭景，令玩家、矿车与车灯按同一套轨迹运动。
玩家手持灵魂灯和铁镐，灯柱上的普通灯笼为发光掉落实体。红石火把、哭泣的黑曜石与灵魂灯笼提供有色方块光。
两路移动光源由 Nacre 计算。actors.csv 记录实际机位、装备、升降、车厢和灯笼的位置，lights.csv 从渲染器读取光源的位置、光级和 RGB。
矿道冻结环境模拟，玩家和车灯逐帧移动，着色时间每秒推进 20 刻。当灯笼距离相机超过 48 格时，渲染器不会将它写入动态光列表。
主世界与下界在同一条弯道重合 84 帧，用连续机位过渡。熔岩湖、水面、雪山共用鸟居几何，门框相对机位固定。
mine/ 下的无损全幅原图按片段帧序号命名。camera/mine 下 mine 指主世界，rail 指下界。主世界带 36 帧前导，下界从片段第 660 帧开始。
path 首行是稳定帧数、采样步长（1 为 60 Hz，0.5 为 120 Hz）与起始着色刻。lamp 每行是灯笼 XYZ、举手高度及两轴摆动。
""",
        )
    with zipfile.ZipFile(dest) as z:
        assert z.testzip() is None
        assert len(z.namelist()) == len(set(z.namelist())), "Duplicate evidence archive path"
        assert len([name for name in z.namelist() if name.endswith("/frametimes.csv")]) == (
            6 if results else 0
        )
    print(dest.name, round(dest.stat().st_size / 1e6, 2), "MB", flush=True)
