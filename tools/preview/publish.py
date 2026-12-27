"""Export from verified segments and decode every frame of every deliverable."""

import json
import re
import subprocess as sp

from evidence import archive
from plans import FPS, SIZE, STAGES, write

MASTER = "Nacre-Metal-1440p60.mp4"
MOBILE = "Nacre-Metal-1080p60.mp4"
EXCERPTS = {"comparison": "Nacre-Shader-Comparison", "mine": "Nacre-Dynamic-Light", "revision": "Nacre-Before-After"}


def probe(file):
    return json.loads(sp.check_output(["ffprobe", "-v", "error", "-show_streams", "-of", "json", file]))[
        "streams"
    ]


def check_video(path, v, n):
    assert v["codec_name"] == "h264"
    assert v["avg_frame_rate"] == "60/1" and int(v["nb_frames"]) == n and v["pix_fmt"] == "yuv420p"
    assert v["color_space"] == v["color_primaries"] == v["color_transfer"] == "bt709"
    assert v["color_range"] == "tv"
    assert (v["width"], v["height"]) == ((1920, 1080) if path.name == MOBILE else SIZE)
    assert float(v["start_time"]) == 0 and float(v["duration"]) == n / FPS
    pts = json.loads(
        sp.check_output(
            [
                "ffprobe",
                "-v",
                "error",
                "-select_streams",
                "v:0",
                "-show_packets",
                "-show_entries",
                "packet=pts,dts,duration",
                "-of",
                "json",
                path,
            ]
        )
    )["packets"]
    assert len(pts) == n and [i["dts"] for i in pts] == list(range(-2000, (n - 2) * 1000, 1000))
    assert sorted(i["pts"] for i in pts) == list(range(0, n * 1000, 1000))
    assert all(i["duration"] == 1000 for i in pts)
    with path.open("rb") as f:
        head = f.read(512)
        assert b"moov" in head and b"mdat" not in head


def inspect(path, n):
    v, a = probe(path)
    check_video(path, v, n)
    assert a["codec_name"] == "aac" and a["channels"] == 2 and a["sample_rate"] == "48000"
    assert float(a["start_time"]) == 0 and abs(float(a["duration"]) - n / FPS) <= 0.001
    result = sp.run(
        [
            "ffmpeg",
            "-hide_banner",
            "-nostats",
            "-xerror",
            "-err_detect",
            "explode",
            "-threads",
            "6",
            "-i",
            path,
            "-map",
            "0:v",
            "-map",
            "0:a",
            "-af",
            "ebur128=peak=true:framelog=verbose",
            "-f",
            "null",
            "-",
        ],
        capture_output=True,
        text=True,
        check=True,
    )
    summary = result.stderr.rsplit("Summary:", 1)[1]
    lufs = float(re.search(r"I:\s+(-?[\d.]+) LUFS", summary)[1])
    peak = float(re.search(r"Peak:\s+(-?[\d.]+) dBFS", summary)[1])
    assert peak < 0
    print(
        f"{path.name} · {n} frames · {n / FPS:g} s · {lufs} LUFS · {peak} dBTP · {path.stat().st_size / 1e6:.1f} MB",
        flush=True,
    )
    return {
        "frames": n,
        "duration": n / FPS,
        "width": v["width"],
        "height": v["height"],
        "lufs": lufs,
        "peak": peak,
    }


