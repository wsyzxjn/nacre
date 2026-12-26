#pragma once
#include "../metal/jni.hpp"
#include "distant.hpp"

static Texture decodeImage(NSData *bytes) {
    auto loader = [[MTKTextureLoader alloc] initWithDevice:device];
    NSError *error = nil;
    auto texture = [loader newTextureWithData:bytes options:@{MTKTextureLoaderOptionSRGB:@NO} error:&error];
    if (!texture) throw std::runtime_error(error.localizedDescription.UTF8String);
    return texture;
}

struct WorldInputs {
    GameFrame frame;
    struct { uint quality, revision, features; float cloudRange; } profile;
    LocalLights lights;
    SectionVisibility visibility;
};
static_assert(offsetof(WorldInputs, lights) == 368 && offsetof(WorldInputs, visibility) == 640);

static uint reflectionRate(uint quality) {
    constexpr uint rates[] = {2, 3, 3, 0};
    if (quality >= 4) throw std::runtime_error("Invalid graphics quality");
    return rates[quality];
}

// The sky and terrain outside wind range are stable for a fixed camera.
// Near the ground, also save stationary surfaces and their lighting guides.
// Entities and water are always rendered over the restored color and depth.
struct TerrainCache {
    Texture color, depth;
    Guides guides;
    simd_float4 sun = {}, weather = {};
    double drawn = 0;
    float localRange = 0;
    uint shadowRevision = 0;
    bool valid = false, nearby = false;

    static bool nearTerrain(const Scene &scene, simd_float3 eye, float range) {
        for (const auto &[origin, mesh] : scene.meshes)
            if (mesh.active && boxDistance(scene.place(origin), eye) <= range * range) return true;
        return false;
    }

    void render(const Recording &recording, Renderer &renderer, const View &view, bool fixed) {
        const auto &light = renderer.environment;
        renderer.backgroundDrawn = false;
        bool local = light.localRange > 0.f;
        auto begin = [&](Texture c, Texture z, const Guides &g) {
            return recording.main(c, z, false, false, g.geometry, g.albedo, local ? g.receiver : nil);
        };
        if (!fixed || !light.haze.w || light.settings.x || light.localRange > float(Landscape::windRange) ||
            (renderer.features & (accumulation | metalDenoise))) {
            valid = false;
            renderer.landscape(begin(renderer.color, renderer.depth, renderer.guides), view, Landscape::all);
            recording.park();
            return;
        }
        if (color.width != renderer.width || color.height != renderer.height) {
            color = target(colorFormat, renderer.width, renderer.height);
            depth = target(MTLPixelFormatDepth32Float, renderer.width, renderer.height);
            valid = false;
        }
        // Raindrops animate even on otherwise stationary blocks.
        if ((renderer.features & wetGround) && (weather.y > 0.f) != (light.weather.y > 0.f)) valid = false;
        if (!valid) {
            bool rain = (renderer.features & wetGround) && light.weather.y > 0.f;
            // Color and depth are copied anyway. Copying the material attachments as well can cost more than drawing the
            // foreground, except within the range of the indirect lighting.
            bool materials = local || (renderer.features & guideMask);
            nearby = !rain && nearTerrain(renderer.scene, view.eyeTime.xyz, materials ? 24.f : float(Landscape::windRange));
        }
        // Pick up the new shadow map one frame later to separate the two
        // expensive draws. Edits and changes in lighting still take priority.
        bool shadow = nearby && renderer.shadowDrawn;
        bool changed = nearby && (localRange != light.localRange || (!shadow && shadowRevision != renderer.shadowUpdates));
        float maxAge = shadow ? 0.12f : 0.1f;
        if (!valid || changed || renderer.cadence.now - drawn >= maxAge ||
            simd_distance_squared(sun, light.sun) > 1.e-6f || simd_any(simd_abs(weather - light.weather) > 0.004f)) {
            renderer.backgroundDrawn = true;
            if (nearby) guides.prepare(color, renderer.features, local);
            auto encoder = begin(color, depth, nearby ? guides : renderer.guides);
            renderer.landscape(encoder, view, nearby ? Landscape::Part(Landscape::still | Landscape::remote) : Landscape::remote);
            recording.park();
            drawn = renderer.cadence.now;
            localRange = light.localRange;
            shadowRevision = renderer.shadowUpdates;
            sun = light.sun;
            weather = light.weather;
            valid = true;
        }
        auto encoder = begin(renderer.color, renderer.depth, renderer.guides);
        pipeline(encoder, renderer.terrainCopy(local, nearby));
        bindTexture(encoder, color, 0);
        bindTexture(encoder, depth, 1);
        if (nearby) {
            if (guides.geometry) guides.bind(encoder);
            if (local) bindTexture(encoder, guides.receiver, 8);
        }
        hold(renderer.writeAll);
        [encoder setDepthStencilState:renderer.writeAll];
        drawScreen(encoder);
        renderer.landscape(encoder, view, nearby ? Landscape::moving : Landscape::nearby);
        recording.park();
    }
};

