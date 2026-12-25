#pragma once

struct Radiance {
    struct Frame {
        simd_float4x4 previous;
        simd_float4 offset, sampling;
        simd_uint4 progress;
        simd_float4 changedLow, changedHigh;
    };

    static constexpr uint traceCount = 4;
    static constexpr uint traceIndex(bool actors, bool localLights) {
        return uint(actors) + 2u * uint(localLights);
    }

    std::array<Pipeline, traceCount> tracing = {};
    std::array<Pipeline, 2> composite = {}; // without and with lamps
    std::array<Pipeline, 2> mirrors = {};   // without and with entities
    Pipeline soften;
    Pipeline marking, casting, seed, svgfStep1, svgfStep3;
    id<MTLDepthStencilState> marks, marked;
    ComputePipeline blockPass, blockFilter, blockClear;
    id<MTLIntersectionFunctionTable> blockTable;
    Buffer blockBound, blockBoundMask, shadowState;
    Texture samples, history, local, casts, mask, reflection, sharp, mirrored, svgfOut, svgfFinal, levels, blockVisible, blockShade;
    std::array<Texture, 2> svgfGeo = {}, svgfMoments = {}, blockShadow = {};
    std::unique_ptr<RayDenoiser> denoiser;
    Irradiance cache;
    MTLPixelFormat sampleFormat = {}, localFormat = {};
    Frame frame = {};
    View last = {};
    simd_float4x4 stillView = {};
    LocalLights lastLights = {}, lastLamps = {};
    simd_float3 sun = {};
    float lastMoon = 0, lastRain = 1;
    uint sequence = 0, deferred = 0, filtered = 0;
    double traced = 0;
    bool direct = false; // whether that found lamps, the sun or the moon
    uint peakSamples = 0, resets = 0;
    uint svgfIndex = 0, shadowIndex = 0, lastEdit = 0, reactiveFrames = 0, fieldFrames = 0, driftFrames = 0, changedFrames = 0;
    bool photo = false;
    bool glossy = false, shadowing = false, shadowPending = false, colored = false, dynamic = false;
    bool active = false, valid = false, underwater = false, svgfReady = false, mapped = false;
    float mirrorScale = 1, castScale = 1;
    // Whether the eye was moving at the last trace. Its reflections and the shadows of entities then follow in every frame.
    bool walking = false;
    simd_float3 eye = {}; // in the last frame
    uint fresh = 0;       // what of the light belongs to this frame, see LightFrame
    simd_float4x4 moved = {}; // from the screen to that of the last trace, zero while they agree

    // Blocks have changed in there. The light of a lamp gets 15 blocks further.
    void disturb(simd_float3 low, simd_float3 high) {
        if (changedFrames) {
            low = simd_min(low, frame.changedLow.xyz + 16.f);
            high = simd_max(high, frame.changedHigh.xyz - 16.f);
        }
        frame.changedLow.xyz = low - 16.f;
        frame.changedHigh.xyz = high + 16.f;
        changedFrames = 4u;
    }

    bool aligned(const View &view, simd_float3 shift, uint width, uint height) const {
        auto projection = last.clip;
        projection.columns[3] = simd_mul(last.clip, simd_make_float4(shift, 1.f));
        auto map = simd_mul(projection, view.inverse);
        simd_float2 size = {float(width), float(height)};
        for (float side : {-1.f, 1.f}) for (float corner : {-1.f, 1.f}) {
            simd_float2 point = {side, corner};
            auto far = simd_mul(map, simd_make_float4(point, 0.f, 1.f));
            for (auto projected : {far, far + map.columns[2]}) {
                if (projected.w <= 0.f || simd_any(simd_abs(projected.xy - point * projected.w) * size > projected.w))
                    return false;
            }
        }
        return true;
    }

    // Between two traces applyLight looks up where a point was at the time.
    bool follows(const View &view, simd_float3 shift) {
        simd_float3x3 map;
        if (simd_length_squared(shift) >= 0.0625f || !turned(last, view, turnLimit, map)) return false;
        moved = last.clip;
        moved.columns[3] = simd_mul(last.clip, simd_make_float4(shift, 1.f));
        moved = simd_mul(moved, view.inverse);
        return true;
    }

