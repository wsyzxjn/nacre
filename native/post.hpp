#pragma once

struct Resolve {
    simd_float4x4 reprojection, inverse, cloudReprojection, fogMap;
    simd_float4 size, sun, color, effects;
    simd_float2 water, wind;
    simd_float4 cloud, solar, white;
    simd_float4 eyeTime, weather, waterTint, tone;
};

static constexpr MTLPixelFormat historyFormat = MTLPixelFormatRGBA8Unorm;

static Pipeline screenPipeline(MTL4FunctionDescriptor *fragment, MTLPixelFormat format, bool history = false, bool additive = false) {
    auto desc = screenDescriptor(fragment, format);
    if (additive) {
        auto att = desc.colorAttachments[0];
        att.blendingState = MTL4BlendStateEnabled;
        att.rgbBlendOperation = MTLBlendOperationAdd;
        att.alphaBlendOperation = MTLBlendOperationAdd;
        att.sourceRGBBlendFactor = MTLBlendFactorOne;
        att.destinationRGBBlendFactor = MTLBlendFactorOne;
        att.sourceAlphaBlendFactor = MTLBlendFactorOne;
        att.destinationAlphaBlendFactor = MTLBlendFactorOne;
    }
    if (history) desc.colorAttachments[1].pixelFormat = historyFormat;
    return renderPipeline(desc);
}

struct Post {
    static constexpr uint bloomLevels = 5;
    Pipeline bloomPrefilter, bloomDown, bloomUp, cloudsPass, resolve, spatial;
    Texture scene;
    std::array<Texture, bloomLevels> bloom = {};
    std::array<Texture, 2> cloudHistory = {};
    Texture fog;
    View fogView = {};
    uint fogRevision = 0;
    LocalLights fogSources = {};
    simd_float4 fogClimate = {};
    id<MTLComputePipelineState> scatter;
    uint tier;
    std::array<Texture, 2> histories;
    View previous = {};
    simd_float2 prevCloudWind = {};
    simd_float3 prevSun = {};
    simd_float4 prevWeather = {};
    float prevCloudDensity = -1.f;
    uint writeIndex = 0, cloudIndex = 0, frameIndex = 0;
    bool valid = false, cloudValid = false, wet = false;

    explicit Post(uint quality = 1, bool lut = false, uint flags = 0) : tier(quality) {
        auto options = qualityOptions(quality, false, flags);
        bloomPrefilter = screenPipeline(shader(@"bloomPrefilter", options), MTLPixelFormatRGBA16Float);
        bloomDown = screenPipeline(shader(@"bloomDown"), MTLPixelFormatRGBA16Float);
        bloomUp = screenPipeline(shader(@"bloomUp"), MTLPixelFormatRGBA16Float, false, true);
        cloudsPass = screenPipeline(shader(@"volumetricClouds", options), MTLPixelFormatRGBA16Float);
        for (bool temporal : {true, false}) {
            options = qualityOptions(quality, lut, flags);
            [options setConstantValue:&temporal type:MTLDataTypeBool atIndex:11];
            (temporal ? resolve : spatial) = screenPipeline(shader(@"resolve", options), colorFormat, temporal);
        }
        if (flags & fogLighting) scatter = computePipeline(@"integrateFog");
    }

    bool projectFog(const View &view, const Lighting &light, const LocalLights &sources,
                    const LightField &field, simd_float4x4 &map) const {
        if (!valid || wet != bool(light.settings.x) || fogRevision != field.revisions ||
            std::abs(view.eyeTime.w - fogView.eyeTime.w) >= 0.04f ||
            simd_distance_squared(view.eyeTime.xyz, fogView.eyeTime.xyz) >= 0.08f * 0.08f ||
            simd_any(light.climate != fogClimate) || simd_any(light.weather != prevWeather) ||
            simd_distance_squared(light.sun.xyz, prevSun) > 1.e-6f ||
            sources.fogMask != fogSources.fogMask ||
            (sources.fogMask && memcmp(&sources, &fogSources, sizeof(sources)))) return false;
        if (view.sameCamera(fogView)) return true;

        // The volume stores integrated light along a direction. Rotate the rays
        // into its original camera only while all four corners are close.
        auto projection = simd_mul(fogView.clip, view.inverse);
        for (float x : {-1.f, 1.f}) for (float y : {-1.f, 1.f}) {
            auto p = simd_mul(projection, simd_float4{x, y, 0.f, 1.f});
            if (p.w <= 0.f || simd_any(simd_abs(p.xy - simd_float2{x, y} * p.w) >= 0.025f * p.w)) return false;
        }
        map = projection;
        return true;
    }

