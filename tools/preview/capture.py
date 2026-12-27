"""Build the current shader and launch isolated 26.4 clients, without invoking launch_mc.main."""

import hashlib
import json
import os
import re
import shutil
import subprocess as sp
import sys
import time
import zipfile
from pathlib import Path

from plans import HERE, PACKS, PROJECT, read, write

sys.path.insert(0, str(PROJECT.parent / "agent-bench"))
import launch_mc as mc

STUDIO = Path(mc.MC_ROOT).parents[1] / "Video/Nacre"
JAVA = Path("/opt/homebrew/opt/openjdk@25")
INSTANCE = Path(mc.INSTANCE_DIR)


def sha(file):
    with file.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def config_hashes():
    files = [INSTANCE / "options.txt", *(INSTANCE / "config").rglob("*")]
    return {str(f.relative_to(INSTANCE)): sha(f) for f in files if f.is_file()}


def sources(inputs):
    """Pin the kit, independent of both the playing instance and the build tree."""
    files = sorted(
        f
        for f in inputs.rglob("*")
        if f.is_file()
        and f.name != ".DS_Store"
        and f.suffix != ".pyc"
        and (f.parent != inputs / "audio" or f.suffix == ".wav")
    )
    groups = {}
    for f in files:
        name = f.relative_to(inputs)
        key = "/".join(name.parts[:2]) if name.parts[0] == "base" else name.parts[0]
        groups.setdefault(key, hashlib.sha256()).update(f"{name} {sha(f)}\n".encode())
    return {k: v.hexdigest() for k, v in groups.items()}


def preflight(inputs):
    for app in ["ffmpeg", "ffprobe", "clang", "osascript", mc.JAVA_BIN, JAVA / "bin/javac"]:
        if shutil.which(app) is None:
            raise SystemExit(f"Missing {app}")
    if not (inputs / "base/saves/study/level.dat").is_file():
        raise SystemExit(f"Missing preview kit at {inputs}. See tools/preview/README.md.")
    expected = read(HERE / "inputs.json")
    actual = sources(inputs)
    changed = [name for name in expected.keys() | actual.keys() if expected.get(name) != actual.get(name)]
    if changed:
        raise SystemExit("Inputs differ from the pinned take: " + ", ".join(sorted(changed)[:8]))
    for slug in PACKS.values():
        pin = read(inputs / "reference" / (slug + ".json"))
        file = inputs / "reference" / pin["filename"]
        if hashlib.sha512(file.read_bytes()).hexdigest() != pin["sha512"]:
            raise ValueError(f"Wrong shader archive: {file.name}")
    return actual


def build(work, inputs):
    sp.run(
        [PROJECT / "gradlew", "--offline", f"-Dorg.gradle.java.home={JAVA}", "jar"], cwd=PROJECT, check=True
    )
    mod = read(PROJECT / "native/game/fabric.mod.json")
    jar = PROJECT / "build/libs" / f"{mod['id']}-{mod['version']}.jar"
    # Take one immutable copy. An unrelated rebuild during filming must not split a take.
    local = Path(shutil.copy2(jar, work))
    with zipfile.ZipFile(local) as z:
        if z.read("assets/nacre/terrain.metal") != (PROJECT / "build/shaders/terrain.metal").read_bytes():
            raise ValueError("Nacre jar does not contain the current Metal shader")
    cp = mc.build_classpath()
    (bench,) = (inputs / "base/mods").glob("renderbench-*.jar")
    src = HERE / "probe"
    classes = work / "classes"
    classes.mkdir()
    tmp = f"-J-Djava.io.tmpdir={work}"
    sp.run(
        [
            JAVA / "bin/javac",
            tmp,
            "--release",
            "25",
            "-proc:none",
            "-cp",
            cp[0] + ":" + str(bench),
            "-d",
            classes,
            "Rig.java",
            "Track.java",
        ],
        cwd=src,
        check=True,
    )
    sp.run(
        [
            JAVA / "bin/jar",
            tmp,
            "cf",
            work / "rig.jar",
            "-C",
            classes,
            ".",
            "fabric.mod.json",
            "preview.mixins.json",
        ],
        cwd=src,
        check=True,
    )
    sp.run(
        [
            "clang",
            "-O2",
            "-fobjc-arc",
            "-framework",
            "Cocoa",
            "-framework",
            "CoreText",
            HERE / "titles.m",
            "-o",
            work / "titles",
        ],
        cwd=work,
        check=True,
    )
    return local, cp


