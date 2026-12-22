package dev.nacre.metal;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.backend.common.BaseGpuBuffer;
import java.nio.ByteBuffer;
import java.util.Objects;
import org.lwjgl.system.MemoryUtil;

final class Storage extends BaseGpuBuffer {
    private final BufferPool pool;
    private final long capacity;
    final long address;
    private long handle;
    private int mapped;
    private long mirror;

    Storage(Driver driver, long length, int usage, String label) {
        super(usage, length);
        pool = driver.buffers;
        capacity = Math.max(16L, Math.addExact(length, 15L) & ~15L);
        handle = pool.take(capacity);
        address = Bridge.address(handle);
        if (driver.labels && label != null) Bridge.name(handle, label);
        if ((usage & USAGE_UNIFORM) != 0 && capacity <= 65536L && (usage & USAGE_MAP_WRITE) == 0)
            mirror = MemoryUtil.nmemCallocChecked(1, capacity);
    }

    long handle() {
        if (handle == 0) throw new IllegalStateException("Buffer closed");
        return handle;
    }

    void initialize(ByteBuffer data) {
        MemoryUtil.memByteBuffer(address, data.remaining()).put(data.duplicate());
        if (mirror != 0) MemoryUtil.memCopy(address, mirror, data.remaining());
    }

    // Uniform reads use a snapshot until a copy or writable map invalidates CPU ownership.
    long snapshot(long offset, long size) {
        return mirror != 0 && size <= 4096 && offset + size <= capacity ? mirror + offset : 0;
    }

    void update(long offset, long source, long size) {
        if (mirror != 0) MemoryUtil.memCopy(source, mirror + offset, size);
    }

    void invalidate() {
        if (mirror != 0) MemoryUtil.nmemFree(mirror);
        mirror = 0;
    }

    @Override public boolean isClosed() { return handle == 0; }

    @Override
    public GpuBufferSlice.MappedView map(long offset, long length, boolean read, boolean write) {
        handle();
        Objects.checkFromIndexSize(offset, length, size());
        int requested = (read ? USAGE_MAP_READ : 0) | (write ? USAGE_MAP_WRITE : 0);
        if (requested == 0 || (usage() & requested) != requested) throw new IllegalArgumentException("Invalid mapping mode");
        if (write) invalidate();
        var bytes = MemoryUtil.memByteBuffer(address + offset, Math.toIntExact(length));
        ++mapped;
        return new GpuBufferSlice.MappedView(slice(offset, length), bytes, new Runnable() {
            boolean open = true;
            @Override public void run() {
                if (open) --mapped;
                open = false;
            }
        });
    }

    @Override
    public void close() {
        if (isClosed()) return;
        if (mapped != 0) throw new IllegalStateException("Buffer is still mapped");
        invalidate();
        pool.give(capacity, handle);
        handle = 0;
    }
}