    void illuminate(Command command, Texture source, const View &view, const Lighting &light, Texture shadows,
                    Texture mountains, Texture shade, const LightField &field, const LocalLights &sources,
                    Texture density, Texture lamps, Texture blueNoise) {
        uint step = tier < 2 ? 16 : std::clamp(uint(source.height / 90), 12u, 16u);
        uint width = (source.width + step - 1) / step, height = (source.height + step - 1) / step;
        if (fog.width != width || fog.height != height) {
            fog = volumeImage(MTLPixelFormatRGBA16Float, width, height, tier < 2 ? 32 : 48);
            fprintf(stderr, "NACRE_FOG %ux%ux%lu\n", width, height, fog.depth);
        }
        auto encoder = computePass(command, @"Nacre volumetric sunlight");
        bindCompute({shadows, mountains ?: shadows, field.radiance ?: density, density, fog, shade,
                     field.cells ?: density, field.roof, lamps ?: shade, blueNoise});
        constants<computeStage>(view);
        constants<computeStage>(light, 1);
        constants<computeStage>(sources, 2);
        pipeline(encoder, scatter);
        [encoder dispatchThreads:MTLSizeMake(width, height, 1) threadsPerThreadgroup:MTLSizeMake(8, 8, 1)];
        finishCompute(encoder);
    }

    Texture prepare(uint width, uint height) {
        if (!scene || scene.width != width || scene.height != height)
            scene = target(colorFormat, width, height);
        return scene;
    }