    void configure(Compilation &pipelines, uint flags) {
        *this = {};
        bool bent = flags & waterOptics;
        flags &= ~waterOptics;
        if (!flags) return;
        photo = flags & accumulation;
        glossy = flags & glossySurfaces;
        shadowing = flags & blockShadows;
        colored = flags & coloredBlocks;
        dynamic = flags & dynamicLights;
        bool diffuse = (flags & bounceVolume) && !(flags & pathMode);
        bool cacheLights = (flags & dynamicLights) && ((flags & fogLighting) || ((flags & bounceVolume) && !photo));
        if (diffuse || cacheLights) cache.configure(pipelines, diffuse, cacheLights);
        auto options = [MTLFunctionConstantValues new];
        auto desc = [MTL4RenderPipelineDescriptor new];
        desc.vertexFunctionDescriptor = shader(@"screen");
        sampleFormat = flags & indirectLight ? MTLPixelFormatRGBA16Float : MTLPixelFormatR16Float;
        localFormat = flags & dynamicLights ? MTLPixelFormatRGBA8Unorm : MTLPixelFormatR8Unorm;
        desc.colorAttachments[0].pixelFormat = sampleFormat;
        desc.colorAttachments[1].pixelFormat = localFormat;
        bool nativeSvgf = (flags & bounceVolume) && !photo && !(flags & metalDenoise);
        if (nativeSvgf) {
            desc.colorAttachments[2].pixelFormat = MTLPixelFormatRGBA8Unorm;
            desc.colorAttachments[3].pixelFormat = MTLPixelFormatRG16Float;
        }
        for (bool sources : {false, true}) {
            uint mask = sources ? flags : flags & ~dynamicLights;
            if (!(mask & (dynamicLights | rayShadows | indirectLight | entityShadows | glossySurfaces | blockShadows)) || (sources && !(flags & dynamicLights))) continue;
            [options setConstantValue:&mask type:MTLDataTypeUInt atIndex:7];
            for (bool actors : {false, true}) {
                if (actors && !(mask & entityShadows)) continue;
                [options setConstantValue:&actors type:MTLDataTypeBool atIndex:8];
                desc.fragmentFunctionDescriptor = shader(@"traceLight", options);
                auto linked = [NSMutableArray arrayWithObject:shader(@"lightFoliage")];
                if (actors) [linked addObject:shader(@"modelCutout")];
                desc.fragmentStaticLinkingDescriptor.functionDescriptors = linked;
                pipelines.add(tracing[traceIndex(actors, sources)], desc);
            }
        }
        [options setConstantValue:&flags type:MTLDataTypeUInt atIndex:7];
        if (flags & entityShadows) {
            auto cast = screenDescriptor(shader(@"traceCast", options), MTLPixelFormatR8Unorm);
            cast.fragmentStaticLinkingDescriptor.functionDescriptors = @[shader(@"modelCutout")];
            pipelines.add(casting, cast);
            cast = screenDescriptor(shader(@"markCast"), MTLPixelFormatR8Unorm);
            cast.vertexFunctionDescriptor = shader(@"markScreen");
            cast.colorAttachments[0].writeMask = MTLColorWriteMaskNone;
            pipelines.add(marking, cast);
            auto state = [MTLDepthStencilDescriptor new];
            state.depthWriteEnabled = YES;
            marks = [device newDepthStencilStateWithDescriptor:state];
            state.depthWriteEnabled = NO;
            state.depthCompareFunction = MTLCompareFunctionLess;
            marked = [device newDepthStencilStateWithDescriptor:state];
        }
        for (bool actors : {false, true}) {
            if (!glossy || (actors && !(flags & entityShadows))) continue;
            [options setConstantValue:&actors type:MTLDataTypeBool atIndex:8];
            auto mirror = screenDescriptor(shader(@"traceMirror", options), MTLPixelFormatRGBA8Unorm);
            mirror.colorAttachments[1].pixelFormat = MTLPixelFormatRGBA16Float;
            auto linked = [NSMutableArray arrayWithObject:shader(@"foliage")];
            if (actors) [linked addObject:shader(@"modelCutout")];
            mirror.fragmentStaticLinkingDescriptor.functionDescriptors = linked;
            pipelines.add(mirrors[actors], mirror);
        }
        if (glossy) pipelines.add(soften, screenDescriptor(shader(@"softenMirror", options), MTLPixelFormatRGBA8Unorm));
        for (bool sources : {false, true}) {
            if (sources && !(flags & dynamicLights)) continue;
            uint mask = sources ? flags : flags & ~dynamicLights;
            [options setConstantValue:&mask type:MTLDataTypeUInt atIndex:7];
            auto resolve = screenDescriptor(shader(@"applyLight", options));
            besideWater(resolve.colorAttachments, bent);
            pipelines.add(composite[sources], resolve);
        }
        if (shadowing) {
            pipelines.add(blockPass, computeDescriptor(@"traceBlockShadow", surfaceOptions(false, flags), @[shader(@"lightFoliage")]));
            pipelines.add(blockFilter, computeDescriptor(@"smoothBlockShadow", surfaceOptions(false, flags)));
            pipelines.add(blockClear, computeDescriptor(@"clearBlockShadow"));
        }
        if (flags & metalDenoise) denoiser = std::make_unique<RayDenoiser>(flags);
        else if (nativeSvgf) {
            auto atrous = screenDescriptor(shader(@"svgfStep1"), MTLPixelFormatRGBA16Float);
            pipelines.add(svgfStep1, atrous);
            atrous.fragmentFunctionDescriptor = shader(@"svgfStep3");
            pipelines.add(svgfStep3, atrous);
        }
        else if ((flags & indirectLight) && !photo) {
            auto tile = [MTL4TileRenderPipelineDescriptor new];
            tile.tileFunctionDescriptor = shader(@"seedBounce");
            tile.threadgroupSizeMatchesTileSize = YES;
            for (uint index = 0; index < 2u; ++index)
                tile.colorAttachments[index].pixelFormat = desc.colorAttachments[index].pixelFormat;
            pipelines.add(seed, tile);
        }
    }

