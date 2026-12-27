"""Edit decision list. Composite original RGB before one conversion to Rec. 709."""

import json
import subprocess
import time

from plans import (
    BEND,
    BEND_OVERLAP,
    CLOUD_OUT,
    FPS,
    GATE_OUT,
    GLIDE_OUT,
    GROVE_OUT,
    ICE_IN,
    PROJECT,
    SHADERS,
    SIZE,
    STAGES,
    SUN_OUT,
    VIEWS,
    WIPE_HALF_PERIOD,
    WIPE_TRAVEL,
    read,
)
from sound import mix


def seconds(n):
    return f"{n / FPS:.8f}"


class Segment:
    def __init__(self, root, name):
        self.root = root
        self.name = name
        self.frames = STAGES[name]
        self.w, self.h = SIZE
        self.inputs = []
        self.i = 0
        self.filters = []
        self.tmp = 0

    def f(self, op):
        key = f"x{self.tmp}"
        self.tmp += 1
        self.filters.append(f"{op}[{key}]")
        return f"[{key}]"

    def source(self, args):
        self.inputs += list(map(str, args))
        self.i += 1
        return f"[{self.i - 1}:v]"

    def raw(self, job, clip, start=0, end=None, hz=60, exposure="pair"):
        p = self.root / "takes" / job / clip
        size, fmt = p.with_suffix(".size").read_text().split()
        assert fmt == "RGBA8_UNORM"
        if end is None:
            end = self.frames
        n = end - start
        assert end * hz // 60 <= int(p.with_suffix(".done").read_text()) and n > 0
        extra = ["-ss", seconds(start)] if start else []
        src = self.source(
            [
                "-f",
                "rawvideo",
                "-pixel_format",
                "rgba",
                "-video_size",
                size,
                "-framerate",
                hz,
                *extra,
                "-t",
                seconds(n),
                "-i",
                p.with_suffix(".rgba"),
            ]
        )
        assert size == f"{self.w}x{self.h}"
        shutter = (
            ""
            if hz == 60
            else ("tmix=frames=2:weights=1 1," if exposure == "pair" else "") + "fps=60:round=down,"
        )
        return self.f(src + shutter + f"trim=end_frame={n},settb=1/60,setpts=N,vflip,setsar=1,format=gbrp")

    def dissolve(self, left, right, start, length):
        """Overlap adjacent readbacks on their common 60 Hz clock."""
        return self.f(
            left
            + right
            + f"xfade=transition=fade:duration={seconds(length)}:offset={seconds(start)},settb=1/60,setpts=N"
        )

    def title(self, main, png, start, fin, fadein, fadeout, y, dy=0, w=None):
        target = w or self.w
        frames = fin - start
        key = self.source(["-framerate", 60, "-i", "edit/" + png + ".png"])
        anim = f"format=rgba,scale={target}:-1:flags=lanczos,loop=loop={frames - 1}:size=1:start=0,settb=1/60,setpts=N"
        if fadein:
            anim += f",fade=t=in:s=0:n={fadein}:alpha=1"
        if fadeout:
            anim += f",fade=t=out:s={frames - fadeout}:n={fadeout}:alpha=1"
        key = self.f(key + anim + f",setpts=PTS+{start}")
        if dy:
            y += f"+{dy}*pow(1-clip((n-{start})/{fadein},0,1),2)"
        return self.f(
            main
            + key
            + f"overlay=x='(W-w)/2':y='{y}':eof_action=pass:repeatlast=0:format=gbrp:alpha=straight"
        )

    def encode(self, main, tag=None):
        fx = self.f(
            main
            + f"trim=end_frame={self.frames},settb=1/60,setpts=N,setsar=1,"
            "scale=out_color_matrix=bt709:out_range=tv:flags=bicubic+accurate_rnd+full_chroma_int,"
            "format=yuv420p,setparams=color_primaries=bt709:color_trc=bt709:colorspace=bt709"
        )
        tag = tag or self.name
        tagfile = self.root / "edit" / f"{tag}.mp4"
        (self.root / "edit" / f"{tag}.filters").write_text(";\n".join(self.filters))
        args = [
            "ffmpeg",
            "-hide_banner",
            "-loglevel",
            "warning",
            "-stats_period",
            "4",
            "-y",
            "-filter_complex_threads",
            "5",
            *self.inputs,
            "-filter_complex",
            ";".join(self.filters),
            "-map",
            fx,
            "-an",
            "-fps_mode",
            "passthrough",
            "-c:v",
            "libx264",
            "-threads",
            "7",
            "-preset",
            "slow",
            "-crf",
            "15",
            "-maxrate",
            "110M",
            "-bufsize",
            "175M",
            "-g",
            "120",
            "-bf",
            "3",
            "-refs",
            "4",
            "-profile:v",
            "high",
            "-level:v",
            "5.1",
            "-colorspace",
            "bt709",
            "-color_primaries",
            "bt709",
            "-color_trc",
            "bt709",
            "-color_range",
            "tv",
            "-video_track_timescale",
            "60000",
            "-movflags",
            "+faststart",
            "-progress",
            "edit/" + tag + ".progress",
            tagfile,
        ]
        (self.root / "edit" / f"{tag}.command").write_text(json.dumps(list(map(str, args))))
        start = time.time()
        with (self.root / "edit" / f"{tag}.log").open("w") as log:
            p = subprocess.run(args, stdout=log, stderr=log, cwd=self.root, check=False)
        if p.returncode:
            raise RuntimeError((self.root / "edit" / f"{tag}.log").read_text()[-1800:])
        frames = int(
            subprocess.check_output(
                ["ffprobe", "-v", "error", "-show_entries", "stream=nb_frames", "-of", "csv=p=0", tagfile]
            )
        )
        print(tag, frames, round(time.time() - start, 2), tagfile.stat().st_size, flush=True)
        assert frames == self.frames


