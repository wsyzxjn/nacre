package dev.nacre.distant;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongCollection;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.nio.IntBuffer;
import net.minecraft.core.SectionPos;
import net.minecraft.world.phys.Vec3;
import org.joml.FrustumIntersection;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

public final class DistantProjection {
    public static final float NEAR_PLANE = 12f;
    public static final float MIN_FAR_PLANE = 16384f;

    /**
     * Builds a reverse-Z distant projection matrix sharing exact FOV, aspect ratio, and TAA/MetalFX jitter
     * with the main world projection matrix.
     */
    public static Matrix4f distantProjection(Matrix4fc mainProjection, float rangeBlocks, Matrix4f out) {
        out.set(mainProjection);
        float near = NEAR_PLANE;
        float far = Math.max(MIN_FAR_PLANE, rangeBlocks * 4f);
        out.m22(near / (far - near));
        out.m32((far * near) / (far - near));
        out.m23(-1f);
        out.m33(0f);
        return out;
    }

    /**
     * Computes mainProjection * inverse(distantProjection) to remap distant reverse-Z depth to main depth.
     */
    public static Matrix4f depthTransform(Matrix4fc mainProjection, Matrix4fc distantProjection, Matrix4f out) {
        return new Matrix4f(mainProjection).mul(new Matrix4f(distantProjection).invert(), out);
    }

    /**
     * Computes clamped screen-space focal length in pixels for projection-aware LOD subdivision.
     * Scales cleanly across window resolutions, half-res vs direct rendering, FOV, and spyglass zoom.
     */
    public static float focalPixels(Matrix4fc mainProjection, int renderWidth, int renderHeight) {
        float m00 = Math.abs(mainProjection.m00());
        float m11 = Math.abs(mainProjection.m11());
        if (!Float.isFinite(m00) || !Float.isFinite(m11) || m11 < 0.25f || renderWidth <= 0 || renderHeight <= 0) {
            return 514f;
        }
        float focal = 0.5f * Math.max(m00 * renderWidth, m11 * renderHeight);
        return Math.clamp(focal, 384f, 8192f);
    }

    /** Focal length for an intended vertical field of view, before the camera finishes zooming. */
    public static float focalPixels(int renderHeight, float fovDegrees) {
        float focal = (float) (0.5 * renderHeight / Math.tan(Math.toRadians(0.5 * fovDegrees)));
        return Math.clamp(focal, 384f, 8192f);
    }

    public static int visibilityIndex(int column, int row) {
        return (column & 63) + (row & 63) * 64;
    }

    public static final class Coverage {
        /** Sodium may reuse a section tree built up to two sections away on each horizontal axis. */
        static final float TREE_SLACK = 48f;

        private final LongSet resident = new LongOpenHashSet();
        private final LongSet empty = new LongOpenHashSet();
        private final LongArrayList lastHidden = new LongArrayList();
        private final IntBuffer lastVisibility = IntBuffer.allocate(64 * 64);
        private final Matrix4f lastClip = new Matrix4f();
        private Vec3 lastEye;
        private float lastRange, lastReach;
        private LongArrayList previous = new LongArrayList();
        private LongArrayList current = new LongArrayList();
        private FrustumIntersection view;
        private SectionMask mask;
        private boolean airChanged, opened;
        private int kept;

        public void setResident(long key, boolean present) {
            if (present ? resident.add(key) : resident.remove(key)) lastEye = null;
        }

        public void setEmpty(long key, boolean air) {
            if (air ? empty.add(key) : empty.remove(key)) airChanged = true;
        }

        public void clear() {
            resident.clear();
            empty.clear();
            mask = null;
        }

