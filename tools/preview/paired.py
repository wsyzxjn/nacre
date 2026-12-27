"""Side-by-side excerpts of the same pixels in two native captures."""

import shutil
import subprocess as sp
import zipfile

import checks
import evidence
import publish
from edit import Segment
from plans import FPS, SIZE, read, write

CAMERAS = ("before", "nacre")
LENGTH = 4 * FPS


def export(work, name, crops, *, zoom=1, sources=None):
    takes = work / "takes"
    sources = sources or {}
    groups = {}
    for key in crops:
        suffix, _ = sources.get(key, ("", 0))
        groups.setdefault(suffix, []).append(key)
    for suffix, shots in groups.items():
        checks.synchronize(takes, [side + suffix for side in CAMERAS], shots)

    label = "water" if zoom == 2 else "versions"
    sp.run([work / "titles", "--" + label], cwd=work, check=True)
    s = Segment(work, "comparison")
    s.frames = len(crops) * LENGTH
    panels = []
    for key, (x, y) in crops.items():
        suffix, start = sources.get(key, ("", 0))
        sides = []
        for camera in CAMERAS:
            raw = s.raw(camera + suffix, key, start, start + LENGTH)
            view = f"crop={s.w // (2 * zoom)}:{s.h // zoom}:{x}:{y}"
            if zoom != 1:
                view += f",scale={s.w // 2}:{s.h}:flags=neighbor,format=gbrp"
            sides.append(s.f(raw + view))
        panels.append(s.f("".join(sides) + "hstack=inputs=2:shortest=1"))
    view = s.f(
        "".join(panels) + f"concat=n={len(panels)}:v=1:a=0,settb=1/60,setpts=N,"
        "drawbox=x=1279:y=0:w=2:h=ih:c=0xdde4e9@0.8:t=fill,format=gbrp"
    )
    clip = f"Nacre-{name}-1440p60"
    s.encode(s.title(view, label, 0, s.frames, 0, 0, "H-h"), tag=clip)
    film = work / "edit" / (clip + ".mp4")
    (video,) = publish.probe(film)
    publish.check_video(film, video, s.frames)
    sp.run(["ffmpeg", "-v", "error", "-xerror", "-i", film, "-f", "null", "-"], check=True)
    regions = [(key, i * 1280 + 8, 8, 1264) for i, key in enumerate(CAMERAS)]
    bottom = 855 if zoom == 2 else SIZE[1] - 168
    hits = evidence.panel_samples(work, clip, regions, crops=crops, zoom=zoom, sources=sources, bottom=bottom)
    write(work / "edit/alignment.json", hits)
    assert all(row["matched"] for row in hits), "Check side-by-side synchronization"
    write(work / "edit/crops.json", dict(zoom=zoom, origins=crops, sources=sources))
    dest = work / "output" / f"Nacre-{name}-Capture.zip"
    with zipfile.ZipFile(dest, "w", zipfile.ZIP_DEFLATED) as z:
        z.write(work / "build.json", "build.json")
        for f in (work / "edit").glob("*.json"):
            z.write(f, f.name)
        for d in sorted(takes.iterdir()):
            for pattern in ("plan.json", "checks.json", "progress.json", "*.csv", "*.path", "*.lamp", "settings/*"):
                for f in d.glob(pattern):
                    z.write(f, f.relative_to(takes))
            # Keep full frames for the edit and for the shorter weather tests.
            for key, shot in read(d / "progress.json")["shots"].items():
                _, start = sources.get(key, ("", 0))
                frame = start + LENGTH // 2 if key in crops else shot["count"] // 2
                png = evidence.rgb_png(d / (key + ".rgba"), frame)
                z.writestr(f"{d.name}/{key}.png", png, compress_type=zipfile.ZIP_STORED)
    with zipfile.ZipFile(dest) as z:
        assert z.testzip() is None
    shutil.move(film, work / "output" / film.name)
