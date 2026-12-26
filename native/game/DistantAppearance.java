package dev.nacre;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import dev.nacre.distant.DistantTileMesher;
import dev.nacre.distant.DistantStyleTable;
import dev.nacre.distant.DistantStyleTable.FaceSpec;
import dev.nacre.distant.DistantStyleTable.StyleSpec;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.FluidModel;
import net.minecraft.client.renderer.block.FluidStateModelSet;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.data.AtlasIds;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.ARGB;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.joml.Vector3fc;

final class DistantAppearance {
    private final DistantStyleTable table;
    private final Reference2IntOpenHashMap<BlockState> stateToStyle = new Reference2IntOpenHashMap<>();
    private final Reference2IntOpenHashMap<Biome> biomeToId = new Reference2IntOpenHashMap<>();
    private final Object2IntOpenHashMap<String> visualSigToStyle = new Object2IntOpenHashMap<>();
    private final Map<TextureAtlasSprite, Integer> spriteTileCache = new IdentityHashMap<>();
    private final Map<TextureAtlasSprite, Integer> darkSpriteTileCache = new IdentityHashMap<>();
    private final Map<Integer, Integer> solidTileCache = new HashMap<>();

    private volatile BlockStateModelSet blockModels;
    private volatile FluidStateModelSet fluidModels;
    private volatile BlockColors blockColors;
    private volatile Object atlasToken;

    DistantAppearance(DistantStyleTable table) {
        this.table = table;
        stateToStyle.defaultReturnValue(-1);
        biomeToId.defaultReturnValue(-1);
        visualSigToStyle.defaultReturnValue(-1);
    }

    synchronized void bindClientResources(Minecraft client) {
        TextureAtlas atlas = client.getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS);
        Object token = atlas.getTexture().texture();
        if (token == atlasToken && blockModels != null) return;
        atlasToken = token;
        blockModels = client.getModelManager().getBlockStateModelSet();
        fluidModels = client.getModelManager().getFluidStateModelSet();
        blockColors = client.getBlockColors();
        spriteTileCache.clear();
        darkSpriteTileCache.clear();
        solidTileCache.clear();
        visualSigToStyle.clear();
        stateToStyle.clear();
        table.resetTiles();