def mux(work):
    segments = []
    for name, frames in STAGES.items():
        (v,) = probe(work / "edit" / f"{name}.mp4")
        assert int(v["nb_frames"]) == frames and v["codec_name"] == "h264" and v["avg_frame_rate"] == "60/1"
        assert (v["width"], v["height"]) == SIZE and v["time_base"] == "1/60000"
        segments.append(f"file '{name}.mp4'\nduration {frames / FPS:.6f}\n")
    recipe = work / "edit/picture.ffconcat"
    recipe.write_text("ffconcat version 1.0\n" + "".join(segments))
    output = work / "output"
    sp.run(
        [
            "ffmpeg",
            "-v",
            "warning",
            "-y",
            "-f",
            "concat",
            "-safe",
            "1",
            "-i",
            recipe,
            "-i",
            work / "edit/master.wav",
            "-map",
            "0:v",
            "-map",
            "1:a",
            "-c:v",
            "copy",
            "-video_track_timescale",
            "60000",
            "-c:a",
            "aac",
            "-b:a",
            "320k",
            "-ar",
            "48000",
            "-movflags",
            "+faststart",
            "-metadata",
            "title=Nacre Metal  |  Minecraft 26.4",
            output / MASTER,
        ],
        check=True,
    )
    sp.run(
        [
            "ffmpeg",
            "-v",
            "warning",
            "-stats_period",
            "5",
            "-progress",
            work / "edit/1080.progress",
            "-y",
            "-threads",
            "4",
            "-i",
            output / MASTER,
            "-map",
            "0:v",
            "-map",
            "0:a",
            "-map_metadata",
            "-1",
            "-filter_threads",
            "3",
            "-vf",
            "scale=1920:1080:flags=lanczos+accurate_rnd,format=yuv420p",
            "-fps_mode",
            "passthrough",
            "-c:v",
            "libx264",
            "-preset",
            "medium",
            "-crf",
            "17.5",
            "-threads",
            "7",
            "-maxrate",
            "14M",
            "-bufsize",
            "19M",
            "-profile:v",
            "high",
            "-level:v",
            "4.2",
            "-g",
            "120",
            "-force_key_frames",
            "4,22,26,30,34,38,42,46,50,54,58,62",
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
            "-c:a",
            "copy",
            "-movflags",
            "+faststart",
            "-metadata",
            "title=Nacre Metal  |  Minecraft 26.4",
            output / MOBILE,
        ],
        check=True,
    )
    hashes = [
        sp.check_output(
            [
                "ffmpeg",
                "-v",
                "error",
                "-i",
                output / name,
                "-vn",
                "-c:a",
                "copy",
                "-f",
                "hash",
                "-hash",
                "sha256",
                "-",
            ]
        )
        for name in (MASTER, MOBILE)
    ]
    assert hashes[0] == hashes[1]


def excerpt(work, name, offset, frames):
    output = work / "output" / EXCERPTS[name]
    seconds = frames / FPS
    sp.run(
        [
            "ffmpeg",
            "-y",
            "-v",
            "error",
            "-i",
            work / "edit" / f"{name}.mp4",
            "-ss",
            str(offset),
            "-t",
            str(seconds),
            "-i",
            work / "edit/master.wav",
            "-map",
            "0:v",
            "-map",
            "1:a",
            "-c:v",
            "copy",
            "-af",
            f"afade=t=in:d=0.09,afade=t=out:st={seconds - 0.45}:d=0.45",
            "-c:a",
            "aac",
            "-b:a",
            "320k",
            "-movflags",
            "+faststart",
            "-video_track_timescale",
            "60000",
            "-metadata",
            "title=" + output.name.replace("-", " "),
            output.with_suffix(".mp4"),
        ],
        check=True,
    )
    sp.run(
        [
            "ffmpeg",
            "-y",
            "-v",
            "error",
            "-ss",
            {"comparison": "9.6", "mine": "9.55", "revision": "6.0"}[name],
            "-i",
            output.with_suffix(".mp4"),
            "-frames:v",
            "1",
            "-vf",
            "scale=in_color_matrix=bt709:out_color_matrix=bt601:out_range=full,format=yuvj444p",
            "-q:v",
            "1",
            output.with_suffix(".jpg"),
        ],
        check=True,
    )


def export(work, results):
    files = {}
    if results:
        mux(work)
        files = {name: sum(STAGES.values()) for name in [MASTER, MOBILE]}
    offset = 0
    for key, frames in STAGES.items():
        clips = [key] if key in EXCERPTS and (results or key == "mine") else []
        if key == "comparison" and (work / "takes/before").is_dir():
            clips.append("revision")
        for name in clips:
            excerpt(work, name, offset / FPS, frames)
            files[EXCERPTS[name] + ".mp4"] = frames
        offset += frames
    checks = {name: inspect(work / "output" / name, frames) for name, frames in files.items()}
    write(work / "edit/validation.json", checks)
    archive(work, results)
