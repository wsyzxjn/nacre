"""Vanilla build commands run only in the capture client’s private world copy."""

WATER = (0, 0, 300)
NETHER = (160, -2, 123)
SUMMIT = (-493, 94, -759)


def gate(origin=WATER):
    """One gate, reused at the same scale on lava, open water and ice."""
    dx, dy, dz = origin
    c = []

    def fill(x, y, z, x2, y2, z2, kind):
        c.append(f"fill {dx + x} {dy + y} {dz + z} {dx + x2} {dy + y2} {dz + z2} minecraft:{kind}")

    def at(x, y, z, kind):
        c.append(f"setblock {dx + x} {dy + y} {dz + z} minecraft:{kind}")

    def bar(x, y, z, zz, typ):
        fill(x, y, z, x, y, zz, typ)

    red = "red_concrete"
    iron = "polished_blackstone_bricks"
    wood = "stripped_mangrove_log"
    fill(-35, 63, -3, -9, 63, 3, "spruce_planks")
    fill(-36, 63, -5, -32, 63, 5, "spruce_planks")
    for sign in [-1, 1]:
        fill(-35, 63, 3 * sign, -9, 63, 3 * sign, "stripped_spruce_log[axis=x]")
        fill(-34, 64, 3 * sign, -10, 64, 3 * sign, "dark_oak_fence")
        for i, x in enumerate(range(-12, -37, -5)):
            z = 3 * sign
            fill(x, 61, z, x, 64, z, "stripped_dark_oak_log")
            at(x, 65, z, "lantern")
            at(x, 64, z + sign, "spruce_trapdoor[half=top]")
        for x in [-32, -36]:
            fill(x, 61, 5 * sign, x, 64, 5 * sign, "stripped_dark_oak_log")
            at(x, 65, 5 * sign, "lantern")
        for x in [-17, -27]:
            z = 4 * sign
            fill(x, 61, z, x, 64, z, iron)
            fill(x, 65, z, x, 69, z, "dark_oak_fence")
            fill(x, 69, sign * 2, x, 69, sign * 3, "dark_oak_fence")
            at(x, 68, sign * 2, "lantern[hanging=true]")
            at(x, 70, z, "dark_oak_slab")
        # Paired timber piers and stone feet.
        z = 7 * sign
        fill(-61, 55, z - 1, -59, 63, z + 1, iron)
        fill(-61, 64, z - 1, -59, 64, z + 1, "chiseled_polished_blackstone")
        fill(-60, 65, z - 1, -60, 74, z + 1, wood)
        fill(-61, 65, z, -59, 74, z, red)
        for x in [-63, -57]:
            fill(x, 58, z, x, 63, z, iron)
            fill(x, 64, z, x, 68, z, red)
            at(x, 69, z, "polished_blackstone_brick_slab")
        fill(-64, 67, z, -56, 67, z, wood + "[axis=x]")
        fill(-61, 74, z - 1, -59, 74, z + 1, iron)
        at(-58, 67, z, "lantern")
        at(-57, 65, z - sign, "ochre_froglight")
        at(-57, 65, z + sign, "ochre_froglight")
        for shift in (-2, 2):
            at(-59, 63, z + shift, "mangrove_planks")
            at(-59, 64, z + shift, "lantern")
        # Upturned tips and corner pendant lamps.
        for x in [-61, -60, -59]:
            bar(x, 77, 10 * sign, 13 * sign, iron)
            bar(x, 78, 12 * sign, 13 * sign, "polished_blackstone_slab")
        bar(-60, 76, 10 * sign, 12 * sign, red)
        for u in [5, 10]:
            fill(-60, 72, u * sign, -60, 74, u * sign, "dark_oak_fence")
        for u, w in (
            (-46, 12),
            (-50, 9),
            (-55, 15),
            (-65, 11),
            (-69, 5),
            (-74, 4),
            (-79, 8),
            (-82, 13),
            (-88, 11),
            (-92, 6),
            (-95, 3),
        ):
            if origin == SUMMIT and u < -67:
                continue
            material = "polished_blackstone" if origin == NETHER else "mangrove"
            at(u, 63, w * sign, material + "_slab[type=top]")
            at(u, 64, w * sign, "lantern")
    bar(-60, 71, -11, 11, red)
    fill(-60, 72, 0, -60, 74, 0, red)
    fill(-59, 72, -1, -59, 74, 1, "gold_block")
    fill(-58, 72, 0, -58, 74, 0, "chiseled_polished_blackstone")
    bar(-60, 75, -12, 12, red)
    fill(-61, 76, -12, -59, 76, 12, iron)
    bar(-60, 77, -10, 10, "polished_blackstone_slab")
    for z in [-11, -10, -4, -2, 2, 4, 10, 11]:
        at(-60, 70, z, "lantern[hanging=true]")
    for x in (-53, -42, -31):
        for z in (-7, 7):
            at(x, 63, z, "mangrove_planks")
            at(x, 64, z, "lantern")
    return c