    void trace(Command command, const Scene &scene, const View &view, const Lighting &environment,
               const LocalLights &sources, uint quality, Texture depth, Texture shadows, Texture lightmap,
               Pipeline state, id<MTLIntersectionFunctionTable> table, float range, const Models *actors, bool moving,
               const Cadence &cadence, bool busy, const LightField &field, const Guides &guides, const Motion &motion) {
        constexpr float scales[] = {5, 4, 3, 2};
        bool paths = environment.surface.y & pathMode;
        float scale = photo ? 1.f : paths ? std::max(scales[quality], 3.f) : scales[quality];
        // Authored surface maps can put a sharp highlight on a single texel. That takes the denser grid.
        mapped = environment.surface.x != 0;
        mirrorScale = scale;
        // Keep 480 rows where possible, without going above half resolution.
        castScale = std::max(scale, std::clamp(float(depth.height) / 480.f, 2.f, 3.f));
        if (svgfStep1 && !paths && quality == 3) {
            scale = castScale;
            if (!mapped) mirrorScale = scale;
        }
        uint width = uint(std::ceil(depth.width / scale)), height = uint(std::ceil(depth.height / scale));
        if (local.width != width || local.height != height) {
            samples = target(sampleFormat, width, height);
            if (sampleFormat == MTLPixelFormatRGBA16Float && !denoiser)
                history = target(sampleFormat, width, height);
            if (svgfStep1) {
                for (uint index = 0; index < 2; ++index) {
                    svgfGeo[index] = target(MTLPixelFormatRGBA8Unorm, width, height);
                    svgfMoments[index] = target(MTLPixelFormatRG16Float, width, height);
                }
                svgfOut = target(MTLPixelFormatRGBA16Float, width, height);
                svgfFinal = target(MTLPixelFormatRGBA16Float, width, height);
                svgfIndex = 0;
                svgfReady = false;
                fprintf(stderr, "NACRE_SVGF %ux%u fragment_atrous=2\n", width, height);
            }
            local = target(localFormat, width, height);
            if (shadowing) {
                for (auto &texture : blockShadow) texture = computeImage(MTLPixelFormatRGBA16Unorm, width, height);
                blockVisible = computeImage(MTLPixelFormatRG16Unorm, width, height);
                blockShade = computeImage(MTLPixelFormatRGBA8Unorm, width, height);
                // The first frame clears them all.
                uint across = (width + 7u) / 8u, down = (height + 7u) / 8u, blocks = across * down;
                vector<uint> state = {blocks, 1u, 1u, 0u, 0u, 1u, 1u, 0u, across, down};
                state.resize(state.size() + 4u * blocks);
                for (uint block = 0; block < blocks; ++block) state[10 + blocks + block] = block;
                shadowState = upload(state);
                shadowIndex = 0;
                shadowPending = false;
            }
            valid = false;
        }
        auto shift = view.eyeTime.xyz - last.eyeTime.xyz;
        bool wet = environment.settings.x != 0.f;
        bool followed = underwater == wet && simd_length_squared(shift) < 16.f;
        bool reuse = valid && followed && simd_dot(sun, environment.sun.xyz) > 0.999f;
        bool sameLights = sources.count == lastLights.count &&
                         !memcmp(sources.sources, lastLights.sources, sources.count * sizeof(LocalLights::Source));
        auto lamps = field.reaching(sources);
        bool sameLamps = lamps.count == lastLamps.count &&
                         !memcmp(lamps.sources, lastLamps.sources, lamps.count * sizeof(LocalLights::Source));
        bool movingLamp = !sameLamps && !lamps.movedFrom(lastLamps, 0.5f);
        lastLamps = lamps;
        bool fieldChanged = lastEdit != field.edits;
        lastEdit = field.edits;
        bool sameMoon = std::abs(lastMoon - environment.moonlight.w) <= 0.01f;
        if (!sameLamps || fieldChanged || !sameMoon) reactiveFrames = 4u;
        if (fieldChanged) fieldFrames = 4u;
        if (std::abs(lastRain - environment.sun.w) > 1.e-4f) driftFrames = 32u;
        moved = {};
        fresh = 0;
        if (!denoiser && !photo && reuse && !cadence.due(traced, busy) && (walking || simd_all(shift == 0.f)) &&
            range == frame.sampling.w && !fieldFrames && !sources.movedFrom(lastLights, 0.1f) && sameMoon && !driftFrames &&
            (aligned(view, shift, width, height) || follows(view, shift))) {
            shadowPending = false;
            ++deferred;
            return;
        }
        walking = moving;
        if (photo) {
            auto camera = simd_mul(motion.viewToClip, motion.worldToView);
            bool fixed = reuse && sameLights && !fieldChanged && simd_length_squared(shift) < 1.e-9f
                         && !memcmp(&camera, &stillView, sizeof(camera)) && simd_distance(sun, environment.sun.xyz) < 0.0007f;
            stillView = camera;
            if (!fixed && frame.progress.x > 1) ++resets;
            frame.progress.x = fixed ? std::min(256u, frame.progress.x + 1) : 1u;
            if (frame.progress.x == 64 || (frame.progress.x == 256 && peakSamples < 256))
                fprintf(stderr, "NACRE_PHOTO samples=%u frame=%u\n", frame.progress.x, sequence);
            peakSamples = std::max(peakSamples, frame.progress.x);
        }
        frame.previous = last.clip;
        frame.offset = simd_make_float4(shift, float(reuse));
        frame.sampling = {1.f / depth.width, 1.f / depth.height, float(sequence & 255u), range};
        frame.progress.y = fieldFrames ? 2u : movingLamp && sameMoon ? 3u : reactiveFrames ? 1u : 0u;
        frame.progress.z = uint(svgfReady) | uint(!moving) << 1;
        frame.progress.w = driftFrames > 0u ? 1u : 0u;
        bool filter = seed && !reuse && environment.settings.y > 0.f && environment.sunlight.w > 0.01f;
        uint prev = svgfIndex, curr = svgfIndex ^ 1u;
        if (history) std::swap(samples, history);
        auto pass = colorPass({samples, local, svgfGeo[curr], svgfMoments[curr]});
        if (filter) pass.tileWidth = pass.tileHeight = 32;
        auto encoder = renderEncoder(command, pass, false);
        encoder.label = @"Nacre light transport";
        pipeline(encoder, state);
        if (actors) actors->bind(state, 0);
        constants<MTLRenderStageFragment>(view);
        constants<MTLRenderStageFragment>(frame, 2);
        constants<MTLRenderStageFragment>(environment, 5);
        constants<MTLRenderStageFragment>(sources, 6);
        bindTracing(MTLRenderStageFragment, scene.world, scene.mask, table);
        bindBuffer<MTLRenderStageFragment>(scene.bases, 3);
        bindTexture(encoder, scene.atlas, 0);
        bindTexture(encoder, depth, 1);
        if (history) bindTexture(encoder, history, 2);
        if (svgfStep1) {
            bindTexture(encoder, svgfGeo[prev], 21);
            bindTexture(encoder, svgfMoments[prev], 22);
        }
        bool lampShadows = shadowing && field.sourced();
        simd_uint4 shadowInfo = {shadowIndex ^ 1u, sequence + 1u, followed ? sequence : 0u, lampShadows};
        if (shadowing) {
            bindBuffer<MTLRenderStageFragment>(shadowState, 13);
            constants<MTLRenderStageFragment>(shadowInfo, 14);
        }
        bindTexture(encoder, shadows, 3);
        bindTexture(encoder, lightmap, 4);
        if (environment.surface.y & (coloredBlocks | bounceVolume)) field.bind(encoder);
        if (cache.activeProbes()) {
            bindTexture(encoder, cache.activeProbes(), 17);
            bindTexture(encoder, cache.activeMoments(), 20);
        }
        if (cache.lamps && sources.count) bindTexture(encoder, cache.lamps, 19);
        if (environment.surface.y & (bounceVolume | glossySurfaces | blockShadows)) guides.bind(encoder);
        drawScreen(encoder);
        if (filter) {
            pipeline(encoder, seed);
            [encoder dispatchThreadsPerTile:MTLSizeMake(encoder.tileWidth, encoder.tileHeight, 1)];
            ++filtered;
        }
        [encoder endEncoding];
        shadowPending = lampShadows;
        if (lampShadows) {
            uint before = shadowIndex;
            shadowIndex ^= 1u;
            if (!blockTable || blockBound != scene.bases || blockBoundMask != scene.mask) {
                blockTable = lightIntersections(blockPass, scene);
                blockBound = scene.bases;
                blockBoundMask = scene.mask;
            }
            auto benc = [command computeCommandEncoder];
            benc.label = @"Nacre block shadows";
            [benc barrierAfterQueueStages:MTLStageFragment beforeStages:MTLStageDispatch
                visibilityOptions:MTL4VisibilityOptionDevice];
            [benc setArgumentTable:arguments(computeStage)];
            resident(scene.bases);
            bindTracing(computeStage, scene.world, scene.mask, blockTable);
            constants<computeStage>(view);
            constants<computeStage>(frame, 2);
            constants<computeStage>(environment, 5);
            bindBuffer<computeStage>(shadowState, 14);
            constants<computeStage>(shadowInfo, 15);
            bindCompute(depth, 1);
            bindCompute(lightmap, 4);
            bindCompute(guides.geometry, 9);
            bindCompute(field.sources[0], 11);
            bindCompute(blockShadow[before], 23);
            bindCompute(blockShadow[shadowIndex], 24);
            auto overBlocks = [&](ComputePipeline state, uint list) {
                pipeline(benc, state);
                [benc dispatchThreadgroupsWithIndirectBuffer:shadowState.gpuAddress + 4 * sizeof(uint) * list
                    threadsPerThreadgroup:MTLSizeMake(8, 8, 1)];
            };
            overBlocks(blockPass, shadowIndex);
            betweenDispatches(benc);
            bindCompute({blockShadow[shadowIndex], blockVisible, blockShade});
            overBlocks(blockFilter, shadowIndex);
            overBlocks(blockClear, before);
            [benc barrierAfterEncoderStages:MTLStageDispatch beforeEncoderStages:MTLStageBlit
                visibilityOptions:MTL4VisibilityOptionDevice];
            [benc fillBuffer:shadowState range:NSMakeRange(4 * sizeof(uint) * before, sizeof(uint)) value:0];
            [benc endEncoding];
        }
        if (svgfStep1) {
            for (uint stage = 0; stage < 2u; ++stage) {
                auto fenc = screenPass(command, stage ? @"Nacre SVGF A-Trous 2" : @"Nacre SVGF A-Trous 1",
                                       stage ? svgfStep3 : svgfStep1, {stage ? svgfFinal : svgfOut});
                bindTexture(fenc, stage ? svgfOut : samples, 0);
                bindTexture(fenc, svgfGeo[curr], 1);
                bindTexture(fenc, svgfMoments[curr], 2);
                finishScreen(fenc);
            }
            svgfIndex = curr;
            svgfReady = true;
        }
        if (changedFrames && !--changedFrames) frame.changedLow = frame.changedHigh = {};
        if (reactiveFrames) --reactiveFrames;
        if (fieldFrames) --fieldFrames;
        if (driftFrames) --driftFrames;
        if (shadowing || dynamic || colored) levels = lightmap;
        if (denoiser) denoiser->run(command, view, last, reuse, guides, motion, samples, depth);
        ++sequence;
        traced = cadence.now;
        direct = environment.localRange > 0.f || environment.casts();
        last = view;
        lastLights = sources;
        sun = environment.sun.xyz;
        lastMoon = environment.moonlight.w;
        lastRain = environment.sun.w;
        underwater = wet;
        valid = true;
    }

