package dev.nacre;

import dev.nacre.distant.DistantStyleTable;
import dev.nacre.distant.DistantTile;
import dev.nacre.distant.DistantTileMesher;
import dev.nacre.distant.SeedGenProgram;
import dev.nacre.distant.TilePos;
import dev.nacre.metal.MetalTestSupport;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.function.IntPredicate;
import java.util.stream.IntStream;
import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterLists;
import net.minecraft.world.level.biome.TheEndBiomeSource;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Compares terrain that Nacre generates from a seed with what vanilla has in the same place. */
class SeedGenTerrainTest {
    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final long SEED = 123456789L;
    private static final List<ResourceKey<NoiseGeneratorSettings>> DIMENSIONS =
            List.of(NoiseGeneratorSettings.OVERWORLD, NoiseGeneratorSettings.NETHER, NoiseGeneratorSettings.END);
    // The numbers that styles have in programs that are compiled without a client.
    private static final int FIRST_LEAVES = 400;
    private static final int MAX_QUADS = 16384;

    private static HolderLookup.Provider worlds;

    private record World(int mode, NoiseGeneratorSettings settings, NoiseBasedChunkGenerator generator, RandomState state,
                         LevelHeightAccessor height) {
        static World of(int mode) {
            var settings = worlds.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(DIMENSIONS.get(mode));
            var presets = worlds.lookupOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST);
            BiomeSource biomes = mode == SeedGenProgram.MODE_END ? TheEndBiomeSource.create(worlds.lookupOrThrow(Registries.BIOME))
                    : MultiNoiseBiomeSource.createFromPreset(presets.getOrThrow(mode == SeedGenProgram.MODE_NETHER
                            ? MultiNoiseBiomeSourceParameterLists.NETHER : MultiNoiseBiomeSourceParameterLists.OVERWORLD));
            var shape = settings.value().noiseSettings();
            return new World(mode, settings.value(), new NoiseBasedChunkGenerator(biomes, settings),
                    RandomState.createForTesting(worlds.lookupOrThrow(Registries.NOISE), SEED, settings.value()),
                    LevelHeightAccessor.create(shape.minY(), shape.height()));
        }

        SeedGenProgram compile(NoiseGeneratorSettings settings) {
            return SeedGenCompiler.compileForTesting("test", settings, generator.getBiomeSource(), state, mode, height.getMinY(),
                    height.getMinY() + height.getHeight(), mode != SeedGenProgram.MODE_NETHER);
        }