def glides(s, shader):
    # Extend the two outgoing flights by a third of a second. Rendering
    # handles are excluded from the separate four-second benchmark windows.
    length = 4 * FPS
    lake, river, trees = [
        s.raw(shader, k["id"], 0, length + (GLIDE_OUT if i < 2 else 0))
        for i, k in enumerate(VIEWS["scenes"])
    ]
    valley = s.dissolve(lake, river, length, GLIDE_OUT)
    return s.dissolve(valley, trees, 2 * length, GLIDE_OUT)


def revision(root):
    s = Segment(root, "comparison")
    before, after = glides(s, "before"), glides(s, "nacre")
    # Move the matte, keeping both cameras at the original screen coordinates.
    size = f"{s.w}x{s.h}:r={FPS}:d={seconds(s.frames)}"
    x = f"W*(0.5+{WIPE_TRAVEL}*sin(PI*t/{WIPE_HALF_PERIOD}))"
    black = s.f(f"color=c=black:s={size},format=gbrp")
    white = s.f(f"color=c=white:s={size},format=gbrp")
    mask = s.f(black + white + f"overlay=x='{x}-W':y=0:format=gbrp,format=gbrp")
    split = s.f(after + before + mask + "maskedmerge=planes=7")
    seam = s.f(f"color=c=white@0.8:s=4x{s.h}:r={FPS}:d={seconds(s.frames)},format=rgba")
    split = s.f(split + seam + f"overlay=x='{x}-2':y=0:format=gbrp")
    s.encode(s.title(split, "versions", 0, s.frames, 0, 0, "H-h"), tag="revision")


def comparison(root):
    s = Segment(root, "comparison")
    panes = [glides(s, shader) for shader in SHADERS]
    # Every column shows the middle 852 pixels of the full 2560x1440 render, with two 2px separators.
    left = s.f(panes[0] + "crop=854:1440:854:0,drawbox=x=852:y=0:w=2:h=1308:c=0xd6d5d3:t=fill,format=gbrp")
    right = s.f(panes[2] + "crop=854:1440:852:0,drawbox=x=0:y=0:w=2:h=1308:c=0xd6d5d3:t=fill,format=gbrp")
    travel = f"clip(min((n-{CLOUD_OUT})/31,({s.frames - GROVE_OUT}-n)/44),0,1)"
    ease = f"(0.5+0.5*cos(PI*{travel}))"
    a = s.f(panes[1] + left + f"overlay=x='-854*{ease}':y=0:format=gbrp:shortest=1")
    a = s.f(a + right + f"overlay=x='1706+854*{ease}':y=0:format=gbrp:shortest=1")
    clouds = s.raw("flight", "arc", STAGES["flight"], STAGES["flight"] + CLOUD_OUT, hz=120, exposure="single")
    a = s.dissolve(clouds, a, 0, CLOUD_OUT)
    # Match the free camera to the last full-frame GLIDE before entering the adit.
    lead = s.raw("mine", "mine", 0, GROVE_OUT)
    a = s.dissolve(a, lead, s.frames - GROVE_OUT, GROVE_OUT)
    a = s.title(a, "scrim", 36, 659, 25, 23, "H-h")
    a = s.title(
        a,
        "labels",
        61,
        642,
        15,
        20,
        f"H-h+{round(s.w * 0.05)}*(0.5+0.5*cos(PI*clip((n-217)/29,0,1)))",
        dy=round(s.w * 0.004),
    )
    a = s.title(a, "scores", 233, 642, 19, 20, "H-h", dy=round(s.w * 0.005))
    s.encode(a)


