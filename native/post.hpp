#pragma once

// Maps the view directions of one camera to the image of another, in texture coordinates.
static simd_float3x3 turn(const View &from, const View &view) {
    auto map = simd_mul(from.clip, view.inverse);
    simd_float3x3 toClip = {simd_float3{2, 0, 0}, {0, -2, 0}, {-1, 1, 1}}, toImage = {simd_float3{0.5f, 0, 0}, {0, -0.5f, 0}, {0.5f, 0.5f, 1}};
    simd_float3x3 plane = {map.columns[0].xyw, map.columns[1].xyw, map.columns[3].xyw};
    return simd_mul(toImage, simd_mul(plane, toClip));
}

// Fails when a corner of the screen lies outside that image by more than the limit, given as a fraction of its size.
static bool turned(const View &from, const View &view, float limit, simd_float3x3 &map) {
    auto plane = turn(from, view);
    for (float x : {0.f, 1.f}) for (float y : {0.f, 1.f}) {
        auto p = simd_mul(plane, simd_float3{x, y, 1.f});
        if (p.z <= 0.f || simd_any(simd_abs(p.xy - 0.5f * p.z) > (0.5f + limit) * p.z)) return false;
    }
    map = plane;
    return true;
}

// How far the content of a held image may lag at the corners. Only a turn of more than 150 degrees in a second gets there.
static constexpr float turnLimit = 0.07f;

// The camera for an image that is to last for a while. It runs ahead of a view that turns, which then passes through the
// middle of the image halfway through that time. The image has to cover the current view all the same.
template<class Covers>
static simd_float4x4 leading(const simd_float4x4 &clip, const simd_float4x4 &last, float frames, Covers covers) {
    for (; frames > 0.5f; frames *= 0.85f) {
        auto next = clip;
        for (uint column = 0; column < 4; ++column) next.columns[column] += frames * (clip.columns[column] - last.columns[column]);
        if (covers(next)) return next;
    }
    return clip;
}

// From clip space to texture coordinates.
static simd_float4x4 onImage(const simd_float4x4 &clip, simd_float2 scale = 1.f, simd_float2 offset = 0.f) {
    simd_float4x4 image = {simd_float4{0.5f * scale.x, 0, 0, 0}, {0, -0.5f * scale.y, 0, 0}, {0, 0, 1, 0},
                           {0.5f * scale.x + offset.x, 0.5f * scale.y + offset.y, 0, 1}};
    return simd_mul(image, clip);
}

struct Resolve {
    simd_float4x4 reprojection, inverse, cloudReprojection, shadeMap;
    simd_float3x3 cloudMap, fogMap, glowMap;
    simd_float4 size, sun, color, effects;
    simd_float2 water, wind;
    simd_float4 cloud, solar, white;
    simd_float4 eyeTime, weather, waterTint, tone;
};

static constexpr MTLPixelFormat historyFormat = MTLPixelFormatRGBA8Unorm;

static MTL4RenderPipelineDescriptor *effectDescriptor(MTL4FunctionDescriptor *fragment, bool additive = false) {
    auto desc = screenDescriptor(fragment, MTLPixelFormatRGBA16Float);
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
    return desc;
}

struct Post {
    static constexpr uint bloomLevels = 4;
    static constexpr uint marginX = 144, marginY = 64; // how much more than the screen the clouds cover, in their own pixels
    static constexpr float cloudLife = 1.f / 40.f; // they drift slowly, and turning the view does not change them
    Pipeline bloomPrefilter, bloomDown, bloomUp, bloomMerge, cloudsPass, occlusion, resolve, spatial;
    ComputePipeline tabulate;
    Texture scene, contacts, tones, halo;
    simd_float4 toned = {};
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
    simd_float3 prevSun = {};
    simd_float4 prevWeather = {};
    // The conditions of the last clouds, glow and contact shading.
    struct Drawn {
        View view = {};
        double time = 0;
        simd_float3 sun = {};
        simd_float4 weather = {};
        simd_float2 wind = {};
        float density = 0;
        bool wet = false, valid = false;

        // The image is rotated along with the view, so the eye may only move as far as its content allows.
        bool serves(const View &camera, const Cadence &cadence, bool busy, float life, float reach, float limit, simd_float3x3 &map) const {
            return !cadence.due(time, busy, life) && simd_distance_squared(camera.eyeTime.xyz, view.eyeTime.xyz) < reach * reach &&
                   turned(view, camera, limit, map);
        }
    } sky, glow, contact;
    uint writeIndex = 0, cloudIndex = 0, cloudFrames = 0;
    bool valid = false, wet = false;
    float timeAboveWater = 1.f;

