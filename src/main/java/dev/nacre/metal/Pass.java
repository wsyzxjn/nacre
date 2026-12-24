package dev.nacre.metal;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.commands.RenderPass.RenderArea;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import com.mojang.renderpearl.util.TextureViewAndSampler;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.function.Supplier;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

/** Keeps logical RenderPearl state across subpasses and Nacre's interruption for water. */
final class Pass implements RenderPassBackend {
    private static final int ATTACHMENT = 40;
    private static final int RECORD = 24;
    private static final int BUFFER = 0, INLINE = 1, TEXTURE = 2, SAMPLER = 3, INDEX = 4;
    static final int BATCH_BYTES = RECORD * (Bindings.MAX_UNIFORMS + Bindings.SAMPLERS + Bindings.VERTEX_COUNT + 1);

    private final Commands queue;
    private final RenderPassDescriptor descriptor;
    private final RenderArea area;
    private final long packet;
    private final Object[] inputs = new Object[Bindings.MAX_UNIFORMS];
    private final GpuBufferSlice[] streams = new GpuBufferSlice[Bindings.VERTEX_COUNT];
    private final ArrayList<String> markers;
    private record Range(GpuBufferSlice slice, GpuFormat format) {}
    private HashMap<Range, Long> texelViews;
    private RenderArea viewport, clip;
    private Storage indices;
    private IndexType indexType;
    private int subpass, width, height, count, changedStreams;
    private long opened, changed;
    private Pipeline pipeline;
    private GpuFormat depth;
    private boolean indexDirty, ended;

    Pass(Commands queue, RenderPassDescriptor descriptor) {
        this.queue = queue;
        this.descriptor = descriptor;
        this.area = descriptor.renderArea();
        this.packet = MemoryUtil.memAddress(queue.bindings);
        this.markers = queue.driver.labels ? new ArrayList<>() : null;
        begin();
    }

    private static int attachment(int raw) {
        return (raw & 255) == 255 ? -1 : raw & 255;
    }

    private Image.View view(int index) {
        var list = descriptor.attachments();
        if (index < 0 || index >= list.size() || list.get(index) == null) return null;
        return (Image.View)list.get(index).textureView();
    }

    private void attach(ByteBuffer block, int position, int index, boolean z) {
        var view = view(index);
        if (view == null) return;
        var attachment = descriptor.attachments().get(index);
        boolean first = (opened & (1L << index)) == 0;
        opened |= 1L << index;
        var value = first ? attachment.clearValue() : null;
        width = view.getWidth(0);
        height = view.getHeight(0);
        boolean discard = first && !attachment.load() && area.fillsTexture(view);
        boolean clear = value != null && (z || value.color() != null);
        if (z) depth = view.texture().getFormat();
        block.putLong(position, view.write(discard || (clear && area.fillsTexture(view))));
        block.putInt(position + 8, clear ? 2 : discard ? 1 : 0);
        if (clear) {
            if (z) {
                block.putInt(position + 12, Byte.toUnsignedInt(value.stencil()));
                block.putDouble(position + 32, value.depth());
            } else {
                value.color().get(position + 16, block);
            }
        }
    }

    private RenderPassLayout.Subpass layout() { return descriptor.layout().subpass(subpass); }

    private void begin() {
        depth = null;
        try (var stack = MemoryStack.stackPush()) {
            var colors = layout().colorAttachments();
            var targets = stack.calloc(8, ATTACHMENT * (colors.size() + 1));
            for (int i = 0; i < colors.size(); i++)
                attach(targets, i * ATTACHMENT, attachment(colors.getByte(i)), false);
            attach(targets, colors.size() * ATTACHMENT, attachment(layout().depthStencilAttachment()), true);
            Bridge.begin(MemoryUtil.memAddress(targets), colors.size(), area.x(), area.y(), area.width(), area.height(),
                    queue.driver.labels ? descriptor.label().get() : null);
        }
        if (markers != null) markers.forEach(Bridge::group);
        if (pipeline != null) install();
        if (viewport != null) Bridge.viewport(viewport.x(), viewport.y(), viewport.width(), viewport.height());
        if (clip != null) Bridge.scissor(clip.x(), clip.y(), clip.width(), clip.height());
        for (int i = 0; i < streams.length; i++) {
            if (streams[i] != null && !streams[i].buffer().isClosed()) changedStreams |= 1 << i;
        }
        indexDirty = indices != null && !indices.isClosed();
    }

    private void suspend() {
        if (ended) throw new IllegalStateException("Render pass has ended");
        if (markers != null) for (int i = markers.size(); i > 0; --i) Bridge.group(null);
        Bridge.end();
    }

    @Override public void nextSubpass() {
        if (subpass + 1 >= descriptor.layout().subpasses().size()) throw new IllegalStateException("No next subpass");
        suspend();
        ++subpass;
        pipeline = null;
        begin();
    }