def blockpos(x, y, s, under):
    return (131 + s, 65 + y, 79 + x) if under else (-12 + x, 98 + y, 55 - s)


def mine(under):
    cmd = []

    def pos(x, y, s):
        return " ".join(map(str, blockpos(x, y, s, under)))

    def fill(x, y, s, u, v, w, b):
        cmd.append(f"fill {pos(x, y, s)} {pos(u, v, w)} minecraft:{b}")

    def at(x, y, s, b):
        cmd.append(f"setblock {pos(x, y, s)} minecraft:{b}")

    axis = "z" if under else "x"
    across = "north_south" if under else "east_west"
    along = "east_west" if under else "north_south"
    # x is the cross track, s is the approach. The same blind corner exists
    # in both dimensions, rotated by 90 degrees in the Nether.
    if not under:
        fill(-6, -3, -23, 6, 5, -9, "stone")
        fill(-3, 0, -23, 3, 4, -8, "air")
        fill(-4, -1, -23, 4, -1, -9, "andesite")
        for x in (-1, 1):
            fill(3 * x, 0, -23, 3 * x, 3, -8, "tuff")
            fill(3 * x, 0, -20, 3 * x, 2, -19, "cobblestone")
            fill(2 * x, 0, -20, 2 * x, 0, -19, "cobbled_deepslate_slab")
            fill(3 * x, 0, -16, 3 * x, 4, -13, "andesite")
            fill(3 * x, 1, -16, 3 * x, 3, -14, "amethyst_block" if x == 1 else "copper_ore")
            if x == 1:
                fill(3, 1, -16, 3, 2, -14, "crying_obsidian")
                at(2, 0, -15, "amethyst_cluster[facing=up]")
            else:
                at(-2, 0, -16, "soul_lantern")
            at(2 * x, 0, -18, "barrel")
            at(2 * x, 1, -18, "redstone_torch")
            for d in (-22, -17, -12):
                fill(x * 2, 0, d, x * 2, 3, d, "stripped_spruce_log")
                at(x * 2, 0, d, "stone_bricks")
                at(x, 3, d, "spruce_slab[type=top]")
            at(2 * x, 3, -16, "cobweb")
        for s in (-22, -17, -12):
            fill(-2, 4, s, 2, 4, s, "stripped_spruce_log[axis=x]")
        # Cut a stairway into the existing hillside. Leave the canopy and middle distance intact.
        for i in range(7):
            s = -24 - 2 * i
            if i < 4:
                fill(-3, i, s, 3, 15, s + 1, "air")
            fill(-3, i - 1, s, 3, i - 1, s + 1, "grass_block")
            fill(-1, i - 1, s, 1, i - 1, s + 1, "gravel")
            fill(-2, i - 1, s, -2, i - 1, s + 1, "cobblestone")
            fill(2, i - 1, s, 2, i - 1, s + 1, "andesite")
        for d in (-1, 1):
            fill(4 * d, 2, -30, 5 * d, 5, -24, "stone")
            fill(4 * d, 6, -30, 5 * d, 6, -24, "moss_block")
            fill(3 * d, 0, -26, 3 * d, 4, -23, "mossy_cobblestone")
            fill(2 * d, 0, -23, 2 * d, 4, -23, "spruce_log")
            fill(2 * d, 0, -24, 2 * d, 1, -24, "stone_bricks")
            at(2 * d, 2, -24, "lantern")
            fill(3 * d, 5, -24, 6 * d, 7, -21, "cherry_leaves[persistent=true]")
            fill(2 * d, 6, -25, 3 * d, 7, -21, "cherry_leaves[persistent=true]")
            fill(4 * d, 5, -28, 6 * d, 6, -26, "cherry_leaves[persistent=true]")
            at(3 * d, 4, -24, "hanging_roots")
            at(2 * d, 5, -25, "hanging_roots")
        fill(-3, 4, -23, 3, 4, -23, "stripped_spruce_log[axis=x]")
        fill(-3, 5, -23, 3, 5, -23, "moss_block")
        fill(-2, 5, -24, 2, 5, -24, "dark_oak_slab")
        fill(-2, 6, -23, 2, 7, -22, "cherry_leaves[persistent=true]")
        fill(-1, 6, -24, 1, 6, -24, "cherry_leaves[persistent=true]")
        fill(-1, 3, -23, 1, 3, -23, "dark_oak_slab[type=top]")
        fill(-4, 6, -28, -4, 10, -28, "cherry_log")
        fill(-5, 9, -29, -3, 10, -27, "cherry_leaves[persistent=true]")
        fill(-4, 6, -29, -3, 7, -28, "cherry_leaves[persistent=true]")
        fill(-4, 7, -30, -4, 10, -27, "cherry_leaves[persistent=true]")
        fill(-5, 5, -26, -4, 9, -25, "cherry_leaves[persistent=true]")
        fill(-6, 5, -31, -5, 9, -27, "cherry_leaves[persistent=true]")
        fill(3, 6, -26, 6, 8, -23, "cherry_leaves[persistent=true]")
        fill(3, 5, -30, 4, 6, -27, "moss_block")
        fill(3, 4, -27, 4, 6, -27, "cherry_leaves[persistent=true]")
        fill(5, 7, -28, 6, 8, -27, "cherry_leaves[persistent=true]")
        fill(-11, 7, -17, -6, 7, -10, "moss_block")
        fill(-10, 8, -17, -7, 8, -12, "cherry_leaves[persistent=true]")
    # Stone, deepslate and an amethyst seam on either side of the crossover.
    fill(-11, -3, -11, 15, 7, 8, "stone")
    fill(-9, 0, -10, 7, 5, 5, "air")
    fill(-9, -1, -10, 7, -1, 5, "andesite")
    fill(-3, 0, -11, 3, 4, -9, "air")
    fill(-9, 5, -10, 8, 5, 5, "tuff")
    for i, x in enumerate(range(-9, 10, 2)):
        depth = 5 + i % 2
        rock = ["stone", "tuff", "andesite", "stone", "cobblestone"][i % 5]
        if depth < 6 or rock != "stone":
            fill(x, 0, depth, x + 1, 5, 6, rock)
        fill(x, 0, depth - 1, x + 1, i % 3, depth, "cobbled_deepslate")
        if i % 2:
            fill(x, 4, depth - 1, x + 1, 4, depth, "stone")
    fill(-3, 1, 5, -1, 3, 5, "amethyst_block")
    fill(-2, 0, 4, -2, 2, 4, "amethyst_block")
    fill(1, 0, 4, 3, 3, 4, "tuff")
    fill(-1, 0, 4, 0, 2, 4, "stone")
    at(-2, 3, 4, "amethyst_cluster[facing=up]")
    fill(-4, 0, 4, -3, 1, 4, "amethyst_block")
    at(-4, 2, 4, "amethyst_cluster[facing=up]")
    at(2, 2, 4, "gold_ore")
    for a in (-1, 1):
        # Rock stacks around the pool and broken timber braces.
        fill(a * 8, 0, -10, a * 6, 4, -4, "tuff")
        fill(a * 6, 0, -9, a * 5, 3, -6, "stone")
        fill(a * 6, 0, -5, a * 5, 1, -4, "andesite")
        fill(a * 5, 0, -10, a * 4, 4, -8, "stone")
        fill(a * 4, 0, -10, a * 3, 2, -9, "cobblestone")
        fill(a * 4, 0, -9, a * 4, 4, -9, "stripped_spruce_log")
        fill(a * 3, 3, -8, a * 6, 4, -8, "stone")
        fill(a * 5, 4, -7, a * 7, 5, 0, "stone")
        fill(a * 2, 0, -11, a * 2, 3, -11, "spruce_log")
        fill(a * 5, 0, -3, a * 5, 1, -2, "cobbled_deepslate")
        at(a * 4, 0, -4, "cobbled_deepslate_slab")
        fill(a * 4, 2, -5, a * 4, 4, -5, "iron_chain[axis=y]")
        at(a * 4, 1, -5, "iron_chain[axis=y]")
        for y, thickness in [(4, "base"), (3, "frustum"), (2, "tip")]:
            at(a * 5, y, -2, f"pointed_dripstone[vertical_direction=down,thickness={thickness}]")
        at(a * 4, 4, -3, "pointed_dripstone[vertical_direction=down,thickness=tip]")
        at(a * 6, 3, -1, "cobweb")
        at(a, 0, -4, "stone_button[face=floor]")
        at(a * 2, 0, -1, "gravel")
        at(a * 3, 0, -2, "cobbled_deepslate_slab")
        fill(a * 3, -1, -4, a * 2, -1, -6, "water")
        fill(a * 4, 0, -2, a * 4, 1, -2, "barrel[facing=up]")
        fill(a * 4, 0, -8, a * 4, 2, -7, "amethyst_block" if a == -1 else "copper_ore")
        if a == -1:
            fill(-4, 0, -7, -4, 2, -7, "crying_obsidian")
            fill(-4, -1, -6, -3, -1, -6, "crying_obsidian")
            at(-3, 1, -8, "crying_obsidian")
        else:
            fill(3, 0, -9, 4, 0, -7, "prismarine_bricks")
            at(4, 1, -7, "soul_torch")
        at(a * 3, 0, -7, "amethyst_cluster[facing=up]" if a == -1 else "gravel")
        # Fence posts project long moving shadows across the rail bed.
        fill(a * 5, 0, 0, a * 5, 4, 0, "spruce_log")
        fill(a * 3, 0, 0, a * 3, 4, 0, "stripped_spruce_log")
        at(a * 3, 0, 0, "chiseled_stone_bricks")
        at(a * 3, 4, 0, "spruce_planks")
        at(a * 4, 0, 0, "chiseled_stone_bricks")
        fill(a * 4, 1, 0, a * 4, 4, 0, "iron_bars")
        at(a * 2, 0, 0, "polished_deepslate_wall")
        fill(a * 2, 1, 0, a * 2, 2, 0, "dark_oak_fence")
        at(a * 2, 4, 0, "spruce_planks")
        at(a * 2, 3, 0, "iron_chain[axis=y]")
        fill(a, 0, 0, a, 1, 0, "dark_oak_fence")
        fill(a, 3, 0, a, 4, 0, "iron_chain[axis=y]")
    fill(-5, 5, 0, 5, 5, 0, f"stripped_spruce_log[axis={axis}]")
    fill(-3, 4, -1, -2, 4, -1, "cobweb")
    fill(1, 4, 1, 2, 4, 1, "cobweb")
    fill(0, 0, -10 if under else -22, 0, 0, 0, f"rail[shape={along}]")
    fill(4, 0, 1, 15, 3, 3, "air")
    fill(4, 0, 4, 15, 3, 4, "air")
    fill(4, -1, 1, 15, -1, 4, "deepslate_tiles")
    fill(4, 0, 0, 14, 4, 0, "deepslate_bricks")
    fill(4, 0, 5, 14, 4, 5, "deepslate_bricks")
    for x in (5, 9, 13):
        for s in (1, 4):
            fill(x, 0, s, x, 3, s, "polished_blackstone_bricks")
            at(x, 0, s, "chiseled_polished_blackstone")
        fill(x, 3, 1, x, 3, 4, "cracked_polished_blackstone_bricks")
    for x, s in [(4, 5), (6, 0), (8, 5), (11, 0), (13, 5)]:
        fill(x, 0, s, x, 2, s, "crying_obsidian")
    fill(7, 0, 5, 7, 1, 5, "amethyst_block")
    fill(6, 0, 4, 7, 0, 4, "crying_obsidian")
    at(7, 1, 4, "amethyst_cluster[facing=up]")
    fill(10, 0, 1, 11, 0, 1, "crying_obsidian")
    at(10, 1, 1, "amethyst_cluster[facing=up]")
    at(7, 2, 5, "amethyst_cluster[facing=up]")
    if under:
        # Open a gap in the cliff and lay a suspended bridge over the lava.
        fill(15, 0, -2, 29, 8, 6, "air")
        cmd.extend(
            [
                "fill 102 106 123 104 108 125 minecraft:basalt",
                "fill 102 89 123 104 105 125 minecraft:air replace minecraft:lava",
                "fill 81 54 103 97 89 143 minecraft:air",
                "fill 98 54 103 112 89 143 minecraft:air",
                "fill 113 57 110 128 81 141 minecraft:air",
                "fill 78 55 103 122 61 143 minecraft:lava",
                "fill 86 61 111 88 91 113 minecraft:lava",
                "fill 86 61 134 88 91 136 minecraft:lava",
                "fill 94 61 103 96 97 105 minecraft:lava",
                "fill 99 61 139 102 92 142 minecraft:lava",
                "fill 105 55 109 106 102 109 minecraft:lava",
                "fill 108 54 107 108 106 107 minecraft:lava",
                "fill 107 55 138 108 103 140 minecraft:lava",
                "fill 113 56 135 113 102 135 minecraft:lava",
                "fill 117 50 103 119 106 105 minecraft:lava",
            ]
        )
        # Break up the shores and the mouths of the falls with basalt columns.
        for side in (-1, 1):
            for i, (u, w, h) in enumerate(
                [
                    (89, 12, 10),
                    (90, 9, 6),
                    (92, 10, 8),
                    (96, 14, 13),
                    (97, 12, 4),
                    (101, 14, 6),
                    (105, 12, 4),
                    (107, 14, 3),
                    (110, 11, 2),
                    (113, 13, 6),
                    (116, 10, 3),
                    (117, 12, 2),
                ]
            ):
                v = 123 + w * side
                stone = "basalt" if i % 3 else "blackstone"
                cmd.append(f"fill {u} 60 {v} {u + 1} {61 + h} {v + side} minecraft:{stone}")
                cmd.append(f"setblock {u + 1} {62 + h} {v} minecraft:magma_block")
        cmd.extend(gate(NETHER))
        fill(15, -1, 0, 32, -1, 4, "cracked_polished_blackstone_bricks")
        for s in (0, 4):
            fill(15, 0, s, 32, 0, s, "polished_blackstone_wall")
            for x in (15, 20, 25, 30):
                fill(x, -6, s, x, 1, s, "blackstone")
                at(x, 2, s, "lantern")
    else:
        fill(15, 0, 1, 17, 3, 4, "deepslate_bricks")
    fill(-9, 0, 2, 32 if under else 14, 0, 2, f"rail[shape={across}]")
    spawn = blockpos(1, 0, 2, under)
    place = f"{spawn[0] + 0.5} {spawn[1] + 0.06} {spawn[2] + 0.5}"
    cmd.extend(
        [
            "kill @e[type=minecraft:item]",
            "kill @e[type=minecraft:minecart]",
            f"summon minecraft:minecart {place} {{NoGravity:1b,Invulnerable:1b}}",
            f'summon minecraft:item {place} {{Item:{{id:"minecraft:lantern",count:1}},NoGravity:1b,Invulnerable:1b,PickupDelay:32767s}}',
            "gamemode creative",
            "clear @s",
            "item replace entity @s weapon.mainhand with minecraft:iron_pickaxe",
            "item replace entity @s weapon.offhand with minecraft:soul_lantern",
            "tick freeze",
        ]
    )
    return ["tick unfreeze", "gamemode spectator"] + cmd