    Post(Compilation &pipelines, uint quality, bool lut, uint flags) : tier(quality) {
        auto options = qualityOptions(quality, false, flags);
        pipelines.add(bloomPrefilter, effectDescriptor(shader(@"bloomPrefilter", options)));
        pipelines.add(bloomDown, effectDescriptor(shader(@"bloomDown")));
        pipelines.add(bloomUp, effectDescriptor(shader(@"bloomUp"), true));
        pipelines.add(bloomMerge, effectDescriptor(shader(@"bloomMerge")));
        pipelines.add(cloudsPass, effectDescriptor(shader(@"volumetricClouds", options)));
        pipelines.add(occlusion, effectDescriptor(shader(@"occlusion", options)));
        pipelines.add(tabulate, computeDescriptor(@"tabulateTone"));
        for (bool temporal : {true, false}) {
            options = qualityOptions(quality, lut, flags);
            [options setConstantValue:&temporal type:MTLDataTypeBool atIndex:11];
            auto desc = screenDescriptor(shader(@"resolve", options));
            desc.vertexFunctionDescriptor = shader(@"resolveScreen", options);
            if (temporal) desc.colorAttachments[1].pixelFormat = historyFormat;
            pipelines.add(temporal ? resolve : spatial, desc);
        }
        if (flags & fogLighting) pipelines.add(scatter, computeDescriptor(@"integrateFog"));
    }

    void reset() {
        valid = sky.valid = glow.valid = contact.valid = false;
        timeAboveWater = 1.f;
    }