struct Game {
    ComputePipeline coverage;
    Stream stream;
    Renderer renderer;
    TerrainCache terrain;
    const bool postEnabled;
    uint quality = 0, revision = 0;
    bool skyActive = false, lutActive = false;
    std::unique_ptr<DistantRenderer> distant;
    View camera = {};
    uint64_t resolved = 0, temporalFrames = 0;
    uint64_t frames = 0, uploads = 0, builds = 0;
    NSUInteger peak = 0;

    Game(Texture water, Texture sky, Texture blue, bool post)
        : stream(water, sky, blue), renderer(stream.scene), postEnabled(post) {
        coverage = computePipeline(@"coverage");
    }

    DistantRenderer &distantRenderer() {
        if (!distant) distant = std::make_unique<DistantRenderer>(skyActive, renderer.features);
        return *distant;
    }

    void atlas(Command command, Texture blocks) {
        auto &scene = stream.scene;
        if (blocks == scene.atlas) return;
        scene.atlas = blocks;
        renderer.radiance.valid = renderer.waterHistory.valid = false;
        if (renderer.post) renderer.post->reset();
        NSUInteger words = (blocks.width * blocks.height + 31) / 32;
        scene.mask = allocate((words + 2) * sizeof(uint));
        renderer.bound = nil;
        auto encoder = computePass(command);
        bindCompute(blocks, 0);
        bindBuffer<computeStage>(scene.mask, 0);
        pipeline(encoder, coverage);
        [encoder dispatchThreads:MTLSizeMake(words, 1, 1) threadsPerThreadgroup:MTLSizeMake(128, 1, 1)];
        finishCompute(encoder, MTLStageFragment | MTLStageDispatch);
        fprintf(stderr, "NACRE_ATLAS %lux%lu\n", (unsigned long)blocks.width, (unsigned long)blocks.height);
    }