def configure(client, out, plan, inputs, local):
    bench = plan["bench"]
    shutil.copytree(inputs / "base", client, ignore=shutil.ignore_patterns(".DS_Store", "__pycache__"))
    if bench:
        (client / "saves/study").rename(client / "saves/renderbench_standard")
    options = client / "options.txt"
    values = {
        "soundCategory_master": 0.0,
        "soundCategory_music": 0.0,
        "enableVsync": False,
        "fullscreen": bench,
        "overrideWidth": 0 if bench else plan["width"],
        "overrideHeight": 0 if bench else plan["height"],
        "bobView": False,
        "fovEffectScale": 0.0,
        "fov": round((plan["fov"] - 70) / 40, 5),
        "renderDistance": plan["near"],
        "pauseOnLostFocus": False,
    }
    lines = [s for s in options.read_text().splitlines() if s.partition(":")[0] not in values]
    options.write_text("\n".join(lines + [f"{k}:{str(v).lower()}" for k, v in values.items()]) + "\n")
    config = client / "config"
    if plan["backend"] == "nacre":
        jar = local
        cfg = config / "nacre"
        cfg.mkdir()
        (cfg / "display.properties").write_text(
            "renderScale=100\nrenderScaleAuto=false\nframeInterpolation=false\n"
        )
        write(
            cfg / "distant.json",
            {
                "enabled": bool(plan["lod"]),
                "renderDistance": plan["lod"] or 128,
                "detail": "BALANCED",
                "halfResolution": False,
                "autoImport": True,
                "seedGen": True,
                "curvature": "OFF",
            },
        )
        write(cfg / "visuals.json", plan["visuals"])
        shutil.copytree(cfg, out / "settings")
    else:
        reference = inputs / "reference"
        (jar,) = reference.glob("iris-fabric-*.jar")
        pin = read(reference / (plan["pack"] + ".json"))
        pack = pin["filename"]
        folder = client / "shaderpacks"
        folder.mkdir()
        shutil.copy2(reference / pack, folder / pack)
        write(out / "shader.json", pin)
        cfg = config / "iris.properties"
        cfg.write_text(
            re.sub("shaderPack=.*", "shaderPack=" + pack, cfg.read_text()).replace(
                "disableUpdateMessage=false", "disableUpdateMessage=true"
            )
        )
        shutil.copy2(cfg, out / "iris.properties")
    mods = client / "mods"
    shutil.copy2(jar, mods / jar.name)
    if bench:
        suite = config / "renderbench/suites"
        suite.mkdir(parents=True)
        shutil.copy2(out / "suite.json", suite / "views.json")
        args = [
            "-Drenderbench.duration=4",
            "-Drenderbench.warmup=4",
            "-Drenderbench.autoquit=true",
            "-Drenderbench.screenshots=false",
            "-Drenderbench.autorun=views",
            "-Drenderbench.label=" + out.name,
            "-Drenderbench.output=" + str(out / "timing"),
        ]
        if plan["backend"] == "nacre":
            args.append("-Dnacre.debug=true")
    else:
        shutil.copy2(HERE / "film.py", client / "minescript")
        with (client / "minescript/config.txt").open("a") as f:
            f.write("\nautorun[*]=film\n")
        shutil.copy2(local.parent / "rig.jar", mods)
        args = ["-Dpreview.dir=" + str(out), "-Dpreview.hidden=true"]
    return args, {
        "jar": jar.name,
        "sha": sha(jar),
        "bench": bench,
        "mods": sorted(f.name for f in mods.glob("*.jar")),
    }


def command(client, classpath, extra, bench):
    cp, index, main = classpath
    tmp = client / "tmp"
    tmp.mkdir()
    natives = mc.NATIVES_DIR
    return [
        mc.JAVA_BIN,
        "-XstartOnFirstThread",
        "-XX:MaxRAMPercentage=25",
        "-XX:+UseCompactObjectHeaders",
        "-XX:+UseZGC",
        "-XX:StackShadowPages=32",
        "--enable-native-access=ALL-UNNAMED",
        "--add-exports",
        "java.base/jdk.internal.misc=ALL-UNNAMED",
        f"-Djava.io.tmpdir={tmp}",
        f"-Djava.library.path={natives}/java",
        f"-Djna.tmpdir={natives}/jna",
        f"-Dorg.lwjgl.system.SharedLibraryExtractPath={natives}/lwjgl",
        f"-Dio.netty.native.workdir={natives}/netty",
        "-Dminecraft.launcher.brand=xmcl",
        "-Dminecraft.launcher.version=agent-bench",
        "-DFabricMcEmu= net.minecraft.client.main.Main ",
        *extra,
        "-cp",
        cp,
        main,
        "--username",
        "NacreCamera",
        "--version",
        mc.VERSION_ID,
        "--gameDir",
        client,
        "--assetsDir",
        mc.MC_ROOT + "/assets",
        "--assetIndex",
        index,
        "--uuid",
        "0" * 32,
        "--accessToken",
        "0",
        "--userType",
        "legacy",
        "--versionType",
        "release",
        *([] if bench else ["--quickPlaySingleplayer", "study"]),
    ]


