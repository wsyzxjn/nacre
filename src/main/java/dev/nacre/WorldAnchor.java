package dev.nacre;

/** Whole-block X/Z offset removed from world coordinates before they reach the GPU as 32-bit floats. */
public final class WorldAnchor {
    // Shared multiple of the 1024-block section mask and the 1536-block cloud pattern, which must not shift.
    static final int STEP = 12288;
    private int x, z;

    public int x() {
        return x;
    }

    public int z() {
        return z;
    }

    public float localX(double worldX) {
        return (float) (worldX - x);
    }

    public float localZ(double worldZ) {
        return (float) (worldZ - z);
    }

    boolean follow(double eyeX, double eyeZ) {
        if (Math.abs(eyeX - x) < STEP && Math.abs(eyeZ - z) < STEP) return false;
        x = (int) Math.rint(eyeX / STEP) * STEP;
        z = (int) Math.rint(eyeZ / STEP) * STEP;
        return true;
    }
}