    void render(const Recording &recording, Texture color, Texture depth, Texture blocks, Texture lightmap, const WorldInputs &input,
                std::span<const uint8_t> data, uint count, const Origin &anchor) {
        auto frame = input.frame;
        auto profile = input.profile;
        // The first draw supplies the feature mask and the resource pack's textures.
        bool profileChanged = !frames || profile.revision != revision;
        if (profileChanged) {
            if (profile.features & accumulation) profile.features = (profile.features | pathMode) & ~metalDenoise;
            if (profile.features & pathMode) profile.features |= bounceVolume;
            if (!(profile.features & (indirectLight | bounceVolume))) profile.features &= ~metalDenoise;
            if (!(profile.features & coloredBlocks)) profile.features &= ~blockShadows;
            bool changeTier = !frames || quality != profile.quality;
            bool changeSky = skyActive != (renderer.panorama != nil);
            bool changeDistant = (renderer.features ^ profile.features) & (coloredBlocks | cloudShadows | cloudReflections | terrainShadows | scatteringSky | otherWorld);
            bool changeLut = lutActive != (renderer.grading != nil);
            bool changeAir = (renderer.features ^ profile.features) & (fogLighting | weatherClouds | scatteringSky);
            quality = profile.quality;
            uint rate = reflectionRate(quality);
            skyActive = renderer.panorama != nil;
            lutActive = renderer.grading != nil;
            Compilation pipelines;
            if (changeTier || changeSky || ((renderer.features ^ profile.features) & (guideMask | waterLighting)))
                renderer.configure(pipelines, quality, profile.features);
            if (distant && (changeSky || changeDistant)) distant->configure(pipelines, skyActive, profile.features);
            if (postEnabled && (changeTier || changeLut || changeAir))
                renderer.post = std::make_unique<Post>(pipelines, quality, lutActive, profile.features);
            if (renderer.post) renderer.post->reset();
            if (distant) distant->valid = false;
            renderer.configureFeatures(pipelines, profile.features, rate);
            pipelines.finish();
            revision = profile.revision;
            fprintf(stderr, "NACRE_VISUALS revision=%u quality=%u shadow=%lu rate=%u effects=%u\n",
                    revision, quality, (unsigned long)renderer.shadows.depth.width, rate, profile.features);
        }
        stream.relocate(anchor);
        simd_int3 offset = {anchor[0], anchor[1], anchor[2]};
        constants<MTLRenderStageObject>(offset, 4);
        constants<MTLRenderStageMesh>(offset, 4);
        auto command = recording.command;
        if (!command || command.device != device || !color || !depth || !blocks || !lightmap || color.pixelFormat != colorFormat ||
            depth.pixelFormat != MTLPixelFormatDepth32Float ||
            color.width != depth.width || color.height != depth.height)
            throw std::runtime_error("Invalid Metal attachments");
        auto &scene = stream.scene;
        auto &view = frame.view;
        for (auto &column : view.clip.columns) column.y = -column.y;
        view.inverse.columns[1] = -view.inverse.columns[1];
        bool fixed = frames && !profileChanged && scene.atlas == blocks && view.sameCamera(camera) &&
                     frame.environment.settings.w == renderer.environment.settings.w;
        atlas(command, blocks);
        stream.consume(data, count);
        fixed = fixed && stream.modified.empty();
        bool shadowDirty = stream.changesShadow(view, frame.environment);
        // Chunks that load far away while someone walks have no part in the light that is traced.
        if (auto [low, high] = stream.changes(view.eyeTime.xyz, float(Lamps::reach) + 16.f); low.x < high.x) {
            renderer.radiance.disturb(low, high);
            if (shadowDirty) renderer.radiance.valid = false;
        }
        if (stream.publishRaster(view.eyeTime.xyz, input.visibility, frame.environment.settings.w)) terrain.valid = false;
        stream.useRaster(command);
        hold(renderer.test);
        scene.pruneHeaps();
        if (distant) distant->heaps.prune();
        scene.makeHeapsResident();
        builds += stream.advance(command, view);
        if (renderer.width != color.width || renderer.height != color.height) {
            renderer.width = uint(color.width);
            renderer.height = uint(color.height);
            fprintf(stderr, "NACRE_METAL_TARGET %ux%u format=%lu depth=%lu\n", renderer.width, renderer.height,
                    (unsigned long)color.pixelFormat, (unsigned long)depth.pixelFormat);
        }
        renderer.color = color;
        renderer.depth = depth;
        renderer.lightmap = lightmap;
        renderer.cloudRange = profile.cloudRange;
        renderer.lights = input.lights;
        camera = view;
        renderer.cadence.tick(view.eyeTime.w);
        renderer.busy = false;
        renderer.illuminate(command, view, frame.environment, shadowDirty);
        bool localActive = renderer.environment.localRange > 0.f;
        renderer.guides.prepare(color, renderer.features, localActive);
        terrain.render(recording, renderer, view, fixed);
        hold(scene.pinned);
        ++frames;
        uploads += count;
        peak = std::max(peak, scene.usedBytes() + stream.rasterBytes);
        if (frames == 1 || frames % 240 == 0)
            fprintf(stderr, "NACRE_METAL_FRAME %llu raster=%zu active=%u cached=%zu updates=%llu builds=%llu peak=%lu runs=%zu\n",
                    (unsigned long long)frames, stream.sources.size(), scene.visible, scene.meshes.size(), (unsigned long long)uploads,
                    (unsigned long long)builds, (unsigned long)peak, scene.transparent.size());
    }
};

extern "C" JNIEXPORT jlong JNICALL Java_dev_nacre_MetalWorld_open(
        JNIEnv *env, jclass, jbyteArray source, jbyteArray water, jbyteArray clouds, jbyteArray volume, jbyteArray blueNoise,
        jlong target, jint quality, jboolean post) {
    return metal::call(env, [&] {
        auto color = metal::get<Texture>(target);
        device = color.device;
        if (!device || !device.supportsRaytracingFromRender || device.argumentBuffersSupport != MTLArgumentBuffersTier2)
            throw std::runtime_error("Nacre requires Metal render-stage ray tracing and tier 2 argument buffers");
        colorFormat = color.pixelFormat;
        auto options = [MTLCompileOptions new];
        options.preserveInvariance = YES;
        auto code = [[NSString alloc] initWithData:metal::contents(env, source) encoding:NSUTF8StringEncoding];
        compileLibrary(code, options);
        auto worley = metal::contents(env, volume), dither = metal::contents(env, blueNoise);
        if (worley.length != 64 * 64 * 64 * 2 || dither.length != 128 * 128 * 4) throw std::runtime_error("Invalid noise data");
        auto game = std::make_unique<Game>(decodeImage(metal::contents(env, water)), decodeImage(metal::contents(env, clouds)),
                                           imageData(MTLPixelFormatRGBA8Unorm, 128, 128, dither.bytes, 4), bool(post));
        game->renderer.volume = volumeImage(MTLPixelFormatRG8Unorm, 64, 64, 64, worley.bytes, 2);
        fprintf(stderr, "NACRE_METAL_OPEN %s host=Nacre encoding=4 rate=%d post=%d\n",
                device.name.UTF8String, reflectionRate(quality), post);
        return reinterpret_cast<jlong>(game.release());
    });
}

