#pragma once

struct LocalLights {
    uint count = 0, fogMask = 0;
    struct Source { simd_float4 position, color; };
    Source sources[8] = {};

    // A smooth translation can keep the indirect history. Switching emitters,
    // changing their power or teleporting needs an immediate full update.
    bool movedFrom(const LocalLights &last, float tolerance) const {
        if (count != last.count) return true;
        for (uint i = 0; i < count; ++i) {
            const auto &a = sources[i], &b = last.sources[i];
            if (simd_any(a.color != b.color) || simd_distance_squared(a.position, b.position) > tolerance * tolerance)
                return true;
        }
        return false;
    }
};

struct ModelDraw {
    uint64_t vertices, indices, image;
    uint vertexOffset, indexOffset, count;
    uint16_t indexBytes, channels;
};
static_assert(sizeof(ModelDraw) == 40 && sizeof(LocalLights) == 272);

struct Models {
    static constexpr uint sunShadows = entityShadows | playerShadows;
    static constexpr uint features = entityReflections | sunShadows | localShadows;
    static constexpr uint cast = 2u, local = 4u;
    struct Material {
        uint64_t vertices, indices;
        MTLResourceID image;
        uint16_t indexBytes, channels;
        uint count;
    };
    static_assert(sizeof(Material) == 32);
    struct Slot {
        Structure geometry;
        Buffer scratch, bindings, bounds;
        std::array<Pipeline, 3> states = {};
        std::array<id<MTLIntersectionFunctionTable>, 3> tables = {};
    };
    std::map<NacreSlot *, Slot> slots;
    Slot *active = nullptr;
    uint channels = 0;
    ComputePipeline envelope;

    void build(Command command, std::span<const ModelDraw> draws, const simd_float4x4 &light) {
        channels = 0;
        active = draws.empty() ? nullptr : &slots[flight];
        if (!active) return;
        auto &[geometry, scratch, bindings, bounds, states, tables] = *active;
        if (!envelope) envelope = computePipeline(@"modelBounds");
        if (!bounds) bounds = allocate(2 * sizeof(simd_float4) + 32 * sizeof(uint));
        if (bindings.length < draws.size() * sizeof(Material)) {
            bindings = allocate(std::max(size_t(32), draws.size()) * sizeof(Material), true);
            tables = {};
        }
        auto materials = static_cast<Material *>(bindings.contents);
        auto geometries = [NSMutableArray arrayWithCapacity:draws.size()];
        for (const auto &draw : draws) {
            auto vertices = (__bridge Buffer)(void *)draw.vertices;
            auto indices = (__bridge Buffer)(void *)draw.indices;
            auto image = (__bridge Texture)(void *)draw.image;
            constexpr uint stride = 36;
            auto vertexBytes = size_t(draw.count / 6) * 4 * stride;
            auto indexBytes = size_t(draw.count) * draw.indexBytes;
            if (draw.count % 6 || draw.vertexOffset + vertexBytes > vertices.length ||
                draw.indexOffset + indexBytes > indices.length || (draw.indexBytes != 2 && draw.indexBytes != 4))
                throw std::runtime_error("Invalid entity geometry");
            resident(vertices);
            resident(indices);
            resident(image);
            auto positions = vertices.gpuAddress + draw.vertexOffset;
            auto elements = indices.gpuAddress + draw.indexOffset;
            [geometries addObject:triangleGeometry(MTL4BufferRangeMake(positions, vertexBytes), stride,
                                                   MTL4BufferRangeMake(elements, indexBytes), draw.indexBytes, false)];
            channels |= draw.channels;
            *materials++ = {positions, elements, image.gpuResourceID, draw.indexBytes, draw.channels, draw.count / 6 * 4};
        }
        resident(bindings);
        auto descriptor = [MTL4PrimitiveAccelerationStructureDescriptor new];
        descriptor.geometryDescriptors = geometries;
        descriptor.usage = MTLAccelerationStructureUsagePreferFastBuild;
        auto sizes = [device accelerationStructureSizesWithDescriptor:descriptor];
        if (geometry.size < sizes.accelerationStructureSize)
            geometry = [device newAccelerationStructureWithSize:sizes.accelerationStructureSize];
        if (scratch.length < sizes.buildScratchBufferSize) scratch = allocate(sizes.buildScratchBufferSize);
        if (!geometry) throw std::runtime_error("Entity acceleration structure allocation failed");
        resident(geometry);
        resident(scratch);
        auto encoder = [command computeCommandEncoder];
        MTLStages producers = MTLStageAccelerationStructure | MTLStageDispatch;
        [encoder barrierAfterQueueStages:MTLStageBlit | MTLStageDispatch beforeStages:producers
            visibilityOptions:MTL4VisibilityOptionDevice];
        resident(bounds);
        bindBuffer<computeStage>(bindings, 0);
        bindBuffer<computeStage>(bounds, 1);
        constants<computeStage>(uint(draws.size()), 2);
        constants<computeStage>(light, 3);
        [encoder setArgumentTable:arguments(computeStage)];
        pipeline(encoder, envelope);
        [encoder dispatchThreadgroups:MTLSizeMake(1, 1, 1) threadsPerThreadgroup:MTLSizeMake(32, 1, 1)];
        [encoder buildAccelerationStructure:geometry descriptor:descriptor
            scratchBuffer:MTL4BufferRangeMake(scratch.gpuAddress, scratch.length)];
        [encoder barrierAfterStages:producers beforeQueueStages:MTLStageFragment
            visibilityOptions:MTL4VisibilityOptionDevice];
        [encoder endEncoding];
    }

    void bind(Pipeline pipeline, uint slot) const {
        auto &table = active->tables[slot];
        if (!table || active->states[slot] != pipeline) {
            table = fragmentIntersections(pipeline, @"modelCutout", active->bindings);
            active->states[slot] = pipeline;
        }
        resident(table);
        auto fragment = arguments(MTLRenderStageFragment);
        [fragment setResource:active->geometry.gpuResourceID atBufferIndex:7];
        [fragment setAddress:active->bindings.gpuAddress atIndex:8];
        [fragment setResource:table.gpuResourceID atBufferIndex:9];
        [fragment setAddress:active->bounds.gpuAddress atIndex:10];
    }
};
