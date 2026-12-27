"""Native before/after passes for daylight, material response, water and weather."""

import shutil

import numpy as np
from scipy.interpolate import CubicSpline

import checks
import paired
import plans

# Time of day and eye poses. The two extra bank samples keep the same
# camera while the weather clears.
ROUTES = {
    "day": (3500, [-48, 82.4, 318, 125, 7.5], [-73, 89.6, 295, 139, 8.5]),
    "ridge": (4700, [68, 155, 375, -100, 8], [70, 154, 377, -78, 9]),
    "sun": (12420, [-8, 66.5, 325, 93, -0.45], [-17, 65.9, 324, 99, -1.2]),
    "shore": (4550, [-32.6, 66.1, 318.3, 104, 19], [-35.3, 65.5, 317.8, 114, 16]),
    "tree": (3300, [-33, 66.7, 318.2, 57, 8], [-33, 66.5, 318.2, 82, 7]),
    "rain": (5150, [-32.9, 65.7, 318.2, 97, 9], [-32.9, 65.7, 318.2, 122, 12]),
}
BANK = [-34.5, 65.35, 318, 117, 18]


def prepare(takes):
    plans.prepare(takes, cave_only=True)
    (takes / "mine").rename(takes / "nacre-mine")
    shutil.copytree(takes / "nacre-mine", takes / "before-mine")
    for camera in paired.CAMERAS:
        reel = plans.Reel(takes / camera, near=16, fov=58, lod=128)
        routes = dict(ROUTES, pavement=(4300, BANK, BANK), after=(4300, BANK, BANK))
        for i, (key, (sun, start, end)) in enumerate(routes.items()):
            count = paired.LENGTH if key in ROUTES else 48
            path = CubicSpline([0, count - 1], [start, end], bc_type="clamped")(np.arange(count))
            weather = "rain" if key in ("rain", "pavement") else "clear"
            wait = 31 if not i else 8 if key in ("ridge", "sun", "rain", "after") else 4
            reel.add(key, sun, path, settle=100, tick=555600 + i * 125, wait=wait, weather=weather)
        # The film crosses the waterline at four seconds in a 120 Hz take.
        reel.add("rise", 12420, plans.flight()[240:720:2], wait=9, settle=120, tick=556470,
                 anchor=[27.5, 57.8, 346, 92, -40])
    return ["before", "nacre", "before-mine", "nacre-mine"]


def export(work):
    takes = work / "takes"
    checks.synchronize(takes, paired.CAMERAS, ("pavement", "after"))
    checks.synchronize(takes, ["before-mine", "nacre-mine"], ["rail"])
    for key in ("mine", "rail"):
        before, after = [(takes / (side + "-mine") / f"{key}-lights.csv").read_bytes() for side in paired.CAMERAS]
        assert before == after, f"Different light sources in {key}"
    # Crop both native images identically. No resize, time remapping or grading.
    crops = {
        "day": (640, 0), "tree": (545, 0), "ridge": (884, 0), "shore": (620, 0),
        "rain": (570, 0), "mine": (640, 0), "rise": (640, 0), "sun": (696, 0),
    }
    paired.export(work, "Lighting", crops, sources={"mine": ("-mine", 415)})