extern "C" JNIEXPORT void JNICALL Java_dev_nacre_LightVolume_upload(
        JNIEnv *env, jclass, jlong handle, jobject volume, jobject heights, jint left, jint bottom, jint back, jboolean edited) {
    metal::call(env, [&] {
        auto &renderer = reinterpret_cast<Game *>(handle)->renderer;
        if (!heights) {
            renderer.field = {};
            return;
        }
        if (env->GetDirectBufferCapacity(heights) != LightField::heightBytes ||
            (volume && env->GetDirectBufferCapacity(volume) != LightField::volumeBytes))
            throw std::runtime_error("Invalid block volume dimensions");
        auto *blocks = volume ? static_cast<const LightUpdate *>(env->GetDirectBufferAddress(volume)) : nullptr;
        auto *roof = static_cast<const float *>(env->GetDirectBufferAddress(heights));
        renderer.field.update(blocks, roof, {float(left), float(bottom), float(back), 1.f}, edited);
        for (int index = 0; blocks && index < blocks->sections; ++index) {
            int entry = blocks->slots[index];
            auto low = renderer.field.corner(entry & 0xffff);
            if (entry & LightUpdate::replaced) renderer.radiance.disturb(low, low + 16.f);
        }
        if (blocks && edited) renderer.radiance.valid = false;
    });
}

extern "C" JNIEXPORT void JNICALL Java_dev_nacre_SurfaceAtlas_upload(
        JNIEnv *env, jclass, jlong handle, jint width, jint height, jobject normal, jobject specular, jint maps) {
    metal::call(env, [&] {
        auto *game = reinterpret_cast<Game *>(handle);
        auto &renderer = game->renderer;
        auto read = [&](jobject source) -> Texture {
            if (!source) return nil;
            if (env->GetDirectBufferCapacity(source) != jlong(width) * height * 4)
                throw std::runtime_error("Invalid material map dimensions");
            return imageData(MTLPixelFormatRGBA8Unorm, width, height, env->GetDirectBufferAddress(source), 4);
        };
        renderer.normals = read(normal);
        renderer.specular = read(specular);
        if ((renderer.features & detailMaterials) && (renderer.normals != nil) != renderer.mapsBound) {
            Compilation pipelines;
            renderer.configureFeatures(pipelines, renderer.features, reflectionRate(game->quality));
            pipelines.finish();
        }
        fprintf(stderr, "NACRE_SURFACES maps=%d atlas=%dx%d\n", maps, width, height);
    });
}

extern "C" JNIEXPORT void JNICALL Java_dev_nacre_MetalWorld_textures(
        JNIEnv *env, jclass, jlong handle, jbyteArray sky, jbyteArray noise, jbyteArray lut) {
    metal::call(env, [&] {
        auto &renderer = reinterpret_cast<Game *>(handle)->renderer;
        renderer.panorama = sky ? decodeImage(metal::contents(env, sky)) : nil;
        renderer.cloudNoise = noise ? decodeImage(metal::contents(env, noise)) : nil;
        renderer.grading = lut ? decodeImage(metal::contents(env, lut)) : nil;
    });
}