def desktop(js):
    return sp.check_output(
        ["osascript", "-l", "JavaScript", "-e", "ObjC.import('AppKit'); " + js], text=True, timeout=10
    ).strip()


def stop(process):
    if process and process.poll() is None:
        process.terminate()
        try:
            process.wait(timeout=12)
        except sp.TimeoutExpired:
            process.kill()
            process.wait()


def swap():
    text = sp.check_output(["sysctl", "-n", "vm.swapusage"], text=True)
    return float(re.search(r"used = ([\d.]+)M", text)[1]) / 1024


def run_client(out, args, bench):
    env = os.environ.copy()
    env.pop("MTL_DEBUG_LAYER", None)
    start = time.monotonic()
    budget = 270 if bench else 760
    baseline = swap()
    front = desktop("$.NSWorkspace.sharedWorkspace.frontmostApplication.processIdentifier")
    watch = None
    focus_attempts = 0
    focused = False
    samples = out / "windows.jsonl"
    with (out / "game.log").open("w") as log, (out / "watch.err").open("w") as err:
        p = sp.Popen(args, cwd=out / "client", env=env, stdout=log, stderr=sp.STDOUT, start_new_session=True)
        try:
            if bench:
                watch = sp.Popen(
                    ["osascript", "-l", "JavaScript", HERE / "window.js", str(p.pid), samples],
                    stdout=sp.DEVNULL,
                    stderr=err,
                )
            while p.poll() is None:
                try:
                    p.wait(timeout=2)
                    break
                except sp.TimeoutExpired:
                    pass
                if time.monotonic() - start > budget:
                    raise TimeoutError(f"{out.name} exceeded {budget} seconds")
                # A fullscreen SDL surface can be visible without owning macOS focus.
                # Bring it forward during startup only. Never reclaim it if the user switches away.
                if bench and not focused and samples.exists():
                    rows = [json.loads(s) for s in samples.read_text().splitlines() if s.endswith("}")]
                    focused = any(row["front"] and row["fullscreen"] for row in rows)
                    if rows and rows[-1]["fullscreen"] and not focused and focus_attempts < 6:
                        focus_attempts += 1
                        activate = (
                            'tell application "System Events" to set frontmost of '
                            f"(first process whose unix id is {p.pid}) to true"
                        )
                        sp.run(
                            ["osascript", "-e", activate],
                            stdout=log,
                            stderr=log,
                            timeout=8,
                            check=True,
                        )
                rss = sp.run(
                    ["ps", "-o", "rss=", "-p", str(p.pid)], capture_output=True, text=True, check=False
                ).stdout.strip()
                if int(rss or 0) / 1048576 > 7.5 or swap() > baseline + 3:
                    raise MemoryError("Preview stopped due to client memory pressure")
        finally:
            stop(p)
            stop(watch)
            if bench and front.isdigit():
                # A terminated app is a truthy JXA proxy for Objective-C nil.
                desktop(
                    f"var app=$.NSRunningApplication.runningApplicationWithProcessIdentifier({front}); "
                    "if (ObjC.unwrap(app)) app.activateWithOptions(3);"
                )
    return p.returncode


def shoot(out, inputs, local, classpath):
    plan = read(out / "plan.json")
    client = out / "client"
    extra, info = configure(client, out, plan, inputs, local)
    args = command(client, classpath, extra, plan["bench"])
    before = config_hashes()
    start = time.monotonic()
    try:
        info["exit"] = run_client(out, args, plan["bench"])
    finally:
        after = config_hashes()
        info.update(
            seconds=round(time.monotonic() - start, 1), configSame=before == after, checkedFiles=len(before)
        )
        write(out / "checks.json", info)
        if not before or before != after:
            raise RuntimeError(f"Playing instance configuration changed during {out.name}")
    if info["exit"] or not (plan["bench"] or read(out / "progress.json")["done"]):
        raise RuntimeError(f"Incomplete {out.name}, see {out}/game.log")
    shutil.rmtree(client)
    print(f"  {info['seconds']}s · {len(before)} configuration files unchanged", flush=True)
