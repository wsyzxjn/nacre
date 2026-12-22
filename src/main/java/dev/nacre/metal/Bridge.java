package dev.nacre.metal;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;
import net.fabricmc.loader.api.FabricLoader;

/** Typed JNI boundary. The build generates the matching C declarations with javac -h. */
final class Bridge {
    private static boolean loaded;

    private Bridge() {}

    static synchronized void load() throws IOException {
        if (loaded) return;
        byte[] image;
        try (var in = Objects.requireNonNull(Bridge.class.getResourceAsStream("/natives/libnacre.dylib"))) {
            image = in.readAllBytes();
        }
        Path dir = Files.createDirectories(FabricLoader.getInstance().getGameDir().resolve(".nacre"));
        String id;
        try {
            id = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(image), 0, 8);
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
        Path file = dir.resolve("libnacre-" + id + ".dylib");
        if (!Files.isRegularFile(file) || !Arrays.equals(Files.readAllBytes(file), image)) {
            Path temp = Files.createTempFile(dir, "libnacre-", ".part");
            try {
                Files.write(temp, image);
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(temp);
            }
        }
        System.load(file.toAbsolutePath().toString());
        loaded = true;
    }

    static native String probe();
    static native long open(byte[] shaders, int flights, boolean labels);
    static native long maxBuffer();
    static native long allocated();
    static native void shutdown();
    static native void release(long handle);
    static native void name(long resource, String name);
    static native int[] formats(String[] names);
    static native int indirectStride(boolean indexed);

    // Only the render thread records work. Compiler threads can create states independently.
    static native long submit();
    static native long completed();
    static native boolean waitFor(long serial, long timeoutNs);
    static native long gpuTime();
    static native long calibration();
    static native long makeQueries(int capacity);
    static native void sample(long pool, int index);
    static native void samples(long pool, int first, long[] destination);

    static native long buffer(long bytes);
    static native long address(long buffer);
    static native long texture(int format, int width, int height, int layers, int levels, boolean target, boolean cube);
    static native long view(long texture, int first, int count);
    static native long texels(long buffer, long offset, long length, int format, int stride);
    static native long sampler(boolean uRepeat, boolean vRepeat, boolean minLinear, boolean magLinear, int anisotropy, float lod);
    static native void copy(long source, long from, long destination, long to, long bytes);
    static native void transfer(long texture, int level, int layer, int x, int y, int width, int height,
                                long buffer, long offset, int pitch, boolean upload);
    static native void blit(long source, long target, int level, int sx, int sy, int dx, int dy, int width, int height);
    static native void clear(long texture, int aspects, float r, float g, float b, float a, double depth, int stencil);

    static native long shader(String source, String entry, boolean safeMath);
    static native long graphics(String label, long vertex, long fragment, int[] layout);
    static native long depth(int compare, boolean write, int[] stencil);
    static native void begin(long attachments, int colors, int x, int y, int width, int height, String label);
    static native void end();
    static native void group(String label);
    static native void viewport(int x, int y, int width, int height);
    static native void scissor(int x, int y, int width, int height);
    static native void program(long state, long depth, int reference, boolean cull, boolean wireframe, float bias, float slope);
    static native void bind(long records, int count);
    static native void constants(long data, int size);
    static native void draw(int mode, boolean indexed, int count, int instances, int start, int baseVertex, int baseInstance);
    static native void drawMany(int mode, boolean indexed, int count, int instances, int firstInstance,
                                long records, long counts, long bases);
    static native void indirect(int mode, boolean indexed, long buffer, long offset, int count);

    static native void connect(long layer);
    static native void configure(int width, int height, boolean vsync, boolean tearing, long refreshNs, long pacingNs, boolean hdr);
    static native void disconnect();
    static native boolean presenting(long texture);
    static native boolean present(long source, boolean direct, float highlights);
    static native float headroom(boolean potential);
    static native long[] statistics();
    static native int thermalState();
    static native boolean prioritizeAudio();

    static native int capabilities();
    static native void resetEffects();
    static native void resetHistory();
    static native void opaqueBoundary(long texture);
    static native void prewarm(long color, int width, int height, boolean mask);
    static native void motion(long depth, long color, int width, int height, float[] transform, int flags);
    static native void scale(long source, long depth, long output, int mode, float sharpness, boolean reset);
    static native void finishScene(long color, long depth, float[] camera, boolean reset, boolean hdr);
    static native int effectStatus();
    static native boolean captureFrames(long previous, long middle, long current, long scene, int width, int height);
}