extern "C" JNIEXPORT void JNICALL Java_dev_nacre_MetalWorld_draw(
        JNIEnv *env, jclass, jlong handle, jlong host, jlong target, jlong depth, jlong atlas, jlong lightmap, jobject uniforms,
        jobject changes, jint length, jint count, jobject movement, jint anchorX, jint anchorZ) {
    metal::call(env, [&] {
        auto game = reinterpret_cast<Game *>(handle);
        auto camera = metal::values<WorldInputs>(env, uniforms, 1, "Invalid native frame");
        auto data = metal::values<uint8_t>(env, changes, length, "Invalid native frame");
        if (!game || !data || count < 0) throw std::runtime_error("Invalid native frame");
        Recording recording(host);
        if (!movement || env->GetDirectBufferCapacity(movement) != sizeof(Motion))
            throw std::runtime_error("Invalid scene motion dimensions");
        memcpy(&game->renderer.motion, env->GetDirectBufferAddress(movement), sizeof(Motion));
        if (!(camera->profile.features & (metalDenoise | interactiveWater | wetGround | scatteringSky | fogLighting | weatherClouds | pathMode | accumulation)))
            game->renderer.motion.weather = {};
        game->render(recording, metal::get<Texture>(target), metal::get<Texture>(depth), metal::get<Texture>(atlas),
                     metal::get<Texture>(lightmap), *camera, {data, size_t(length)}, uint(count), {anchorX, 0, anchorZ});
    });
}

extern "C" JNIEXPORT jboolean JNICALL Java_dev_nacre_MetalWorld_drawTranslucent(
        JNIEnv *env, jclass, jlong handle, jlong host, jlong nextColor, jlong nextDepth, jobject models, jint count) {
    return metal::call(env, [&] {
        auto game = reinterpret_cast<Game *>(handle);
        auto &renderer = game->renderer;
        Recording recording(host);
        bool water = renderer.scene.batches[2] && !renderer.environment.settings.x;
        auto draws = metal::values<ModelDraw>(env, models, count, "Invalid model buffer");
        bool cast = (renderer.features & Models::sunShadows) && renderer.environment.casts();
        bool reflect = (renderer.features & glossySurfaces) || ((renderer.features & waterOptics) && renderer.scene.batches[2]);
        bool local = (renderer.features & localShadows) && renderer.lights.count;
        renderer.models.build(recording.command, {draws, (water || cast || reflect || local) && renderer.scene.world ? size_t(count) : 0},
                              game->camera, renderer.environment.light, renderer.cadence, renderer.busy || renderer.backgroundDrawn,
                              renderer.radiance.active ? renderer.radiance.traced : INFINITY);
        if (game->distant) game->distant->deliver(recording, renderer);
        bool distantDrawn = game->distant && game->distant->lastWork == game->frames;
        renderer.busy |= distantDrawn || renderer.backgroundDrawn;
        renderer.traceLights(recording.command, game->camera, game->quality);
        bool refract = (renderer.features & waterOptics) && renderer.scene.batches[2];
        bool swap = water || renderer.radiance.active || refract;
        if (renderer.scene.batches[2] || swap) {
            game->stream.useRaster(recording.command);
            Texture other = metal::get<Texture>(nextDepth);
            auto &history = renderer.waterHistory;
            history.resize(renderer.width, renderer.height);
            auto [record, note] = !renderer.scene.batches[2] ? history.skip() :
                history.advance(game->camera, game->frames, renderer.cadence,
                                renderer.environment.settings.x != 0.f, renderer.motion.jitterX || renderer.motion.jitterY);
            auto encoder = recording.main(swap ? metal::get<Texture>(nextColor) : renderer.color, swap ? other : renderer.depth,
                                          !swap, !swap, nil, nil, nil, record, note);
            renderer.bindTerrain(encoder);
            renderer.translucent(encoder, game->camera, swap ? renderer.depth : other, swap);
            recording.park();
        }
        renderer.color = nil;
        renderer.depth = nil;
        renderer.lightmap = nil;
        return swap;
    });
}

extern "C" JNIEXPORT void JNICALL Java_dev_nacre_MetalWorld_finish(
        JNIEnv *env, jclass, jlong handle, jlong host, jlong source, jlong target, jlong depth, jboolean temporal) {
    metal::call(env, [&] {
        auto game = reinterpret_cast<Game *>(handle);
        auto input = metal::get<Texture>(source);
        auto output = metal::get<Texture>(target);
        auto depthMap = metal::get<Texture>(depth);
        if (!game || !game->renderer.post || !input || !output || input == output || !depthMap ||
            input.width != output.width || input.height != output.height || input.width != depthMap.width ||
            input.height != depthMap.height || input.pixelFormat != colorFormat || output.pixelFormat != colorFormat)
            throw std::runtime_error("Invalid world resolve attachments");
        Recording recording(host);
        game->renderer.resolveWorld(recording.command, input, output, depthMap, game->camera, temporal);
        ++game->resolved;
        game->temporalFrames += temporal;
    });
}