def winter():
    # A frozen pool set into the hillside. Never carve the mountains beyond the sill.
    shift, height, v = SUMMIT

    def xyz(x, y, z):
        return f"{x + shift} {y + height} {z + v}"

    def box(x, y, z, u, w, d, block):
        base.append(f"fill {xyz(x, y, z)} {xyz(u, w, d)} minecraft:{block}")

    base = []
    box(-66, 47, -15, -32, 62, 15, "stone")
    box(-67, 63, -15, -32, 63, 15, "snow_block")
    box(-63, 63, -3, -37, 63, 3, "packed_ice")
    box(-60, 63, -4, -42, 63, 4, "blue_ice")
    for s in [-1, 1]:
        for x, d, w, y in [
            (-44, 6, 5, 1),
            (-53, 8, 2, 1),
            (-55, 6, 3, 2),
            (-46, 12, 4, 3),
            (-53, 11, 6, 2),
            (-63, 9, 4, 3),
            (-64, 5, 2, 1),
            (-66, 10, 6, 3),
        ]:
            box(x, 63, s * d, x + w, 62 + y, s * (d + w), "stone")
            box(x, 63 + y, s * d, x + w, 63 + y, s * (d + w), "snow_block")
        for x, d, h in [(-48, 9, 8), (-56, 12, 10), (-63, 12, 6), (-43, 10, 12)]:
            z = s * d
            box(x, 63, z, x, 63 + h, z, "spruce_log")
            for y, r in [(h - 5, 2), (h - 4, 1), (h - 3, 2), (h - 2, 1), (h - 1, 1), (h, 0)]:
                box(x - r, 64 + y, z - r, x + r, 64 + y, z + r, "spruce_leaves[persistent=true]")
                if r == 2 or r == 0:
                    box(x - r, 65 + y, z - r, x + r, 65 + y, z + r, "snow")
        for x, u, d in [(-64, -60, 2), (-61, -54, 5), (-53, -51, 4), (-49, -46, 5), (-40, -39, 4)]:
            box(x, 63, d * s, u, 63, (d + 1) * s, "packed_ice")
    return base + gate(SUMMIT)
