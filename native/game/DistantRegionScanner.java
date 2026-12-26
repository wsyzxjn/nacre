package dev.nacre;

import com.mojang.logging.LogUtils;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;

/**
 * Strictly read-only background scanner for singleplayer Anvil .mca region files.
 * Never acquires write handles or interferes with the integrated server's chunk storage.
 */
final class DistantRegionScanner {
    private static final Pattern MCA_NAME = Pattern.compile("r\\.(-?\\d+)\\.(-?\\d+)\\.mca");
    private static final int SECTOR_BYTES = 4096;
    private static final long MAX_REGION_BYTES = 64L << 20;

    interface ChunkSink {
        void accept(int cx, int cz, SerializableChunkData data);
        void onRegionComplete(int rx, int rz, long mtimeMillis);
    }

    record RegionEntry(int rx, int rz, Path path, long mtimeMillis, double distSq) {}

    private record StableRegion(byte[] bytes, long mtimeMillis) {}

    static List<RegionEntry> discoverPending(Path regionDir, int camChunkX, int camChunkZ, int rangeChunks,
                                             Long2LongOpenHashMap importedManifest, boolean checkMtime) {
        if (regionDir == null || !Files.isDirectory(regionDir)) return List.of();
        double maxChunkDist = rangeChunks + 32.0;
        List<RegionEntry> list = new ArrayList<>();
        try (var stream = Files.list(regionDir)) {
            for (Path path : stream.toList()) {
                Matcher m = MCA_NAME.matcher(path.getFileName().toString());
                if (!m.matches()) continue;
                int rx = Integer.parseInt(m.group(1));
                int rz = Integer.parseInt(m.group(2));
                double centerX = (rx * 32.0 + 16.0) - camChunkX;
                double centerZ = (rz * 32.0 + 16.0) - camChunkZ;
                double minDist = Math.max(0.0, Math.hypot(centerX, centerZ) - 23.0);
                if (minDist > maxChunkDist) continue;
                long mtime;
                try {
                    mtime = Files.getLastModifiedTime(path).toMillis();
                } catch (IOException ignored) {
                    continue;
                }
                long key = packRegion(rx, rz);
                if (importedManifest.containsKey(key) && (!checkMtime || importedManifest.get(key) == mtime)) continue;
                list.add(new RegionEntry(rx, rz, path, mtime, centerX * centerX + centerZ * centerZ));
            }
        } catch (IOException failure) {
            LogUtils.getLogger().warn("Cannot list singleplayer regions in {}", regionDir, failure);
        }
        list.sort(Comparator.comparingDouble(RegionEntry::distSq));
        return list;
    }

    static long packRegion(int rx, int rz) {
        return (((long) rx) << 32) | (rz & 0xFFFFFFFFL);
    }

    static boolean scanRegion(RegionEntry region, LevelHeightAccessor heightAccessor,
                              PalettedContainerFactory containerFactory, AtomicBoolean cancelled, ChunkSink sink) {
        try {
            StableRegion snapshot = readStableRegionBytes(region.path);
            if (snapshot == null) return false;
            byte[] bytes = snapshot.bytes();
            if (bytes.length < SECTOR_BYTES * 2) {
                if (!cancelled.get()) sink.onRegionComplete(region.rx, region.rz, snapshot.mtimeMillis());
                return true;
            }
            ByteBuffer data = ByteBuffer.wrap(bytes);
            // Visit in 2x2 groups so that the chunks of a LOD 0 tile arrive together.
            for (int slot = 0; slot < 1024; ++slot) {
                if (cancelled.get()) return false;
                int lx = ((slot >> 1) & 30) | (slot & 1);
                int lz = ((slot >> 5) & 30) | ((slot >> 1) & 1);
                int loc = data.getInt(((lz << 5) | lx) * Integer.BYTES);
                int sectorOffset = loc >>> 8;
                int sectorBytes = (loc & 0xFF) * SECTOR_BYTES;
                if (sectorOffset < 2 || sectorBytes == 0) continue;
                long byteOffset = (long) sectorOffset * SECTOR_BYTES;
                if (byteOffset + sectorBytes > bytes.length) return false;
                int length = data.getInt((int) byteOffset);
                int versionByte = bytes[(int) byteOffset + 4] & 0xFF;
                if (length <= 1 || length > (16 << 20) || 4L + length > sectorBytes) return false;
                if ((versionByte & 0x80) != 0) continue;

                CompoundTag tag = readChunkTag(bytes, (int) byteOffset + 5, length - 1, versionByte);
                if (tag == null) return false;
                ChunkPos expected = new ChunkPos((region.rx << 5) + lx, (region.rz << 5) + lz);
                ChunkPos stored = new ChunkPos(tag.getIntOr("xPos", expected.x()), tag.getIntOr("zPos", expected.z()));
                SerializableChunkData parsed = heightAccessor == null || containerFactory == null || !stored.equals(expected)
                        ? null : parseChunkTag(tag, heightAccessor, containerFactory);
                if (parsed != null) stored = parsed.chunkPos();
                if (!stored.equals(expected)) {
                    LogUtils.getLogger().debug("Rejected torn region {} slot {} holding chunk {}", region.path, expected, stored);
                    return false;
                }
                if (parsed != null && parsed.chunkStatus().isOrAfter(ChunkStatus.FULL))
                    sink.accept(expected.x(), expected.z(), parsed);
            }
            if (!cancelled.get()) {
                sink.onRegionComplete(region.rx, region.rz, snapshot.mtimeMillis());
                return true;
            }
        } catch (IOException | RuntimeException failure) {
            LogUtils.getLogger().debug("Skipped concurrent/unreadable region {}", region.path, failure);
        }
        return false;
    }

    private static StableRegion readStableRegionBytes(Path path) throws IOException {
        for (int attempt = 0; attempt < 2; ++attempt) {
            long mtime0 = Files.getLastModifiedTime(path).toMillis();
            long size0 = Files.size(path);
            if (size0 > MAX_REGION_BYTES) return null;
            if (size0 < SECTOR_BYTES * 2L) return new StableRegion(new byte[0], mtime0);
            byte[] bytes = Files.readAllBytes(path);
            long mtime1 = Files.getLastModifiedTime(path).toMillis();
            long size1 = Files.size(path);
            if (bytes.length == size0 && size0 == size1 && mtime0 == mtime1) {
                return new StableRegion(bytes, mtime1);
            }
        }
        return null;
    }

    private static CompoundTag readChunkTag(byte[] bytes, int offset, int compressedLen, int versionByte) {
        try {
            RegionFileVersion version = RegionFileVersion.fromId(versionByte);
            if (version == null) return null;

            try (var in = new DataInputStream(new BufferedInputStream(
                    version.wrap(new ByteArrayInputStream(bytes, offset, compressedLen))))) {
                return NbtIo.read(in);
            }
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    private static SerializableChunkData parseChunkTag(CompoundTag tag,
                                                       LevelHeightAccessor heightAccessor,
                                                       PalettedContainerFactory containerFactory) {
        try {
            return SerializableChunkData.parse(heightAccessor, containerFactory, tag);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private DistantRegionScanner() {}
}
