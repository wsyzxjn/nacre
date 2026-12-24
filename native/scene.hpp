#pragma once

using Origin = std::array<int32_t, 3>;
using Addresses = std::array<uint64_t, 2>;

static id<MTLHeap> makeHeap(MTLStorageMode storage, NSUInteger size) {
    auto desc = [MTLHeapDescriptor new];
    desc.storageMode = storage;
    desc.hazardTrackingMode = MTLHazardTrackingModeTracked;
    desc.size = size;
    auto result = [device newHeapWithDescriptor:desc];
    if (!result) throw std::runtime_error("Metal heap allocation failed");
    return result;
}

static MTL4AccelerationStructureTriangleGeometryDescriptor *triangleGeometry(MTL4BufferRange vertices, uint stride,
                                                                             MTL4BufferRange indices, uint indexBytes, bool opaque) {
    auto triangles = [MTL4AccelerationStructureTriangleGeometryDescriptor new];
    triangles.vertexBuffer = vertices;
    triangles.indexBuffer = indices;
    triangles.vertexFormat = MTLAttributeFormatFloat3;
    triangles.vertexStride = stride;
    triangles.indexType = indexBytes == 2 ? MTLIndexTypeUInt16 : MTLIndexTypeUInt32;
    triangles.triangleCount = indices.length / indexBytes / 3;
    triangles.opaque = opaque;
    return triangles;
}

struct HeapPool {
    struct Slab {
        id<MTLHeap> heap;
        uint idle = 0;
    };
    const char *label;
    MTLStorageMode storage;
    NSUInteger slabBytes;
    vector<Slab> slabs;

    HeapPool(const char *kind, MTLStorageMode mode, NSUInteger initial, NSUInteger growth)
        : label(kind), storage(mode), slabBytes(growth) {
        slabs.push_back({makeHeap(mode, initial), 0});
    }

    void makeResident() const {
        for (const auto &entry : slabs) ::resident(entry.heap);
    }

    NSUInteger usedBytes() const {
        NSUInteger total = 0;
        for (const auto &entry : slabs) total += entry.heap.usedSize;
        return total;
    }

    NSUInteger allocatedBytes() const {
        NSUInteger total = 0;
        for (const auto &entry : slabs) total += entry.heap.size;
        return total;
    }

    id<MTLHeap> grow(NSUInteger required) {
        constexpr NSUInteger quantum = 16ul << 20;
        NSUInteger target = std::max(slabBytes, ((required + quantum - 1) / quantum) * quantum);
        id<MTLHeap> next = makeHeap(storage, target);
        slabs.push_back({next, 0});
        ::resident(next);
        fprintf(stderr, "NACRE_METAL_HEAP action=grow kind=%s slabs=%zu added=%lu total=%lu used=%lu\n",
                label, slabs.size(), (unsigned long)target, (unsigned long)allocatedBytes(), (unsigned long)usedBytes());
        return next;
    }

    template<class Allocate> auto place(Allocate allocate, MTLSizeAndAlign sizing) {
        for (auto &entry : slabs) {
            if (auto result = allocate(entry.heap)) {
                entry.idle = 0;
                return result;
            }
        }
        auto result = allocate(grow(sizing.size + sizing.align));
        if (!result) throw std::runtime_error("Resident geometry heap exhausted");
        return result;
    }

    Buffer buffer(NSUInteger bytes) {
        return place([&](id<MTLHeap> heap) { return [heap newBufferWithLength:bytes options:MTLResourceStorageModeShared]; },
                     [device heapBufferSizeAndAlignWithLength:bytes options:MTLResourceStorageModeShared]);
    }

    Structure structure(NSUInteger bytes) {
        return place([&](id<MTLHeap> heap) { return [heap newAccelerationStructureWithSize:bytes]; },
                     [device heapAccelerationStructureSizeAndAlignWithSize:bytes]);
    }

    void prune() {
        constexpr uint idleLimit = 240;
        bool removed = false;
        for (size_t index = 1; index < slabs.size();) {
            auto &entry = slabs[index];
            if (entry.heap.usedSize == 0) {
                if (++entry.idle >= idleLimit) {
                    hold(entry.heap);
                    slabs.erase(slabs.begin() + index);
                    removed = true;
                    continue;
                }
            } else entry.idle = 0;
            ++index;
        }
        if (removed)
            fprintf(stderr, "NACRE_METAL_HEAP action=prune kind=%s slabs=%zu total=%lu used=%lu\n",
                    label, slabs.size(), (unsigned long)allocatedBytes(), (unsigned long)usedBytes());
    }
};