    void cast(Command command, const View &view, const Lighting &environment, Texture depth, Texture shadows,
              const Models &actors, const Guides &guides) {
        uint width = uint(std::ceil(depth.width / castScale)), height = uint(std::ceil(depth.height / castScale));
        if (casts.width != width || casts.height != height) {
            casts = target(MTLPixelFormatR8Unorm, width, height);
            mask = target(MTLPixelFormatDepth16Unorm, width, height, MTLStorageModeMemoryless);
        }
        auto pass = colorPass({casts}, MTLLoadActionClear);
        depthTarget(pass, mask, MTLLoadActionDontCare);
        pass.depthAttachment.storeAction = MTLStoreActionDontCare;
        auto encoder = renderEncoder(command, pass, false);
        encoder.label = @"Nacre entity shadows";
        actors.bind(casting, 4);
        auto onSunMap = simd_mul(environment.light, view.inverse);
        constants<MTLRenderStageVertex>(onSunMap);
        constants<MTLRenderStageFragment>(onSunMap, 1);
        constants<MTLRenderStageFragment>(view);
        constants<MTLRenderStageFragment>(frame, 2);
        constants<MTLRenderStageFragment>(environment, 5);
        bindTexture(encoder, depth, 1);
        bindTexture(encoder, shadows, 3);
        if (environment.surface.y & guideMask) guides.bind(encoder);
        for (auto [state, test] : {std::pair{marking, marks}, {casting, marked}}) {
            pipeline(encoder, state);
            hold(test);
            [encoder setDepthStencilState:test];
            drawScreen(encoder);
        }
        [encoder endEncoding];
        fresh |= 2u;
    }

