"""Reject incomplete shots and mismatched benchmark sessions before rendering any titles."""

import csv
import json
import math
import re
from collections import defaultdict

import numpy as np
from plans import (
    BEND,
    BEND_OVERLAP,
    FPS,
    GROVE_OUT,
    ICE_IN,
    SHADERS,
    SIZE,
    STAGES,
    VIEWS,
    read,
    write,
)
from sets import NETHER, SUMMIT, WATER


def trace(folder, name):
    with (folder / f"{name}.csv").open() as f:
        return list(csv.DictReader(f))


def actors(folder, log, state, track, name):
    """Compare scripted positions with the player, cart, item and renderer at every frame."""

    def samples(label):
        marker = f"PREVIEW_{label} {name} "
        return [line.split(marker)[1].split() for line in log.splitlines() if marker in line]

    entities = samples("LIGHT")
    assert [int(r[0]) for r in entities] == list(range(len(track)))
    assert state["game"] == state["endTick"], "The railway simulation must stay frozen"
    assert len({r[1] for r in entities}) == len({r[5] for r in entities}) == 1
    assert all(
        r[12] == "true" and r[13] == "minecraft:iron_pickaxe" and r[15] == "minecraft:soul_lantern"
        for r in entities
    )
    commands = np.loadtxt(folder / f"{name}.lamp")
    positions = np.array([r[2:5] for r in entities], float)
    carts = np.array([r[6:9] for r in entities], float)
    eyes = np.array([r[9:12] for r in entities], float)
    np.testing.assert_allclose(positions, commands[:, :3], atol=1e-6, rtol=0)
    np.testing.assert_allclose(carts, positions - [0, 0.94, 0], atol=1e-6, rtol=0)
    np.testing.assert_allclose(eyes, track[:, :3], atol=2e-5, rtol=0)
    raised = [r[17] == "true" for r in entities]
    assert np.array_equal(raised, commands[:, 3] > 0)
    np.testing.assert_allclose([float(r[16]) for r in entities], commands[:, 3] + 0.11, atol=1e-5, rtol=0)
    sources = samples("SOURCE")
    # The camera starts above the grove, outside the cart light's 48-block range.
    # Validate the two actual GPU inputs throughout the first-person sequence.
    by_frame = defaultdict(list)
    for row in sources:
        by_frame[int(row[0])].append((row[1], np.array(row[2:], float)))
    lit = 0
    for i, visible in enumerate(raised):
        if not visible:
            continue
        held = [v for kind, v in by_frame[i] if kind == "held"]
        world = [
            v
            for kind, v in by_frame[i]
            if kind == "world" and np.linalg.norm(v[:3] - positions[i] - [0, 0.25, 0]) < 0.001
        ]
        assert len(held) == len(world) == 1, (name, i, "missing emitter")
        cool, warm = held[0], world[0]
        assert np.linalg.norm(cool[:3] - eyes[i]) < 0.5
        assert cool[3] > 0 and warm[3] > 0 and cool[6] > cool[4] and warm[4] > warm[6]
        lit += 1
    assert lit > FPS and np.linalg.norm(carts[-1] - carts[0]) > 1
    for file, header, rows in [
        (
            "actors",
            "frame,lanternId,x,y,z,cartId,cartX,cartY,cartZ,eyeX,eyeY,eyeZ,firstPerson,main,mainHeight,offhand,offHeight,showHands",
            entities,
        ),
        ("lights", "frame,kind,x,y,z,level,r,g,b", sources),
    ]:
        with (folder / f"{name}-{file}.csv").open("w") as f:
            writer = csv.writer(f)
            writer.writerow(header.split(","))
            writer.writerows(rows)
    print(f"  {name}: {lit} first-person frames with both active light sources", flush=True)


def camera(rows):
    return np.array([[float(row[k]) for k in ("x", "y", "z", "yaw", "pitch")] for row in rows])