extern "C" JNIEXPORT void JNICALL Java_dev_nacre_MetalWorld_distantStyles(
        JNIEnv *env, jclass, jlong handle, jobject facesBuf, jobject metaBuf, jobject biomesBuf,
        jobject atlasBuf, jint atlasWidth, jint atlasHeight) {
    metal::call(env, [&] {
        auto *game = reinterpret_cast<Game *>(handle);
        if (!game || !facesBuf || !metaBuf || !biomesBuf || !atlasBuf || atlasWidth <= 0 || atlasHeight <= 0)
            throw std::runtime_error("Invalid Nacre distant style buffers");
        game->distantRenderer().updateStyles(
            env->GetDirectBufferAddress(facesBuf), size_t(env->GetDirectBufferCapacity(facesBuf)),
            env->GetDirectBufferAddress(metaBuf), size_t(env->GetDirectBufferCapacity(metaBuf)),
            env->GetDirectBufferAddress(biomesBuf), size_t(env->GetDirectBufferCapacity(biomesBuf)),
            env->GetDirectBufferAddress(atlasBuf), size_t(env->GetDirectBufferCapacity(atlasBuf)),
            uint(atlasWidth), uint(atlasHeight));
    });
}

extern "C" JNIEXPORT void JNICALL Java_dev_nacre_MetalWorld_distantSync(
        JNIEnv *env, jclass, jlong handle, jobject uploadsBuf, jint uploadBytes, jint uploadCount,
        jobject removalsBuf, jint removeCount) {
    metal::call(env, [&] {
        auto *game = reinterpret_cast<Game *>(handle);
        if (!game || uploadCount < 0 || (uploadCount && !uploadsBuf))
            throw std::runtime_error("Invalid Nacre distant sync arguments");
        auto uploads = metal::values<uint8_t>(env, uploadsBuf, uploadBytes, "Invalid Nacre distant upload buffer");
        auto removals = metal::values<uint64_t>(env, removalsBuf, removeCount, "Invalid Nacre distant removal buffer");
        game->distantRenderer().syncMeshes(uploads, size_t(uploadBytes), uint(uploadCount), removals, uint(removeCount));
    });
}

extern "C" JNIEXPORT void JNICALL Java_dev_nacre_MetalWorld_distantClear(JNIEnv *, jclass, jlong handle) {
    @autoreleasepool {
        auto *game = reinterpret_cast<Game *>(handle);
        if (!game) return;
        if (game->distant) game->distant->clearMeshes();
        game->renderer.mountains = {};
        game->renderer.environment.surface.w = 0;
    }
}

extern "C" JNIEXPORT jlong JNICALL Java_dev_nacre_MetalWorld_distantHeapBytes(JNIEnv *, jclass, jlong handle) {
    auto *game = reinterpret_cast<Game *>(handle);
    return (game && game->distant) ? jlong(game->distant->heaps.usedBytes()) : 0;
}

extern "C" JNIEXPORT void JNICALL Java_dev_nacre_MetalWorld_distantSeedGenProgram(
        JNIEnv *env, jclass, jlong handle, jobject programBuf, jint bytes) {
    metal::call(env, [&] {
        auto *game = reinterpret_cast<Game *>(handle);
        if (!game) throw std::runtime_error("Invalid Nacre handle");
        if (!programBuf || bytes <= 0) {
            if (game->distant) game->distant->seedgen.clear();
            return;
        }
        auto *ptr = env->GetDirectBufferAddress(programBuf);
        if (!ptr || env->GetDirectBufferCapacity(programBuf) < bytes)
            throw std::runtime_error("Invalid Nacre SeedGen program buffer");
        game->distantRenderer().setSeedGenProgram(ptr, size_t(bytes));
    });
}

extern "C" JNIEXPORT jboolean JNICALL Java_dev_nacre_MetalWorld_distantSeedGenDispatch(
        JNIEnv *env, jclass, jlong handle, jobject jobsBuf, jint jobsBytes,
        jobject octavesBuf, jint octavesBytes, jint count) {
    return metal::call(env, [&] {
        auto *game = reinterpret_cast<Game *>(handle);
        if (!game || count <= 0 || !jobsBuf) return false;
        auto *jobsPtr = env->GetDirectBufferAddress(jobsBuf);
        auto *octPtr = octavesBuf ? env->GetDirectBufferAddress(octavesBuf) : nullptr;
        return game->distantRenderer().dispatchSeedGen(jobsPtr, size_t(jobsBytes), octPtr, size_t(octavesBytes), uint32_t(count));
    });
}

