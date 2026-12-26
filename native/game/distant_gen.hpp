#pragma once
#import <Metal/Metal.h>
#include <cstdint>
#include <cstring>
#include <stdexcept>
#include <vector>

struct SeedGenTileJob {
    uint64_t key;
    int32_t originX;
    int32_t originZ;
    int32_t stride;
    uint32_t lod;
    uint32_t octaveBaseOffset;
    uint32_t pad;
};

struct SeedGenResult {
    uint64_t key;
    uint32_t opaqueCount;
    uint32_t waterCount;
    uint32_t totalBytes;
    uint32_t pad;
};

struct SeedGenProbeInput {
    int32_t wx;
    int32_t wy;
    int32_t wz;
    uint32_t octaveBaseOffset;
};

struct SeedGenProbeOutput {
    float surface;
    float density;
    float climate[6];
    uint32_t biomeIdx;
    uint32_t topStyle;
    uint32_t clayStyle;
    uint32_t pad1;
};

static_assert(sizeof(SeedGenTileJob) == 32);
static_assert(sizeof(SeedGenResult) == 24);
static_assert(sizeof(SeedGenProbeInput) == 16);
static_assert(sizeof(SeedGenProbeOutput) == 48);

struct SeedGenGpu {
    static constexpr uint32_t maxBatch = 32;
    static constexpr uint32_t columnsPerTile = 34 * 34;
    static constexpr uint32_t columnBytes = 40;
    static constexpr uint32_t cellBytes = 24;
    static constexpr uint32_t distantPrefixBytes = 64 + ((columnsPerTile + 7) & ~7);
    static constexpr uint32_t maxQuadsPerTile = 16384;
    static constexpr uint32_t stagingStride = distantPrefixBytes + maxQuadsPerTile * 8;
    static constexpr uint32_t slotCount = 2;

    struct Slot {
        id<MTL4CommandAllocator> allocator = nil;
        id<MTL4CommandBuffer> command = nil;
        id<MTL4ArgumentTable> table = nil;
        id<MTLResidencySet> residency = nil;
        Buffer jobs = nil;
        Buffer octaves = nil;
        Buffer cells = nil;
        Buffer columns = nil;
        Buffer staging = nil;
        Buffer results = nil;
        Buffer constants = nil;
        uint64_t ticket = 0;
        uint32_t count = 0;
        bool inFlight = false;
    };

    id<MTL4CommandQueue> queue = nil;
    id<MTLSharedEvent> event = nil;
    ComputePipeline cellsPipe = nil;
    ComputePipeline columnsPipe = nil;
    ComputePipeline meshPipe = nil;
    Buffer program = nil;
    uint64_t nextTicket = 0;
    uint64_t generatedTiles = 0;
    Slot slots[slotCount];

    static Buffer makeShared(size_t bytes) {
        size_t aligned = std::max<size_t>(256, (bytes + 255) & ~size_t(255));
        Buffer buf = [device newBufferWithLength:aligned options:MTLResourceStorageModeShared];
        if (!buf) throw std::runtime_error("Cannot allocate Nacre SeedGen shared buffer");
        return buf;
    }

    static Buffer makePrivate(size_t bytes) {
        size_t aligned = std::max<size_t>(256, (bytes + 255) & ~size_t(255));
        Buffer buf = [device newBufferWithLength:aligned options:MTLResourceStorageModePrivate];
        if (!buf) throw std::runtime_error("Cannot allocate Nacre SeedGen private buffer");
        return buf;
    }

