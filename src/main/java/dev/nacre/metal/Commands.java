package dev.nacre.metal;

import com.mojang.renderpearl.api.buffers.*;
import com.mojang.renderpearl.api.commands.*;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Objects;
import org.joml.Vector4fc;

final class Commands implements CommandEncoderBackend {
    private record Return(long serial, Runnable recycle) {}

    private final ArrayDeque<Return> returns = new ArrayDeque<>();
    private final Scratch scratch;
    final Driver driver;
    final ByteBuffer bindings = ByteBuffer.allocateDirect(Pass.BATCH_BYTES);
    private long serial = 1;
    private Pass active;

    Commands(Driver driver) {
        this.driver = driver;
        scratch = new Scratch(driver);
    }

    @Override public Scratch transientMemory() { return scratch; }

    void afterSubmit(Runnable action) { returns.addLast(new Return(serial, action)); }

    private void retire(long through) {
        while (!returns.isEmpty() && returns.getFirst().serial <= through) returns.removeFirst().recycle.run();
    }

    void drain() {
        if (active != null) submitRenderPass();
        submit();
        if (!Bridge.waitFor(serial - 1, 5_000_000_000L)) throw new IllegalStateException("Timeout draining Metal queue");
        retire(serial - 1);
        scratch.close();
    }

    @Override
    public void submit() {
        outside();
        afterSubmit(scratch.submit());
        long done = Bridge.submit();
        driver.buffers.advance(++serial, done);
        retire(done);
        if (driver.display != null && DisplayOptions.Toggle.AUTOMATIC.get())
            DisplayOptions.frameTime(Bridge.gpuTime());
        if (Driver.DEBUG) Diagnostics.submit(serial - 1, driver.buffers.bytes());
    }

    private void outside() {
        if (active != null) throw new IllegalStateException("Operation not permitted within a render pass");
    }

    @Override
    public Pass createRenderPass(RenderPassDescriptor descriptor) {
        outside();
        if (Driver.DEBUG) ++Diagnostics.passes;
        return active = new Pass(this, descriptor);
    }

    @Override
    public void submitRenderPass() {
        if (active == null) throw new IllegalStateException("No open render pass");
        active.finish();
        active = null;
    }

    void interrupt(Runnable work) {
        if (active == null) work.run();
        else active.interrupt(work);
    }

    @Override
    public void clearColorTexture(GpuTexture target, Vector4fc rgba) {
        outside();
        Bridge.clear(((Image)target).write(true), 1, rgba.x(), rgba.y(), rgba.z(), rgba.w(), 0, 0);
    }

    @Override
    public void clearDepthTexture(GpuTexture target, double value) {
        outside();
        Bridge.clear(((Image)target).handle(), 2, 0, 0, 0, 0, value, 0);
    }

    @Override
    public void clearStencilTexture(GpuTexture target, byte value) {
        outside();
        Bridge.clear(((Image)target).handle(), 4, 0, 0, 0, 0, 0, Byte.toUnsignedInt(value));
    }

    @Override
    public void clearColorAndDepthTextures(GpuTexture color, Vector4fc rgba, GpuTexture depth, double z) {
        clearColorTexture(color, rgba);
        clearDepthTexture(depth, z);
    }

    @Override
    public void writeToBuffer(GpuBufferSlice dst, ByteBuffer data) {
        outside();
        if (!data.hasRemaining()) return;
        var buffer = (Storage)dst.buffer();
        Objects.checkFromIndexSize(dst.offset(), (long)data.remaining(), buffer.size());
        var slice = scratch.uploadStaging(data, 4, GpuBuffer.USAGE_COPY_SRC);
        var source = (Storage)slice.buffer();
        buffer.update(dst.offset(), source.address + slice.offset(), data.remaining());
        Bridge.copy(source.handle(), slice.offset(), buffer.handle(), dst.offset(), data.remaining());
    }

    @Override
    public void copyToBuffer(GpuBufferSlice source, GpuBufferSlice target) {
        outside();
        if (source.length() == 0) return;
        var dst = (Storage)target.buffer();
        dst.invalidate();
        Bridge.copy(NacreFrame.read(source.buffer()), source.offset(), dst.handle(), target.offset(), source.length());
    }

    @Override
    public void writeToTexture(GpuTexture target, ByteBuffer bytes, int level, int layer, int x, int y, int w, int h) {
        outside();
        int texel = target.getFormat().blockSize();
        var source = scratch.uploadStaging(bytes, Math.max(4, texel), GpuBuffer.USAGE_COPY_SRC);
        copyBufferToTexture(source, 0, 0, w, h, target, x, y, w, h, level, layer);
    }

    @Override
    public void copyBufferToTexture(GpuBufferSlice src, int sx, int sy, int stride, int rows, GpuTexture dst,
                                    int x, int y, int w, int h, int level, int layer) {
        outside();
        int pixel = dst.getFormat().blockSize();
        long start = src.offset() + (sx + (long)sy * stride) * pixel;
        Bridge.transfer(((Image)dst).write(false), level, layer, x, y, w, h, NacreFrame.read(src.buffer()), start,
                Math.multiplyExact(stride, pixel), true);
    }

    @Override
    public void copyTextureToBuffer(GpuTexture src, GpuBuffer dst, long offset, int level, int x, int y, int w, int h) {
        outside();
        ((Storage)dst).invalidate();
        Bridge.transfer(NacreFrame.read(src), level, 0, x, y, w, h, NacreFrame.read(dst), offset,
                Math.multiplyExact(w, src.getFormat().blockSize()), false);
    }

    @Override
    public void copyTextureToTexture(GpuTexture src, GpuTexture dst, int level, int x, int y, int sx, int sy, int w, int h) {
        outside();
        Bridge.blit(NacreFrame.read(src), ((Image)dst).write(false), level, sx, sy, x, y, w, h);
    }

    @Override public void writeTimestamp(GpuQueryPool pool, int index) { ((ClockQueries)pool).stamp(index); }

    @Override
    public GpuFence createFence() {
        return new GpuFence() {
            private final long target = serial;
            private boolean signaled;
            @Override public void close() { signaled = true; }
            @Override
            public boolean awaitCompletion(long timeoutNs) {
                if (signaled) return true;
                if (target == serial) {
                    if (timeoutNs == 0) return false;
                    throw new IllegalStateException("Fence not yet submitted");
                }
                return signaled = Bridge.waitFor(target, timeoutNs);
            }
        };
    }
}
