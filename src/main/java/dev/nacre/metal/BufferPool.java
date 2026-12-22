package dev.nacre.metal;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayDeque;
import org.lwjgl.system.MemoryUtil;

/** Pending returns become reusable only after the associated submission completes. */
final class BufferPool implements AutoCloseable {
    private record Block(long size, long handle, long submit, long since) {}
    private final ArrayDeque<Block> pending = new ArrayDeque<>();
    private final Long2ObjectOpenHashMap<ArrayDeque<Block>> free = new Long2ObjectOpenHashMap<>();
    private long bytes, sweep, recording = 1;
    private boolean closed;
    private static final long LIMIT = 512L << 20;
    private static final long IDLE_NS = 15_000_000_000L;

    synchronized long take(long size) {
        var queue = free.get(size);
        if (queue == null || queue.isEmpty()) {
            long handle = Bridge.buffer(size);
            if (Driver.DEBUG) Diagnostics.buffer(size, false);
            return handle;
        }
        if (Driver.DEBUG) Diagnostics.buffer(size, true);
        var block = queue.removeLast();
        bytes -= block.size;
        MemoryUtil.memSet(Bridge.address(block.handle), 0, size);
        return block.handle;
    }

    synchronized void give(long size, long handle) {
        if (Driver.DEBUG) Diagnostics.buffer(-size, false);
        if (closed || size > (64L << 20) || bytes + size > LIMIT) {
            Bridge.release(handle);
            return;
        }
        pending.addLast(new Block(size, handle, recording, System.nanoTime()));
        bytes += size;
    }

    synchronized void advance(long next, long done) {
        recording = next;
        while (!pending.isEmpty() && pending.getFirst().submit <= done) {
            var b = pending.removeFirst();
            free.computeIfAbsent(b.size, ignored -> new ArrayDeque<>()).addLast(b);
        }
        long now = System.nanoTime();
        if (now - sweep > 2_000_000_000L) {
            expire(now - IDLE_NS);
            sweep = now;
        }
    }

    private void expire(long before) {
        free.values().removeIf(queue -> {
            while (!queue.isEmpty() && queue.getFirst().since <= before) {
                var b = queue.removeFirst();
                bytes -= b.size;
                Bridge.release(b.handle);
            }
            return queue.isEmpty();
        });
    }

    synchronized void trim() { expire(Long.MAX_VALUE); }
    synchronized long bytes() { return bytes; }

    @Override
    public synchronized void close() {
        closed = true;
        trim();
        while (!pending.isEmpty()) Bridge.release(pending.removeFirst().handle);
        bytes = 0;
    }
}