    void ensureInit() {
        if (queue) return;
        NSError *error = nil;
        auto qDesc = [MTL4CommandQueueDescriptor new];
        qDesc.label = @"Nacre SeedGen";
        queue = [device newMTL4CommandQueueWithDescriptor:qDesc error:&error];
        if (!queue) throw std::runtime_error(error ? error.localizedDescription.UTF8String : "Cannot create SeedGen queue");
        event = [device newSharedEvent];
        if (!event) throw std::runtime_error("Cannot create SeedGen event");

        Compilation pipes;
        pipes.add(cellsPipe, computeDescriptor(@"seedgenCells"));
        pipes.add(columnsPipe, computeDescriptor(@"seedgenColumns"));
        pipes.add(meshPipe, computeDescriptor(@"seedgenMesh"));
        pipes.finish();

        for (uint32_t i = 0; i < slotCount; ++i) {
            auto &slot = slots[i];
            slot.allocator = [device newCommandAllocator];
            slot.command = [device newCommandBuffer];
            auto tDesc = [MTL4ArgumentTableDescriptor new];
            tDesc.maxBufferBindCount = 8;
            tDesc.initializeBindings = YES;
            slot.table = [device newArgumentTableWithDescriptor:tDesc error:&error];
            if (!slot.table) throw std::runtime_error(error ? error.localizedDescription.UTF8String : "Cannot create SeedGen table");
            auto rDesc = [MTLResidencySetDescriptor new];
            rDesc.label = @"Nacre SeedGen slot";
            rDesc.initialCapacity = 16;
            slot.residency = [device newResidencySetWithDescriptor:rDesc error:&error];
            if (!slot.residency) throw std::runtime_error(error ? error.localizedDescription.UTF8String : "Cannot create SeedGen residency");
            slot.jobs = makeShared(size_t(maxBatch) * sizeof(SeedGenTileJob));
            slot.octaves = makeShared(size_t(maxBatch) * 256 * 8);
            slot.cells = makePrivate(size_t(maxBatch) * columnsPerTile * cellBytes);
            slot.columns = makePrivate(size_t(maxBatch) * columnsPerTile * columnBytes);
            slot.staging = makeShared(size_t(maxBatch) * stagingStride);
            slot.results = makeShared(size_t(maxBatch) * sizeof(SeedGenResult));
            slot.constants = makeShared(256);
            auto *consts = reinterpret_cast<uint32_t *>(slot.constants.contents);
            consts[0] = stagingStride;
            consts[1] = maxQuadsPerTile;
            [queue addResidencySet:slot.residency];
        }
    }

    void waitAll() {
        if (!event) return;
        for (uint32_t i = 0; i < slotCount; ++i) {
            if (slots[i].inFlight) {
                [event waitUntilSignaledValue:slots[i].ticket timeoutMS:5000];
                slots[i].inFlight = false;
                slots[i].count = 0;
            }
        }
    }

    void setProgram(const void *bytes, size_t len) {
        ensureInit();
        waitAll();
        program = makeShared(len);
        memcpy(program.contents, bytes, len);
    }

    void clear() {
        waitAll();
        program = nil;
    }

    bool hasFreeSlot() const {
        for (uint32_t i = 0; i < slotCount; ++i) {
            if (!slots[i].inFlight) return true;
        }
        return false;
    }

    // The terrain of 34 x 34 columns for each tile, then their looks, then the mesh.
    static void encode(id<MTL4ComputeCommandEncoder> enc, id<MTL4ArgumentTable> table, ComputePipeline cellsPipe,
                       ComputePipeline columnsPipe, ComputePipeline meshPipe, Buffer program, Buffer jobs, Buffer octaves,
                       Buffer cells, Buffer columns, Buffer staging, Buffer results, Buffer constants, uint32_t count) {
        MTLSize grid = MTLSizeMake((34 + 7) / 8, (34 + 7) / 8, count);
        auto wait = [&] {
            [enc barrierAfterEncoderStages:MTLStageDispatch beforeEncoderStages:MTLStageDispatch
                visibilityOptions:MTL4VisibilityOptionDevice];
        };
        [enc setArgumentTable:table];
        [enc setComputePipelineState:cellsPipe];
        [table setAddress:program.gpuAddress atIndex:0];
        [table setAddress:jobs.gpuAddress atIndex:1];
        [table setAddress:octaves.gpuAddress atIndex:2];
        [table setAddress:cells.gpuAddress atIndex:3];
        [enc dispatchThreadgroups:grid threadsPerThreadgroup:MTLSizeMake(8, 8, 1)];
        wait();
        [enc setComputePipelineState:columnsPipe];
        [table setAddress:cells.gpuAddress atIndex:2];
        [table setAddress:columns.gpuAddress atIndex:3];
        [table setAddress:octaves.gpuAddress atIndex:4];
        [enc dispatchThreadgroups:grid threadsPerThreadgroup:MTLSizeMake(8, 8, 1)];
        wait();
        [enc setComputePipelineState:meshPipe];
        [table setAddress:jobs.gpuAddress atIndex:0];
        [table setAddress:columns.gpuAddress atIndex:1];
        [table setAddress:staging.gpuAddress atIndex:2];
        [table setAddress:results.gpuAddress atIndex:3];
        [table setAddress:constants.gpuAddress atIndex:4];
        [table setAddress:constants.gpuAddress + 4 atIndex:5];
        // One SIMD group per tile. Each lane owns one column of a layer or one row of walls.
        [enc dispatchThreadgroups:MTLSizeMake(count, 1, 1) threadsPerThreadgroup:MTLSizeMake(32, 1, 1)];
    }