    void finish(Command command, Texture source, Texture output, Texture depth, const View &view,
                const Lighting &light, bool temporal, Texture grading,
                float cloudRange, Texture clouds, Texture volume, Texture shadows, Texture mountains,
                Texture shade, const LightField &field, const LocalLights &sources, Texture lamps, Texture transmission,
                Texture blueNoise) {
        uint width = uint(output.width), height = uint(output.height);
        uint halfW = std::max(1u, (width + 1u) / 2u), halfH = std::max(1u, (height + 1u) / 2u);
        if (!bloom[0] || bloom[0].width != halfW || bloom[0].height != halfH) {
            uint bw = halfW, bh = halfH;
            for (uint level = 0; level < bloomLevels; ++level) {
                bloom[level] = target(MTLPixelFormatRGBA16Float, bw, bh);
                bw = std::max(1u, (bw + 1u) / 2u);
                bh = std::max(1u, (bh + 1u) / 2u);
            }
            for (auto &history : cloudHistory)
                history = target(MTLPixelFormatRGBA16Float, halfW, halfH);
            cloudValid = false;
        }
        if (!temporal) {
            histories = {};
            valid = false;
        } else if (!histories[0] || histories[0].width != width || histories[0].height != height) {
            for (auto &history : histories)
                history = target(historyFormat, width, height);
            valid = false;
        }
        Resolve params = {};
        const auto &look = light.look;
        params.color = {look.color.x, look.color.y, look.color.z, look.color.w};
        params.effects = {light.haze.w * (1.f - light.settings.x), look.effects.y,
                          std::min(0.21f, 0.14f * look.effects.z), 0.84f * look.effects.w};
        params.water = light.look.water.xy;
        auto shift = view.eyeTime.xyz - previous.eyeTime.xyz;
        bool underwater = light.settings.x != 0.f;
        params.eyeTime = view.eyeTime;
        params.weather = light.weather;
        params.solar = light.sun;
        params.waterTint = light.waterTint;
        params.fogMap = matrix_identity_float4x4;
        if (scatter && !projectFog(view, light, sources, field, params.fogMap)) {
            illuminate(command, source, view, light, shadows, mountains, shade ?: clouds, field, sources, volume, lamps, blueNoise);
            fogView = view;
            fogRevision = field.revisions;
            fogSources = sources;
            fogClimate = light.climate;
        }
        bool cloudActive = !underwater && light.haze.w && cloudRange > 0 && look.sky.w > 0;
        if (cloudActive) {
            params.cloud = {light.settings.z - view.eyeTime.y, cloudRange, look.sky.w, light.sun.w};
            params.wind = view.eyeTime.xz - light.clouds.xy;
            params.white = light.cloudWhite;
        }
        bool reuse = valid && wet == underwater && simd_length_squared(shift) < 256.f;
        bool cloudReuse = cloudValid && wet == underwater && simd_length_squared(shift) < 256.f
                       && simd_dot(prevSun, light.sun.xyz) > 0.9985f
                       && std::abs(prevWeather.z - light.weather.z) < 0.05f
                       && std::abs(prevWeather.w - light.weather.w) < 0.05f
                       && std::abs(prevCloudDensity - look.sky.w) < 0.01f;
        if (temporal) cloudReuse = cloudReuse && valid;
        params.size = {1.f / output.width, 1.f / output.height, float(reuse), float(underwater)};
        params.inverse = view.inverse;
        params.tone = {look.effects.x, look.color.y, float(frameIndex & 255u), float(cloudReuse)};
        if (reuse) {
            auto projected = previous.clip;
            projected.columns[3] = simd_mul(previous.clip, simd_make_float4(shift, 1.f));
            params.reprojection = simd_mul(projected, view.inverse);
        }
        if (cloudReuse) {
            simd_float3 cloudShift = shift - simd_float3{light.clouds.x - prevCloudWind.x, 0.f, light.clouds.y - prevCloudWind.y};
            auto cloudPrev = previous.clip;
            cloudPrev.columns[3] = simd_mul(previous.clip, simd_make_float4(cloudShift, 1.f));
            params.cloudReprojection = cloudPrev;
        }
        auto sun = simd_mul(view.clip, simd_make_float4(light.sun.xyz, 0.f));
        if (underwater) params.sun.z = simd_smoothstep(-0.1f, 0.22f, light.sun.y) * light.sun.w;
        if (!underwater && light.haze.w && sun.w > 0.f && simd_all(simd_abs(sun.xy) < sun.w)) {
            auto location = sun.xy / sun.w;
            float edge = simd_reduce_max(simd_abs(location));
            params.sun = {location.x * 0.5f + 0.5f, 0.5f - location.y * 0.5f, 0,
                          light.sun.w * std::clamp(light.sun.y * 5.f, 0.f, 1.f) * std::min(1.f, 2.f - 2.f * edge)};
        }
        Texture currentClouds = bloom[0];
        if (cloudActive) {
            auto encoder = screenPass(command, @"Nacre volumetric clouds", cloudsPass, {cloudHistory[cloudIndex]});
            constants<MTLRenderStageFragment>(params);
            bindTexture(encoder, depth, 1);
            bindTexture(encoder, clouds, 2);
            bindTexture(encoder, volume, 5);
            bindTexture(encoder, cloudHistory[cloudIndex ^ 1u], 6);
            if (light.surface.y & scatteringSky) bindTexture(encoder, transmission ?: clouds, 8);
            bindTexture(encoder, blueNoise, 9);
            finishScreen(encoder);
            currentClouds = cloudHistory[cloudIndex];
            cloudIndex ^= 1u;
        }
        cloudValid = cloudActive;
        auto prefilter = screenPass(command, @"Nacre bloom prefilter", bloomPrefilter, {bloom[0]});
        constants<MTLRenderStageFragment>(params);
        bindTexture(prefilter, source, 0);
        bindTexture(prefilter, depth, 1);
        finishScreen(prefilter);
        auto blur = [&](uint from, uint to, simd_float2 strength) {
            auto encoder = screenPass(command, @"Nacre bloom", to > from ? bloomDown : bloomUp, {bloom[to]},
                                      to > from ? MTLLoadActionDontCare : MTLLoadActionLoad);
            constants<MTLRenderStageFragment>(simd_float4{1.f / bloom[from].width, 1.f / bloom[from].height, strength.x, strength.y});
            bindTexture(encoder, bloom[from], 0);
            finishScreen(encoder);
        };
        for (uint level = 1; level < bloomLevels; ++level) blur(level - 1, level, simd_float2{});
        for (uint level = bloomLevels - 1; level > 0; --level)
            blur(level, level - 1, simd_float2{0.66f, level == 1u ? 1.f : 0.f});
        auto encoder = screenPass(command, @"Nacre world resolve", temporal ? resolve : spatial, {output, histories[writeIndex]});
        constants<MTLRenderStageFragment>(params);
        bindTexture(encoder, source, 0);
        bindTexture(encoder, depth, 1);
        if (temporal) bindTexture(encoder, histories[writeIndex ^ 1], 2);
        bindTexture(encoder, bloom[0], 3);
        if (grading) bindTexture(encoder, grading, 4);
        bindTexture(encoder, currentClouds, 5);
        if (scatter) bindTexture(encoder, fog, 6);
        if (light.surface.y & weatherClouds) bindTexture(encoder, clouds, 7);
        if (light.surface.y & scatteringSky) bindTexture(encoder, transmission ?: clouds, 8);
        bindTexture(encoder, blueNoise, 9);
        finishScreen(encoder);
        writeIndex ^= 1;
        ++frameIndex;
        valid = temporal;
        wet = underwater;
        previous = view;
        prevCloudWind = light.clouds.xy;
        prevSun = light.sun.xyz;
        prevWeather = light.weather;
        prevCloudDensity = look.sky.w;
    }
};
