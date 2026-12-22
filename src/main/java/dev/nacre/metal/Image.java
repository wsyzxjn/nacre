package dev.nacre.metal;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.backend.common.BaseGpuTexture;
import com.mojang.renderpearl.backend.common.BaseGpuTextureView;
import it.unimi.dsi.fastutil.longs.LongArrayList;

final class Image extends BaseGpuTexture {
    private final Driver driver;
    private long current;
    private LongArrayList rotation;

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
        if (isClosed()) throw new IllegalStateException("Texture closed: " + getLabel());
        return current;
    }

    void exchange(Image other) {
        long saved = handle();
        current = other.handle();
        other.current = saved;
    }

    void presented() {
        if (rotation == null) rotation = new LongArrayList();
    }

    // The display queue may still be sampling the last image. Preserve it on partial updates.
    long write(boolean discard) {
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
            if (!image().isClosed()) image().write(discard && mipLevels() == image().getMipLevels());
            return handle();
        }

        long handle() {
            if (closed) throw new IllegalStateException("Texture view closed");
            // RenderPearl may release the source texture immediately after making a view.
            // The view owns its native reference until it is closed independently.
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
