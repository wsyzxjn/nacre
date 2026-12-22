#pragma once

struct LightField {
    static constexpr uint side = 48;
    static constexpr uint gridBytes = side * side * side * sizeof(uint);
    static constexpr uint heightBytes = side * side * sizeof(float);
    static constexpr uint emitterCap = 4096, clusterSide = side / 4, clusterSlots = 16;
    static constexpr uint clusterCount = clusterSide * clusterSide * clusterSide;
    static constexpr uint emitterBytes = (1 + emitterCap + clusterCount * (1 + clusterSlots)) * sizeof(uint);
    Texture cells, roof, radiance, scratch;
    Buffer emitters;
    ComputePipeline propagate, collect, bucket;
    simd_float4 origin = {};
    simd_float3 glassLow = {}, glassHigh = {};
    bool dirty = false;
    uint properties = 0;
    float waterTop = 0;
    uint revisions = 0;
    uint listRevision = ~0u;

    void update(const uint *data, const float *heights, simd_float4 base, uint flags) {
        if (!data && cells) {
            cells = radiance = scratch = nil;
            emitters = nil;
            propagate = collect = bucket = nil;
            listRevision = ~0u;
        }
        origin = base;
        properties = flags;
        if (properties & Field::glass) {
            glassLow = simd_float3(float(side));
            glassHigh = {};
            for (uint index = 0; index < side * side * side; ++index) {
                if ((data[index] >> 24) != 2u) continue;
                simd_float3 cell = {float(index % side), float(index / side % side), float(index / (side * side))};
                glassLow = simd_min(glassLow, cell);
                glassHigh = simd_max(glassHigh, cell + 1.f);
            }
        }
        if (data) cells = volumeImage(MTLPixelFormatRGBA8Unorm, side, side, side, data, 4);
        roof = imageData(MTLPixelFormatR32Float, side, side, heights, sizeof(float));
        dirty = properties & Field::emission;
        ++revisions;
    }

    // Bounced light reads moving lamps only inside this volume. The others keep their slots, which the fog mask indexes.
    LocalLights reaching(const LocalLights &lights) const {
        auto result = lights;
        for (uint index = 0; index < lights.count; ++index) {
            auto &source = result.sources[index];
            auto gap = simd_max(simd_max(origin.xyz - source.position.xyz, source.position.xyz - origin.xyz - float(side)), 0.f);
            if (simd_length_squared(gap) >= source.position.w * source.position.w) source = {};
        }
        return result;
    }

    bool listed() const {
        return emitters && listRevision == revisions && (properties & Field::emission);
    }

    void prepare(Command command, bool lists) {
        if (lists && !emitters) {
            emitters = [device newBufferWithLength:emitterBytes options:MTLResourceStorageModePrivate];
            if (!emitters) throw std::runtime_error("Cannot allocate block light emitter lists");
        }
        bool sort = lists && (properties & Field::emission) && cells && listRevision != revisions;
        if (!dirty && !sort) return;
        if (dirty && !propagate) {
            propagate = computePipeline(@"spreadLight");
            radiance = volumeImage(MTLPixelFormatRGBA8Unorm, side, side, side);
            scratch = volumeImage(MTLPixelFormatRGBA8Unorm, side, side, side);
        }
        if (sort && !collect) {
            collect = computePipeline(@"collectEmitters");
            bucket = computePipeline(@"bucketEmitters");
        }
        auto encoder = computePass(command, @"Nacre block emission", MTLStageDispatch | MTLStageBlit);
        bindCompute(cells, 0);
        auto dispatch = [&](ComputePipeline state) {
            pipeline(encoder, state);
            [encoder dispatchThreads:MTLSizeMake(side, side, side) threadsPerThreadgroup:MTLSizeMake(8, 4, 4)];
        };
        if (dirty) {
            for (uint step = 0; step < 15; ++step) {
                if (step) betweenDispatches(encoder);
                bindCompute(scratch, 1);
                bindCompute(radiance, 2);
                constants<computeStage>(step);
                dispatch(propagate);
                if (step < 14) std::swap(scratch, radiance);
            }
        }
        if (sort) {
            bindBuffer<computeStage>(emitters, 0);
            [encoder fillBuffer:emitters range:NSMakeRange(0, sizeof(uint)) value:0];
            betweenDispatches(encoder, MTLStageBlit | MTLStageDispatch);
            dispatch(collect);
            betweenDispatches(encoder);
            pipeline(encoder, bucket);
            [encoder dispatchThreads:MTLSizeMake(clusterCount, 1, 1) threadsPerThreadgroup:MTLSizeMake(64, 1, 1)];
            listRevision = revisions;
        }
        finishCompute(encoder, MTLStageFragment | MTLStageDispatch);
        dirty = false;
    }

    void bind(Encoder encoder) const {
        bindTexture(encoder, properties & Field::emission ? radiance : cells, 11);
        bindTexture(encoder, cells, 12);
        bindTexture(encoder, roof, 13);
    }
};