    bool dispatch(const void *jobsData, size_t jobsBytes,
                  const void *octavesData, size_t octavesBytes, uint32_t count) {
        if (!program || count == 0 || count > maxBatch) return false;
        if (jobsBytes < size_t(count) * sizeof(SeedGenTileJob))
            throw std::runtime_error("Truncated SeedGen jobs buffer");
        Slot *chosen = nullptr;
        for (uint32_t i = 0; i < slotCount; ++i) {
            if (!slots[i].inFlight) {
                chosen = &slots[i];
                break;
            }
        }
        if (!chosen) return false;
        auto &slot = *chosen;
        if (slot.octaves.length < octavesBytes) {
            slot.octaves = makeShared(std::max(octavesBytes, slot.octaves.length * 2));
        }
        memcpy(slot.jobs.contents, jobsData, size_t(count) * sizeof(SeedGenTileJob));
        if (octavesBytes > 0) memcpy(slot.octaves.contents, octavesData, octavesBytes);

        [slot.residency removeAllAllocations];
        id<MTLAllocation> allocs[] = {program, slot.jobs, slot.octaves, slot.cells, slot.columns, slot.staging, slot.results, slot.constants};
        [slot.residency addAllocations:allocs count:8];
        [slot.residency commit];

        [slot.allocator reset];
        [slot.command beginCommandBufferWithAllocator:slot.allocator];
        slot.command.label = @"Nacre SeedGen batch";

        auto enc = [slot.command computeCommandEncoder];
        enc.label = @"Nacre SeedGen terrain + mesh";
        encode(enc, slot.table, cellsPipe, columnsPipe, meshPipe, program, slot.jobs, slot.octaves,
               slot.cells, slot.columns, slot.staging, slot.results, slot.constants, count);

        [enc endEncoding];
        [slot.command endCommandBuffer];

        id<MTL4CommandBuffer> list[] = {slot.command};
        [queue commit:list count:1];
        slot.ticket = ++nextTicket;
        [queue signalEvent:event value:slot.ticket];
        slot.count = count;
        slot.inFlight = true;
        return true;
    }

    template <typename AcceptFn>
    uint32_t poll(AcceptFn &&accept) {
        if (!event) return 0;
        uint64_t signaled = event.signaledValue;
        uint32_t total = 0;
        for (uint32_t i = 0; i < slotCount; ++i) {
            auto &slot = slots[i];
            if (!slot.inFlight || signaled < slot.ticket) continue;
            auto *res = reinterpret_cast<const SeedGenResult *>(slot.results.contents);
            auto *stagingBase = reinterpret_cast<const uint8_t *>(slot.staging.contents);
            for (uint32_t b = 0; b < slot.count; ++b) {
                accept(res[b], stagingBase + size_t(b) * stagingStride);
                ++generatedTiles;
                ++total;
            }
            slot.inFlight = false;
            slot.count = 0;
        }
        return total;
    }

    ~SeedGenGpu() {
        waitAll();
        if (queue) {
            for (uint32_t i = 0; i < slotCount; ++i) {
                if (slots[i].residency) [queue removeResidencySet:slots[i].residency];
            }
        }
    }
};

/**
 * Standalone Metal 4 GPU SeedGen test runner used by JUnit SeedGenGpuTest to validate
 * numerical parity against MC 26.4 Java samplers and verify GPU mesh output on real hardware.
 */