extern "C" JNIEXPORT jboolean JNICALL Java_dev_nacre_MetalWorld_distantSeedGenReady(JNIEnv *, jclass, jlong handle) {
    auto game = reinterpret_cast<Game *>(handle);
    return (game && game->distant && game->distant->seedgen.hasFreeSlot()) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jint JNICALL Java_dev_nacre_MetalWorld_distantSeedGenPoll(
        JNIEnv *env, jclass, jlong handle, jobject outResultsBuf, jint maxResults) {
    return metal::call(env, [&] {
        auto *game = reinterpret_cast<Game *>(handle);
        if (!game || !game->distant || !outResultsBuf || maxResults <= 0) return jint(0);
        auto *outPtr = reinterpret_cast<SeedGenResult *>(env->GetDirectBufferAddress(outResultsBuf));
        if (!outPtr || env->GetDirectBufferCapacity(outResultsBuf) < jlong(maxResults) * jlong(sizeof(SeedGenResult)))
            throw std::runtime_error("Invalid Nacre SeedGen poll buffer");
        return jint(game->distant->pollSeedGen(outPtr, uint32_t(maxResults)));
    });
}

extern "C" JNIEXPORT jlong JNICALL Java_dev_nacre_distant_SeedGenProgram_runStandalone(
        JNIEnv *env, jclass, jstring shaderPathStr,
        jobject programBuf, jint programBytes,
        jobject probeInBuf, jint probeCount,
        jobject probeOctBuf, jint probeOctBytes,
        jobject probeOutBuf,
        jobject tileJobsBuf, jint tileCount,
        jobject tileOctaveBuf, jint tileOctaveBytes,
        jobject tileResultsOutBuf,
        jobject meshesOutBuf, jint meshesCap) {
    return metal::call(env, [&] {
        const char *path = env->GetStringUTFChars(shaderPathStr, nullptr);
        if (!path) throw std::runtime_error("Missing shader path");
        int64_t elapsed = 0;
        try {
            seedgenRunStandalone(
                path,
                env->GetDirectBufferAddress(programBuf), size_t(programBytes),
                probeInBuf ? env->GetDirectBufferAddress(probeInBuf) : nullptr, uint32_t(std::max(0, probeCount)),
                probeOctBuf ? env->GetDirectBufferAddress(probeOctBuf) : nullptr, size_t(std::max(0, probeOctBytes)),
                probeOutBuf ? env->GetDirectBufferAddress(probeOutBuf) : nullptr,
                tileJobsBuf ? env->GetDirectBufferAddress(tileJobsBuf) : nullptr, uint32_t(std::max(0, tileCount)),
                tileOctaveBuf ? env->GetDirectBufferAddress(tileOctaveBuf) : nullptr, size_t(std::max(0, tileOctaveBytes)),
                tileResultsOutBuf ? env->GetDirectBufferAddress(tileResultsOutBuf) : nullptr,
                meshesOutBuf ? env->GetDirectBufferAddress(meshesOutBuf) : nullptr, size_t(std::max(0, meshesCap)),
                &elapsed);
        } catch (...) {
            env->ReleaseStringUTFChars(shaderPathStr, path);
            throw;
        }
        env->ReleaseStringUTFChars(shaderPathStr, path);
        return jlong(elapsed);
    });
}

extern "C" JNIEXPORT jboolean JNICALL Java_dev_nacre_MetalWorld_needsSunMap(
        JNIEnv *, jclass, jlong handle, jlong revision) {
    auto &game = *reinterpret_cast<Game *>(handle);
    auto &renderer = game.renderer;
    auto &light = renderer.environment;
    if (light.sun.y <= 0.015f || !light.haze.w || light.sunlight.w < 0.01f) return false;
    auto elapsed = game.frames - renderer.mountainFrame;
    if (!renderer.mountains.depth) return !renderer.mountainFrame || elapsed >= 12;
    return !light.surface.w || simd_distance(game.camera.eyeTime.xyz, renderer.mountains.eye.xyz) > 32.f ||
           simd_distance(light.sun.xyz, renderer.mountainSun) > 0.0015f ||
           (uint64_t(revision) != renderer.mountainRevision && elapsed >= 24);
}

extern "C" JNIEXPORT void JNICALL Java_dev_nacre_MetalWorld_drawSunMap(
        JNIEnv *env, jclass, jlong handle, jlong host, jobject sections, jint count, jlong revision) {
    metal::call(env, [&] {
        auto &game = *reinterpret_cast<Game *>(handle);
        auto &distant = game.distantRenderer();
        auto data = metal::values<uint64_t>(env, sections, count, "Invalid Nacre mountain shadow frame");
        Recording recording(host);
        distant.castMountains(recording.command, game.renderer, game.camera, game.frames, revision,
                              {data, size_t(count)});
    });
}

extern "C" JNIEXPORT jboolean JNICALL Java_dev_nacre_MetalWorld_reproject(
        JNIEnv *env, jclass, jlong handle, jlong host, jfloat offsetX, jfloat offsetY, jobject frame,
        jlong maskRevision, jlong openedRevision) {
    return metal::call(env, [&] {
        auto game = reinterpret_cast<Game *>(handle);
        if (!game || !game->distant) return false;
        auto uniforms = const_cast<DistantFrame *>(metal::values<DistantFrame>(env, frame, 1, "Invalid Nacre distant frame"));
        return game->distant->reuse(host, game->renderer, game->frames,
            game->quality, *uniforms, {offsetX, offsetY}, uint64_t(maskRevision), uint64_t(openedRevision));
    });
}

extern "C" JNIEXPORT void JNICALL Java_dev_nacre_MetalWorld_distant(
        JNIEnv *env, jclass, jlong handle, jlong host, jboolean halfResolution, jfloat offsetX, jfloat offsetY,
        jlong maskRevision, jint maskW, jint maskH, jobject maskBuf,
        jobject frame, jobject sections, jint count) {
    metal::call(env, [&] {
        auto game = reinterpret_cast<Game *>(handle);
        constexpr auto problem = "Invalid Nacre distant frame";
        auto uniforms = metal::values<DistantFrame>(env, frame, 1, problem);
        auto data = metal::values<DistantDrawItem>(env, sections, count, problem);
        if (!game || maskW <= 0 || maskH <= 0) throw std::runtime_error(problem);
        auto mask = metal::values<uint8_t>(env, maskBuf, jlong(maskW) * maskH, problem);
        auto &distant = game->distantRenderer();
        if (!count) {
            distant.valid = false;
            return;
        }
        Recording recording(host);
        distant.draw(recording, game->renderer, game->camera.eyeTime.w, game->frames, halfResolution, game->quality,
            uint64_t(maskRevision), uint(maskW), uint(maskH), mask,
            *uniforms, {data, size_t(count)}, {offsetX, offsetY});
    });
}

extern "C" JNIEXPORT void JNICALL Java_dev_nacre_MetalWorld_release(JNIEnv *, jclass, jlong handle) {
    @autoreleasepool {
        std::unique_ptr<Game> game(reinterpret_cast<Game *>(handle));
        if (game->distant) fprintf(stderr, "NACRE_DISTANT_CACHE refreshed=%llu reused=%llu staged=%llu completed=%llu resident=%zu uploaded=%llu heap=%zu\n",
            (unsigned long long)game->distant->refreshed, (unsigned long long)game->distant->reused,
            (unsigned long long)game->distant->started, (unsigned long long)game->distant->completed,
            game->distant->meshes.size(), (unsigned long long)game->distant->uploadedMeshes,
            game->distant->heaps.usedBytes());
        auto &lighting = game->renderer.radiance;
        if (lighting.peakSamples > 1)
            fprintf(stderr, "NACRE_PHOTO peak=%u resets=%u\n", lighting.peakSamples, lighting.resets);
        fprintf(stderr, "NACRE_RADIANCE traced=%u deferred=%u filtered=%u\n",
                lighting.sequence, lighting.deferred, lighting.filtered);
        fprintf(stderr, "NACRE_RESOLVE frames=%llu taa=%llu external=%llu\n", (unsigned long long)game->resolved,
                (unsigned long long)game->temporalFrames, (unsigned long long)(game->resolved - game->temporalFrames));
        fprintf(stderr, "NACRE_METAL_CLOSE frames=%llu builds=%llu peak=%lu shadows=%u\n",
                (unsigned long long)game->frames, (unsigned long long)game->builds, (unsigned long)game->peak,
                game->renderer.shadowUpdates);
        game.reset();
        library = nil;
        device = nil;
    }
}