    bool projectFog(const View &view, const Lighting &light, const LocalLights &sources,
                    const LightField &field, float reach, simd_float3x3 &map) const {
        // The climate matters outside the overworld. In there it keeps changing for a while after the biome does.
        if (!valid || wet != bool(light.settings.x) || fogRevision != field.revisions ||
            std::abs(view.eyeTime.w - fogView.eyeTime.w) >= 0.04f ||
            simd_distance_squared(view.eyeTime.xyz, fogView.eyeTime.xyz) >= reach * reach ||
            (!light.haze.w && simd_any(light.climate != fogClimate)) || simd_any(simd_abs(light.weather - prevWeather) > 0.01f) ||
            simd_distance_squared(light.sun.xyz, prevSun) > 1.e-6f ||
            sources.fogMask != fogSources.fogMask ||
            (sources.fogMask && memcmp(&sources, &fogSources, sizeof(sources)))) return false;
        // The volume stores integrated light along a direction. Rotate the rays
        // into its original camera only while all four corners are close.
        return view.sameCamera(fogView) || turned(fogView, view, turnLimit, map);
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
                Texture blueNoise, const Cadence &cadence, bool busy, float clearance) {
        uint width = uint(output.width), height = uint(output.height);
        uint halfW = std::max(1u, (width + 1u) / 2u), halfH = std::max(1u, (height + 1u) / 2u);
        if (!contacts || contacts.width != halfW || contacts.height != halfH) {
            uint bw = std::max(1u, (width + 3u) / 4u), bh = std::max(1u, (height + 3u) / 4u);
            halo = target(MTLPixelFormatRGBA16Float, bw, bh);
            for (uint level = 0; level < bloomLevels; ++level) {
                bloom[level] = target(MTLPixelFormatRGBA16Float, bw, bh);
                bw = std::max(1u, (bw + 1u) / 2u);
                bh = std::max(1u, (bh + 1u) / 2u);
            }
            for (auto &history : cloudHistory)
                history = target(MTLPixelFormatRGBA16Float, halfW + marginX, halfH + marginY);
            contacts = target(MTLPixelFormatRGBA16Float, halfW, halfH);
            sky.valid = glow.valid = contact.valid = false;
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
        params.color = look.color;
        params.effects = {light.haze.w * (1.f - light.settings.x), look.effects.y,
                          std::min(0.21f, 0.14f * look.effects.z), 0.84f * look.effects.w};
        params.water = light.look.water.xy;
        auto shift = view.eyeTime.xyz - previous.eyeTime.xyz;
        bool underwater = light.settings.x != 0.f;
        // Briefly attenuate the first view through the water film. Do not
        // mix differently refracted histories or rebuild the tone LUT.
        if (underwater) timeAboveWater = 0.f;
        else if (timeAboveWater < 1.f) {
            float dt = view.eyeTime.w - previous.eyeTime.w;
            timeAboveWater = dt < 0.f || simd_length_squared(shift) > 16.f ? 1.f : timeAboveWater + dt;
        }
        float day = light.haze.w ? light.skyFactors.x * light.sun.w : 0.f;
        params.color.x = underwater ? 1.f + 0.16f * day
            : 1.f - 0.50f * day * (1.f - simd_smoothstep(0.f, 0.34f, timeAboveWater));
        params.eyeTime = view.eyeTime;
        params.weather = light.weather;
        params.solar = light.sun;
        params.waterTint = light.waterTint;
        params.cloudMap = params.fogMap = params.glowMap = matrix_identity_float3x3;
        // These images follow a turning view, but not the parallax of a moving eye. High above the ground there is little of it.
        auto reach = [&](float close) { return std::max(close, std::min(clearance / 40.f, 1.5f)); };
        if (scatter && !projectFog(view, light, sources, field, reach(0.08f), params.fogMap)) {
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
        auto same = [&](const Drawn &image) {
            return image.valid && image.wet == underwater && simd_dot(image.sun, light.sun.xyz) > 0.9985f
                && std::abs(image.weather.z - light.weather.z) < 0.05f && std::abs(image.weather.w - light.weather.w) < 0.05f
                && (!temporal || valid);
        };
        auto cloudShift = view.eyeTime.xyz - sky.view.eyeTime.xyz;
        bool cloudReuse = same(sky) && simd_length_squared(cloudShift) < 256.f && std::abs(sky.density - look.sky.w) < 0.01f;
        bool drawClouds = cloudActive && !(cloudReuse && sky.serves(view, cadence, busy, cloudLife, reach(0.5f), 0.f, params.cloudMap));
        bool drawGlow = !(same(glow) && glow.serves(view, cadence, busy, Cadence::period, reach(0.1f), turnLimit, params.glowMap));
        simd_float3x3 unused;
        bool drawContact = !(contact.valid && contact.wet == underwater && (!temporal || valid) &&
                             contact.serves(view, cadence, busy, Cadence::period, reach(0.25f), turnLimit, unused));
        Drawn current = {view, cadence.now, light.sun.xyz, light.weather, light.clouds.xy, look.sky.w, underwater, true};
        params.size = {1.f / output.width, 1.f / output.height, float(reuse), float(underwater)};
        params.inverse = view.inverse;
        params.tone = {look.effects.x, look.color.y, float(cloudFrames & 255u), float(cloudReuse)};
        if (reuse) {
            auto projected = previous.clip;
            projected.columns[3] = simd_mul(previous.clip, simd_make_float4(shift, 1.f));
            params.reprojection = onImage(simd_mul(projected, view.inverse));
        }
        // From this screen to the texture coordinates of the contact shading, whose texels stand for the first pixel of their block.
        const auto &seen = drawContact ? view : contact.view;
        auto place = seen.clip;
        place.columns[3] = simd_mul(seen.clip, simd_make_float4(view.eyeTime.xyz - seen.eyeTime.xyz, 1.f));
        simd_float2 scale = {0.5f * width / halfW, 0.5f * height / halfH}, offset = {0.25f / halfW, 0.25f / halfH};
        params.shadeMap = onImage(simd_mul(place, view.inverse), scale, offset);
        if (cloudReuse) {
            cloudShift -= simd_float3{light.clouds.x - sky.wind.x, 0.f, light.clouds.y - sky.wind.y};
            params.cloudReprojection = sky.view.clip;
            params.cloudReprojection.columns[3] = simd_mul(sky.view.clip, simd_make_float4(cloudShift, 1.f));
        }
        auto sun = simd_mul(view.clip, simd_make_float4(light.sun.xyz, 0.f));
        if (underwater) params.sun.z = simd_smoothstep(-0.1f, 0.22f, light.sun.y) * light.sun.w;
        if (!underwater && light.haze.w && sun.w > 0.f && simd_all(simd_abs(sun.xy) < sun.w)) {
            auto location = sun.xy / sun.w;
            float edge = simd_reduce_max(simd_abs(location));
            params.sun = {location.x * 0.5f + 0.5f, 0.5f - location.y * 0.5f, 0,
                          light.sun.w * std::clamp(light.sun.y * 5.f, 0.f, 1.f) * std::min(1.f, 2.f - 2.f * edge)};
        }
        if (drawClouds) {
            auto wide = [&](simd_float4x4 clip) {
                simd_float2 share = {float(halfW) / (halfW + marginX), float(halfH) / (halfH + marginY)};
                for (auto &column : clip.columns) column.xy *= share;
                return View{clip, simd_inverse(clip), view.eyeTime};
            };
            auto covers = [&](const simd_float4x4 &clip) { return turned(wide(clip), view, 0.f, params.cloudMap); };
            auto camera = wide(cloudReuse ? leading(view.clip, previous.clip, 0.5f * cloudLife / cadence.average, covers) : view.clip);
            // The pass itself looks up which clouds the terrain hides.
            auto drawing = params;
            drawing.inverse = camera.inverse;
            drawing.cloudMap = turn(view, camera);
            params.cloudMap = turn(camera, view);
            auto encoder = screenPass(command, @"Nacre volumetric clouds", cloudsPass, {cloudHistory[cloudIndex]});
            constants<MTLRenderStageFragment>(drawing);
            constants<MTLRenderStageFragment>(view, 1);
            bindTexture(encoder, depth, 1);
            bindTexture(encoder, clouds, 2);
            bindTexture(encoder, volume, 5);
            bindTexture(encoder, cloudHistory[cloudIndex ^ 1u], 6);
            if (light.surface.y & scatteringSky) bindTexture(encoder, transmission ?: clouds, 8);
            bindTexture(encoder, blueNoise, 9);
            finishScreen(encoder);
            cloudIndex ^= 1u;
            ++cloudFrames;
            sky = current;
            sky.view = camera;
        }
        sky.valid = cloudActive;
        if (drawGlow) {
            auto prefilter = screenPass(command, @"Nacre bloom prefilter", bloomPrefilter, {bloom[0]});
            constants<MTLRenderStageFragment>(params);
            bindTexture(prefilter, source, 0);
            bindTexture(prefilter, depth, 1);
            finishScreen(prefilter);
            auto blur = [&](Pipeline state, uint from, Texture into, Texture wide) {
                auto encoder = screenPass(command, @"Nacre bloom", state, {into},
                                          state == bloomUp ? MTLLoadActionLoad : MTLLoadActionDontCare);
                constants<MTLRenderStageFragment>(simd_float4{1.f / bloom[from].width, 1.f / bloom[from].height,
                                                              1.f / bloom[1].width, 1.f / bloom[1].height});
                bindTexture(encoder, bloom[from], 0);
                if (wide) bindTexture(encoder, wide, 1);
                finishScreen(encoder);
            };
            for (uint level = 1; level < bloomLevels; ++level) blur(bloomDown, level - 1, bloom[level], nil);
            for (uint level = bloomLevels - 1; level > 1; --level) blur(bloomUp, level, bloom[level - 1], nil);
            blur(bloomMerge, 0, halo, bloom[1]);
            glow = current;
        }
        if (drawContact) {
            auto encoder = screenPass(command, @"Nacre contact shading", occlusion, {contacts});
            constants<MTLRenderStageFragment>(params);
            bindTexture(encoder, source, 0);
            bindTexture(encoder, depth, 1);
            finishScreen(encoder);
            contact = current;
        }
        simd_float4 tone = {look.color.x, params.tone.x, params.tone.y, params.color.z};
        if (!tones || simd_any(tone != toned)) {
            if (!tones) tones = volumeImage(MTLPixelFormatRGB10A2Unorm, 64, 64, 64);
            auto encoder = computePass(command, @"Nacre tone table");
            bindCompute(tones, 0);
            constants<computeStage>(tone);
            pipeline(encoder, tabulate);
            [encoder dispatchThreads:MTLSizeMake(64, 64, 64) threadsPerThreadgroup:MTLSizeMake(8, 8, 1)];
            finishCompute(encoder);
            toned = tone;
        }
        std::array<Texture, 12> inputs = {source, depth, temporal ? histories[writeIndex ^ 1] : nil, halo, grading, cloudHistory[cloudIndex ^ 1u],
                                          scatter ? fog : nil, light.surface.y & weatherClouds ? clouds : nil, nil, blueNoise, contacts, tones};
        auto state = temporal ? resolve : spatial;
        // The hand, the overlays and the interface follow in the same pass.
        nacre_backdrop(output, temporal ? histories[writeIndex] : nil, source, depth, ^(Encoder encoder) {
            encoder.label = @"Nacre world resolve";
            [worldTables(encoder, false) setArgumentTable:arguments(MTLRenderStageFragment) atStages:MTLRenderStageFragment];
            pipeline(encoder, state);
            constants<MTLRenderStageFragment>(params);
            constants<MTLRenderStageVertex>(params);
            for (NSUInteger index = 0; index < inputs.size(); ++index) if (inputs[index]) bindTexture(encoder, inputs[index], index);
            drawScreen(encoder);
        });
        writeIndex ^= 1;
        valid = temporal;
        wet = underwater;
        previous = view;
        prevSun = light.sun.xyz;
        prevWeather = light.weather;
    }
};
