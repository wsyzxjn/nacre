package dev.nacre.metal;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.buffers.TransientMemory;
import com.mojang.renderpearl.backend.util.TransientBlockAllocator;
import com.mojang.renderpearl.backend.util.TransientBlockAllocator.Allocator;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.util.Mth;
import org.lwjgl.system.MemoryUtil;

/** Both upload paths use RenderPearl's allocator over host-visible Metal memory. */
final class Scratch implements TransientMemory, AutoCloseable {
    private static final int BLOCK = 1 << 20;
    private static final int USAGE = GpuBuffer.USAGE_HINT_CLIENT_STORAGE | GpuBuffer.USAGE_MAP_READ
            | GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_COPY_SRC
            | GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER | GpuBuffer.USAGE_INDEX
            | GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_INDIRECT_PARAMETERS;
    private final TransientBlockAllocator<Allocator.CpuBlock> cpu =
            new TransientBlockAllocator<>(BLOCK, 16, Allocator.CpuBlock.memalloc());
    private final TransientBlockAllocator<Page> shared;

    private record Page(Storage memory) implements Allocator.Block {
        @Override public boolean suboptimal() { return false; }
    }

    Scratch(Driver owner) {
        shared = new TransientBlockAllocator<>(BLOCK, 1L << 62, Allocator.create(
                length -> new Page(new Storage(owner, length, USAGE, "Nacre staging")),
                page -> page.memory.close()));
    }

    Runnable submit() {
        cpu.rotate().run();
        return shared.rotate();
    }

    @Override public void close() {
        shared.close();
        cpu.close();
    }

    @Override
    public ByteBuffer allocateCpu(long bytes, long alignment, long min, long stride) {
        var area = cpu.allocate(bytes, alignment, min, stride);
        return MemoryUtil.memByteBuffer(area.block().address() + area.offset(), Math.toIntExact(area.size()));
    }

    @Override
    public GpuBufferSlice allocateGpu(long bytes, long alignment, int usage, long min, long stride) {
        var area = shared.allocate(bytes, alignment, min, stride);
        return area.block().memory.slice(area.offset(), area.size());
    }

    @Override
    public GpuBufferSlice.MappedView allocateGpuMapped(long bytes, long alignment, int usage, long min, long stride) {
        var area = allocateGpu(bytes, alignment, usage, min, stride);
        return new GpuBufferSlice.MappedView(area, MemoryUtil.memByteBuffer(((Storage)area.buffer()).address +
                area.offset(), Math.toIntExact(area.length())), () -> {});
    }

    @Override
    public GpuBufferSlice.MappedView allocateStaging(long bytes, long alignment, int usage, long min, long stride) {
        return allocateGpuMapped(bytes, alignment, usage, min, stride);
    }

    @Override
    public GpuBufferSlice uploadGpu(List<ByteBuffer> data, long alignment, int usage, long min, long stride) {
        long bytes = 0;
        for (var piece : data) bytes = Mth.roundToward(bytes + piece.remaining(), alignment);
        var target = allocateGpu(bytes, alignment, usage, min, stride);
        long ptr = ((Storage)target.buffer()).address + target.offset();
        long written = 0;
        for (var piece : data) {
            int count = (int)Math.min(target.length() - written, piece.remaining());
            if (piece.isDirect()) MemoryUtil.memCopy(MemoryUtil.memAddress(piece), ptr + written, count);
            else MemoryUtil.memByteBuffer(ptr + written, count).put(piece.slice(piece.position(), count));
            written = Mth.roundToward(written + count, alignment);
            if (written >= target.length()) break;
        }
        return target;
    }

    @Override
    public GpuBufferSlice uploadStaging(List<ByteBuffer> data, long alignment, int usage, long min, long stride) {
        return uploadGpu(data, alignment, usage, min, stride);
    }

    @Override
    public List<GpuBufferSlice> multiUploadGpu(List<ByteBuffer> parts, long alignment, int usage) {
        var result = new ArrayList<GpuBufferSlice>(parts.size());
        for (var src : parts) {
            try (var mapped = allocateGpuMapped(src.remaining(), alignment, usage)) {
                mapped.data().put(src.duplicate());
                result.add(mapped.slice());
            }
        }
        return result;
    }

    @Override
    public List<GpuBufferSlice> multiUploadStaging(List<ByteBuffer> parts, long alignment, int usage) {
        return multiUploadGpu(parts, alignment, usage);
    }
}