    void interrupt(Runnable world) {
        suspend();
        try {
            world.run();
        } finally {
            begin();
        }
    }

    void finish() {
        suspend();
        ended = true;
        if (texelViews != null) texelViews.values().forEach(Bridge::release);
    }

    @Override public void pushDebugGroup(Supplier<String> label) {
        if (markers == null) return;
        String text = label.get();
        markers.add(text);
        Bridge.group(text);
    }

    @Override public void popDebugGroup() {
        if (markers == null) return;
        markers.removeLast();
        Bridge.group(null);
    }

    private void install() {
        pipeline.apply(depth);
        changed = pipeline.bindings.mask;
    }

    @Override public void setPipeline(BackendRenderPipeline next) {
        pipeline = (Pipeline)next;
        Arrays.fill(inputs, 0, pipeline.bindings.slots.length, null);
        install();
    }

    @Override public void setUniform(int index, Object value) {
        inputs[index] = value;
        changed |= 1L << index;
        // A clear nobody has seen yet needs a pass of its own before the texture is sampled.
        if (value instanceof TextureViewAndSampler sampled && sampled.view() instanceof Image.View view && view.image().cleared())
            interrupt(view.image()::settle);
    }

    @Override public void pushConstants(ByteBuffer value) {
        Bridge.constants(MemoryUtil.memAddress(value), value.remaining());
    }

    @Override public void setViewport(int x, int y, int w, int h) {
        if (w <= 0 || h <= 0) return;
        viewport = new RenderArea(x, y, w, h);
        Bridge.viewport(x, y, w, h);
    }

    @Override public void enableScissor(int x, int y, int w, int h) {
        int x0 = Math.clamp(x, 0, width), y0 = Math.clamp(y, 0, height);
        int sw = Math.clamp((long)x + w, x0, width) - x0;
        int sh = Math.clamp((long)y + h, y0, height) - y0;
        clip = new RenderArea(x0, y0, sw, sh);
        Bridge.scissor(x0, y0, sw, sh);
    }

    @Override public void disableScissor() { enableScissor(area.x(), area.y(), area.width(), area.height()); }

    @Override public void setVertexBuffer(int index, GpuBufferSlice value) {
        if (value == null || value.equals(streams[index])) return;
        streams[index] = value;
        changedStreams |= 1 << index;
    }

    @Override public void setIndexBuffer(GpuBuffer buffer, IndexType type) {
        if (indices == buffer && indexType == type) return;
        indices = (Storage) buffer;
        indexType = type;
        indexDirty = true;
    }

    private void emit(int kind, int slot, long object, long argument) {
        long address = packet + (long)RECORD * count++;
        MemoryUtil.memPutInt(address, kind);
        MemoryUtil.memPutInt(address + 4, slot);
        MemoryUtil.memPutLong(address + 8, object);
        MemoryUtil.memPutLong(address + 16, argument);
    }

    private void uniform(int index) {
        var slot = pipeline.bindings.slots[index];
        var decl = slot.uniform();
        Object value = inputs[index];
        if (decl.type() == com.mojang.renderpearl.api.pipeline.UniformType.INPUT_ATTACHMENT)
            value = view(attachment(layout().inputAttachments().getByte(decl.inputAttachmentIndex())));
        if (value == null) throw new IllegalStateException("Missing " + decl.name() + " in " + pipeline.name);
        switch (decl.type()) {
            case INPUT_ATTACHMENT -> emit(TEXTURE, slot.texture(), ((Image.View)value).handle(), 0);
            case COMBINED_IMAGE_SAMPLER -> {
                var combined = (TextureViewAndSampler)value;
                emit(TEXTURE, slot.texture(), ((Image.View)combined.view()).handle(), pipeline.bindings.vertex >>> index & 1);
                emit(SAMPLER, slot.sampler(), ((Sampler)combined.sampler()).handle(), 0);
            }
            case UNIFORM_BUFFER -> {
                var slice = (GpuBufferSlice)value;
                Storage block = (Storage)slice.buffer();
                long bytes = (slice.length() + 15L) & ~15L;
                long copy = block.snapshot(slice.offset(), bytes);
                if (copy == 0) emit(BUFFER, slot.buffer(), block.handle(), slice.offset());
                else emit(INLINE, slot.buffer(), copy, bytes);
            }
            case TEXEL_BUFFER -> {
                if (texelViews == null) texelViews = new HashMap<>();
                long handle = texelViews.computeIfAbsent(new Range((GpuBufferSlice)value, decl.gpuFormat()), key ->
                        Bridge.texels(NacreFrame.read(key.slice.buffer()), key.slice.offset(), key.slice.length(),
                                Formats.pixel(key.format), key.format.blockSize()));
                emit(TEXTURE, slot.texture(), handle, pipeline.bindings.vertex >>> index & 1);
            }
        }
    }