        /**
         * Collects the sections near terrain accounts for. An uploaded section that is not drawn is merely hidden when
         * its column is well inside Sodium's search distance or has another section in view. Outside the view there is
         * no telling, so a section stays as it was.
         *
         * @param hidden sections without a mesh because Sodium's search never reached them
         * @param clip the camera-relative view as for {@link #frustum}
         */
        public SectionMask update(LongArrayList hidden, IntBuffer visibility, Vec3 eye, float range, float reach, Matrix4fc clip) {
            // Sodium finalizes its render lists even when it did not update them.
            // Both input buffers are filled in place, so compare their contents.
            if (mask != null && !airChanged && eye.equals(lastEye) && range == lastRange && reach == lastReach
                    && (kept == 0 || lastClip.equals(clip))
                    && lastVisibility.equals(visibility) && lastHidden.equals(hidden)) return mask;
            lastEye = eye;
            lastClip.set(clip);
            view = null;
            kept = 0;
            lastRange = range;
            lastReach = reach;
            lastVisibility.put(0, visibility, 0, lastVisibility.capacity());
            lastHidden.clear();
            lastHidden.addAll(hidden);
            current.clear();
            double inner = Math.max(0f, reach - TREE_SLACK);
            var sections = resident.iterator();
            while (sections.hasNext()) {
                long key = sections.nextLong();
                int column = SectionPos.x(key), row = SectionPos.z(key), height = SectionPos.y(key);
                int bits = visibility.get(visibilityIndex(column, row));
                if ((bits & (1 << (height & 31))) != 0 || eye.y - height * 16 >= range || settled(key, bits, eye, inner)
                        || stays(key)) current.add(key);
            }
            var unreached = hidden.iterator();
            while (unreached.hasNext()) {
                long key = unreached.nextLong();
                if (settled(key, visibility.get(visibilityIndex(SectionPos.x(key), SectionPos.z(key))), eye, inner)
                        || stays(key)) current.add(key);
            }
            if (mask == null || airChanged || !current.equals(previous)) {
                // Empty sections are independent of the camera. Append them
                // only for a rebuild, outside the per-frame comparison.
                int count = current.size();
                current.addAll(empty);
                opened = mask == null;
                mask = buildSectionMask(current);
                airChanged = false;
                current.size(count);
                for (int i = 0; !opened && i < previous.size(); ++i) {
                    long key = previous.getLong(i);
                    opened = !mask.covers(key) && inView(key);
                }
                LongArrayList swap = previous;
                previous = current;
                current = swap;
            }
            return mask;
        }

        /** Whether the last mask lacks a section in view that the one before had. */
        public boolean opened() {
            return opened;
        }

        private boolean stays(long key) {
            if (mask == null || !mask.covers(key) || inView(key)) return false;
            ++kept;
            return true;
        }

        private boolean inView(long key) {
            if (view == null) view = frustum(lastClip, 1f, 1f);
            float x = (float) (SectionPos.x(key) * 16.0 - lastEye.x);
            float y = (float) (SectionPos.y(key) * 16.0 - lastEye.y);
            float z = (float) (SectionPos.z(key) * 16.0 - lastEye.z);
            return view.testAab(x, y, z, x + 16f, y + 16f, z + 16f);
        }

        private static boolean settled(long key, int columnBits, Vec3 eye, double inner) {
            if (outside(eye.y, SectionPos.y(key)) >= inner) return false;
            double dx = outside(eye.x, SectionPos.x(key)), dz = outside(eye.z, SectionPos.z(key));
            return columnBits != 0 || dx * dx + dz * dz < inner * inner;
        }

        private static double outside(double eye, int section) {
            double start = section * 16.0;
            return Math.max(0.0, Math.max(start - eye, eye - start - 16.0));
        }
    }

    // Each texture row is one horizontal strip of a single section height, ordered by Y then Z.
    public record SectionMask(int minX, int minY, int minZ, int width, int height, int depth, byte[] flags) {
        boolean covers(long key) {
            int x = SectionPos.x(key) - minX, y = SectionPos.y(key) - minY, z = SectionPos.z(key) - minZ;
            return x >= 0 && y >= 0 && z >= 0 && x < width && y < height && z < depth && flags[(y * depth + z) * width + x] != 0;
        }

        public boolean isFullyInterior(int x, int y, int z, int size) {
            int x0 = x - minX, y0 = y - minY, z0 = z - minZ;
            if (x0 < 0 || y0 < 0 || z0 < 0 || x0 + size > width || y0 + size > height || z0 + size > depth)
                return false;
            for (int dy = 0; dy < size; ++dy) {
                for (int dz = 0; dz < size; ++dz) {
                    int row = ((y0 + dy) * depth + z0 + dz) * width + x0;
                    for (int dx = 0; dx < size; ++dx) {
                        if (flags[row + dx] != 1) return false;
                    }
                }
            }
            return true;
        }

