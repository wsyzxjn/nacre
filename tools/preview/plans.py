"""Camera coordinates are eye positions. A step is measured in 60 Hz output frames."""

import json
from pathlib import Path

import numpy as np
import sets
from scipy.interpolate import CubicSpline, PchipInterpolator

HERE = Path(__file__).resolve().parent
PROJECT = HERE.parents[1]
SHADERS = {"unbound": "Complementary Unbound", "nacre": "Nacre Metal", "photon": "Photon"}
PACKS = {"unbound": "complementary-unbound", "photon": "photon-shader"}
VIEWS = json.loads((HERE / "views.json").read_text())
STAGES = {
    "flight": 1320,
    "comparison": 720,
    "mine": 1200,
    "gate": 240,
    "sunset": 240,
    "pearl": 360,
}
FPS = 60
SIZE = (2560, 1440)
# All transition overlaps are extra frames captured at source, never held frames.
CLOUD_OUT = 36
GLIDE_OUT = 20
WIPE_TRAVEL = 0.36  # Maximum distance of the version divider from the center, in screen widths.
WIPE_HALF_PERIOD = 2  # Seconds between passes through the center.
GROVE_OUT = 36
BEND = 11 * FPS
BEND_OVERLAP = 84
GATE_OUT = FPS
ICE_IN = 42
SUN_OUT = 30


def read(file):
    return json.loads(file.read_text())


def write(file, data):
    file.write_text(json.dumps(data, indent=2, ensure_ascii=False) + "\n")


def cinematic(**adjustments):
    result = read(HERE / "cinematic.json")
    result["adjustments"].update(adjustments)
    return result


def spline(keys, step=1):
    k = np.array(keys, float)
    return CubicSpline(k[:, 0], k[:, 1:], bc_type="natural")(np.arange(0, round(k[-1, 0] * FPS), step) / FPS)