    private boolean ready() {
        if (pipeline == null) {
            if (Driver.DEBUG) ++Diagnostics.skipped;
            return false;
        }
        if (Driver.DEBUG) ++Diagnostics.draws;
        if ((changed | changedStreams) == 0 && !indexDirty) return true;
        count = 0;
        for (long bits = changed; bits != 0; bits &= bits - 1) uniform(Long.numberOfTrailingZeros(bits));
        for (int bits = changedStreams; bits != 0; bits &= bits - 1) {
            int i = Integer.numberOfTrailingZeros(bits);
            var slice = streams[i];
            emit(BUFFER, Bindings.VERTICES + i, NacreFrame.read(slice.buffer()), slice.offset());
        }
        if (indexDirty) emit(INDEX, 0, indices.handle(), indexType.bytes);
        Bridge.bind(packet, count);
        changed = 0;
        changedStreams = 0;
        indexDirty = false;
        return true;
    }

    @Override public void draw(int vertices, int instances, int first, int baseInstance) {
        if (vertices <= 0 || instances <= 0 || !ready()) return;
        if (pipeline.topology == PrimitiveTopology.TRIANGLE_FAN) fan(vertices, instances, 0, first, baseInstance, false);
        else Bridge.draw(pipeline.mode, false, vertices, instances, first, 0, baseInstance);
    }

    @Override public void drawIndexed(int n, int instances, int first, int vertex, int baseInstance) {
        if (n <= 0 || instances <= 0 || !ready()) return;
        if (pipeline.topology == PrimitiveTopology.TRIANGLE_FAN) fan(n, instances, first, vertex, baseInstance, true);
        else Bridge.draw(pipeline.mode, true, n, instances, first, vertex, baseInstance);
    }

    private int fanVertex(int i, boolean indexed) {
        if (!indexed) return i;
        long start = indices.address + (long)i * indexType.bytes;
        return indexType == IndexType.INT ? MemoryUtil.memGetInt(start) : Short.toUnsignedInt(MemoryUtil.memGetShort(start));
    }

    private void fan(int n, int instances, int first, int vertex, int baseInstance, boolean indexed) {
        if (n < 3) return;
        try (var buffer = queue.transientMemory().allocateGpuMapped((n - 2L) * 12, 4, GpuBuffer.USAGE_INDEX)) {
            var output = buffer.data().asIntBuffer();
            int root = fanVertex(first, indexed), last = fanVertex(first + 1, indexed);
            for (int i = 2; i < n; i++) {
                int next = fanVertex(first + i, indexed);
                output.put(root).put(last).put(next);
                last = next;
            }
            count = 0;
            emit(INDEX, 0, NacreFrame.read(buffer.slice().buffer()), Integer.BYTES);
            Bridge.bind(packet, count);
            Bridge.draw(pipeline.mode, true, output.position(), instances, (int)(buffer.slice().offset() / 4), vertex, baseInstance);
            indexDirty = indices != null;
        }
    }

    @Override public void multiDraw(IntBuffer data, int instances, int first, int n) {
        if (n > 0 && ready()) Bridge.drawMany(pipeline.mode, false, n, instances, first, MemoryUtil.memAddress(data), 0, 0);
    }

    @Override public void multiDraw(IntBuffer starts, IntBuffer sizes, int n) {
        if (n > 0 && ready()) Bridge.drawMany(pipeline.mode, false, n, 1, 0, MemoryUtil.memAddress(starts),
                MemoryUtil.memAddress(sizes), 0);
    }

    @Override public void multiDrawIndexed(IntBuffer data, int instances, int first, int n) {
        if (n > 0 && ready()) Bridge.drawMany(pipeline.mode, true, n, instances, first, MemoryUtil.memAddress(data), 0, 0);
    }

    @Override public void multiDrawIndexed(PointerBuffer offsets, IntBuffer sizes, IntBuffer bases, int n) {
        if (n > 0 && ready()) Bridge.drawMany(pipeline.mode, true, n, 1, 0, MemoryUtil.memAddress(offsets),
                MemoryUtil.memAddress(sizes), MemoryUtil.memAddressSafe(bases));
    }

    private void indirect(GpuBufferSlice args, int n, boolean indexed) {
        if (n > 0 && ready()) Bridge.indirect(pipeline.mode, indexed, NacreFrame.read(args.buffer()), args.offset(), n);
    }
    @Override public void drawIndexedIndirect(GpuBufferSlice args, int n) { indirect(args, n, true); }
    @Override public void drawIndirect(GpuBufferSlice args, int n) { indirect(args, n, false); }
    @Override public void writeTimestamp(GpuQueryPool pool, int index) { queue.writeTimestamp(pool, index); }
}
