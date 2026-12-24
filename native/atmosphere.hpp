#pragma once

struct Atmosphere {
    ComputePipeline extinction, scattering, radiance, aerialPipeline;
    Texture transmission, multiple, veils;
    // The sky and the air follow the sun. Each update goes to images that no frame on its way still reads, so it runs
    // beside the end of the last frame and the mesh stage does not wait.
    struct Images { Texture sky, aerial; };
    std::array<Images, 4> images;
    uint current = 0;
    bool rebuilt = false;
    simd_float4 parameters = {-1.f, 0.f, 0.f, 0.f};
    simd_float4 biome = {-1.f, 0.f, 0.f, 0.f};

    void prepare(Command command, const View &view, Lighting &light) {
        if (!(light.surface.y & scatteringSky) || !light.haze.w) {
            light.skyView = {};
            light.aerialView = {};
            bool end = (light.surface.y & scatteringSky) && !light.haze.w && light.climate.x > 0.5f;
            if (transmission || !end) *this = {};
            if (!end) return;
            if (!veils) {
                veils = computeImage(MTLPixelFormatRGBA16Float, 512, 512);
                auto encoder = computePass(command, @"Nacre End veils");
                bindCompute({veils});
                pipeline(encoder, computePipeline(@"mapEndVeils"));
                [encoder dispatchThreads:MTLSizeMake(veils.width, veils.height, 1) threadsPerThreadgroup:MTLSizeMake(8, 8, 1)];
                finishCompute(encoder);
            }
            resident(veils);
            light.skyView = veils.gpuResourceID;
            return;
        }
        veils = nil;
        if (!transmission) {
            extinction = computePipeline(@"skyTransmittance");
            scattering = computePipeline(@"skyMultipleScattering");
            radiance = computePipeline(@"skyRadiance");
            aerialPipeline = computePipeline(@"skyAerial");
            transmission = computeImage(MTLPixelFormatRGBA16Float, 256, 64);
            multiple = computeImage(MTLPixelFormatRGBA16Float, 32, 32);
            for (auto &image : images)
                image = {computeImage(MTLPixelFormatRGBA16Float, 192, 108), volumeImage(MTLPixelFormatRGBA16Float, 16, 16, 16)};
            fprintf(stderr, "NACRE_ATMOSPHERE transmission=256x64 multiple=32x32 sky=192x108 aerial=16x16x16 lanes=%lu\n",
                    (unsigned long)scattering.threadExecutionWidth);
        }
        float height = std::clamp((view.eyeTime.y - 63.f) * 0.001f, 0.001f, 90.f);
        float rain = std::round(light.weather.x * 64.f) / 64.f;
        float elevation = std::max(-0.22f, light.sun.y);
        float humidity = std::round(std::clamp(light.climate.y, 0.f, 1.f) * 32.f) / 32.f;
        float aridity = std::round(std::clamp(light.climate.z, 0.f, 1.f) * 32.f) / 32.f;
        float coldness = std::round(std::clamp((0.25f - light.climate.x) * 1.4f, 0.f, 1.f) * 32.f) / 32.f;
        simd_float4 nextBiome = {humidity, aridity, coldness, 0.f};
        bool rebuild = parameters.x != light.look.sky.y || parameters.y != rain ||
                       biome.x != nextBiome.x || biome.y != nextBiome.y || biome.z != nextBiome.z;
        bool keep = !rebuild && std::abs(parameters.z - height) < 0.004f && std::abs(parameters.w - elevation) < 0.00008f;
        if (!keep) current = (current + 1) % images.size();
        auto [sky, aerial] = images[current];
        resident(sky);
        resident(aerial);
        resident(transmission);
        light.skyView = sky.gpuResourceID;
        light.aerialView = aerial.gpuResourceID;
        if (keep) return;
        parameters = {light.look.sky.y, rain, height, elevation};
        biome = nextBiome;
        bool independent = !rebuild && !rebuilt;
        rebuilt = rebuild;
        auto encoder = computePass(command, @"Nacre atmosphere", MTLStageDispatch, independent);
        bindCompute({transmission, multiple, sky, aerial});
        constants<computeStage>(parameters);
        constants<computeStage>(biome, 1);
        if (rebuild) {
            pipeline(encoder, extinction);
            [encoder dispatchThreads:MTLSizeMake(transmission.width, transmission.height, 1)
                threadsPerThreadgroup:MTLSizeMake(16, 8, 1)];
            betweenDispatches(encoder);
            pipeline(encoder, scattering);
            [encoder dispatchThreadgroups:MTLSizeMake(multiple.width, multiple.height, 1)
                threadsPerThreadgroup:MTLSizeMake(scattering.threadExecutionWidth, 1, 1)];
            betweenDispatches(encoder);
        }
        pipeline(encoder, radiance);
        [encoder dispatchThreads:MTLSizeMake(sky.width, sky.height, 1) threadsPerThreadgroup:MTLSizeMake(16, 8, 1)];
        pipeline(encoder, aerialPipeline);
        [encoder dispatchThreads:MTLSizeMake(aerial.width, aerial.height, aerial.depth)
            threadsPerThreadgroup:MTLSizeMake(8, 8, 4)];
        finishCompute(encoder, MTLStageMesh | MTLStageFragment);
    }
};
