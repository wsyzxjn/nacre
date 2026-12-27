"""Native water close-ups, from fixed cameras through a short glide and back to rest."""

import numpy as np
from scipy.interpolate import CubicSpline

import paired
from paired import CAMERAS, LENGTH
from plans import FPS, SIZE, Reel, read, write

# Time of day, start/end eye poses, and top left of each 640x720 crop in the 1440p source.
SHOTS = {
    "glint": (11250, (6.6, 65.34, 341, 103, 14), (5.4, 65.34, 341, 105, 14), (960, 438)),
    "grazing": (6500, (7.3, 64.85, 341.5, 106, 4), (4.7, 64.85, 340.5, 110, 4), (880, 535)),
    "shore": (3500, (-32.6, 66.7, 318.3, 109, 11), (-35.3, 66.6, 317.8, 113, 11), (1210, 396)),
}
START, STOP = round(1.2 * FPS), round(3.2 * FPS)


def prepare(takes):
    t = np.arange(LENGTH).clip(START, STOP)
    for camera in CAMERAS:
        reel = Reel(takes / camera, near=16, fov=58)
        for i, (name, (sun, start, end, _)) in enumerate(SHOTS.items()):
            path = CubicSpline([START, STOP], [start, end], bc_type="clamped")(t)
            # Let despawn particles expire before freezing the disposable world.
            reel.add(
                name,
                sun,
                path,
                settle=108,
                tick=556640,
                wait=15 if not i else 4,
                delay=1.8,
                pre=["tick unfreeze", "kill @e[type=!minecraft:player]", "tick freeze"],
            )
    return CAMERAS


def fixed_metrics(takes, crops):
    """Measure raw RGB only while the camera is still. Motion includes real displacement."""
    luma = np.array([0.2126, 0.7152, 0.0722], dtype="f")
    rows = []
    for name, (x, y) in crops.items():
        for camera in CAMERAS:
            raw = np.memmap(takes / camera / (name + ".rgba"), "u1", "r", shape=(LENGTH, *SIZE[::-1], 4))
            region = raw[:, ::-1][:, y : y + 720, x : x + 640, :3]
            for first, end in [(0, START), (STOP, LENGTH)]:
                peaks = []
                jumps = 0
                prev = delta = None
                for rgb in region[first:end]:
                    level = np.einsum("ijk,k->ij", rgb, luma)
                    peaks.append(np.percentile(level, 99.9))
                    if prev is not None:
                        change = level - prev
                        if delta is not None:
                            jumps += np.count_nonzero(
                                ((delta > 24) & (change < -24)) | ((delta < -24) & (change > 24))
                            )
                        delta = change
                    prev = level
                rows.append(
                    dict(
                        scene=name,
                        camera=camera,
                        first=first,
                        endExclusive=end,
                        jump24Per10000=10000 * jumps / ((end - first - 2) * region[0, :, :, 0].size),
                        meanP999=float(np.mean(peaks)),
                    )
                )
    return rows


def export(work):
    takes = work / "takes"
    for camera in CAMERAS:
        for shot in read(takes / camera / "progress.json")["shots"].values():
            assert shot["game"] == shot["endTick"]
    crops = {name: spec[-1] for name, spec in SHOTS.items()}
    write(work / "edit/metrics.json", fixed_metrics(takes, crops))
    paired.export(work, "Water", crops, zoom=2)
