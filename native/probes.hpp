#pragma once

struct Irradiance {
    static constexpr uint count = LightField::side / 2;
    static constexpr uint tile = 6;
    struct ProbeParams {
        simd_float4 prevOrigin, camera;
        simd_uint4 flags;
    };
    ComputePipeline lighting;
    id<MTLIntersectionFunctionTable> probeTable;
    Buffer probeBound;
    Pipeline lampPipeline;
    std::array<Texture, 2> probes = {}, moments = {};
    Texture lamps;
    uint activeIndex = 0, fieldVersion = 0, updates = 0, pendingPasses = 0;
    double rested = 0; // when the lamps will have rested for long enough
    bool hasHistory = false, hadLights = false;
    simd_float4 prevOrigin = {};
    simd_float3 sun = {};
    float daylight = 0, moonlight = 0;
    LocalLights previous = {}, bounced = {}; // the lamps of the last visibility and of the last probes

    void configure(Compilation &pipelines, bool diffuse, bool local) {
        if (diffuse) {
            pipelines.add(lighting, computeDescriptor(@"probeLight", nil, @[shader(@"lightFoliage")]));
            for (uint index = 0; index < 2; ++index) {
                probes[index] = computeImage(MTLPixelFormatRGBA16Float, count * count * tile, count * tile);
                moments[index] = computeImage(MTLPixelFormatRG16Float, count * count * tile, count * tile);
            }
            probeTable = nil;
            probeBound = nil;
            activeIndex = 0;
            hasHistory = false;
            pendingPasses = 3;
        }
        if (local) {
            auto desc = screenDescriptor(shader(@"probeLamp"), MTLPixelFormatRGBA8Unorm);
            desc.fragmentStaticLinkingDescriptor.functionDescriptors = @[shader(@"lightFoliage")];
            pipelines.add(lampPipeline, desc);
        }
    }

    Texture activeProbes() const { return probes[activeIndex]; }
    Texture activeMoments() const { return moments[activeIndex]; }

    void prepare(Command command, const Scene &scene, const View &view, const LightField &field, const Lighting &light,
                 Texture shadows, bool shadowReady, Texture lightmap, id<MTLIntersectionFunctionTable> localTable, const LocalLights &sources,
                 double now) {
        bool changed = fieldVersion != field.revisions;
        auto lights = field.reaching(sources);
        bool move = lights.movedFrom(previous, 0.1f);
        bool gradual = move && !lights.movedFrom(previous, 0.5f);
        if (move || changed) {
            previous = lights;
            if (localTable && sources.count && field.cells) {
                constexpr uint side = LightField::side;
                if (!lamps) lamps = target(MTLPixelFormatRGBA8Unorm, side * side, side);
                auto encoder = screenPass(command, @"Nacre secondary lamp visibility", lampPipeline, {lamps});
                constants<MTLRenderStageFragment>(light, 5);
                constants<MTLRenderStageFragment>(sources, 6);
                bindTracing(MTLRenderStageFragment, scene.world, scene.mask, localTable);
                bindTexture(encoder, field.cells, 12);
                finishScreen(encoder);
            }
        }
        fieldVersion = field.revisions;
        if (!lighting || !field.cells) return;
        // The probes hold what lamps light up by way of two surfaces. That changes little within a fraction of a block.
        bool lit = sources.count || hadLights, lampChange = lit && lights.movedFrom(bounced, 0.3f);
        bool lightChange = simd_distance(sun, light.sun.xyz) >= 0.01f || std::abs(daylight - light.sunlight.w) >= 0.02f ||
                           std::abs(moonlight - light.moonlight.w) >= 0.02f;
        if (move && lit) {
            pendingPasses = std::max(pendingPasses, 2u);
            rested = gradual ? now + 0.05 : 0;
        }
        if (changed || lightChange || lampChange) {
            // Update the first bounce now. If the lamp keeps moving, spend
            // the other two passes refining its new position once it stops.
            pendingPasses = 3;
        } else if (!pendingPasses || now < rested) {
            return;
        }
        bounced = lights;
        sun = light.sun.xyz;
        daylight = light.sunlight.w;
        moonlight = light.moonlight.w;
        hadLights = sources.count > 0;
        if (!probeTable || probeBound != scene.bases) {
            probeTable = lightIntersections(lighting, scene);
            probeBound = scene.bases;
        }
        uint passes = updates == 0 ? 2u : 1u;
        auto encoder = computePass(command, @"Nacre DDGI irradiance probes");
        bindTracing(computeStage, scene.world, scene.mask, probeTable);
        bindBuffer<computeStage>(scene.bases, 3);
        constants<computeStage>(light, 5);
        constants<computeStage>(sources, 6);
        bindCompute(scene.atlas, 0);
        bindCompute(shadows, 3);
        bindCompute(lightmap, 4);
        bindCompute(field.properties & Field::emission ? field.radiance : field.cells, 11);
        bindCompute(field.cells, 12);
        bindCompute(lamps ?: lightmap, 19);
        pipeline(encoder, lighting);
        for (uint pass = 0; pass < passes && pendingPasses > 0; ++pass) {
            if (pass) betweenDispatches(encoder);
            uint next = activeIndex ^ 1u;
            ProbeParams params = {prevOrigin, view.eyeTime,
                {uint(hasHistory), uint(lamps != nil && sources.count > 0), uint(shadows != nil && shadowReady && light.settings.y > 0.f), updates}};
            constants<computeStage>(params);
            bindCompute(probes[activeIndex], 17);
            bindCompute(moments[activeIndex], 18);
            bindCompute(probes[next], 20);
            bindCompute(moments[next], 21);
            [encoder dispatchThreadgroups:MTLSizeMake(count * count, count, 1) threadsPerThreadgroup:MTLSizeMake(32, 1, 1)];
            activeIndex = next;
            prevOrigin = field.origin;
            hasHistory = true;
            --pendingPasses;
        }
        finishCompute(encoder);
        if (!updates++) fprintf(stderr, "NACRE_PROBES grid=%u rays=32 oct=4x4 ddgi=1\n", count);
    }
};