def railway():
    """One eye path, one minecart and one native hand animation, in local coordinates."""
    scene = VIEWS["scenes"][-1]
    first = [
        0,
        scene["endX"] + 11.5,
        scene["endY"] + 1.62 - 98,
        55.5 - scene["endZ"],
        scene["endYaw"] + 180,
        scene["endPitch"],
    ]
    key = np.array(
        [
            first,
            [0.8, -10.65, 11.22, -44.15, 24, 3.2],
            [1.52, -6.20, 11.65, -36.20, 19.3, 18.5],
            [2.2, -2.77, 9.00, -30.94, 14.55, 28.64],
            [2.97, -0.7, 5.17, -26.4, 6.48, 25.43],
            [3.75, -0.10, 2.38, -22.9, 1.4, 9.87],
            [4.22, 0, 1.65, -20.9, 2.1, 4.4],
            [5.26, 0.48, 1.62, -16.08, 11.5, 6.2],
            [6.4, 0.26, 1.62, -11.58, -8, 3],
            [7.3, -0.53, 1.62, -8.55, -13.1, 8.7],
            [8.15, -0.97, 1.62, -6.82, -3.3, 13.6],
            [9.25, -1.05, 1.62, -5.43, 7.35, 14.9],
            [10.2, -0.74, 1.62, -3.80, 15, 12.6],
            [11.3, -0.04, 1.62, -0.71, 27, 7.8],
            [11.92, 0.08, 1.62, 0.85, 56, 5.4],
            [12.47, 1.02, 1.62, 1.94, 80, 5],
            [13.12, 3.15, 1.62, 2.34, 89, 6.6],
            [14.05, 6.65, 1.62, 2.37, 94, 6.15],
            [15, 10.8, 1.62, 2.46, 92, 3.57],
            [15.75, 14.57, 1.7, 2.42, 93, 0.6],
            [16.34, 18.26, 2.73, 2.30, 100, 9.4],
            [17.43, 26.81, 5.61, 1.71, 120, 13.9],
            [18.55, 37.55, 2.98, -0.97, 151.5, 4.5],
            [19.32, 42.82, -0.91, -3.68, 174, -4.65],
            [19.93, 44.0, -1.84, -5.0, 180, -7],
            [21, 44.0, -1.84, -5.0, 180, -7],
        ]
    )
    t = np.arange(STAGES["mine"] + GATE_OUT) / FPS
    view = CubicSpline(key[:, 0], key[:, 1:], bc_type="natural")(t)
    view[:, 1] = PchipInterpolator(key[:, 0], key[:, 2])(t)

    def ramp(t, a, b):
        m = np.clip((t - a) / (b - a), 0, 1)
        return m * m * (3 - 2 * m)

    lock = ramp(t, 18.88, 20)
    view += lock[:, None] * (key[-1, 1:] - view)
    walk = ramp(t, 3.35, 4.2) * (1 - ramp(t, 15.46, 16.58))
    phase = np.pi * (t - 3.75) * 2.13
    view[:, 0] += 0.045 * np.cos(phase) * walk * np.cos(np.radians(view[:, 3]))
    view[:, 2] -= 0.045 * np.cos(phase) * walk * np.sin(np.radians(view[:, 3]))
    view[:, 1] += 0.026 * np.sin(phase * 2) * walk
    view[:, 4] += 0.18 * np.cos(phase * 2) * walk
    height = ramp(t, 3.24, 4.17) * (1 - ramp(t, 15.37, 16.39)) * (1 + 0.018 * np.sin(phase * 2 - 0.6))
    hand = np.c_[
        height, -22 + 4.6 * np.sin(phase * 2 - 0.38), 9 * np.sin(phase + 0.38) + np.gradient(view[:, 3]) * 7
    ]
    speeds = np.array(
        [
            (0, -8.4),
            (5.8, -8.4),
            (7.3, -6.67),
            (8.65, -2.24),
            (9.6, 0.2),
            (10.75, 2.60),
            (12.15, 5.06),
            (13.1, 6.81),
            (14.3, 10.79),
            (15.25, 15.29),
            (16.8, 23.56),
            (18.6, 31.34),
            (21, 31.34),
        ]
    )
    cart = PchipInterpolator(speeds[:, 0], speeds[:, 1])(t)
    return view, hand, cart


def mine_tracks(under):
    p, hand, cart = railway()
    idx = slice(BEND, None) if under else slice(0, BEND + BEND_OVERLAP)
    p = p[idx]
    cart = cart[idx]
    x, y, s, yaw, pitch = p.T
    if under:
        camera = np.c_[131.5 + s, 65 + y, 79.5 + x, yaw - 90, pitch]
        lights = np.c_[np.full(len(cart), 133.5), np.full(len(cart), 66.0), 79.5 + cart, hand[idx]]
    else:
        camera = np.c_[-11.5 + x, 98 + y, 55.5 - s, yaw - 180, pitch]
        lights = np.c_[-11.5 + cart, np.full(len(cart), 99.0), np.full(len(cart), 53.5), hand[idx]]
    if not under:
        # Overlap with the actual last 0.6 s of the comparison for a matched world-to-set dissolve.
        k = VIEWS["scenes"][-1]
        start = np.array([k["x"], k["y"] + 1.62, k["z"], k["yaw"], k["pitch"]])
        lead = np.linspace(start, camera[0], 4 * FPS, endpoint=False)[-GROVE_OUT:]
        camera = np.concatenate((lead, camera))
        lights = np.concatenate((np.repeat(lights[0:1], GROVE_OUT, axis=0), lights))
    return camera, lights