struct Mesh {
    Buffer vertices;
    Structure structure;
    // Ray geometry is contiguous: solid first, then cutouts and non-water translucent quads.
    std::array<uint, 2> faces = {};
    bool active = false;

    Addresses addresses() const {
        auto base = vertices.gpuAddress;
        return {base, faces[0] && faces[1] ? base + faces[0] * 4 * sizeof(Vertex) : 0};
    }

    bool sameGeometry(const Mesh &other) const {
        if (faces != other.faces) return false;
        auto points = static_cast<const Vertex *>(vertices.contents);
        auto previous = static_cast<const Vertex *>(other.vertices.contents);
        for (uint i = 0; i < (faces[0] + faces[1]) * 4; ++i)
            if (memcmp(points[i].position, previous[i].position, sizeof(Vertex::position))) return false;
        return true;
    }
};

struct Builds {
    NSMutableArray *descriptors = [NSMutableArray array], *objects = [NSMutableArray array];
    vector<NSUInteger> offsets;
    NSUInteger bytes = 0;
    uint faces = 0;
};

struct TransparentRun {
    size_t count;
    bool water;

    static void append(vector<TransparentRun> &runs, size_t count, bool water) {
        if (!count) return;
        if (!runs.empty() && runs.back().water == water) runs.back().count += count;
        else runs.push_back({count, water});
    }
};

struct Scene {
    Buffer bases, mask, indices, scratch;
    std::array<Buffer, 3> batches = {};
    std::array<Buffer, 2> shadowBatches = {};
    Texture atlas, waves, clouds, blueNoise;
    HeapPool vertexHeaps, structureHeaps;
    NSArray *pinned;
    Structure world;
    std::map<Origin, Mesh> meshes;
    Origin anchor = {};
    uint visible = 0;
    vector<TransparentRun> transparent;
    // The main view lists its sections from near to far. Where the batches of each start, by layer.
    struct Reach { float distance; std::array<uint, 2> first; };
    vector<Reach> reaches;
    simd_float3 reachEye = {};
    static constexpr auto usage = MTLAccelerationStructureUsagePreferFastIntersection;

    Scene(Texture water, Texture sky, Texture blue)
        : waves(water), clouds(sky), blueNoise(blue),
          vertexHeaps("vertex", MTLStorageModeShared, 128ul << 20, 64ul << 20),
          structureHeaps("structure", MTLStorageModePrivate, 256ul << 20, 128ul << 20) {}

    void makeHeapsResident() const {
        vertexHeaps.makeResident();
        structureHeaps.makeResident();
    }

    void pruneHeaps() {
        vertexHeaps.prune();
        structureHeaps.prune();
    }

    simd_float3 place(const Origin &origin) const {
        return {float(origin[0] - anchor[0]), float(origin[1] - anchor[1]), float(origin[2] - anchor[2])};
    }

    // How far a section may come closer than its center did when they were sorted. It spans 14 blocks from there, or 28 with
    // models that stand out by half a section.
    float slack(simd_float3 eye) const { return 29.f + simd_distance(eye, reachEye); }

    // No terrain in view is closer than this.
    float clearance(simd_float3 eye) const { return reaches.empty() ? INFINITY : std::max(0.f, reaches.front().distance - slack(eye)); }

    // Everything within the range comes before the first index, everything beyond it from the second one on.
    std::pair<size_t, size_t> divide(uint layer, simd_float3 eye, float range) const {
        float margin = slack(eye);
        auto from = [&](float limit) {
            auto entry = std::lower_bound(reaches.begin(), reaches.end(), limit,
                                          [](const Reach &item, float value) { return item.distance < value; });
            return entry == reaches.end() ? SIZE_MAX : size_t(entry->first[layer]);
        };
        return {from(range + margin), from(range - margin)};
    }

    NSUInteger usedBytes() const { return vertexHeaps.usedBytes() + structureHeaps.usedBytes(); }