def continuity(takes, cave_only):
    """Check joins from the observed cameras, independently of the generated paths."""
    mine = trace(takes / "mine", "mine")
    rail = trace(takes / "mine", "rail")
    a, b = mine[GROVE_OUT + BEND :], rail[:BEND_OVERLAP]
    assert len(a) == len(b) == BEND_OVERLAP
    assert [(i["tick"], i["partial"]) for i in a] == [(i["tick"], i["partial"]) for i in b]
    x, y, z, yaw, pitch = camera(a).T
    transformed = np.c_[131.5 + (55.5 - z), y - 33, 79.5 + (x + 11.5), yaw + 90, pitch]
    np.testing.assert_allclose(transformed, camera(b), atol=4e-5, rtol=0)
    result = {"matchedBendFrames": len(b)}
    if not cave_only:
        grove = trace(takes / "nacre", "grove")[-GROVE_OUT:]
        np.testing.assert_allclose(camera(grove), camera(mine[:GROVE_OUT]), atol=4e-5, rtol=0)
        assert all(
            (u["tick"], u["partial"], u["sun"]) == (v["tick"], v["partial"], v["sun"])
            for u, v in zip(grove, mine, strict=False)
        )
        result["matchedGroveFrames"] = len(grove)
        gate_pose = camera(rail[STAGES["mine"] - BEND :]) - np.array([*NETHER, 0, 0])
        for clip, origin in [(trace(takes / "gate", k), WATER) for k in ("light", "blue", "stars")] + [
            (trace(takes / "finale", "peak")[: ICE_IN * 2], SUMMIT)
        ]:
            local = camera(clip) - np.array([*origin, 0, 0])
            np.testing.assert_allclose(local - gate_pose[0], 0, atol=1e-5, rtol=0)
        np.testing.assert_allclose(gate_pose - gate_pose[0], 0, atol=1e-5, rtol=0)
        result["gatePoseRelativeToSet"] = gate_pose[0].tolist()
    write(takes.parent / "edit/continuity.json", result)


def check_shot(folder, plan, shot, state, log):
    name = shot["id"]
    f = folder / name
    assert state["near"] == plan["near"] and state["hud"] and state["day"] == shot["sun"]
    assert state["dim"] == "minecraft:" + shot.get("dim", "overworld")
    data = trace(folder, name)
    path = f.with_suffix(".path")
    _, step, tick = map(float, path.read_text().splitlines()[0].split())
    track = np.loadtxt(path, skiprows=1)
    n = len(track)
    assert state["count"] == n == len(data) == int(f.with_suffix(".done").read_text())
    assert f.with_suffix(".size").read_text() == "2560x1440 RGBA8_UNORM"
    assert f.with_suffix(".rgba").stat().st_size == SIZE[0] * SIZE[1] * 4 * n
    pose = camera(data)
    np.testing.assert_allclose(pose, track, atol=3e-5, rtol=0)
    for i, row in enumerate(data):
        assert int(row["i"]) == i
        assert abs(int(row["tick"]) + float(row["partial"]) - tick - i * step / 3) < 1e-5
    if name == "arc":
        assert [i for i, row in enumerate(data) if row["fog"] == "WATER"] == list(range(int(4 * FPS / step)))
    if name in ("mine", "rail"):
        actors(folder, log, state, track, name)
    print("  ", name, n, "frames ·", int(tick), "→", data[-1]["tick"], flush=True)


def check_iris_clock(folder, log):
    rows = defaultdict(list)
    for line in log.splitlines():
        if "IRIS_SHOOT_TIME " in line:
            scene, i, t, dt = line.split("IRIS_SHOOT_TIME ")[1].split()
            rows[scene].append((int(i), float(t), float(dt)))
    with (folder / "iris-clock.csv").open("w") as f:
        writer = csv.writer(f)
        writer.writerow(["scene", "frame", "shader_seconds", "frame_seconds"])
        for scene in VIEWS["scenes"]:
            key = scene["id"]
            poses = trace(folder, key)
            for pos, (i, t, dt) in zip(poses, rows[key], strict=True):
                assert i == int(pos["i"]) and abs(dt - 1 / FPS) < 1e-6
                assert abs((int(pos["tick"]) % 72000 + float(pos["partial"])) / 20 - t) < 0.00025
                writer.writerow([key, i, t, dt])


