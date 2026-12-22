package dev.nacre.metal;

import java.util.concurrent.ConcurrentHashMap;
import java.util.function.ToLongFunction;

/** Share immutable Metal states across the currently live RenderPearl pipelines. */
final class ObjectsCache<K> implements AutoCloseable {
    private final ConcurrentHashMap<K, Entry> live = new ConcurrentHashMap<>();
    private final ToLongFunction<K> factory;

    private static final class Entry {
        final long handle;
        int uses;
        Entry(long handle) { this.handle = handle; }
    }

    ObjectsCache(ToLongFunction<K> factory) { this.factory = factory; }

    long retain(K key) {
        return live.compute(key, (k, entry) -> {
            if (entry == null) entry = new Entry(factory.applyAsLong(k));
            ++entry.uses;
            return entry;
        }).handle;
    }

    void drop(K key) {
        live.computeIfPresent(key, (k, entry) -> {
            if (--entry.uses != 0) return entry;
            Bridge.release(entry.handle);
            return null;
        });
    }

    @Override
    public void close() {
        live.forEach((k, entry) -> Bridge.release(entry.handle));
        live.clear();
    }
}
