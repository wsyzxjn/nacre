# Runs only inside disposable Minescript clients created by capture.py
import json
import time
import traceback
from pathlib import Path

import minescript as m
from java import JavaClass, eval_pyjinn_script

out = Path(__file__).resolve().parents[2]
plan = json.loads((out / "plan.json").read_text())
mc = JavaClass("net.minecraft.client.Minecraft").getInstance()
Sys = JavaClass("java.lang.System")
states = {"done": False, "shots": {}}


def save():
    (out / "progress.json").write_text(json.dumps(states, indent=1))


def cmd(s, w=0.13):
    m.execute("/" + s)
    time.sleep(w)


def java(body):
    with eval_pyjinn_script('mc=JavaClass("net.minecraft.client.Minecraft").getInstance()\n' + body):
        time.sleep(0.17)


def go(k):
    name = k["id"]
    states["last"] = name
    save()
    p = list(map(float, (out / (name + ".path")).read_text().splitlines()[1].split()))
    x, y, z, yaw, pitch = k.get("anchor", p)
    dim = k.get("dim", "overworld")
    cmd("weather " + k.get("weather", "clear"))
    cmd("time set " + str(k["sun"]))
    tp = f"execute in minecraft:{dim} run tp @s {x:.4f} {y - 1.62:.4f} {z:.4f} {yaw:.4f} {pitch:.4f}"
    cmd(tp, 0.7)
    cmd(tp, 0.16)
    for command in k.get("pre", []):
        cmd(command, k.get("delay", 0.1))
    mc.getFramerateLimitTracker().onInputReceived()
    time.sleep(k.get("wait", 3))
    if not mc.gui.hud.isHidden():
        java("mc.schedule(lambda:mc.gui.hud.toggle())")
    wi = m.world_info()
    states["shots"][name] = {
        "near": int(mc.options.getEffectiveRenderDistance()),
        "game": wi.game_ticks,
        "day": wi.day_ticks,
        "dim": wi.dimension,
        "pos": m.player_position(),
        "hud": bool(mc.gui.hud.isHidden()),
    }
    save()
    Sys.setProperty("preview.go", name)
    end = time.monotonic() + k.get("timeout", 260)
    while not (out / (name + ".done")).exists():
        if time.monotonic() > end:
            raise RuntimeError(name + " timed out")
        time.sleep(0.1)
    states["shots"][name]["count"] = int((out / (name + ".done")).read_text())
    states["shots"][name]["endTick"] = m.world_info().game_ticks
    save()


try:
    time.sleep(1)
    for line in [
        "tick unfreeze",
        "gamemode spectator",
        "gamerule advance_time false",
        "gamerule advance_weather false",
        "gamerule random_tick_speed 0",
        "gamerule send_command_feedback false",
        "gamerule spawn_mobs false",
        "weather clear",
        "kill @e[type=!minecraft:player]",
        "effect clear @s",
        "time set 4000",
    ]:
        if line.startswith("kill ") and (out / "suite.json").exists():
            continue
        cmd(line)
    w = mc.getWindow()
    states.update(
        width=int(w.getWidth()),
        height=int(w.getHeight()),
        fov=int(mc.options.fov().get()),
        active=bool(w.isFocused()),
    )
    if plan["backend"] == "nacre":
        states["lod"] = str(JavaClass("dev.nacre.distant.DistantConfig").current())
        states["scale"] = float(JavaClass("dev.nacre.metal.DisplayOptions").scale())
        states["profile"] = str(JavaClass("dev.nacre.VisualOptions").current())
    save()
    for shot in plan["shots"]:
        go(shot)
    states["done"] = True
except Exception:
    states["error"] = traceback.format_exc()
    raise
finally:
    save()
    eval_pyjinn_script(
        'mc=JavaClass("net.minecraft.client.Minecraft").getInstance()\nmc.schedule(lambda:mc.stop())'
    )