    void prepare(Mesh &mesh, Builds &pending) {
        if (mesh.structure || !mesh.vertices) return;
        auto geometries = [NSMutableArray array];
        for (uint layer = 0; layer < mesh.faces.size(); ++layer) {
            uint faces = mesh.faces[layer];
            if (!faces) continue;
            if (indices.length < faces * 6 * sizeof(uint)) {
                vector<uint> pattern;
                uint capacity = std::max(16384u, faces);
                pattern.reserve(capacity * 6);
                for (uint face = 0; face < capacity; ++face)
                    for (uint corner : {0u, 1u, 2u, 2u, 3u, 0u}) pattern.push_back(face * 4 + corner);
                indices = upload(pattern);
            }
            auto offset = layer == 0 ? 0 : mesh.faces[0] * 4 * sizeof(Vertex);
            ::resident(indices);
            [geometries addObject:triangleGeometry(
                MTL4BufferRangeMake(mesh.vertices.gpuAddress + offset, faces * 4 * sizeof(Vertex)), sizeof(Vertex),
                MTL4BufferRangeMake(indices.gpuAddress, faces * 6 * sizeof(uint)), sizeof(uint), layer == 0)];
            pending.faces += faces;
        }
        auto desc = [MTL4PrimitiveAccelerationStructureDescriptor new];
        desc.geometryDescriptors = geometries;
        hold(mesh.vertices);
        desc.usage = usage;
        auto sizes = [device accelerationStructureSizesWithDescriptor:desc];
        mesh.structure = structureHeaps.structure(sizes.accelerationStructureSize);
        [pending.objects addObject:mesh.structure];
        [pending.descriptors addObject:desc];
        pending.offsets.push_back(pending.bytes);
        pending.bytes += (sizes.buildScratchBufferSize + 255) & ~NSUInteger(255);
    }

    MTL4AccelerationStructureDescriptor *publish(bool rebuild) {
        vector<Addresses> locations;
        vector<MTLIndirectAccelerationStructureInstanceDescriptor> indirect;
        auto resources = [NSMutableArray array];
        visible = 0;
        for (const auto &[origin, mesh] : meshes) {
            if (!mesh.active || !mesh.vertices) continue;
            ++visible;
            [resources addObject:mesh.vertices];
            if (!mesh.structure) continue;
            locations.push_back(mesh.addresses());
            [resources addObject:mesh.structure];
            if (!rebuild) continue;
            auto &instance = indirect.emplace_back();
            instance.transformationMatrix.columns[0].x = 1;
            instance.transformationMatrix.columns[1].y = 1;
            instance.transformationMatrix.columns[2].z = 1;
            auto corner = place(origin);
            instance.transformationMatrix.columns[3] = MTLPackedFloat3Make(corner.x, corner.y, corner.z);
            instance.mask = 255;
            instance.accelerationStructureID = mesh.structure.gpuResourceID;
        }
        pinned = resources;
        bases = locations.empty() ? nil : upload(locations);
        if (locations.empty()) world = nil;
        if (!rebuild || locations.empty()) return nil;
        auto buffer = upload(indirect);
        ::resident(buffer);
        auto top = [MTL4InstanceAccelerationStructureDescriptor new];
        top.usage = usage;
        top.instanceDescriptorType = MTLAccelerationStructureInstanceDescriptorTypeIndirect;
        top.instanceDescriptorStride = sizeof(MTLIndirectAccelerationStructureInstanceDescriptor);
        top.instanceDescriptorBuffer = MTL4BufferRangeMake(buffer.gpuAddress, buffer.length);
        top.instanceCount = locations.size();
        return top;
    }

    void encode(Command command, const Builds &pending, MTL4AccelerationStructureDescriptor *top) {
        if (!top && pending.offsets.empty()) return;
        auto sizes = top ? [device accelerationStructureSizesWithDescriptor:top] : MTLAccelerationStructureSizes{};
        NSUInteger bytes = pending.bytes + sizes.buildScratchBufferSize;
        if (scratch.length < bytes) scratch = allocate(bytes);
        if (top) {
            world = [device newAccelerationStructureWithSize:sizes.accelerationStructureSize];
            if (!world) throw std::runtime_error("Instance structure allocation failed");
        }
        ::resident(scratch);
        if (!pending.offsets.empty()) {
            hold(pending.objects);
            auto encoder = computePass(command, @"Nacre section structures", MTLStageAccelerationStructure);
            for (NSUInteger index = 0; index < pending.offsets.size(); ++index) {
                auto offset = pending.offsets[index];
                auto end = index + 1 < pending.offsets.size() ? pending.offsets[index + 1] : pending.bytes;
                [encoder buildAccelerationStructure:pending.objects[index] descriptor:pending.descriptors[index]
                    scratchBuffer:MTL4BufferRangeMake(scratch.gpuAddress + offset, end - offset)];
            }
            [encoder endEncoding];
        }
        if (top) {
            ::resident(world);
            auto encoder = computePass(command, @"Nacre scene structure", MTLStageAccelerationStructure);
            [encoder buildAccelerationStructure:world descriptor:top
                scratchBuffer:MTL4BufferRangeMake(scratch.gpuAddress + pending.bytes, sizes.buildScratchBufferSize)];
            [encoder barrierAfterStages:MTLStageAccelerationStructure beforeQueueStages:MTLStageFragment | MTLStageDispatch
                visibilityOptions:MTL4VisibilityOptionDevice];
            [encoder endEncoding];
        }
    }
};
