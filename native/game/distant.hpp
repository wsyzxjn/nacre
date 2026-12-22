#pragma once
#include <algorithm>
#include <unordered_map>

struct DistantFrame {
    simd_float4x4 clip, transform;
    simd_float4 eye, shade, fog, ranges;
    simd_int4 sections;
    simd_float4 settings;
};

struct DistantResolve {
    simd_float4x4 clip, transform;
    uint jittered;
};

struct DistantMesh {
    Buffer buffer;
    uint opaque = 0, water = 0;
};

struct DistantUploadHeader {
    uint64_t key;
    uint opaque, water, bytes, pad;
};

struct DistantCommand {
    uint64_t address;
    uint first, count;
};

static_assert(sizeof(DistantFrame) == 224 && sizeof(DistantCommand) == 16 && sizeof(DistantUploadHeader) == 24);
static_assert(sizeof(DistantResolve) == 144);

static void distantBlend(MTL4RenderPipelineColorAttachmentDescriptor *state, bool premultiplied) {
    state.blendingState = MTL4BlendStateEnabled;
    state.sourceRGBBlendFactor = premultiplied ? MTLBlendFactorOne : MTLBlendFactorSourceAlpha;
    state.destinationRGBBlendFactor = MTLBlendFactorOneMinusSourceAlpha;
    state.sourceAlphaBlendFactor = MTLBlendFactorOne;
    state.destinationAlphaBlendFactor = MTLBlendFactorOneMinusSourceAlpha;
}

static Pipeline distantPipeline(bool water, bool sky, uint flags) {
    auto desc = meshDescriptor(shader(@"dispatchDistant"), shader(@"emitDistant"));
    uint mask = cloudShadows | cloudReflections | terrainShadows | scatteringSky | otherWorld;
    desc.fragmentFunctionDescriptor = shader(@"shadeDistant", surfaceOptions(sky, flags & mask));
    desc.colorAttachments[0].pixelFormat = colorFormat;

    if (water) distantBlend(desc.colorAttachments[0], false);
    return renderPipeline(desc);
}

struct DistantRenderer {
    Pipeline terrain, water;
    std::array<Pipeline, 4> resolve = {};
    Texture color, distantDepth, nextColor, nextDepth;
    Pipeline mountain;
    HeapPool heaps{"distant", MTLStorageModeShared, 64ul << 20, 64ul << 20};
    std::unordered_map<uint64_t, DistantMesh> meshes;
    vector<id> retired;
    Buffer styleFaces, styleMeta, biomeColors;
    Texture atlas;
    Buffer stagedAtlas;
    Texture sectionMask;
    uint64_t maskVersion = 0;
    uint maps = 0;
    uint width = 0, height = 0;
    vector<DistantCommand> commands;
    DistantFrame cached = {}, staged = {};
    vector<uint64_t> pending, lastDrawnKeys;
    size_t split = 0;
    uint64_t started = 0, completed = 0, lastWork = 0;
    uint64_t lastDraw = 0, lastRefresh = 0, reused = 0, refreshed = 0;
    uint64_t uploadedMeshes = 0;

    bool project(const DistantFrame &current, const DistantFrame &origin, simd_float4 bounds, simd_float4x4 &map) const {
        if (current.settings.w != origin.settings.w || simd_any(current.sections != origin.sections) ||
            current.eye.w != origin.eye.w) return false;
        auto shift = current.eye.xyz - origin.eye.xyz;
        if (simd_length_squared(shift) > 0.25f) return false;
        auto prior = origin.clip;
        prior.columns[3] = simd_mul(prior, simd_make_float4(shift, 1.f));
        map = simd_mul(prior, simd_inverse(current.clip));
        if (map.columns[0].x < 0.95f * width / color.width || map.columns[1].y < 0.95f * height / color.height) return false;
        for (float side : {bounds.x, bounds.z}) for (float corner : {bounds.y, bounds.w}) {
            auto farPoint = simd_mul(map, simd_float4{side, corner, 0.f, 1.f});
            auto nearPoint = farPoint + map.columns[2] * 0.25f;
            if (simd_any(simd_abs(farPoint.xy) >= farPoint.w) || simd_any(simd_abs(nearPoint.xy) >= nearPoint.w)) return false;
        }
        return true;
    }