        List<String> keys = table.snapshotStyleKeys();
        for (int id = 1; id < keys.size(); ++id) {
            BlockState parsed = parseCanonicalState(keys.get(id));
            Extracted extracted = extract(parsed);
            if (extracted != null) {
                table.updateStyleVisual(id, extracted.spec);
                visualSigToStyle.putIfAbsent(extracted.signature, id);
            } else {
                table.updateStyleVisual(id, fallbackSpec(parsed));
            }
        }
    }

    synchronized void restoreSavedPalette(List<String> savedStyles, List<DistantStyleTable.BiomeTint> savedBiomes) {
        for (int i = 1; i < savedStyles.size(); ++i) {
            String key = savedStyles.get(i);
            if (table.findStyle(key) >= 0) continue;
            BlockState state = parseCanonicalState(key);
            Extracted extracted = extract(state);
            StyleSpec spec = extracted != null ? extracted.spec : fallbackSpec(state);
            int id = table.registerStyle(key, spec);
            if (extracted != null) visualSigToStyle.putIfAbsent(extracted.signature, id);
        }
        for (var b : savedBiomes) {
            table.registerBiome(b.id(), b.grass(), b.foliage(), b.dryFoliage(), b.water());
        }
    }

    int resolveBlock(BlockState state) {
        if (state == null || state.isAir()) return 0;
        synchronized (this) {
            int cached = stateToStyle.getInt(state);
            if (cached >= 0) return cached;
            Extracted extracted = extract(state);
            if (extracted == null) {
                stateToStyle.put(state, 0);
                return 0;
            }
            int existing = visualSigToStyle.getInt(extracted.signature);
            if (existing >= 0) {
                stateToStyle.put(state, existing);
                return existing;
            }
            String canonical = BlockStateParser.serialize(state);
            int id = table.registerStyle(canonical, extracted.spec);
            visualSigToStyle.put(extracted.signature, id);
            stateToStyle.put(state, id);
            return id;
        }
    }

    int resolveBiome(Holder<Biome> holder) {
        if (holder == null || !holder.isBound()) return 0;
        Biome biome = holder.value();
        synchronized (this) {
            int cached = biomeToId.getInt(biome);
            if (cached >= 0) return cached;
            String idStr = holder.unwrapKey().map(k -> k.identifier().toString()).orElse("minecraft:plains");
            int existing = table.findBiome(idStr);
            if (existing >= 0) {
                biomeToId.put(biome, existing);
                return existing;
            }
            int grass = biome.getGrassColor(0.0, 0.0) & 0xFFFFFF;
            int foliage = biome.getFoliageColor() & 0xFFFFFF;
            int dryFoliage = biome.getDryFoliageColor() & 0xFFFFFF;
            int water = biome.getWaterColor() & 0xFFFFFF;
            int id = table.registerBiome(idStr, grass, foliage, dryFoliage, water);
            biomeToId.put(biome, id);
            return id;
        }
    }

    static int waterDepthMeta(BlockState state) {
        FluidState fluid = state.getFluidState();
        if (fluid.isEmpty()) return 0;
        if (fluid.isSource() || fluid.isFalling()) return 3;
        int amount = fluid.getAmount(); // 1..8
        if (amount >= 7) return 3;
        if (amount >= 5) return 2;
        if (amount >= 3) return 1;
        return 0;
    }

    private record Extracted(StyleSpec spec, String signature) {}

    private Extracted extract(BlockState state) {
        if (state == null || state.isAir() || blockModels == null || fluidModels == null) return null;

        FluidState fluid = state.getFluidState();
        if (!fluid.isEmpty()) {
            boolean pureFluid = state.getRenderShape() == RenderShape.INVISIBLE;
            boolean thinUnderwater = !state.canOcclude() && !state.isSolidRender()
                    && state.getLightEmission() < 10
                    && state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty();
            if (pureFluid || thinUnderwater) {
                return extractFluid(fluid);
            }
        }

        if (state.getRenderShape() != RenderShape.MODEL) return null;

        int emission = state.getLightEmission();
        boolean isLeaves = state.is(BlockTags.LEAVES);
        int mat = TerrainMaterial.block(state);
        VoxelShape shape = state.getShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
        VoxelShape collision = state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
        AABB bounds = shape.isEmpty() ? null : shape.bounds();
        AABB colBounds = collision.isEmpty() ? null : collision.bounds();
        double colVolume = colBounds == null ? 0.0 : colBounds.getXsize() * colBounds.getYsize() * colBounds.getZsize();
        boolean keepShape = emission >= 10 || isLeaves || state.canOcclude() || state.isSolidRender()
                || mat == TerrainMaterial.GLASS || mat == TerrainMaterial.ICE || mat == TerrainMaterial.SNOW
                || colVolume >= 0.12;
        if (!keepShape) return null;

        BlockStateModel model = blockModels.get(state);
        List<BlockStateModelPart> parts = new ArrayList<>(4);
        model.collectParts(RandomSource.create(42L), parts);

        TextureAtlasSprite particle = model.particleMaterial().sprite();
        boolean fullCube = state.canOcclude() && state.isSolidRender()
                && bounds != null && bounds.minY <= 0.01 && bounds.maxY >= 0.99
                && bounds.minX <= 0.01 && bounds.maxX >= 0.99 && bounds.minZ <= 0.01 && bounds.maxZ >= 0.99;
        int topInset = 0;
        if (!fullCube && bounds != null && bounds.minY <= 0.05 && bounds.maxY < 0.99 && bounds.maxY > 0.02) {
            topInset = Math.max(0, Math.min(14, (int) Math.round((1.0 - bounds.maxY) * 16.0)));
        }

        FaceSpec[] faceSpecs = new FaceSpec[6];
        int constantTint = 0xFFFFFF;
        int overlayTile = 0;
        boolean anyTranslucent = false;
        boolean anyCutout = false;
        boolean darkened = isLeaves || state.is(Blocks.MANGROVE_ROOTS);
        StringBuilder sig = new StringBuilder(160);

        for (int f = 0; f < 6; ++f) {
            Direction dir = Direction.from3DDataValue(f);
            BakedQuad bestUntinted = null;
            float bestUntintedArea = -1f;
            BakedQuad bestTinted = null;
            float bestTintedArea = -1f;

            for (BlockStateModelPart part : parts) {
                // Keep face-specific quads ahead of unculled quads when areas tie.
                for (int group = 0; group < 2; ++group) {
                    Direction cullFace = group == 0 ? dir : null;
                    for (BakedQuad quad : part.getQuads(cullFace)) {
                        if (cullFace == null && quad.direction() != dir) continue;
                        float area = quadArea(quad, dir);
                        if (quad.materialInfo().isTinted()) {
                            if (area > bestTintedArea) {
                                bestTintedArea = area;
                                bestTinted = quad;
                            }
                        } else if (area > bestUntintedArea) {
                            bestUntintedArea = area;
                            bestUntinted = quad;
                        }
                    }
                }
            }

            boolean hasOverlay = bestUntinted != null && bestTinted != null
                    && bestTinted.materialInfo().layer() != ChunkSectionLayer.SOLID
                    && bestTintedArea >= bestUntintedArea * 0.5f;
            boolean tinted = bestTinted != null && bestTintedArea >= bestUntintedArea;
            BakedQuad primary = tinted && !hasOverlay ? bestTinted : bestUntinted;
            if (hasOverlay) overlayTile = bakeSpriteTile(bestTinted.materialInfo().sprite(), state, false);

            int tintKind = DistantStyleTable.TINT_NONE;
            boolean fallbackTint = primary == null && (isLeaves || mat == TerrainMaterial.PLANT || mat == TerrainMaterial.GRASS);
            if (hasOverlay || tinted || fallbackTint) {
                TintProbe probe = probeTint(state, fallbackTint ? 0 : bestTinted.materialInfo().tintIndex());
                tintKind = probe.kind;
                if (tintKind == DistantStyleTable.TINT_CONSTANT) constantTint = probe.constantRgb;
            }

            TextureAtlasSprite sprite = primary != null ? primary.materialInfo().sprite() : particle;
            ChunkSectionLayer layer = primary != null ? primary.materialInfo().layer() : ChunkSectionLayer.SOLID;
            boolean translucent = !isLeaves && layer == ChunkSectionLayer.TRANSLUCENT;
            boolean cutout = !isLeaves && layer == ChunkSectionLayer.CUTOUT;
            if (translucent) anyTranslucent = true;
            if (cutout) anyCutout = true;
            boolean emissive = emission > 0;
            boolean noShade = emission >= 12;
            boolean doubleSided = translucent || (!fullCube && cutout);
            int tileId = bakeSpriteTile(sprite, state, darkened);

            int flags = DistantStyleTable.packFaceFlags(
                    tintKind, cutout, translucent, false, emissive, doubleSided, noShade, hasOverlay, emission, topInset)
                    | (isLeaves ? DistantStyleTable.FLAG_LEAVES : 0);
            faceSpecs[f] = new FaceSpec(tileId, flags);

            sig.append(sprite.contents().name()).append('|').append(flags).append(darkened ? 'd' : 'n').append(';');
        }

        byte renderClass;
        if (isLeaves) renderClass = DistantStyleTable.CLASS_LEAVES;
        else if (anyTranslucent) renderClass = DistantStyleTable.CLASS_TRANSLUCENT;
        else if (anyCutout && !state.canOcclude()) renderClass = DistantStyleTable.CLASS_CUTOUT;
        else renderClass = DistantStyleTable.CLASS_OPAQUE;

        sig.append('c').append(renderClass).append('t').append(constantTint).append('o').append(overlayTile);
        StyleSpec spec = new StyleSpec(faceSpecs, constantTint, overlayTile,
                renderClass, (byte) emission, fullCube);
        return new Extracted(spec, sig.toString());
    }

    private Extracted extractFluid(FluidState fluid) {
        boolean isWater = fluid.typeHolder().is(FluidTags.WATER);
        boolean isLava = fluid.typeHolder().is(FluidTags.LAVA);
        FluidModel fm = fluidModels.get(fluid);
        TextureAtlasSprite sprite = fm.stillMaterial().sprite();
        BlockState block = fluid.createLegacyBlock();
        int tileId = bakeSpriteTile(sprite, block, false);
        int emission = isLava ? 15 : block.getLightEmission();
        int tintKind = isWater ? DistantStyleTable.TINT_WATER : DistantStyleTable.TINT_NONE;
        byte renderClass = isWater ? DistantStyleTable.CLASS_WATER : DistantStyleTable.CLASS_LAVA;

        FaceSpec[] faceSpecs = new FaceSpec[6];
        for (int f = 0; f < 6; ++f) {
            boolean waterTop = isWater && f == DistantTileMesher.FACE_UP;
            int flags = DistantStyleTable.packFaceFlags(
                    tintKind,
                    false,
                    isWater,
                    waterTop,
                    isLava || emission > 0,
                    isWater,
                    isLava,
                    false,
                    emission,
                    0);
            faceSpecs[f] = new FaceSpec(tileId, flags);
        }
        String sig = "fluid:" + (isWater ? "water" : isLava ? "lava" : sprite.contents().name());
        StyleSpec spec = new StyleSpec(faceSpecs, 0xFFFFFF, 0, renderClass, (byte) emission, !isWater);
        return new Extracted(spec, sig);
    }

    private int bakeSpriteTile(TextureAtlasSprite sprite, BlockState fallbackState, boolean darkened) {
        if (sprite != null) {
            Map<TextureAtlasSprite, Integer> cache = darkened ? darkSpriteTileCache : spriteTileCache;
            Integer cached = cache.get(sprite);
            if (cached != null) return cached;
            NativeImage img = sprite.contents().originalImage;
            if (img != null && !img.isClosed()) {
                int w = Math.min(sprite.contents().width(), img.getWidth());
                int h = Math.min(sprite.contents().height(), img.getHeight());
                if (w > 0 && h > 0) {
                    int[] src = new int[w * h];
                    for (int i = 0; i < src.length; ++i) src[i] = ARGB.toABGR(img.getPixel(i % w, i / w));
                    int id = table.registerTile(DistantStyleTable.resampleTo16(src, w, h), darkened);
                    cache.put(sprite, id);
                    return id;
                }
            }
        }
        int col = fallbackState.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).col;
        return solidTileCache.computeIfAbsent(ARGB.toABGR(ARGB.opaque(col)), table::registerSolidTile);
    }

    private static float quadArea(BakedQuad q, Direction dir) {
        Vector3fc p0 = q.position0();
        Vector3fc p1 = q.position1();
        Vector3fc p2 = q.position2();
        float ax = p1.x() - p0.x(), ay = p1.y() - p0.y(), az = p1.z() - p0.z();
        float bx = p2.x() - p0.x(), by = p2.y() - p0.y(), bz = p2.z() - p0.z();
        float cx = ay * bz - az * by;
        float cy = az * bx - ax * bz;
        float cz = ax * by - ay * bx;
        return Math.abs(cx * dir.getStepX() + cy * dir.getStepY() + cz * dir.getStepZ());
    }

    private record TintProbe(int kind, int constantRgb) {}

    private TintProbe probeTint(BlockState state, int tintIndex) {
        BlockTintSource source = blockColors.getTintSource(state, tintIndex);
        if (source == null) return new TintProbe(DistantStyleTable.TINT_NONE, 0xFFFFFF);
        int base = source.colorInWorld(state, new SentinelTintGetter(0), BlockPos.ZERO) & 0xFFFFFF;
        int alt = source.colorInWorld(state, new SentinelTintGetter(15), BlockPos.ZERO) & 0xFFFFFF;
        if (base == alt) {
            return base == 0xFFFFFF
                    ? new TintProbe(DistantStyleTable.TINT_NONE, 0xFFFFFF)
                    : new TintProbe(DistantStyleTable.TINT_CONSTANT, base);
        }
        for (int kind = DistantStyleTable.TINT_GRASS; kind <= DistantStyleTable.TINT_WATER; ++kind) {
            int color = source.colorInWorld(state, new SentinelTintGetter(1 << (kind - 1)), BlockPos.ZERO) & 0xFFFFFF;
            if (color != base) return new TintProbe(kind, 0xFFFFFF);
        }
        return new TintProbe(DistantStyleTable.TINT_GRASS, 0xFFFFFF);
    }

    /** Biome tints in the order of the TINT constants. A set bit switches that tint to its second probe color. */
    private record SentinelTintGetter(int changed) implements BlockAndTintGetter {
        private static final List<ColorResolver> RESOLVERS = List.of(BiomeColors.GRASS_COLOR_RESOLVER,
                BiomeColors.FOLIAGE_COLOR_RESOLVER, BiomeColors.DRY_FOLIAGE_COLOR_RESOLVER, BiomeColors.WATER_COLOR_RESOLVER);

        @Override public CardinalLighting cardinalLighting() { return CardinalLighting.DEFAULT; }
        @Override public LevelLightEngine getLightEngine() { return null; }
        @Override public BlockEntity getBlockEntity(BlockPos pos) { return null; }
        @Override public BlockState getBlockState(BlockPos pos) { return Blocks.AIR.defaultBlockState(); }
        @Override public FluidState getFluidState(BlockPos pos) { return Blocks.AIR.defaultBlockState().getFluidState(); }
        @Override public int getMinY() { return 0; }
        @Override public int getHeight() { return 16; }

        @Override
        public int getBlockTint(BlockPos pos, ColorResolver resolver) {
            int index = Math.max(0, RESOLVERS.indexOf(resolver));
            return (changed >> index & 1) == 0 ? 0x112233 + index * 0x111111 : 0xCCDDEE - index * 0x111111;
        }
    }

    private StyleSpec fallbackSpec(BlockState state) {
        FaceSpec face = new FaceSpec(bakeSpriteTile(null, state, false), 0);
        return new StyleSpec(new FaceSpec[]{face, face, face, face, face, face},
                0xFFFFFF, 0, DistantStyleTable.CLASS_OPAQUE, (byte) state.getLightEmission(), true);
    }

    static BlockState parseCanonicalState(String text) {
        try {
            return BlockStateParser.parseForBlock(BuiltInRegistries.BLOCK, text, false).blockState();
        } catch (CommandSyntaxException unknown) {
            // Properties may change between game versions. Keep the block itself where it still exists.
            int bracket = text.indexOf('[');
            return bracket > 0 ? parseCanonicalState(text.substring(0, bracket)) : Blocks.STONE.defaultBlockState();
        }
    }
}