def verify(folder):
    plan = read(folder / "plan.json")
    info = read(folder / "checks.json")
    log = (folder / "game.log").read_text(errors="replace")
    assert info["configSame"] and info["exit"] == 0 and info["bench"] == plan["bench"]
    assert ("rig.jar" in info["mods"]) != info["bench"]
    assert "Metal API Validation Enabled" not in log
    if plan["backend"] == "nacre":
        assert "Using graphics backend Metal, using drivers: Nacre Metal 4" in log
        assert "NACRE_METAL_TARGET 2560x1440" in log and "Cannot read Nacre visuals" not in log
        assert not any(f.startswith("iris-") for f in info["mods"])
    else:
        pack = read(folder / "shader.json")
        assert "Using shaderpack: " + pack["filename"] in log
        assert "profile:high (+0 options changed by user)" in log.lower()
        assert "Using graphics backend Vulkan" in log and "MoltenVK" in log
        assert not re.search(
            "Shaders are disabled|Failed to (?:load shader|create pipeline|compile shader)|Shader compilation failed",
            log,
            re.IGNORECASE,
        )
        assert not any(f.startswith("nacre-") for f in info["mods"])
    if info["bench"]:
        write(folder / "metrics.json", measure(folder, plan, log))
        return
    state = read(folder / "progress.json")
    assert state["done"] and (state["width"], state["height"]) == SIZE and state["fov"] == plan["fov"]
    if plan["backend"] == "nacre":
        assert state["scale"] == 100 and ("enabled=" + str(bool(plan["lod"])).lower()) in state["lod"]
        profile = plan["visuals"]
        assert "quality=" + profile["quality"] in state["profile"] and "style=CINEMATIC" in state["profile"]
        assert all(flag in state["profile"] for flag in profile["advanced"])
        assert all(f"{key}={val}" in state["profile"] for key, val in profile["adjustments"].items())
    else:
        check_iris_clock(folder, log)
    for shot in plan["shots"]:
        check_shot(folder, plan, shot, state["shots"][shot["id"]], log)