def flight():
    route = spline(
        [
            (0, 27.5, 57.8, 346, 92, -40),
            (1.65, 24, 58.45, 345.2, 94, -35),
            (3.1, 18.7, 60.25, 344.1, 98, -21.6),
            (4, 12.4, 62.89, 342.1, 102, -8),
            (5.2, 2.5, 65.25, 338.4, 109, 0.5),
            (6.5, -12, 65.8, 332.5, 117, 2.3),
            (7.9, -28, 66.4, 321, 113, 3),
            (9.5, -49, 64.95, 308, 100, 0),
            (10.7, -70, 64.3, 302, 101, -1),
            (11.9, -94, 66.4, 298, 113, -3),
            (13.1, -116, 81, 290, 142, 1.5),
            (14.5, -128, 110, 267, 162, 9),
            (15.65, -135, 134, 237, 155, 15),
            (16.9, -139, 162, 200, 132, 14),
            (18, -147, 190, 171, 111, 9),
            (19.45, -167, 231, 146, 94, 4),
            (20.8, -191, 250, 133, 89, 3),
            (22, -210, 257, 126, 86, 3.5),
        ],
        0.5,
    )
    # Cross the moving surface decisively at the change in sound perspective.
    delta = np.arange(len(route)) / 120 - 4
    route[:, 1] += 2.9 * delta * np.exp(-((delta / 0.41) ** 2))
    slope = route[-1] - route[-2]
    tail = route[-1] + np.arange(1, 2 * CLOUD_OUT + 1)[:, None] * slope
    return np.concatenate((route, tail))


def ascent():
    shift, height, v = sets.SUMMIT
    keys = np.array(
        [
            [0, -33.5, 65.16, 0.5, 90, -7],
            [0.67, -38.1, 65.87, 0.5, 90, -6.4],
            [1.52, -60, 68.01, 0.5, 90, -7.27],
            [1.89, -70, 72.5, 0.34, 91, -6],
            [2.3, -81, 79, -0.08, 95, -2.8],
            [2.81, -94, 86.9, -2.0, 99, 2.36],
            [3.56, -109.6, 92.35, -6.75, 95.25, 2.17],
            [4, -114, 93, -8.3, 93.13711175, 1.57],
        ]
    )
    keys[:, 1:4] += [shift, height, v]
    t = np.clip(np.arange(-ICE_IN * 2, (STAGES["sunset"] + SUN_OUT) * 2) / (2 * FPS), 0, 4)
    return CubicSpline(keys[:, 0], keys[:, 1:], bc_type="clamped")(t)


class Reel:
    def __init__(self, folder, backend="nacre", *, near, fov, lod=0, visuals=None, bench=False):
        self.folder = folder
        folder.mkdir()
        self.plan = {
            "backend": backend,
            "width": SIZE[0],
            "height": SIZE[1],
            "near": near,
            "fov": fov,
            "lod": lod,
            "bench": bench,
            "shots": [],
        }
        if backend == "nacre":
            self.plan["visuals"] = visuals or cinematic()
        else:
            self.plan["pack"] = PACKS[backend]
        write(folder / "plan.json", self.plan)

    def add(self, name, sun, track, *, settle, tick, wait, step=1, light=None, **options):
        self.plan["shots"].append(dict(id=name, sun=sun, wait=wait, **options))
        np.savetxt(
            self.folder / (name + ".path"), track, fmt="%.7f", header=f"{settle} {step} {tick}", comments=""
        )
        if light is not None:
            assert len(light) == len(track)
            np.savetxt(self.folder / (name + ".lamp"), light, fmt="%.5f")
        write(self.folder / "plan.json", self.plan)


def comparison(folder, backend, bench=False):
    r = Reel(folder, backend, near=16, fov=58, bench=bench)
    write(folder / "suite.json", VIEWS)
    if bench:
        return
    # RenderBench evaluates the GLIDE in Java. This track also gives us a
    # reference against which to check the recorded coordinates, frame by frame.
    for scene, tick, wait in zip(VIEWS["scenes"], [556600, 556700, 554928], [22, 6, 13], strict=True):
        a = [scene[k] for k in ("x", "y", "z", "yaw", "pitch")]
        b = [scene[k] for k in ("endX", "endY", "endZ", "endYaw", "endPitch")]
        duration = FPS * scene["durationSeconds"]
        extra = 0 if scene["id"] == "grove" else GLIDE_OUT
        track = np.array(a) + (np.array(b) - a) * np.arange(duration + extra)[:, None] / duration
        track[:, 1] += 1.62
        r.add(scene["id"], scene["timeOfDay"], track, settle=110, wait=wait, tick=tick)