    void configure(bool sky, uint flags) {
        terrain = distantPipeline(false, sky, flags);
        water = distantPipeline(true, sky, flags);
    }

    DistantRenderer(bool sky, uint flags) {
        configure(sky, flags);
    }

    void drainRetired() {
        for (id obj : retired) hold(obj);
        retired.clear();
    }

    void updateStyles(const void *faces, size_t facesBytes, const void *meta, size_t metaBytes,
                      const void *biomes, size_t biomesBytes,
                      const void *atlasData, size_t atlasBytes, uint atlasW, uint atlasH) {
        if (atlasW < 16u || atlasH < 16u || (atlasW & 15u) != 0u || (atlasH & 15u) != 0u)
            throw std::runtime_error("Invalid Nacre distant atlas dimensions");
        size_t expectedAtlasBytes = 0;
        for (uint m = 0; m < 5u; ++m) expectedAtlasBytes += size_t(atlasW >> m) * size_t(atlasH >> m) * 4ull;
        if (atlasBytes < expectedAtlasBytes)
            throw std::runtime_error("Truncated Nacre distant atlas payload");
        if (styleFaces) retired.push_back(styleFaces);
        if (styleMeta) retired.push_back(styleMeta);
        if (biomeColors) retired.push_back(biomeColors);
        if (atlas) retired.push_back(atlas);
        if (stagedAtlas) retired.push_back(stagedAtlas);
        styleFaces = upload(faces, facesBytes);
        styleMeta = upload(meta, metaBytes);
        biomeColors = upload(biomes, biomesBytes);
        stagedAtlas = upload(atlasData, expectedAtlasBytes);
        auto desc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatRGBA8Unorm
            width:atlasW height:atlasH mipmapped:NO];
        desc.mipmapLevelCount = 5;
        desc.storageMode = MTLStorageModePrivate;
        desc.usage = MTLTextureUsageShaderRead;
        atlas = [device newTextureWithDescriptor:desc];
        if (!atlas) throw std::runtime_error("Cannot allocate Nacre distant atlas texture");
        lastRefresh = 0;
        split = 0;
    }

    void syncMeshes(const uint8_t *uploads, size_t uploadBytes, uint uploadCount,
                    const uint64_t *removals, uint removeCount) {
        bool affectsCached = false, affectsPending = false;
        auto retire = [&](uint64_t key, const DistantMesh &mesh) {
            retired.push_back(mesh.buffer);
            if (std::binary_search(lastDrawnKeys.begin(), lastDrawnKeys.end(), key)) affectsCached = true;
            if (split && std::find(pending.begin(), pending.end(), key) != pending.end()) affectsPending = true;
        };
        for (uint i = 0; i < removeCount; ++i) {
            auto it = meshes.find(removals[i]);
            if (it == meshes.end()) continue;
            retire(it->first, it->second);
            meshes.erase(it);
        }
        size_t offset = 0;
        for (uint i = 0; i < uploadCount; ++i) {
            if (offset + sizeof(DistantUploadHeader) > uploadBytes)
                throw std::runtime_error("Truncated Nacre distant upload header");
            DistantUploadHeader rec;
            memcpy(&rec, uploads + offset, sizeof(rec));
            offset += sizeof(rec);
            size_t expected = 64ull + (uint64_t(rec.opaque) + rec.water) * 8ull;
            if (rec.bytes < expected || offset + rec.bytes > uploadBytes)
                throw std::runtime_error("Invalid Nacre distant mesh payload");
            Buffer buf = heaps.buffer(rec.bytes);
            memcpy(buf.contents, uploads + offset, rec.bytes);
            offset += rec.bytes;
            auto [it, inserted] = meshes.try_emplace(rec.key);
            if (!inserted) retire(rec.key, it->second);
            it->second = {buf, rec.opaque, rec.water};
            ++uploadedMeshes;
        }
        if (affectsCached) lastRefresh = 0;
        if (affectsCached || affectsPending) split = 0;
    }

    void clearMeshes() {
        for (auto &[key, mesh] : meshes) retired.push_back(mesh.buffer);
        meshes.clear();
        pending.clear();
        lastDrawnKeys.clear();
        lastRefresh = 0;
        split = 0;
    }

    void updateSectionMask(uint64_t revision, uint width, uint height, const uint8_t *flags) {
        if (sectionMask && maskVersion == revision) return;
        sectionMask = imageData(MTLPixelFormatR8Uint, width, height, flags, 1);
        maskVersion = revision;
        lastRefresh = 0;
        split = 0;
    }

    void append(uint64_t address, uint first, uint count) {
        constexpr uint limit = 32 * 512;
        for (uint offset = 0; offset < count; offset += limit)
            commands.push_back({address, first + offset, std::min(count - offset, limit)});
    }

    void collectOpaque(std::span<const uint64_t> keys) {
        commands.clear();
        for (uint64_t key : keys) {
            auto it = meshes.find(key);
            if (it == meshes.end() || !it->second.opaque) continue;
            append(it->second.buffer.gpuAddress, 0, it->second.opaque);
        }
    }

    void castMountains(Command command, Renderer &renderer, const View &camera, uint64_t sequence, uint64_t revision,
                       std::span<const uint64_t> keys) {
        drainRetired();
        collectOpaque(keys);
        renderer.mountainFrame = sequence;
        renderer.mountainRevision = revision;
        if (commands.empty()) {
            renderer.mountains = {};
            renderer.environment.surface.w = 0;
            return;
        }
        heaps.makeResident();
        if (!mountain) mountain = renderPipeline(meshDescriptor(shader(@"dispatchDistant"), shader(@"emitMountain")));
        auto &map = renderer.mountains;
        if (!map.depth) map.depth = target(MTLPixelFormatDepth16Unorm, 2048, 2048);
        auto &light = renderer.environment;
        auto matrix = light.light;
        for (uint column = 0; column < 3; ++column) {
            matrix.columns[column].xy *= 64.f / 1024.f;
            matrix.columns[column].z *= 320.f / 4096.f;
        }
        matrix.columns[3] = {0.f, 0.f, 0.5f, 1.f};
        auto offset = simd_mul(matrix, simd_make_float4(camera.eyeTime.xyz, 0.f));
        matrix.columns[3].x = std::remainder(offset.x, 2.f / 2048.f);
        matrix.columns[3].y = std::remainder(offset.y, 2.f / 2048.f);
        map.eye = camera.eyeTime;
        map.light = matrix;
        renderer.mountainSun = light.sun.xyz;
        light.mountain = matrix;
        light.surface.w = 1;
        auto pass = renderPass();
        depthTarget(pass, map.depth, MTLLoadActionClear);
        auto encoder = renderEncoder(command, pass, true);
        encoder.label = @"Nacre mountain shadows";
        [encoder barrierAfterQueueStages:MTLStageBlit | MTLStageDispatch beforeStages:MTLStageObject | MTLStageMesh
            visibilityOptions:MTL4VisibilityOptionDevice];
        [encoder setDepthStencilState:renderer.test];
        pipeline(encoder, mountain);
        bindBuffer<MTLRenderStageObject>(upload(commands), 0);
        constants<MTLRenderStageObject>(simd_make_float4(camera.eyeTime.xyz + light.sun.xyz * 100000.f, 1.f), 1);
        constants<MTLRenderStageMesh>(matrix);
        constants<MTLRenderStageMesh>(camera.eyeTime, 1);
        drawMeshes(encoder, commands.size());
        [encoder endEncoding];
        ++maps;
        if (maps == 1 || maps % 100 == 0)
            fprintf(stderr, "NACRE_MOUNTAIN sections=%zu groups=%zu updates=%u\n", keys.size(), commands.size(), maps);
    }

    static Encoder begin(Command command, Texture color, Texture depth, bool load) {
        auto action = load ? MTLLoadActionLoad : MTLLoadActionClear;
        auto pass = colorPass({color}, action);
        pass.colorAttachments[0].clearColor = MTLClearColorMake(0, 0, 0, 0);
        depthTarget(pass, depth, action);
        return renderEncoder(command, pass, true);
    }

    static simd_float4 corners(Texture scene, simd_float2 jitter) {
        simd_float4 bounds = {-1.f, -1.f, 1.f, 1.f};
        if (simd_any(jitter != 0.f)) {
            simd_float2 halfPixel = {1.f / scene.width, 1.f / scene.height};
            bounds.xy += jitter - halfPixel;
            bounds.zw += jitter + halfPixel;
        }
        return bounds;
    }

    static constexpr float maxAge[] = {1.f / 20.f, 1.f / 24.f, 1.f / 30.f, 1.f / 30.f};

    bool reuse(jlong host, const Renderer &renderer, float time, uint64_t sequence, uint quality,
               DistantFrame frame, simd_float2 jitter, uint64_t maskRevision) {
        auto scene = renderer.color;
        if (!color || !lastRefresh || maskVersion != maskRevision || lastDraw + 1 != sequence ||
            width != (scene.width + 1) / 2 || height != (scene.height + 1) / 2) return false;
        constexpr uint interval[] = {10, 8, 5, 4};
        bool shadow = renderer.shadowDrawn;
        auto age = std::abs(time - cached.settings.z);
        if (split) {
            if (!shadow || lastWork != lastDraw || age >= 2.f * maxAge[quality]) return false;
        } else {
            // With a fixed eye the projection is a rotation, without parallax.
            bool sameEye = simd_all(frame.eye.xyz == cached.eye.xyz);
            // Keep the two terrain refreshes from routinely landing on the same frame.
            bool busy = shadow || renderer.backgroundDrawn;
            if (sequence - lastRefresh >= (sameEye ? 24u : interval[quality]) + uint(busy) ||
                age > (sameEye ? 0.1f : maxAge[quality]) + (busy ? 1.f / 60.f : 0.f)) return false;
        }
        frame.settings.w = renderer.environment.settings.x;
        for (auto &column : frame.clip.columns) column.y = -column.y;
        DistantResolve display{{}, frame.transform, uint(simd_any(jitter != 0.f))};
        if (!project(frame, cached, corners(scene, jitter), display.clip)) return false;
        Recording recording(host, true);
        drainRetired();
        composite(recording, renderer, display);
        ++reused;
        lastDraw = sequence;
        return true;
    }

    void draw(const Recording &recording, const Renderer &renderer, float time, uint64_t sequence, bool halfResolution, uint quality,
              uint64_t maskRevision, uint maskW, uint maskH, const uint8_t *maskFlags,
              DistantFrame frame, std::span<const uint64_t> keys, simd_float2 jitter) {
        drainRetired();
        Texture scene = renderer.color;
        if (keys.empty() || !styleFaces || !styleMeta || !biomeColors || !atlas || !renderer.lightmap) return;
        bool direct = !halfResolution;
        uint nextWidth = direct ? scene.width : (scene.width + 1) / 2;
        uint nextHeight = direct ? scene.height : (scene.height + 1) / 2;
        if (width != nextWidth || height != nextHeight || bool(color) != halfResolution) {
            width = nextWidth;
            height = nextHeight;
            color = direct ? nil : target(colorFormat, width + 48, height + 32);
            distantDepth = direct ? nil : target(MTLPixelFormatDepth32Float, color.width, color.height);
            nextColor = nextDepth = nil;
            lastRefresh = 0;
            fprintf(stderr, "NACRE_DISTANT_TARGET %ux%u direct=%d storage=%lux%lu\n", width, height, direct,
                (unsigned long)(direct ? width : color.width), (unsigned long)(direct ? height : color.height));
        }
        updateSectionMask(maskRevision, maskW, maskH, maskFlags);
        frame.settings.y = float(direct);
        frame.settings.z = time;
        frame.settings.w = renderer.environment.settings.x;
        for (auto &column : frame.clip.columns) column.y = -column.y;
        DistantResolve display{{}, frame.transform, uint(simd_any(jitter != 0.f))};
        bool shadowDrawn = renderer.shadowDrawn;
        bool start = false, finish = false, anchored = false;
        if (halfResolution && lastRefresh && lastDraw + 1 == sequence) {
            auto bounds = corners(scene, jitter);
            bool completing = split && !(shadowDrawn && lastWork == lastDraw);
            finish = completing && !pending.empty() &&
                     project(frame, staged, bounds, display.clip);
            if (!finish && project(frame, cached, bounds, display.clip)) {
                auto age = std::abs(time - cached.settings.z);
                start = !completing && !shadowDrawn && quality < 3 && age < 2.f * maxAge[quality];
                anchored = simd_all(frame.eye.xyz == cached.eye.xyz);
            }
        }
        if (!finish) split = 0;
        std::span<const uint64_t> activeKeys = finish ? std::span<const uint64_t>(pending) : keys;
        collectOpaque(activeKeys);
        auto solidCount = commands.size();
        for (size_t index = activeKeys.size(); index > 0; --index) {
            auto it = meshes.find(activeKeys[index - 1]);
            if (it != meshes.end() && it->second.water)
                append(it->second.buffer.gpuAddress, it->second.opaque, it->second.water);
        }
        if (commands.empty()) return;
        heaps.makeResident();
        bool uploadedAtlas = stagedAtlas != nil;
        if (uploadedAtlas) {
            auto blit = [recording.command computeCommandEncoder];
            blit.label = @"Nacre distant atlas upload";
            resident(stagedAtlas);
            resident(atlas);
            size_t mipOffset = 0;
            for (uint m = 0; m < 5u; ++m) {
                uint mw = atlas.width >> m, mh = atlas.height >> m;
                size_t rowBytes = size_t(mw) * 4ull;
                [blit copyFromBuffer:stagedAtlas sourceOffset:mipOffset
                   sourceBytesPerRow:rowBytes sourceBytesPerImage:rowBytes * mh
                          sourceSize:MTLSizeMake(mw, mh, 1)
                           toTexture:atlas destinationSlice:0 destinationLevel:m
                   destinationOrigin:MTLOriginMake(0, 0, 0) options:MTLBlitOptionNone];
                mipOffset += rowBytes * mh;
            }
            [blit endEncoding];
            hold(stagedAtlas);
            stagedAtlas = nil;
        }
        auto batches = upload(commands);
        auto test = renderer.test;
        size_t first = finish ? split : 0, end = commands.size();
        if (halfResolution) {
            start = start && commands.size() > 1;
            if (finish) {
                frame = staged;
                std::swap(color, nextColor);
                std::swap(distantDepth, nextDepth);
                ++completed;
                split = 0;
            } else if (anchored) {
                frame.clip = cached.clip;
            } else {
                simd_float2 scale = {float(width) / color.width, float(height) / color.height};
                for (auto &column : frame.clip.columns) column.xy = (column.xy - jitter * column.w) * scale;
                if (!start) {
                    display.clip = matrix_identity_float4x4;
                    display.clip.columns[0].x = scale.x;
                    display.clip.columns[1].y = scale.y;
                    display.clip.columns[3].xy = -jitter * scale;
                }
            }
            if (start) {
                if (!nextColor) {
                    nextColor = target(colorFormat, color.width, color.height);
                    nextDepth = target(MTLPixelFormatDepth32Float, color.width, color.height);
                }
                uint64_t faces = 0, count = 0;
                for (const auto &batch : commands) faces += batch.count;
                while (split + 1 < commands.size() && 2 * count < faces) count += commands[split++].count;
                staged = frame;
                pending.assign(keys.begin(), keys.end());
                end = split;
                ++started;
                ++reused;
            } else {
                cached = frame;
                lastRefresh = finish ? lastWork : sequence;
                lastDrawnKeys.assign(activeKeys.begin(), activeKeys.end());
                std::sort(lastDrawnKeys.begin(), lastDrawnKeys.end());
                ++refreshed;
            }
            lastDraw = lastWork = sequence;
        }
        auto encoder = direct ? recording.main(scene, renderer.depth, true, true) :
            begin(recording.command, start ? nextColor : color, start ? nextDepth : distantDepth, finish);
        encoder.label = @"Nacre distant";
        [encoder barrierAfterQueueStages:MTLStageBlit | MTLStageDispatch
                            beforeStages:uploadedAtlas ? (MTLStageObject | MTLStageMesh | MTLStageFragment)
                                                       : (MTLStageObject | MTLStageMesh)
            visibilityOptions:MTL4VisibilityOptionDevice];
        [encoder setDepthStencilState:test];
        hold(test);
        constants<MTLRenderStageObject>(frame.eye, 1);
        constants<MTLRenderStageMesh>(frame);
        bindBuffer<MTLRenderStageMesh>(styleFaces, 1);
        bindBuffer<MTLRenderStageMesh>(styleMeta, 2);
        bindBuffer<MTLRenderStageMesh>(biomeColors, 3);
        bindTexture<MTLRenderStageMesh>(encoder, renderer.lightmap, 0);
        bindTexture<MTLRenderStageMesh>(encoder, sectionMask, 1);
        constants<MTLRenderStageFragment>(frame);
        bindBuffer<MTLRenderStageFragment>(styleFaces, 1);
        bindBuffer<MTLRenderStageFragment>(styleMeta, 2);
        constants<MTLRenderStageFragment>(renderer.environment, 5);
        bindTexture(encoder, atlas, 0);
        bindTexture(encoder, sectionMask, 1);
        bindTexture(encoder, renderer.scene.waves, 2);
        renderer.atlas.bind(encoder, renderer.scene.clouds);
        if (renderer.features & terrainShadows) bindTexture(encoder, renderer.mountains.depth ?: renderer.shadows.depth, 16);
        if (renderer.panorama) bindTexture(encoder, renderer.panorama, 6);
        for (bool transparent : {false, true}) {
            auto offset = transparent ? std::max(solidCount, first) : first;
            auto limit = transparent ? end : std::min(solidCount, end);
            if (offset >= limit) continue;
            pipeline(encoder, transparent ? water : terrain);
            bindBuffer<MTLRenderStageObject>(batches, 0, offset * sizeof(DistantCommand));
            drawMeshes(encoder, limit - offset);
        }
        if (direct) {
            recording.park();
            return;
        }
        [encoder endEncoding];
        composite(recording, renderer, display);
    }

    void composite(const Recording &recording, const Renderer &renderer, const DistantResolve &frame) {
        const auto &guides = renderer.guides;
        bool material = recording.resumeMain && guides.geometry;
        bool local = recording.resumeMain && renderer.environment.localRange > 0.f;
        auto &state = resolve[uint(material) | (uint(local) << 1)];
        if (!state) {
            auto desc = screenDescriptor(shader(@"compositeDistant"));
            distantBlend(desc.colorAttachments[0], true);
            guideFormats(desc.colorAttachments, (material ? guideMask : 0u) | (local ? dynamicLights : 0u), false);
            state = renderPipeline(desc);
        }
        auto encoder = recording.main(renderer.color, renderer.depth, true, true, material ? guides.geometry : nil,
                                      material ? guides.albedo : nil, local ? guides.receiver : nil);
        if (!recording.resumeMain) encoder.label = @"Nacre distant resolve";
        hold(renderer.test);
        [encoder setDepthStencilState:renderer.test];
        pipeline(encoder, state);
        constants<MTLRenderStageFragment>(frame);
        bindTexture(encoder, color, 0);
        bindTexture(encoder, distantDepth, 1);
        drawScreen(encoder);
        recording.park();
    }
};