        /** True when every section in [x..x+size) x [minSecY..maxSecY] x [z..z+size) is interior (flag == 1). */
        public boolean isColumnInterior(int x, int minSecY, int maxSecY, int z, int size) {
            int x0 = x - minX, y0 = minSecY - minY, y1 = maxSecY - minY, z0 = z - minZ;
            if (x0 < 0 || y0 < 0 || y1 < y0 || z0 < 0 || x0 + size > width || y1 >= height || z0 + size > depth)
                return false;
            for (int y = y0; y <= y1; ++y) {
                for (int dz = 0; dz < size; ++dz) {
                    int row = (y * depth + z0 + dz) * width + x0;
                    for (int dx = 0; dx < size; ++dx) {
                        if (flags[row + dx] != 1) return false;
                    }
                }
            }
            return true;
        }
    }

    /**
     * Camera-relative frustum of a reverse-Z clip matrix (clip = proj * viewRotation), widened by (padX, padY) to
     * include half-resolution overscan and reprojection guard margins. Its far plane lies beyond the real one.
     */
    public static FrustumIntersection frustum(Matrix4fc clip, float padX, float padY) {
        return new FrustumIntersection(new Matrix4f().scaling(1f / padX, 1f / padY, 1f).mul(clip), false);
    }

    /** A frustum for tiles that sink with distance like in the shader's {@code distantCurvePoint}. */
    public record View(FrustumIntersection frustum, float curvature, float flatRadius) {
        public boolean sees(long key, double eyeX, double eyeY, double eyeZ, int minWorldY, int maxWorldY) {
            int size = TilePos.tileBlocks(TilePos.lod(key));
            float minX = (float) (TilePos.x(key) * (double) size - eyeX);
            float minZ = (float) (TilePos.z(key) * (double) size - eyeZ);
            float bentX = Math.max(0f, Math.max(-minX, minX + size) - flatRadius);
            float bentZ = Math.max(0f, Math.max(-minZ, minZ + size) - flatRadius);
            float drop = curvature * (bentX * bentX + bentZ * bentZ);
            return frustum.testAab(minX, (float) (minWorldY - eyeY) - drop, minZ,
                    minX + size, (float) (maxWorldY - eyeY), minZ + size);
        }
    }

    public static SectionMask buildSectionMask(LongCollection drawn) {
        if (drawn.isEmpty()) return new SectionMask(0, 0, 0, 1, 1, 1, new byte[1]);
        int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
        int minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;
        int minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
        var it = drawn.iterator();
        while (it.hasNext()) {
            long key = it.nextLong();
            int x = SectionPos.x(key), y = SectionPos.y(key), z = SectionPos.z(key);
            minX = Math.min(minX, x); maxX = Math.max(maxX, x);
            minY = Math.min(minY, y); maxY = Math.max(maxY, y);
            minZ = Math.min(minZ, z); maxZ = Math.max(maxZ, z);
        }
        int width = maxX - minX + 1, height = maxY - minY + 1, depth = maxZ - minZ + 1;
        if (width > 256 || depth > 256 || height * depth > 16384)
            return new SectionMask(0, 0, 0, 1, 1, 1, new byte[1]);
        byte[] flags = new byte[width * height * depth];
        it = drawn.iterator();
        while (it.hasNext()) {
            long key = it.nextLong();
            int x = SectionPos.x(key) - minX, y = SectionPos.y(key) - minY, z = SectionPos.z(key) - minZ;
            flags[(y * depth + z) * width + x] = 1;
        }
        for (int row = 0; row < height * depth; ++row) {
            int z = row % depth;
            for (int x = 0, i = row * width; x < width; ++x, ++i) {
                if (flags[i] == 0) continue;
                if (x == 0 || flags[i - 1] == 0) flags[i] |= 2;
                if (x + 1 == width || flags[i + 1] == 0) flags[i] |= 4;
                if (z == 0 || flags[i - width] == 0) flags[i] |= 8;
                if (z + 1 == depth || flags[i + width] == 0) flags[i] |= 16;
            }
        }
        return new SectionMask(minX, minY, minZ, width, height, depth, flags);
    }

    private DistantProjection() {}
}
