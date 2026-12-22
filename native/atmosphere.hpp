#pragma once

struct Atmosphere {
    ComputePipeline extinction, scattering, radiance, aerialPipeline;
    Texture transmission, multiple, sky, aerial;
    simd_float4 parameters = {-1.f, 0.f, 0.f, 0.f};
    simd_float4 biome = {-1.f, 0.f, 0.f, 0.f};

    void prepare(Command command, const View &view, Lighting &light) {
        if (!(light.surface.y & scatteringSky) || !light.haze.w) {
            light.skyView = {};
            light.aerialView = {};
            if (sky) *this = {};
            return;
        }
        if (!sky) {
            extinction = computePipeline(@"skyTransmittance");
            scattering = computePipeline(@"skyMultipleScattering");
            radiance = computePipeline(@"skyRadiance");
            aerialPipeline = computePipeline(@"skyAerial");
            transmission = computeImage(MTLPixelFormatRGBA16Float, 256, 64);
            multiple = computeImage(MTLPixelFormatRGBA16Float, 32, 32);
            sky = computeImage(MTLPixelFormatRGBA16Float, 192, 108);
            aerial = volumeImage(MTLPixelFormatRGBA16Float, 16, 16, 16);
            fprintf(stderr, "NACRE_ATMOSPHERE transmission=256x64 multiple=32x32 sky=192x108 aerial=16x16x16 lanes=%lu\n",
                    (unsigned long)scattering.threadExecutionWidth);
        }
        resident(sky);
        resident(aerial);
        resident(transmission);
        light.skyView = sky.gpuResourceID;
        light.aerialView = aerial.gpuResourceID;
        float height = std::clamp((view.eyeTime.y - 63.f) * 0.001f, 0.001f, 90.f);
        float rain = std::round(light.weather.x * 64.f) / 64.f;
        float elevation = std::max(-0.22f, light.sun.y);
        float humidity = std::round(std::clamp(light.climate.y, 0.f, 1.f) * 32.f) / 32.f;
        float aridity = std::round(std::clamp(light.climate.z, 0.f, 1.f) * 32.f) / 32.f;
        float coldness = std::round(std::clamp((0.25f - light.climate.x) * 1.4f, 0.f, 1.f) * 32.f) / 32.f;
        simd_float4 nextBiome = {humidity, aridity, coldness, 0.f};
        bool rebuild = parameters.x != light.look.sky.y || parameters.y != rain ||
                       biome.x != nextBiome.x || biome.y != nextBiome.y || biome.z != nextBiome.z;
        if (!rebuild && std::abs(parameters.z - height) < 0.004f && std::abs(parameters.w - elevation) < 0.00008f)
            return;
        parameters = {light.look.sky.y, rain, height, elevation};
        biome = nextBiome;
        auto encoder = computePass(command, @"Nacre atmosphere");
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
        finishCompute(encoder);
    }
};
