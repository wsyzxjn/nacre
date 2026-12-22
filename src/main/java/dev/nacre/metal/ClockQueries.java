package dev.nacre.metal;

import com.mojang.renderpearl.api.commands.GpuQueryPool;
import java.util.Objects;
import java.util.OptionalLong;

final class ClockQueries implements GpuQueryPool {
    private final int size;
    private long pool;

    ClockQueries(int count) {
        if (count < 0 || count > 1 << 20) throw new IllegalArgumentException("Invalid timestamp capacity");
        size = count;
        pool = Bridge.makeQueries(count);
    }

    @Override public int size() { return size; }

    synchronized void stamp(int index) {
        Objects.checkIndex(index, size);
        if (pool != 0) Bridge.sample(pool, index);
    }

    @Override public OptionalLong getValue(int index) { return getValues(index, 1)[0]; }

    @Override
    public synchronized OptionalLong[] getValues(int start, int count) {
        Objects.checkFromIndexSize(start, count, size);
        long[] times = new long[count];
        if (pool != 0 && count != 0) Bridge.samples(pool, start, times);
        var result = new OptionalLong[count];
        for (int i = 0; i < count; ++i)
            result[i] = times[i] > 0 ? OptionalLong.of(times[i]) : OptionalLong.empty();
        return result;
    }

    @Override
    public synchronized void close() {
        if (pool != 0) Bridge.release(pool);
        pool = 0;
    }
}