def journey(work):
    s = Segment(work, "mine")
    first = s.raw("mine", "mine", GROVE_OUT, GROVE_OUT + BEND + BEND_OVERLAP)
    second = s.raw("mine", "rail", 0, s.frames - BEND)
    take = s.dissolve(first, second, BEND, BEND_OVERLAP)
    s.encode(s.title(take, "lantern", 310, 487, 26, 26, "0", dy=7))


def gate(root):
    s = Segment(root, "gate")
    # The pilot comes to rest on the same coordinates relative to each gate.
    end = STAGES["mine"] - BEND
    lava = s.raw("mine", "rail", end, end + GATE_OUT)
    dusk = s.raw("gate", "light", 21, 21 + 133)
    blue = s.raw("gate", "blue", 21 + 64, 21 + 186)
    stars = s.raw("gate", "stars", 21 + 132, 21 + s.frames)
    ice = s.raw("finale", "peak", 0, ICE_IN, hz=120, exposure="single")
    view = s.dissolve(lava, dusk, 0, GATE_OUT)
    view = s.dissolve(view, blue, 64, 69)
    view = s.dissolve(view, stars, 132, 54)
    s.encode(s.dissolve(view, ice, s.frames - ICE_IN, ICE_IN))


def pearl(root):
    s = Segment(root, "pearl")
    w = s.w
    plate = s.source(["-f", "lavfi", "-i", f"color=c=0x060a15:s={w}x{s.h}:r=60:d=6"])
    base = s.f(plate + "format=gbrp,settb=1/60,setpts=N")
    end = ICE_IN + STAGES["sunset"]
    sky = s.raw("finale", "peak", end, end + SUN_OUT, hz=120, exposure="single")
    base = s.dissolve(sky, base, 0, SUN_OUT)
    logo = s.source(["-framerate", 60, "-i", PROJECT / "docs/assets/logo.png"])
    side = 2 * round(w * 0.09)
    # Open with the same angular size as the sun, then allow the wordmark to resolve.
    span = f"2*round(({w}/2560)*(148-77*pow(1-min(n/48,1),3)))"
    logo = s.f(
        logo
        + f"format=rgba,loop=loop=359:size=1:start=0,settb=1/60,setpts=N,scale=w='{span}':h=-1:eval=frame:flags=lanczos,"
        + f"format=rgba,pad={side}:{side}:(ow-iw)/2:(oh-ih)/2:color=black@0:eval=frame,"
        + "fade=t=in:s=0:n=16:alpha=1,fade=t=out:s=293:n=59:alpha=1"
    )
    a = s.f(base + logo + "overlay=x=(W-w)/2:y=H*0.387-h/2:format=gbrp:alpha=straight")
    a = s.title(a, "end", 14, 352, 34, 59, "H*0.455", dy=round(w / 200))
    a = s.f(a + "fade=t=out:s=313:n=46")
    s.encode(a)


def compose(work, inputs, results):
    args = [work / "titles"]
    if results:
        env = read(work / results["nacre"]["runs"][0]["report"] / "report.json")["environment"]
        args.append(env["gpuName"])
    subprocess.run(args, cwd=work, check=True)
    mix(work, inputs)

    journey(work)
    if not results:
        return
    s = Segment(work, "flight")
    arc = s.raw("flight", "arc", hz=120, exposure="single")
    arc = s.f(arc + "fade=t=in:s=0:n=27")
    s.encode(s.title(arc, "intro", 18, 200, 46, 40, "(H-h)/2"))
    comparison(work)
    if (work / "takes/before").is_dir():
        revision(work)
    gate(work)
    s = Segment(work, "sunset")
    s.encode(s.raw("finale", "peak", ICE_IN, ICE_IN + s.frames, hz=120, exposure="single"))
    pearl(work)