def prepare(takes, cave_only=False):
    v = cinematic(EXPOSURE=117, BLOOM=132, SATURATION=126, CONTRAST=114, AMBIENT=95, CAVE_LIGHT=77)
    v["advanced"].append("LOCAL_SHADOWS")
    reel = Reel(takes / "mine", near=16, fov=58, visuals=v)
    for under, name, anchor, dim in [
        (False, "mine", [-11.5, 99.65, 65.5, -180, 5], "overworld"),
        (True, "rail", [133.5, 66.65, 80.5, 0, 5], "the_nether"),
    ]:
        camera, lights = mine_tracks(under)
        offset = BEND if under else -GROVE_OUT
        reel.add(
            name,
            VIEWS["scenes"][-1]["timeOfDay"],
            camera,
            light=lights,
            settle=114,
            tick=555008 + offset // 3,
            pre=sets.mine(under),
            delay=0.065,
            wait=17,
            timeout=320,
            anchor=anchor,
            dim=dim,
        )
    if cave_only:
        return ["mine"]

    for backend in SHADERS:
        comparison(takes / backend, backend)
        for run in ("a", "b"):
            comparison(takes / f"bench-{run}-{backend}", backend, bench=True)

    r = Reel(
        takes / "flight",
        near=20,
        fov=62,
        lod=128,
        visuals=cinematic(
            CLARITY=146, EXPOSURE=105, CONTRAST=112, SATURATION=109, SCATTERING=112, CLOUD_DENSITY=104
        ),
    )
    r.add(
        "arc",
        12420,
        flight(),
        step=0.5,
        settle=124,
        tick=556390,
        anchor=[-88, 100, 239, 124, 0],
        wait=35,
        timeout=540,
        pre=["kill @e[type=minecraft:item]"],
    )

    r = Reel(
        takes / "finale",
        near=16,
        fov=58,
        lod=128,
        visuals=cinematic(
            SCATTERING=107,
            SUN_SIZE=150,
            CLOUD_DENSITY=69,
            SATURATION=111,
            WARMTH=117,
            AMBIENT=108,
            CONTRAST=114,
            EXPOSURE=103,
        ),
    )
    r.add(
        "peak",
        12390,
        ascent(),
        step=0.5,
        settle=120,
        tick=557624,
        anchor=[-567, 186, -795, 90, 0],
        wait=29,
        pre=sets.winter(),
        delay=0.065,
    )

    v = cinematic(SCATTERING=98, SATURATION=115, BLOOM=116, CLARITY=130, CAVE_LIGHT=125)
    v["quality"] = "PATH_TRACED"
    v["advanced"].remove("MULTI_BOUNCE")
    v["advanced"].append("PATH_LIGHT")
    r = Reel(takes / "gate", near=12, fov=58, lod=128, visuals=v)
    fixed = np.repeat([[-33.5, 65.16, 300.5, 90, -7]], 300, axis=0)
    for i, (name, sun) in enumerate([("light", 12790), ("blue", 13330), ("stars", 17300)]):
        r.add(
            name,
            sun,
            fixed,
            pre=sets.gate() if not i else [],
            delay=0.065,
            wait=6.5 if not i else 3.2,
            settle=104,
            tick=556700,
        )

    return [
        "mine",
        "flight",
        *SHADERS,
        "finale",
        "gate",
        *(f"bench-a-{key}" for key in SHADERS),
        *(f"bench-b-{key}" for key in reversed(SHADERS)),
    ]