    // Between two traces the reflections may wait while the eye stays in place. Those of authored maps also follow each turn, as
    // they may show on a single texel.
    bool mirrorDue(const Cadence &cadence) const {
        return glossy && (traced == cadence.now || walking || (mapped && moved.columns[3].w != 0.f));
    }

    void reflect(Command command, const Scene &scene, const View &view, const Lighting &environment, Texture color, Texture depth,
                 Texture lightmap, id<MTLIntersectionFunctionTable> table, const Models *actors, const Guides &guides) {
        uint width = uint(std::ceil(depth.width / mirrorScale)), height = uint(std::ceil(depth.height / mirrorScale));
        if (reflection.width != width || reflection.height != height) {
            for (auto texture : {&reflection, &sharp}) *texture = target(MTLPixelFormatRGBA8Unorm, width, height);
            mirrored = target(MTLPixelFormatRGBA16Float, width, height);
        }
        auto state = mirrors[actors != nullptr];
        auto encoder = screenPass(command, @"Nacre reflections", state, {reflection, mirrored});
        if (actors) actors->bind(state, 3);
        constants<MTLRenderStageFragment>(view);
        constants<MTLRenderStageFragment>(frame, 2);
        constants<MTLRenderStageFragment>(environment, 5);
        bindTracing(MTLRenderStageFragment, scene.world, scene.mask, table);
        bindBuffer<MTLRenderStageFragment>(scene.bases, 3);
        bindTexture(encoder, scene.atlas, 0);
        bindTexture(encoder, depth, 1);
        bindTexture(encoder, lightmap, 4);
        bindTexture(encoder, color, 18);
        guides.bind(encoder);
        finishScreen(encoder);
        for (bool upright : {false, true}) {
            auto blur = screenPass(command, @"Nacre reflection blur", soften, {upright ? reflection : sharp});
            constants<MTLRenderStageFragment>(view);
            constants<MTLRenderStageFragment>(frame, 2);
            constants<MTLRenderStageFragment>(simd_int2{!upright, upright}, 3);
            bindTexture(blur, depth, 1);
            bindTexture(blur, upright ? sharp : reflection, 5);
            bindTexture(blur, mirrored, 6);
            guides.bind(blur);
            finishScreen(blur);
        }
        fresh |= 1u;
    }