def measure(folder, plan, log):
    backend = plan["backend"]
    film = folder.parent / backend
    assert read(folder / "suite.json") == read(film / "suite.json") == VIEWS
    settings = read(film / "plan.json")
    assert settings | {"bench": True, "shots": []} == plan
    info = read(folder / "checks.json")
    source = read(film / "checks.json")
    assert info["sha"] == source["sha"] and info["mods"] == [m for m in source["mods"] if m != "rig.jar"]
    assert "RIG_START" not in log and "IRIS_SHOOT_TIME" not in log
    (report,) = (folder / "timing").glob("*/report.json")
    r = read(report)
    e = r["environment"]
    assert (
        r["suiteId"] == VIEWS["id"] and r["standardWorld"] and r["singleplayer"] and r["label"] == folder.name
    )
    assert (e["windowWidth"], e["windowHeight"]) == SIZE and e["fullscreen"] and e["exclusiveFullscreen"]
    assert (
        e["fov"] == plan["fov"]
        and e["effectiveRenderDistance"] == plan["near"]
        and e["simulationDistance"] == 10
    )
    assert not e["vsync"] and not e["autoScaleActive"] and e["fpsLimit"] == 260
    assert e["renderScalePercent"] == 100 and e["upscaler"] == "Native" and not e["frameInterpolationEnabled"]
    assert e["distantLodSummary"] == "off"
    if backend == "nacre":
        assert e["gpuDriver"] == "Nacre Metal 4" and "EXTREME/CINEMATIC" in e["shaderOrProfile"]
        assert (
            not re.findall(r"NACRE_DISPLAY.*(?:generated|interpolated)=[1-9]", log) and "NACRE_DISPLAY" in log
        )
    else:
        pack = read(folder / "shader.json")
        assert pack == read(film / "shader.json")
        assert e["shaderOrProfile"] == pack["filename"] and e["rendererKind"] == "iris"
    assert r["overall"]["compromisedFrames"] == r["overall"]["interpolatedFrames"] == 0
    # Exclusive window samples must span all three settles, warmups and measured intervals.
    samples = [
        json.loads(line) for line in (folder / "windows.jsonl").read_text().splitlines() if line.endswith("}")
    ]
    good = [idx for idx, s in enumerate(samples) if s["good"]]
    duration = sum(s["durationSeconds"] + s["warmupSeconds"] + s["settleSeconds"] for s in VIEWS["scenes"])
    assert good and good[-1] - good[0] + 1 == len(good), "Interrupted foreground benchmark"
    assert samples[good[-1]]["time"] - samples[good[0]]["time"] >= (duration - 2) * 1000
    with report.with_name("frametimes.csv").open() as f:
        rows = list(csv.DictReader(f))
    assert len(rows) == r["overall"]["frames"] and all(int(x["flags"]) == 0 for x in rows)
    details = []
    for actual, expected in zip(r["scenes"], VIEWS["scenes"], strict=True):
        assert actual["id"] == expected["id"] and actual["motion"] == "glide"
        assert actual["timeOfDay"] == expected["timeOfDay"] and actual["weather"] == "clear"
        stats = actual["stats"]
        meters = math.dist(
            [expected[k] for k in ("x", "y", "z")], [expected[k] for k in ("endX", "endY", "endZ")]
        )
        assert abs(stats["cameraTravelBlocks"] - meters) < 0.11
        frames = [float(x["frame_ms"]) for x in rows if x["scene"] == actual["id"]]
        sec = sum(frames) / 1000
        assert len(frames) == stats["frames"] and abs(len(frames) / sec - stats["avgFps"]) < 0.025
        assert abs(sec - expected["durationSeconds"]) < 0.12
        details.append(
            {
                "scene": actual["id"],
                "frames": len(frames),
                "seconds": sec,
                "fps": len(frames) / sec,
                "low": stats["onePercentLowFps"],
            }
        )
    sec = sum(o["seconds"] for o in details)
    assert sum(o["frames"] for o in details) == len(rows)
    print(f"  {len(rows)} frames · {sec:.3f} s · {len(rows) / sec:.2f} rendered FPS", flush=True)
    return {
        "job": folder.name,
        "frames": len(rows),
        "seconds": sec,
        "fps": len(rows) / sec,
        "metrics": details,
        "report": str(report.parent.relative_to(folder.parent.parent)),
    }


def synchronize(takes, cameras, names):
    traces = {}
    for b in cameras:
        for k in names:
            values = [{i: x for i, x in row.items() if i != "ns"} for row in trace(takes / b, k)]
            assert traces.setdefault(k, values) == values, f"{b} out of sync at {k}"
    print(f"{sum(map(len, traces.values()))} synchronized camera samples including handles", flush=True)


def collect(work, cave_only):
    continuity(work / "takes", cave_only)
    if cave_only:
        return {}
    takes = work / "takes"
    data = {}
    hardware = set()
    cameras = list(SHADERS)
    if (takes / "before").is_dir():
        for file in ("plan.json", "suite.json"):
            assert read(takes / "before" / file) == read(takes / "nacre" / file)
        cameras.append("before")
    synchronize(takes, cameras, [s["id"] for s in VIEWS["scenes"]])
    for b in SHADERS:
        runs = [read(takes / f"bench-{letter}-{b}/metrics.json") for letter in ("a", "b")]
        for run in runs:
            e = read(work / run["report"] / "report.json")["environment"]
            hardware.add(
                tuple(
                    e[k]
                    for k in ("gpuName", "monitorRefreshHz", "minecraftVersion", "javaVersion", "osVersion")
                )
            )
        data[b] = {"fps": sum(r["frames"] for r in runs) / sum(r["seconds"] for r in runs), "runs": runs}
    assert len(hardware) == 1
    assert (takes / "unbound/iris-clock.csv").read_bytes() == (takes / "photon/iris-clock.csv").read_bytes()
    write(work / "edit/results.json", data)
    return data
