"""Mix the five original 48 kHz stereo stems on the same clock as the shots."""

import json
import re
import subprocess as sp

from plans import FPS, STAGES

RATE = 48000


def loudness(path):
    result = sp.run(
        [
            "ffmpeg",
            "-nostats",
            "-hide_banner",
            "-i",
            path,
            "-vn",
            "-af",
            "loudnorm=I=-15:TP=-1.4:LRA=18:print_format=json",
            "-f",
            "null",
            "-",
        ],
        capture_output=True,
        text=True,
        check=True,
    )
    return json.loads(re.search(r"\{[^}]+\}", result.stderr).group())


def mix(work, inputs):
    # Source, in, length, timeline position, gain in dB, attack, release, filter.
    sweep = "pan=stereo|c0=c1|c1=c0,asetrate=41100,aresample=48000,lowpass=f=10000"
    tail = "lowpass=f=2400,aecho=0.8:0.8:159|350|588|845|1163|1600:0.55|0.39|0.27|0.18|0.12|0.055"
    # Reprise the opening strings under the footsteps. The rail impact and each
    # spatial change lead the picture slightly, before the score returns on the bridge.
    cues = [
        (0, 0, 38.92, 0, 0, 0.005, 2.11, ""),
        (0, 35.9, 2.4, 36.1, -6, 1.23, 0.95, tail),
        (0, 3.74, 14.69, 35.52, -1.75, 2.15, 1.45, "lowpass=f=4700"),
        (0, 35.60, 20.4, 47.60, 0, 2.44, 0.22, ""),
        (3, 0.61, 6.16, 38.0, 1.6, 0.50, 1.7, ""),
        (4, 0, 16, 33.63, 7.2, 1.8, 0.80, ""),
        (4, 1.1, 6.12, 34.75, 6.0, 0.88, 1.7, ""),
        (3, 4.85, 3.15, 46.59, -8.0, 0.8, 0.50, ""),
        (2, 19.1, 1.96, 49.05, -12, 0.24, 0.38, ""),
        (1, 1.35, 15.9, 0, 5.8, 0.42, 2.2, ""),
        (1, 11, 9.8, 10.7, 12, 1.6, 1.6, ""),
        (2, 7.9, 5.2, 11.85, -12, 0.25, 1, ""),
        (2, 19.1, 1.94, 17.91, -13, 0.23, 0.30, ""),
        (2, 0.77, 1.45, 25.235, 15, 0.15, 0.23, sweep),
        (2, 4.63, 1.65, 29.085, 19.5, 0.20, 0.32, sweep),
        (2, 19.1, 1.98, 33.10, -9, 0.25, 0.23, ""),
        (2, 7.9, 5.3, 48.92, -8.5, 0.25, 1, ""),
        (2, 13.9, 5.18, 52.8, 26, 0.6, 0.7, ""),
        (2, 19.1, 1.98, 57.1, -10.5, 0.22, 0.30, ""),
        (2, 0, 0.65, 61.86, -10, 0.01, 0.28, ""),
    ]
    args = ["ffmpeg", "-y", "-v", "error"]
    for seconds in [56, 24, 22, 8, 16]:
        (source,) = (inputs / "audio").glob(f"music-{seconds}s-*.wav")
        args.extend(["-i", source])
    filters = []
    for j, (src, start, duration, at, db, attack, release, fx) in enumerate(cues):
        extra = "," + fx if fx else ""
        filters.append(
            f"[{src}:a]atrim=start={start}:duration={duration},asetpts=PTS-STARTPTS,"
            f"volume={db}dB,afade=t=in:d={attack},afade=t=out:st={duration - release}:d={release}"
            f"{extra},adelay={round(at * RATE)}S:all=1[c{j}]"
        )
    pads = "".join(f"[c{j}]" for j in range(len(cues)))
    n = sum(STAGES.values()) * RATE // FPS
    filters.append(
        f"{pads}amix=inputs={len(cues)}:duration=longest:normalize=0,highpass=f=25,atrim=end_sample={n}[mix]"
    )
    premix = work / "edit/premix.wav"
    sp.run(
        args + ["-filter_complex", ";".join(filters), "-map", "[mix]", "-acodec", "pcm_f32le", premix],
        check=True,
    )
    values = loudness(premix)
    gain = min(-15 - float(values["input_i"]), -1.55 - float(values["input_tp"]))
    sp.run(
        [
            "ffmpeg",
            "-y",
            "-v",
            "error",
            "-i",
            premix,
            "-af",
            f"volume={gain}dB",
            "-c:a",
            "pcm_s24le",
            work / "edit/master.wav",
        ],
        check=True,
    )