        int ground(int x, int z) {
            return generator.getBaseColumn(x, z, height, state).findTopSolidBlockY();
        }
    }

    /** What can be seen of a generated tile. Walls are blocks at its western and eastern edge. */
    private record Tile(int[] ground, boolean[] water, boolean[][] west, boolean[][] east, BitSet floors, ByteBuffer opaqueQuads) {}

    /** Blocks by the number of their style. */
    private static final class Looks {
        final DistantStyleTable styles = new DistantStyleTable();

        int of(BlockState state) {
            byte kind = state.getBlock() instanceof LeavesBlock ? DistantStyleTable.CLASS_LEAVES : DistantStyleTable.CLASS_OPAQUE;
            var face = new DistantStyleTable.FaceSpec(1, 0);
            return styles.registerStyle(state.getBlock().toString(), new DistantStyleTable.StyleSpec(
                    new DistantStyleTable.FaceSpec[]{face, face, face, face, face, face}, 0xFFFFFF, 0, kind, (byte) 0, true));
        }
    }

    @BeforeAll static void start() {
        worlds = VanillaRegistries.createWorldLookup();
    }

    private static ByteBuffer buffer(int bytes) {
        return ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
    }

    private static Tile[] generate(SeedGenProgram program, long[] keys) {
        String shaders = MetalTestSupport.requireWorldShader();
        ByteBuffer code = program.packProgramBuffer(), jobs = buffer(keys.length * SeedGenProgram.TILE_JOB_BYTES);
        ByteBuffer octaves = buffer(keys.length * program.octaves.length * 8), results = buffer(keys.length * 24);
        program.packBatch(keys, keys.length, jobs, octaves);
        int size = DistantTileMesher.PREFIX_BYTES + MAX_QUADS * DistantTileMesher.QUAD_BYTES;
        ByteBuffer meshes = buffer(keys.length * size);
        SeedGenProgram.runStandalone(shaders, code, code.remaining(), null, 0, null, 0, null, jobs, keys.length, octaves, octaves.remaining(),
                results, meshes, meshes.capacity());
        return IntStream.range(0, keys.length).mapToObj(i -> read(meshes, i * size + DistantTileMesher.PREFIX_BYTES,
                results.getInt(i * 24 + 8), results.getInt(i * 24 + 12))).toArray(Tile[]::new);
    }

    private static Tile read(ByteBuffer quads, int start, int opaque, int fluid) {
        Tile tile = new Tile(new int[TilePos.AREA], new boolean[TilePos.AREA], new boolean[TilePos.SIDE][512],
                new boolean[TilePos.SIDE][512], new BitSet(), quads.slice(start, opaque * 8).order(quads.order()));
        Arrays.fill(tile.ground, DistantTile.NO_Y);
        for (int i = 0; i < opaque + fluid; ++i) {
            int low = quads.getInt(start + i * 8), high = quads.getInt(start + i * 8 + 4);
            int x = low & 31, z = low >>> 5 & 31, y = TilePos.decodeWorldY(low >>> 10), face = low >>> 22 & 7;
            int width = (low >>> 25 & 31) + 1, length = (high & 31) + 1;
            if ((high >>> 5 & 0x3FFF) >= FIRST_LEAVES) continue;
            if (face <= 1) {
                for (int col = 0; col < width * length; ++col) {
                    int at = TilePos.columnIndex(x + col % width, z + col / width);
                    if (i >= opaque) tile.water[at] = true;
                    else {
                        if (face == 1) tile.ground[at] = Math.max(tile.ground[at], y);
                        // A top face lies above its block, a ceiling below it.
                        tile.floors.flip((y + face + 64) * TilePos.AREA + at);
                    }
                }
            } else if (face == 4 && x == 0 || face == 5 && x == TilePos.SIDE - 1) {
                for (int d = 0; d < width; ++d)
                    Arrays.fill((face == 4 ? tile.west : tile.east)[z + d], Math.max(0, y + 64), Math.min(512, y + length + 64), true);
            }
        }
        return tile;
    }

    private static long tileAt(int lod, int x, int z) {
        return TilePos.pack(lod, Math.floorDiv(x, TilePos.SIDE << lod), Math.floorDiv(z, TilePos.SIDE << lod));
    }

    @Test void fourBlockCrownsStandOnSingleBlockTrunks() {
        World world = World.of(SeedGenProgram.MODE_OVERWORLD);
        var random = new Random(37);
        long[] keys = IntStream.range(0, 16).mapToLong(i -> tileAt(2, random.nextInt(-20000, 20000), random.nextInt(-20000, 20000))).toArray();
        int gpu = 0, cpu = 0;
        for (Tile tile : generate(world.compile(world.settings), keys))
            gpu += checkTrunks(tile.opaqueQuads, style -> style >= FIRST_LEAVES && style < 500);
        var looks = new Looks();
        var generator = new SeedGenCpu(world.generator, world.state, world.mode, -64, 320, true, looks::of, biome -> 0);
        var scratch = new DistantTileMesher.Scratch();
        for (long key : keys) {
            var mesh = DistantTileMesher.mesh(key, generator.generateTile(key).copy(), null, looks.styles, scratch, true);
            ByteBuffer bytes = ByteBuffer.wrap(mesh.bytes()).order(ByteOrder.nativeOrder());
            cpu += checkTrunks(bytes.slice(DistantTileMesher.PREFIX_BYTES, mesh.opaqueCount() * 8).order(bytes.order()), looks.styles::isLeaves);
        }
        assertTrue(gpu > 0 && cpu > 0);
    }

    // At stride four each raised canopy represents a tree. Read the actual ground, leaf undersides and trunk walls.
    private static int checkTrunks(ByteBuffer quads, IntPredicate leaves) {
        int[] bottom = new int[TilePos.AREA], ground = new int[TilePos.AREA], walls = new int[TilePos.AREA];
        Arrays.fill(bottom, DistantTile.NO_Y);
        Arrays.fill(ground, DistantTile.NO_Y);
        for (int i = 0; i < quads.remaining(); i += 8) {
            int lo = quads.getInt(i), hi = quads.getInt(i + 4);
            int col = lo & 1023, face = lo >>> 22 & 7, y = TilePos.decodeWorldY(lo >>> 10);
            int w = (lo >>> 25 & 31) + 1, h = (hi & 31) + 1;
            if (face < 2) {
                if (face == 0 && !leaves.test(hi >>> 5 & 0x3FFF)) continue;
                for (int j = 0; j < w * h; ++j) {
                    int at = col + j % w + j / w * TilePos.SIDE;
                    if (face == 0) bottom[at] = y;
                    else if (y < bottom[at]) ground[at] = Math.max(ground[at], y);
                }
            } else if ((hi & DistantTileMesher.TRUNK_BIT) != 0) {
                assertEquals(1, w);
                assertEquals(ground[col] + 1, y);
                assertEquals(bottom[col], y + h);
                walls[col] |= 1 << face;
            }
        }
        int raised = 0;
        for (int col = 0; col < TilePos.AREA; ++col) {
            if (bottom[col] == DistantTile.NO_Y) continue;
            assertNotEquals(DistantTile.NO_Y, ground[col]);
            if (bottom[col] > ground[col] + 1) {
                assertEquals(0b111100, walls[col], "Unsupported crown in column " + col);
                ++raised;
            }
        }
        return raised;
    }

    @Test void densityFunctionsMatchVanillaInEveryDimension() {
        int points = 128;
        var random = new Random(7);
        int[][] places = new int[points][];
        // On the corners of density cells, between which the generator interpolates on its own, and as far away as one can get.
        for (int i = 0; i < points; ++i) {
            int reach = i % 2 == 0 ? 1000 : 1_870_000;
            places[i] = new int[]{random.nextInt(-reach, reach) * 16, random.nextInt(-6, 34) * 8, random.nextInt(-reach, reach) * 16};
        }
        for (int mode = 0; mode < DIMENSIONS.size(); ++mode) {
            World world = World.of(mode);
            NoiseRouter router = world.settings.noiseRouter();
            Map<String, DensityFunction> functions = new TreeMap<>();
            String own = List.of("overworld/", "nether/", "end/").get(mode);
            worlds.lookupOrThrow(Registries.DENSITY_FUNCTION).listElements()
                    .filter(holder -> holder.key().identifier().getPath().startsWith(own))
                    .forEach(holder -> functions.put(holder.key().identifier().getPath(), holder.value()));
            functions.put("temperature", router.temperature());
            functions.put("vegetation", router.vegetation());
            functions.put("final density", router.finalDensity());
            var samplers = world.state.samplersWithContext(SamplerContext.EMPTY_UNCACHED);
            functions.forEach((name, function) -> {
                var changed = new NoiseRouter(router.temperature(), router.vegetation(), router.continents(), router.erosion(), router.depth(),
                        router.ridges(), router.chunkSurfaceLevel(), function);
                var settings = world.settings;
                SeedGenProgram program = world.compile(new NoiseGeneratorSettings(settings.noiseSettings(), settings.defaultFluid(), changed,
                        settings.materialRule(), settings.spawnTarget(), settings.seaLevel(), settings.disableMobGeneration(), settings.aquifers(),
                        settings.useLegacyRandomSource(), settings.debugFunctions()));
                assertNotNull(program, name);
                ByteBuffer found = evaluate(program, places);
                for (int i = 0; i < points; ++i) {
                    float expected = samplers.get(function).sampleValue(places[i][0], places[i][1], places[i][2]);
                    assertEquals(expected, found.getFloat(i * 48 + 4), 0.002f + 0.001f * Math.abs(expected),
                            name + " at " + Arrays.toString(places[i]));
                }
            });
        }
    }

    private static ByteBuffer evaluate(SeedGenProgram program, int[][] places) {
        String shaders = MetalTestSupport.requireWorldShader();
        ByteBuffer code = program.packProgramBuffer(), in = buffer(places.length * 16), out = buffer(places.length * 48);
        ByteBuffer octaves = buffer(places.length * program.octaves.length * 8);
        for (int i = 0; i < places.length; ++i) {
            int x = places[i][0], z = places[i][2];
            in.putInt(x).putInt(places[i][1]).putInt(z).putInt(i * program.octaves.length);
            for (var octave : program.octaves) {
                boolean turned = (octave.flags() & SeedGenProgram.OctaveMeta.FLAG_SHIFT_B) != 0;
                octaves.putFloat(SeedGenProgram.wrap256(SeedGenProgram.wrapMc((turned ? z : x) * octave.freqXZ()) + octave.offsetX()));
                octaves.putFloat(SeedGenProgram.wrap256(SeedGenProgram.wrapMc((turned ? x : z) * octave.freqXZ())
                        + (turned ? octave.offsetY() : octave.offsetZ())));
            }
        }
        SeedGenProgram.runStandalone(shaders, code, code.remaining(), in.flip(), places.length, octaves.flip(), octaves.remaining(), out,
                null, 0, null, 0, null, null, 0);
        return out;
    }

    @Test void clayBandsUseTheEntireWorldPaletteAndItsNoise() {
        World world = World.of(SeedGenProgram.MODE_OVERWORLD);
        var program = world.compile(world.settings);
        var system = world.state.materialSystem();
        var badlands = worlds.lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.BADLANDS);
        var reference = new MaterialRuleContext(system, world.state, new DensityVolume(1, 1, 1, 0, 0, 0),
                world.state.samplersWithContext(SamplerContext.EMPTY_UNCACHED), (x, y, z) -> badlands,
                world.generator.getBiomeSource().possibleBiomes());
        assertEquals(system.clayBands.length, program.clayBands.length);
        var random = new Random(13);
        int[][] places = IntStream.range(world.height.getMinY(), world.height.getMinY() + world.height.getHeight())
                .mapToObj(y -> new int[]{random.nextInt(-20000, 20000), y, random.nextInt(-20000, 20000)}).toArray(int[][]::new);
        ByteBuffer output = evaluate(program, places);
        for (int i = 0; i < places.length; ++i) {
            int[] point = places[i];
            int style = output.getInt(i * 48 + 40);
            int band = Arrays.binarySearch(program.clayBands, style);
            assertTrue(band >= 0);
            assertEquals(reference.getBand(point[0], point[1], point[2]), system.clayBands[band], Arrays.toString(point));
        }
    }

    @Test void groundAndWaterMatchVanillaOnEveryLevel() {
        World world = World.of(SeedGenProgram.MODE_OVERWORLD);
        SeedGenProgram program = world.compile(world.settings);
        int[][] places = {{0, 0}, {3000, -7000}, {-12000, 5000}, {20000, 20000}};
        for (int lod : new int[]{0, 1, 2, 4, 6}) {
            long[] keys = Arrays.stream(places).mapToLong(place -> tileAt(lod, place[0], place[1])).toArray();
            Tile[] tiles = generate(program, keys);
            int[] truth = IntStream.range(0, keys.length * TilePos.AREA).parallel().map(i -> {
                long key = keys[i / TilePos.AREA];
                return world.ground(TilePos.x(key) * TilePos.SIDE + i % 32 << lod, TilePos.z(key) * TilePos.SIDE + i / 32 % 32 << lod);
            }).toArray();
            int columns = 0, sum = 0, far = 0, wrongWater = 0;
            for (int i = 0; i < truth.length; ++i) {
                Tile tile = tiles[i / TilePos.AREA];
                int ground = tile.ground[i % TilePos.AREA];
                if (tile.water[i % TilePos.AREA] != (truth[i] < world.settings.seaLevel() - 1)) ++wrongWater;
                if (ground == DistantTile.NO_Y) continue; // Below a crown that hides it.
                ++columns;
                sum += Math.abs(ground - truth[i]);
                if (Math.abs(ground - truth[i]) > 8) ++far;
            }
            String level = "level " + lod + ", " + columns + " columns";
            assertTrue(columns > truth.length / 3, level);
            assertTrue(sum < 0.6 * columns, level + " are off by " + sum + " blocks");
            assertTrue(far < 0.02 * columns, level + ", " + far + " far off");
            assertTrue(wrongWater < 0.03 * truth.length, level + ", " + wrongWater + " with water on land or the other way round");
        }
    }

    @Test void netherCavernsAndEndIslandsMatchVanillaBetweenDensitySamples() {
        for (int mode : new int[]{SeedGenProgram.MODE_NETHER, SeedGenProgram.MODE_END}) {
            World world = World.of(mode);
            SeedGenProgram program = world.compile(world.settings);
            var random = new Random(41);
            for (int lod : new int[]{0, 1, 2, 4}) {
                long[] keys = IntStream.range(0, 12).mapToLong(i ->
                        tileAt(lod, random.nextInt(-12000, 12000), random.nextInt(-12000, 12000))).toArray();
                Tile[] tiles = generate(program, keys);
                int wrong = 0, total = 0, missedColumns = 0;
                for (int i = 0; i < keys.length; ++i) {
                    for (int col = 0; col < TilePos.AREA; col += 7) {
                        int x = (TilePos.x(keys[i]) * TilePos.SIDE + col % TilePos.SIDE) << lod;
                        int z = (TilePos.z(keys[i]) * TilePos.SIDE + col / TilePos.SIDE) << lod;
                        var truth = world.generator.getBaseColumn(x, z, world.height, world.state);
                        // Scan from above because the mesher omits the underside at the bottom of the dimension.
                        boolean solid = false, expected = false, present = false;
                        for (int y = program.maxY - 1; y >= program.minY; --y) {
                            solid ^= tiles[i].floors.get((y + 1 + 64) * TilePos.AREA + col);
                            present |= solid;
                            expected |= truth.isSolid(y);
                            if (solid != truth.isSolid(y)) ++wrong;
                            ++total;
                        }
                        if (present != expected) ++missedColumns;
                    }
                }
                String where = DIMENSIONS.get(mode) + " level " + lod;
                // More than four disjoint floors cannot be represented by a tile column.
                assertTrue(wrong < total * 0.006, where + ": " + wrong + " of " + total + " blocks differ");
                assertTrue(missedColumns <= 2, where + ": " + missedColumns + " columns changed between solid and void");
            }
        }
    }

    @Test void levelsMeetWithoutGaps() {
        World world = World.of(SeedGenProgram.MODE_OVERWORLD);
        SeedGenProgram program = world.compile(world.settings);
        int[][] places = {{0, 0}, {3000, -7000}, {-12000, 5000}, {20000, 20000}, {-3000, -21000}, {9000, 1000}, {5000, 5000}, {-7000, -7000}};
        for (int lod = 0; lod < 6; ++lod) {
            long[] keys = new long[places.length * 3];
            for (int i = 0; i < places.length; ++i) {
                long coarse = keys[i * 3] = tileAt(lod + 1, places[i][0], places[i][1]);
                keys[i * 3 + 1] = TilePos.pack(lod, TilePos.x(coarse) * 2 + 2, TilePos.z(coarse) * 2);
                keys[i * 3 + 2] = TilePos.pack(lod, TilePos.x(coarse) * 2 + 2, TilePos.z(coarse) * 2 + 1);
            }
            Tile[] tiles = generate(program, keys);
            int open = 0, steps = 0;
            for (int i = 0; i < places.length * 2 * TilePos.SIDE; ++i) {
                int place = i / (2 * TilePos.SIDE), z = i % (2 * TilePos.SIDE);
                Tile coarse = tiles[place * 3], fine = tiles[place * 3 + 1 + z / TilePos.SIDE];
                int near = fine.ground[TilePos.columnIndex(0, z % TilePos.SIDE)], far = coarse.ground[TilePos.columnIndex(TilePos.SIDE - 1, z / 2)];
                if (near == DistantTile.NO_Y || far == DistantTile.NO_Y) continue;
                boolean[] wall = near > far ? fine.west[z % TilePos.SIDE] : coarse.east[z / 2];
                for (int y = Math.min(near, far) + 1; y <= Math.max(near, far); ++y, ++steps) if (!wall[y + 64]) ++open;
            }
            assertTrue(open <= 0.1 * steps, "Between level " + lod + " and the next one " + open + " of " + steps + " blocks are open");
        }
    }

    @Test void theCpuGeneratorMatchesVanillaInEveryDimension() {
        for (int mode = 0; mode < DIMENSIONS.size(); ++mode) {
            World world = World.of(mode);
            Looks looks = new Looks();
            var generator = new SeedGenCpu(world.generator, world.state, mode, world.height.getMinY(),
                    world.height.getMinY() + world.height.getHeight(), mode != SeedGenProgram.MODE_NETHER, looks::of, biome -> 0);
            for (int lod : new int[]{0, 2, 5}) {
                long key = tileAt(lod, 3000, -7000);
                DistantTile tile = generator.generateTile(key);
                assertTrue(tile.isComplete());
                int compared = 0, wrong = 0;
                for (int col = 0; col < TilePos.AREA; ++col) {
                    var truth = world.generator.getBaseColumn(TilePos.x(key) * TilePos.SIDE + col % 32 << lod,
                            TilePos.z(key) * TilePos.SIDE + col / 32 << lod, world.height, world.state);
                    boolean same = true;
                    if (mode == SeedGenProgram.MODE_OVERWORLD) {
                        int ground = tile.spanCount(col) > 1 && tile.spanSkyLight(col, 0) == 0 ? 1 : 0;
                        if (tile.spanTopStyle(col, ground) == looks.of(Blocks.SNOW.defaultBlockState())) continue;
                        same = tile.spanMaxY(col, ground) == truth.findTopSolidBlockY();
                    } else {
                        for (int y = world.height.getMinY(); y < world.height.getMinY() + world.height.getHeight(); ++y) {
                            boolean solid = false;
                            for (int span = 0; span < tile.spanCount(col); ++span)
                                solid |= y >= tile.spanMinY(col, span) && y <= tile.spanMaxY(col, span);
                            same &= solid == truth.isSolid(y);
                        }
                    }
                    ++compared;
                    if (!same) ++wrong;
                }
                // Columns of the Nether with more floors than a tile can hold lose some.
                assertTrue(compared > TilePos.AREA / 2 && wrong < 0.05 * compared,
                        DIMENSIONS.get(mode).identifier() + " level " + lod + ": " + wrong + " of " + compared + " columns differ");
            }
        }
    }

    @Test void generatedWoodsCloseUpLikeExploredOnes() {
        World world = World.of(SeedGenProgram.MODE_OVERWORLD);
        Looks looks = new Looks();
        var generator = new SeedGenCpu(world.generator, world.state, SeedGenProgram.MODE_OVERWORLD, -64, 320, true, looks::of, biome -> 0);
        int top = 4;
        long wooded = 0L;
        double best = 0.0;
        for (int i = 0; i < 64; ++i) {
            long key = TilePos.pack(top, i % 8 - 4, i / 8 - 4);
            double cover = cover(List.of(generator.generateTile(key)), looks);
            if (cover > best) {
                best = cover;
                wooded = key;
            }
        }
        List<Long> keys = new ArrayList<>();
        List<DistantTile> tiles = new ArrayList<>();
        for (int i = 0; i < 1 << 2 * top; ++i) {
            keys.add(TilePos.pack(0, (TilePos.x(wooded) << top) + i % (1 << top), (TilePos.z(wooded) << top) + i / (1 << top)));
            tiles.add(generator.generateTile(keys.getLast()));
        }
        for (int lod = 1; lod <= top; ++lod) {
            List<Long> parents = new ArrayList<>();
            List<DistantTile> explored = new ArrayList<>();
            for (int i = 0; i < keys.size(); ++i) {
                long parent = TilePos.parent(keys.get(i));
                if (!parents.contains(parent)) {
                    parents.add(parent);
                    explored.add(new DistantTile());
                }
                explored.get(parents.indexOf(parent)).downsampleFromChild(TilePos.x(keys.get(i)) & 1, TilePos.z(keys.get(i)) & 1, tiles.get(i), looks.styles);
            }
            double expected = cover(explored, looks), found = cover(parents.stream().map(generator::generateTile).toList(), looks);
            assertEquals(expected, found, 0.12, "Tree cover on level " + lod);
            keys = parents;
            tiles = explored;
        }
    }

    private static double cover(List<DistantTile> tiles, Looks looks) {
        int crowns = 0;
        for (DistantTile tile : tiles)
            for (int col = 0; col < TilePos.AREA; ++col)
                if (tile.spanCount(col) > 0 && looks.styles.isLeaves(tile.spanTopStyle(col, tile.spanCount(col) - 1))) ++crowns;
        return crowns / (double) (tiles.size() * TilePos.AREA);
    }

    @Test void treesComeFromTheFeaturesOfABiome() {
        assertEquals(List.of(), trees(Biomes.DESERT));
        assertEquals(List.of(Blocks.OAK_LEAVES, Blocks.BIRCH_LEAVES), trees(Biomes.FOREST));
        assertEquals(List.of(Blocks.SPRUCE_LEAVES), trees(Biomes.TAIGA));
        assertTrue(trees(Biomes.JUNGLE).contains(Blocks.JUNGLE_LEAVES));
        assertTrue(trees(Biomes.SAVANNA).contains(Blocks.ACACIA_LEAVES));
        assertTrue(density(Biomes.DARK_FOREST) > density(Biomes.FOREST) && density(Biomes.FOREST) > 5.0 * density(Biomes.PLAINS));
        for (var tree : SeedGenTrees.of(biome(Biomes.TAIGA))) assertTrue(tree.conifer() && tree.rise() > 5 && tree.rise() < 14);
        for (var tree : SeedGenTrees.of(biome(Biomes.FOREST))) assertTrue(!tree.conifer() && tree.rise() > 4 && tree.rise() < 10);
    }

    private static Biome biome(ResourceKey<Biome> key) {
        return worlds.lookupOrThrow(Registries.BIOME).getOrThrow(key).value();
    }

    private static List<Block> trees(ResourceKey<Biome> key) {
        return SeedGenTrees.of(biome(key)).stream().map(tree -> tree.leaves().getBlock()).toList();
    }

    private static double density(ResourceKey<Biome> key) {
        return SeedGenTrees.of(biome(key)).stream().mapToDouble(SeedGenTrees.Tree::chance).sum();
    }
}
