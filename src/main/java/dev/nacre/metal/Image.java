package dev.nacre.metal;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.backend.common.BaseGpuTexture;
import com.mojang.renderpearl.backend.common.BaseGpuTextureView;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import org.joml.Vector4f;
import org.joml.Vector4fc;

final class Image extends BaseGpuTexture {
    private static final int COLOR = 1, DEPTH = 2, STENCIL = 4;
    private final Driver driver;
    private long current;
    private LongArrayList rotation;
    // A clear waits here until something reads the texture or draws over part of it. The frame graph clears
    // targets that often stay unused, and a render pass without draws stalls the geometry of the next frame.
    private final Vector4f fill = new Vector4f();
    private double far;
    private int stencil, cleared;
    // A draw that is still to come reads the depth. Once that is cleared, the texture goes on with the memory of this one.
    private Image spare;

    Image(Driver driver, int usage, String label, GpuFormat format, int w, int h, int layers, int levels) {
        super(usage, label, format, w, h, layers, levels);
        this.driver = driver;
        current = allocate();
        if (Driver.DEBUG) Diagnostics.texture(this,1);
    }

    private long allocate() {
        long texture = Bridge.texture(Formats.pixel(getFormat()), getWidth(0), getHeight(0), getDepthOrLayers(),
                getMipLevels(), (usage() & USAGE_RENDER_ATTACHMENT) != 0, (usage() & USAGE_CUBEMAP_COMPATIBLE) != 0);
        if (driver.labels && getLabel() != null) Bridge.name(texture, getLabel());
        return texture;
    }

    long handle() {
        settle();
        if (isClosed()) throw new IllegalStateException("Texture closed: " + getLabel());
        return current;
    }

    private void clear(int aspect) {
        if (isClosed()) throw new IllegalStateException("Texture closed: " + getLabel());
        cleared |= aspect;
    }

    void clearColor(Vector4fc value) {
        clear(COLOR);
        fill.set(value);
    }

    void clearDepth(double value) {
        clear(DEPTH);
        far = value;
        if (spare != null && !spare.isClosed()) {
            long read = current;
            current = spare.current;
            spare.current = read;
        }
        spare = null;
    }

    void lend(Image other) {
        boolean same = getFormat() == other.getFormat() && getWidth(0) == other.getWidth(0) && getHeight(0) == other.getHeight(0);
        spare = same && getFormat() == GpuFormat.D32_FLOAT ? other : null;
    }

    void clearStencil(int value) {
        clear(STENCIL);
        stencil = value;
    }

    boolean cleared() { return cleared != 0; }

    void settle() {
        if (cleared == 0) return;
        int aspects = cleared;
        long target = (aspects & COLOR) != 0 ? write(true) : current;
        cleared = 0;
        Bridge.clear(target, aspects, fill.x, fill.y, fill.z, fill.w, far, stencil);
    }

    void exchange(Image other) {
        spare = other.spare = null;
        long saved = handle();
        current = other.handle();
        other.current = saved;
    }

    void presented() {
        if (rotation == null) rotation = new LongArrayList();
    }

    // The display queue may still be sampling the last image. Preserve it on partial updates.
    long write(boolean discard) {
        if (discard) cleared = 0;
        long old = handle();
        if (rotation == null || !Bridge.presenting(old)) return old;
        int i = 0;
        while (i < rotation.size() && Bridge.presenting(rotation.getLong(i))) ++i;
        current = i == rotation.size() ? allocate() : rotation.removeLong(i);
        rotation.add(old);
        if (!discard) {
            Bridge.blit(old, current, 0, 0, 0, 0, 0, getWidth(0), getHeight(0));
            driver.display.copied();
        }
        return current;
    }

    @Override public boolean isClosed() { return current == 0; }

    @Override
    public void close() {
        if (isClosed()) return;
        if (Driver.DEBUG) Diagnostics.texture(this,-1);
        // A view may outlive its texture and still show the clear.
        if (Driver.active == driver) settle();
        cleared = 0;
        Bridge.release(current);
        current = 0;
        if (rotation != null) {
            for (int i = 0; i < rotation.size(); ++i) Bridge.release(rotation.getLong(i));
            rotation = null;
        }
    }

    static final class View extends BaseGpuTextureView {
        private long backing, view;
        private boolean closed;

        View(Image owner, int first, int count) {
            super(owner, first, count);
            backing = owner.handle();
            view = Bridge.view(backing, first, count);
        }

        Image image() { return (Image) texture(); }
        long write(boolean discard) {
            var image = image();
            if (!image.isClosed()) image.write(discard && mipLevels() == image.getMipLevels() && image.getDepthOrLayers() == 1);
            return handle();
        }

        long handle() {
            if (closed) throw new IllegalStateException("Texture view closed");
            // RenderPearl may release the source texture immediately after making a view.
            // The view owns its native reference until it is closed independently.
            image().settle();
            long source = image().current;
            if (source != 0 && source != backing) {
                long replacement = Bridge.view(source, baseMipLevel(), mipLevels());
                if (view != 0) Bridge.release(view);
                backing = source;
                view = replacement;
            }
            return view;
        }

        @Override public boolean isClosed() { return closed; }

        @Override
        public void close() {
            if (!closed) Bridge.release(view);
            closed = true;
        }
    }
}
