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
    // The entities of one frame, with their own copy of what the host overwrites in the next.
    struct Set {
        Structure geometry;
        Buffer store, scratch, bindings, bounds;
        std::array<Pipeline, 5> states = {};
        std::array<id<MTLIntersectionFunctionTable>, 5> tables = {};
        vector<Texture> images;
    };
    // Frames on their way may still read the last three.
    std::array<Set, 4> sets;
    Set *active = nullptr;
    uint current = 0, channels = 0;
    View view = {};
    simd_float4x4 sun = {};
    double built = 0;
    ComputePipeline envelope;
    Pipeline caster;
    id<MTLDepthStencilState> nearest;
    Texture outline; // the ones around the eye as the sun sees them

    // While the eye rests they only have to be as recent as the light that is traced against them.
    void build(Command command, std::span<const ModelDraw> draws, const View &camera, const simd_float4x4 &light,
               const Cadence &cadence, bool busy, double traced) {
        if (draws.empty()) {
            active = nullptr;
            channels = 0;
            return;
        }
        if (active && simd_all(camera.eyeTime.xyz == view.eyeTime.xyz) && simd_equal(light, sun) &&
            !cadence.due(std::min(built, traced), busy)) {
            resident(active->geometry);
            resident(active->store);
            resident(active->bindings);
            resident(active->bounds);
            for (Texture image : active->images) resident(image);
            return;
        }
        view = camera;
        sun = light;
        built = cadence.now;
        channels = 0;
        current = (current + 1) % sets.size();
        active = &sets[current];
        auto &[geometry, store, scratch, bindings, bounds, states, tables, images] = *active;
        images.clear();
        if (!envelope) envelope = computePipeline(@"modelBounds");
        if (!bounds) bounds = allocate(2 * sizeof(simd_float4) + 256 * 256 / 8); // see ModelBounds
        if (bindings.length < draws.size() * sizeof(Material)) {
            bindings = allocate(std::max(size_t(32), draws.size()) * sizeof(Material), true);
            tables = {};
        }
        constexpr uint stride = 36;
        auto place = [](size_t bytes) { return (bytes + 15) & ~size_t(15); };
        size_t total = 0;
        for (const auto &draw : draws) {
            auto vertexBytes = size_t(draw.count / 6) * 4 * stride, indexBytes = size_t(draw.count) * draw.indexBytes;
            if (draw.count % 6 || draw.vertexOffset + vertexBytes > ((__bridge Buffer)(void *)draw.vertices).length ||
                draw.indexOffset + indexBytes > ((__bridge Buffer)(void *)draw.indices).length || (draw.indexBytes != 2 && draw.indexBytes != 4))
                throw std::runtime_error("Invalid entity geometry");
            total += place(vertexBytes) + place(indexBytes);
        }
        if (store.length < total) store = allocate(total + total / 2);
        resident(store);
        auto encoder = [command computeCommandEncoder];
        encoder.label = @"Nacre entity structure";
        [encoder barrierAfterQueueStages:MTLStageBlit | MTLStageDispatch beforeStages:MTLStageBlit
            visibilityOptions:MTL4VisibilityOptionDevice];
        size_t used = 0;
        auto copy = [&](Buffer source, size_t offset, size_t bytes) {
            [encoder copyFromBuffer:source sourceOffset:offset toBuffer:store destinationOffset:used size:bytes];
            return store.gpuAddress + std::exchange(used, used + place(bytes));
        };
        auto materials = static_cast<Material *>(bindings.contents);
        auto geometries = [NSMutableArray arrayWithCapacity:draws.size()];
        for (const auto &draw : draws) {
            auto vertices = (__bridge Buffer)(void *)draw.vertices;
            auto indices = (__bridge Buffer)(void *)draw.indices;
            auto image = (__bridge Texture)(void *)draw.image;
            auto vertexBytes = size_t(draw.count / 6) * 4 * stride;
            auto indexBytes = size_t(draw.count) * draw.indexBytes;
            resident(vertices);
            resident(indices);
            resident(image);
            images.push_back(image);
            auto positions = copy(vertices, draw.vertexOffset, vertexBytes);
            auto elements = copy(indices, draw.indexOffset, indexBytes);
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
        MTLStages producers = MTLStageAccelerationStructure | MTLStageDispatch;
        [encoder barrierAfterEncoderStages:MTLStageBlit beforeEncoderStages:producers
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
        [encoder barrierAfterStages:producers | MTLStageBlit beforeQueueStages:MTLStageVertex | MTLStageFragment
            visibilityOptions:MTL4VisibilityOptionDevice];
        [encoder endEncoding];
        drawOutline(command, draws, light);
    }

    void drawOutline(Command command, std::span<const ModelDraw> draws, const simd_float4x4 &light) {
        if (!outline) {
            outline = target(MTLPixelFormatDepth16Unorm, 1024, 1024);
            auto desc = [MTL4RenderPipelineDescriptor new];
            desc.vertexFunctionDescriptor = shader(@"castModel");
            desc.fragmentFunctionDescriptor = shader(@"cutModel");
            caster = renderPipeline(desc);
            auto state = [MTLDepthStencilDescriptor new];
            state.depthWriteEnabled = YES;
            state.depthCompareFunction = MTLCompareFunctionGreater;
            nearest = [device newDepthStencilStateWithDescriptor:state];
        }
        auto pass = renderPass();
        depthTarget(pass, outline, MTLLoadActionClear);
        auto encoder = renderEncoder(command, pass, false);
        encoder.label = @"Nacre entity outline";
        pipeline(encoder, caster);
        hold(nearest);
        [encoder setDepthStencilState:nearest];
        bindBuffer<MTLRenderStageVertex>(active->bindings, 0);
        bindBuffer<MTLRenderStageFragment>(active->bindings, 0);
        constants<MTLRenderStageVertex>(light, 1);
        auto materials = static_cast<const Material *>(active->bindings.contents);
        for (uint index = 0; index < draws.size(); ++index) {
            const auto &draw = draws[index];
            if (!(draw.channels & cast)) continue;
            [encoder drawIndexedPrimitives:MTLPrimitiveTypeTriangle indexCount:draw.count
                                 indexType:draw.indexBytes == 2 ? MTLIndexTypeUInt16 : MTLIndexTypeUInt32
                               indexBuffer:materials[index].indices indexBufferLength:size_t(draw.count) * draw.indexBytes
                             instanceCount:1 baseVertex:0 baseInstance:index];
        }
        [encoder endEncoding];
    }

    void bind(Encoder encoder, Pipeline pipeline, uint slot) const {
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
        bindTexture(encoder, outline, 15);
    }
};