inline void seedgenRunStandalone(const char *shaderPath,
                                 const void *programBytes, size_t programLen,
                                 const void *probeInputs, uint32_t probeCount,
                                 const void *probeOctaves, size_t probeOctBytes,
                                 void *probeOutputs,
                                 const void *tileJobs, uint32_t tileCount,
                                 const void *tileOctaves, size_t tileOctaveBytes,
                                 void *tileResultsOut,
                                 void *meshesOut, size_t meshesCap,
                                 int64_t *elapsedNanosOut) {
    @autoreleasepool {
        id<MTLDevice> dev = MTLCreateSystemDefaultDevice();
        if (!dev) throw std::runtime_error("No Metal device available");
        NSError *error = nil;
        NSString *source = [NSString stringWithContentsOfFile:[NSString stringWithUTF8String:shaderPath]
                                                     encoding:NSUTF8StringEncoding error:&error];
        if (!source) throw std::runtime_error(error ? error.localizedDescription.UTF8String : "Cannot read shader source");
        auto opts = [MTLCompileOptions new];
        opts.languageVersion = MTLLanguageVersion4_0;
        id<MTLLibrary> lib = [dev newLibraryWithSource:source options:opts error:&error];
        if (!lib) throw std::runtime_error(error ? error.localizedDescription.UTF8String : "Cannot compile terrain.metal");

        auto cDesc = [MTL4CompilerDescriptor new];
        id<MTL4Compiler> compiler = [dev newCompilerWithDescriptor:cDesc error:&error];
        if (!compiler) throw std::runtime_error(error ? error.localizedDescription.UTF8String : "Cannot create MTL4Compiler");

        auto makePipe = [&](NSString *name) -> id<MTLComputePipelineState> {
            auto fn = [MTL4LibraryFunctionDescriptor new];
            fn.library = lib;
            fn.name = name;
            auto desc = [MTL4ComputePipelineDescriptor new];
            desc.computeFunctionDescriptor = fn;
            id<MTLComputePipelineState> p = [compiler newComputePipelineStateWithDescriptor:desc compilerTaskOptions:nil error:&error];
            if (!p) throw std::runtime_error(error ? error.localizedDescription.UTF8String : "Cannot compile compute pipeline");
            return p;
        };

        id<MTLComputePipelineState> probePipe = makePipe(@"seedgenProbe");
        id<MTLComputePipelineState> cellPipe = makePipe(@"seedgenCells");
        id<MTLComputePipelineState> colPipe = makePipe(@"seedgenColumns");
        id<MTLComputePipelineState> meshPipe = makePipe(@"seedgenMesh");

        auto qDesc = [MTL4CommandQueueDescriptor new];
        id<MTL4CommandQueue> q = [dev newMTL4CommandQueueWithDescriptor:qDesc error:&error];
        id<MTL4CommandAllocator> alloc = [dev newCommandAllocator];
        id<MTL4CommandBuffer> cmd = [dev newCommandBuffer];
        auto tDesc = [MTL4ArgumentTableDescriptor new];
        tDesc.maxBufferBindCount = 8;
        tDesc.initializeBindings = YES;
        id<MTL4ArgumentTable> tbl = [dev newArgumentTableWithDescriptor:tDesc error:&error];
        auto rDesc = [MTLResidencySetDescriptor new];
        rDesc.initialCapacity = 16;
        id<MTLResidencySet> res = [dev newResidencySetWithDescriptor:rDesc error:&error];
        id<MTLSharedEvent> ev = [dev newSharedEvent];

        auto buf = [&](size_t len) -> id<MTLBuffer> {
            return [dev newBufferWithLength:std::max<size_t>(256, len) options:MTLResourceStorageModeShared];
        };

        id<MTLBuffer> progBuf = buf(programLen);
        memcpy(progBuf.contents, programBytes, programLen);

        id<MTLBuffer> pInBuf = buf(size_t(std::max(1u, probeCount)) * sizeof(SeedGenProbeInput));
        id<MTLBuffer> pOctBuf = buf(std::max<size_t>(256, probeOctBytes));
        id<MTLBuffer> pOutBuf = buf(size_t(std::max(1u, probeCount)) * sizeof(SeedGenProbeOutput));
        if (probeCount > 0) {
            memcpy(pInBuf.contents, probeInputs, size_t(probeCount) * sizeof(SeedGenProbeInput));
            if (probeOctBytes > 0) memcpy(pOctBuf.contents, probeOctaves, probeOctBytes);
        }

        uint32_t safeTiles = std::max(1u, tileCount);
        id<MTLBuffer> bJobsBuf = buf(size_t(safeTiles) * sizeof(SeedGenTileJob));
        id<MTLBuffer> bOctBuf = buf(std::max<size_t>(256, tileOctaveBytes));
        id<MTLBuffer> bCellsBuf = buf(size_t(safeTiles) * SeedGenGpu::columnsPerTile * SeedGenGpu::cellBytes);
        id<MTLBuffer> bColsBuf = buf(size_t(safeTiles) * SeedGenGpu::columnsPerTile * SeedGenGpu::columnBytes);
        id<MTLBuffer> bStageBuf = buf(size_t(safeTiles) * SeedGenGpu::stagingStride);
        id<MTLBuffer> bResBuf = buf(size_t(safeTiles) * sizeof(SeedGenResult));
        id<MTLBuffer> constBuf = buf(256);
        auto *consts = reinterpret_cast<uint32_t *>(constBuf.contents);
        consts[0] = SeedGenGpu::stagingStride;
        consts[1] = SeedGenGpu::maxQuadsPerTile;
        if (tileCount > 0) {
            memcpy(bJobsBuf.contents, tileJobs, size_t(tileCount) * sizeof(SeedGenTileJob));
            if (tileOctaveBytes > 0) memcpy(bOctBuf.contents, tileOctaves, tileOctaveBytes);
        }

        id<MTLAllocation> all[] = {progBuf, pInBuf, pOctBuf, pOutBuf, bJobsBuf, bOctBuf, bCellsBuf, bColsBuf, bStageBuf, bResBuf, constBuf};
        [res addAllocations:all count:11];
        [res commit];
        [q addResidencySet:res];

        uint64_t t0 = clock_gettime_nsec_np(CLOCK_UPTIME_RAW);
        [cmd beginCommandBufferWithAllocator:alloc];
        auto enc = [cmd computeCommandEncoder];
        [enc setArgumentTable:tbl];

        if (probeCount > 0) {
            [enc setComputePipelineState:probePipe];
            [tbl setAddress:progBuf.gpuAddress atIndex:0];
            [tbl setAddress:pInBuf.gpuAddress atIndex:1];
            [tbl setAddress:pOctBuf.gpuAddress atIndex:2];
            [tbl setAddress:pOutBuf.gpuAddress atIndex:3];
            [enc dispatchThreadgroups:MTLSizeMake(probeCount, 1, 1) threadsPerThreadgroup:MTLSizeMake(1, 1, 1)];
        }
        if (tileCount > 0) {
            SeedGenGpu::encode(enc, tbl, cellPipe, colPipe, meshPipe, progBuf, bJobsBuf, bOctBuf,
                               bCellsBuf, bColsBuf, bStageBuf, bResBuf, constBuf, tileCount);
        }
        [enc endEncoding];
        [cmd endCommandBuffer];

        id<MTL4CommandBuffer> list[] = {cmd};
        [q commit:list count:1];
        [q signalEvent:ev value:1];
        if (![ev waitUntilSignaledValue:1 timeoutMS:5000]) {
            throw std::runtime_error("Standalone SeedGen GPU timed out");
        }
        uint64_t t1 = clock_gettime_nsec_np(CLOCK_UPTIME_RAW);
        if (elapsedNanosOut) *elapsedNanosOut = int64_t(t1 - t0);

        if (probeCount > 0 && probeOutputs) {
            memcpy(probeOutputs, pOutBuf.contents, size_t(probeCount) * sizeof(SeedGenProbeOutput));
        }
        if (tileCount > 0 && tileResultsOut) {
            memcpy(tileResultsOut, bResBuf.contents, size_t(tileCount) * sizeof(SeedGenResult));
            if (meshesOut) memcpy(meshesOut, bStageBuf.contents, std::min(meshesCap, size_t(tileCount) * SeedGenGpu::stagingStride));
        }
        [q removeResidencySet:res];
    }
}
