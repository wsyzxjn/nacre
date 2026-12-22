package dev.nacre.metal;

import com.mojang.logging.LogUtils;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.device.*;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.textures.*;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.api.GpuDeviceBackend;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.slf4j.Logger;

final class Driver implements GpuDeviceBackend {
    static final Logger LOG = LogUtils.getLogger();
    static final boolean DEBUG = Boolean.getBoolean("nacre.debug");
    static volatile Driver active;

    final long context;
    final Commands commands;
    final BufferPool buffers = new BufferPool();
    final ObjectsCache<Shader.Source> functions = new ObjectsCache<>(Shader.Source::compile);
    final ObjectsCache<Sampler.State> samplers = new ObjectsCache<>(Sampler.State::make);
    final ObjectsCache<Pipeline.Depth> depths = new ObjectsCache<>(Pipeline.Depth::make);
    final boolean labels;
    private final DeviceInfo info;
    private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock();
    private volatile boolean closed;
    Display display;

    Driver(String gpu, GpuDebugOptions options, byte[] shaders) {
        labels = options.useLabels();
        int flights = Math.clamp(Integer.getInteger("nacre.submitsInFlight", 2), 1, 4);
        context = Bridge.open(shaders, flights, labels);
        try {
            var limits = new DeviceLimits(16, 256, 16384, Bridge.maxBuffer(), Integer.MAX_VALUE, 8, 1 << 24);
            var features = new DeviceFeatures(false, true, true, true, true, true, true, true, true);
            info = new DeviceInfo(gpu, "Apple", "Nacre Metal 4", true, "Metal", 1.0f, limits, features, Set.of(),
                    new HintsAndWorkarounds(false, false, true, false), DeviceType.INTEGRATED);
            commands = new Commands(this);
            active = this;
            LOG.info("Nacre Metal 4 on {}, {} submissions in flight", gpu, flights);
        } catch (RuntimeException | Error ex) {
            Bridge.shutdown();
            throw ex;
        }
    }

    @Override public DeviceInfo getDeviceInfo() { return info; }
    @Override public List<String> getLastDebugMessages() { return List.of(); }
    @Override public boolean isDebuggingEnabled() { return labels; }
    @Override public Commands createCommandEncoder() { return commands; }

    @Override
    public Display createSurface(long window, BooleanSupplier minimized, boolean dxgi) {
        if (display != null) throw new IllegalStateException("Window already connected");
        return display = new Display(this, window);
    }

    @Override
    public GpuSampler createSampler(AddressMode u, AddressMode v, FilterMode min, FilterMode mag, int aniso, OptionalDouble lod) {
        return new Sampler(this, new Sampler.State(u, v, min, mag, aniso, lod));
    }

    @Override
    public GpuTexture createTexture(String name, int usage, GpuFormat format, int width, int height, int layers, int levels) {
        return new Image(this, usage, name, format, width, height, layers, levels);
    }

    @Override
    public GpuTextureView createTextureView(GpuTexture texture, int first, int count) {
        return new Image.View((Image) texture, first, count);
    }

    @Override
    public Storage createBuffer(Supplier<String> name, int usage, long length) {
        return new Storage(this, length, usage, labels && name != null ? name.get() : null);
    }

    @Override
    public GpuBuffer createBuffer(Supplier<String> name, int usage, ByteBuffer data) {
        Storage storage = createBuffer(name, usage, data.remaining());
        storage.initialize(data);
        return storage;
    }

    @Override
    public BackendRenderPipeline.Pending compilePipeline(CompiledRenderPipeline.CreateInfo create) {
        // RenderPearl also compiles on resource-loading workers.
        var ticket = lifecycle.readLock();
        ticket.lock();
        try {
            if (closed) throw new IllegalStateException("Compiler is closed");
            var pipeline = new Pipeline(this, create);
            return () -> pipeline;
        } catch (RuntimeException ex) {
            LOG.error("Could not compile pipeline {}", create.name(), ex);
            return BackendRenderPipeline.Pending.NULL;
        } finally {
            ticket.unlock();
        }
    }

    @Override public GpuQueryPool createTimestampQueryPool(int size) { return new ClockQueries(size); }

    @Override
    public long getTimestampCalibrationOffset() {
        long start = System.nanoTime();
        long gpu = Bridge.calibration();
        return gpu == 0 ? 0 : start + (System.nanoTime() - start) / 2 - gpu;
    }

    @Override
    public void close() {
        var ticket = lifecycle.writeLock();
        ticket.lock();
        try {
            if (closed) return;
            closed = true;
            commands.drain();
            if (display != null) display.close();
            buffers.close();
            samplers.close();
            depths.close();
            functions.close();
            active = null;
            Bridge.shutdown();
        } finally {
            ticket.unlock();
        }
    }
}