    void apply(Encoder encoder, const View &view, const Lighting &environment, const Guides &guides, const LightField &field, Texture fallbackField) const {
        pipeline(encoder, composite[dynamic && environment.localRange > 0.f]);
        constants<MTLRenderStageFragment>(view);
        auto shown = frame;
        shown.previous = moved;
        shown.offset.w = moved.columns[3].w != 0.f;
        shown.progress.z = fresh | (direct ? 4u : 0u);
        constants<MTLRenderStageFragment>(shown, 2);
        constants<MTLRenderStageFragment>(environment, 5);
        bindTexture(encoder, svgfStep3 ? svgfFinal : samples, 1);
        bindTexture(encoder, local, 2);
        if (glossy) bindTexture(encoder, reflection, 5);
        if (casting) bindTexture(encoder, casts ?: local, 13);
        if (svgfStep3) bindTexture(encoder, svgfGeo[svgfIndex], 6);
        if (colored) {
            Texture lampField = (field.properties & Field::emission ? field.radiance : field.cells) ?: fallbackField;
            if (lampField) bindTexture(encoder, lampField, 7);
        }
        if (dynamic) bindTexture(encoder, guides.receiver ?: local, 8);
        if (shadowing || dynamic || colored) bindTexture(encoder, levels, 12);
        if (environment.surface.y & guideMask) guides.bind(encoder);
        if (shadowing) {
            if (shadowPending)
                [encoder barrierAfterQueueStages:MTLStageDispatch | MTLStageBlit beforeStages:MTLStageFragment
                    visibilityOptions:MTL4VisibilityOptionDevice];
            bindTexture(encoder, blockVisible, 11);
            bindTexture(encoder, blockShade, 14);
            bindBuffer<MTLRenderStageFragment>(shadowState, 13);
            simd_uint4 info = {shadowIndex, sequence, 0u, 0u};
            constants<MTLRenderStageFragment>(info, 14);
        }
        if (denoiser) bindTexture(encoder, denoiser->output, 4);
    }
};
