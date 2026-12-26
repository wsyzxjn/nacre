package dev.nacre.distant;

import com.mojang.logging.LogUtils;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import org.apache.commons.io.function.IOConsumer;
import org.apache.commons.io.function.IOFunction;

public final class DistantStorage {
    private static final int MAGIC = 0x4E54494C; // 'NTIL'
    private static final int FORMAT_VERSION = 1;
    private static final int PALETTE_MAGIC = 0x4E50414C; // 'NPAL'
    private static final int IMPORT_MAGIC = 0x4E494D50; // 'NIMP'

    private final Path directory;
    private final Object ioLock = new Object();

    public DistantStorage(Path directory) {
        this.directory = directory;
    }

    public Path directory() {
        return directory;
    }

    public Path regionFile(int lod, int rx, int rz) {
        return directory.resolve("r." + lod + "." + rx + "." + rz + ".ntile");
    }

    public record PaletteData(List<String> styles, List<DistantStyleTable.BiomeTint> biomes) {}

    public PaletteData loadPalette() {
        return load(directory.resolve("palette.dat"), PALETTE_MAGIC, null, in -> {
            int styleCount = in.readInt();
            if (styleCount < 1 || styleCount > DistantStyleTable.MAX_STYLES) return null;
            String[] styles = new String[styleCount];
            for (int i = 0; i < styleCount; ++i) styles[i] = in.readUTF();
            int biomeCount = in.readInt();
            if (biomeCount < 1 || biomeCount > DistantStyleTable.MAX_BIOMES) return null;
            DistantStyleTable.BiomeTint[] biomes = new DistantStyleTable.BiomeTint[biomeCount];
            for (int i = 0; i < biomeCount; ++i) {
                biomes[i] = new DistantStyleTable.BiomeTint(in.readUTF(),
                        in.readInt(), in.readInt(), in.readInt(), in.readInt());
            }
            return new PaletteData(List.of(styles), List.of(biomes));
        });
    }

    public void savePalette(DistantStyleTable table) {
        List<String> styles = table.snapshotStyleKeys();
        List<DistantStyleTable.BiomeTint> biomes = table.snapshotBiomes();
        save(directory.resolve("palette.dat"), PALETTE_MAGIC, out -> {
            out.writeInt(styles.size());
            for (String key : styles) out.writeUTF(key);
            out.writeInt(biomes.size());
            for (var biome : biomes) {
                out.writeUTF(biome.id());
                out.writeInt(biome.grass());
                out.writeInt(biome.foliage());
                out.writeInt(biome.dryFoliage());
                out.writeInt(biome.water());
            }
        });
    }

    public Long2LongOpenHashMap loadImportedManifest() {
        Long2LongOpenHashMap map = new Long2LongOpenHashMap();
        return load(directory.resolve("imported.dat"), IMPORT_MAGIC, map, in -> {
            int count = in.readInt();
            for (int i = 0; i < count; ++i) map.put(in.readLong(), in.readLong());
            return map;
        });
    }

    public void saveImportedManifest(Long2LongMap manifest) {
        save(directory.resolve("imported.dat"), IMPORT_MAGIC, out -> {
            out.writeInt(manifest.size());
            for (var entry : manifest.long2LongEntrySet()) {
                out.writeLong(entry.getLongKey());
                out.writeLong(entry.getLongValue());
            }
        });
    }

    public Long2ObjectOpenHashMap<DistantTile> loadRegion(int lod, int rx, int rz) {
        Long2ObjectOpenHashMap<DistantTile> result = new Long2ObjectOpenHashMap<>();
        return load(regionFile(lod, rx, rz), MAGIC, result, in -> {
            int count = in.readInt();
            if (count <= 0 || count > 65536) return result;
            long[] keys = new long[count];
            int[] compressedLengths = new int[count];
            for (int i = 0; i < count; ++i) {
                keys[i] = in.readLong();
                compressedLengths[i] = in.readInt();
            }
            for (int i = 0; i < count; ++i) {
                int len = compressedLengths[i];
                if (len <= 0) {
                    result.put(keys[i], new DistantTile());
                } else {
                    byte[] comp = in.readNBytes(len);
                    if (comp.length != len) break;
                    result.put(keys[i], DistantTile.decodeCompressed(comp));
                }
            }
            return result;
        });
    }

    private <T> T load(Path file, int magic, T fallback, IOFunction<DataInputStream, T> read) {
        if (!Files.exists(file)) return fallback;
        synchronized (ioLock) {
            try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file), 65536))) {
                return in.readInt() == magic && in.readInt() == FORMAT_VERSION ? read.apply(in) : fallback;
            } catch (IOException | RuntimeException failure) {
                LogUtils.getLogger().warn("Cannot load Nacre distant cache {}", file, failure);
                return fallback;
            }
        }
    }

    public void saveRegion(int lod, int rx, int rz, Long2ObjectMap<DistantTile> updates) {
        if (updates == null || updates.isEmpty()) return;

        synchronized (ioLock) {
            Long2ObjectOpenHashMap<DistantTile> merged = loadRegion(lod, rx, rz);
            for (var entry : updates.long2ObjectEntrySet()) {
                DistantTile tile = entry.getValue();
                if (tile == null || (tile.isEmpty() && tile.populatedQuadrantMask() == 0)) merged.remove(entry.getLongKey());
                else merged.put(entry.getLongKey(), tile);
            }
            // Publish a zero count when the last tile is removed, or the previous file would resurrect it.
            Path file = regionFile(lod, rx, rz);
            if (merged.isEmpty() && !Files.exists(file)) return;
            save(file, MAGIC, out -> {
                byte[][] payloads = new byte[merged.size()][];
                int count = 0;
                out.writeInt(merged.size());
                for (var entry : merged.long2ObjectEntrySet()) {
                    byte[] payload = entry.getValue().encodeCompressed();
                    out.writeLong(entry.getLongKey());
                    out.writeInt(payload.length);
                    payloads[count++] = payload;
                }
                for (int i = 0; i < count; ++i) out.write(payloads[i]);
            });
        }
    }

    private void save(Path file, int magic, IOConsumer<DataOutputStream> write) {
        synchronized (ioLock) {
            try {
                Files.createDirectories(directory);
                Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
                try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp), 65536))) {
                    out.writeInt(magic);
                    out.writeInt(FORMAT_VERSION);
                    write.accept(out);
                }
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException failure) {
                LogUtils.getLogger().warn("Cannot save Nacre distant cache {}", file, failure);
            }
        }
    }
}
