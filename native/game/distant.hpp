#pragma once
#include <algorithm>
#include <unordered_map>
#include <unordered_set>
#include "distant_gen.hpp"

struct DistantFrame {
    simd_float4x4 clip, transform;
    simd_float4 eye, shade, fog, ranges;
    simd_int4 sections;
    simd_float4 settings;
    simd_float4 curve;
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
    uint fadeMeta, pad;
};

struct DistantDrawItem {
    uint64_t key;
    uint fadeMeta, pad;
};

static_assert(sizeof(DistantFrame) == 240 && sizeof(DistantCommand) == 24 && sizeof(DistantUploadHeader) == 24);
static_assert(sizeof(DistantDrawItem) == 16);
static_assert(sizeof(DistantResolve) == 144);

static void distantBlend(MTL4RenderPipelineColorAttachmentDescriptor *state, bool premultiplied) {
    state.blendingState = MTL4BlendStateEnabled;
    state.sourceRGBBlendFactor = premultiplied ? MTLBlendFactorOne : MTLBlendFactorSourceAlpha;
    state.destinationRGBBlendFactor = MTLBlendFactorOneMinusSourceAlpha;
    state.sourceAlphaBlendFactor = MTLBlendFactorOne;
    state.destinationAlphaBlendFactor = MTLBlendFactorOneMinusSourceAlpha;
}

static MTL4PipelineDescriptor *distantDescriptor(bool water, bool sky, uint flags) {
    auto desc = meshDescriptor(shader(@"dispatchDistant"), shader(@"emitDistant", surfaceOptions(false, flags & (coloredBlocks | otherWorld))));
    uint mask = cloudShadows | cloudReflections | terrainShadows | scatteringSky | otherWorld;
    desc.fragmentFunctionDescriptor = shader(@"shadeDistant", surfaceOptions(sky, flags & mask));
    desc.colorAttachments[0].pixelFormat = colorFormat;

    if (water) distantBlend(desc.colorAttachments[0], false);
    return desc;
}

struct DistantRenderer {
    // How much more than the screen an image shows, in its own pixels. DistantWorld.java selects sections for the same.
    static constexpr uint marginX = 256, marginY = 128;
    // How many blocks the eye may move away from that of an image. The depth of every pixel accounts for the parallax, but
    // not for what appears behind an edge.
    static constexpr float reach = 1.5f;
    Pipeline terrain, water;
    std::array<Pipeline, 4> resolve = {};
    Texture color, distantDepth, nextColor, nextDepth;
    Pipeline mountain;
    HeapPool heaps{"distant", MTLStorageModeShared, 64ul << 20, 64ul << 20};
    std::unordered_map<uint64_t, DistantMesh> meshes;
    std::unordered_set<uint64_t> realKeys;
    SeedGenGpu seedgen;
    vector<id> retired;
    Buffer styleFaces, styleMeta, biomeColors;
    Texture atlas;
    Buffer stagedAtlas;
    // The sections that near terrain covers, in the last image and as of now. A half-finished image keeps its own.
    Texture sectionMask, nextMask;
    uint64_t maskVersion = 0, nextVersion = 0;
    uint maps = 0;
    uint width = 0, height = 0;
    vector<DistantCommand> commands;
    // The camera of the image, of a new one that is still half done, and of the last frame.
    DistantFrame cached = {}, staged = {}, shown = {};
    double drawn = 0, stagedTime = 0;
    vector<DistantDrawItem> pending;
    vector<uint64_t> lastDrawnKeys;
    size_t split = 0;
    uint64_t started = 0, completed = 0, lastWork = 0;
    uint64_t lastDraw = 0, reused = 0, refreshed = 0;
    uint64_t uploadedMeshes = 0;
    bool valid = false, stale = false, anchored = false, fading = false;

    bool project(const DistantFrame &current, const DistantFrame &origin, simd_float4 bounds, simd_float4x4 &map) const {
        if (current.settings.w != origin.settings.w || current.eye.w != origin.eye.w || current.curve.x != origin.curve.x) return false;
        auto shift = current.eye.xyz - origin.eye.xyz;
        if (simd_length_squared(shift) > reach * reach) return false;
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

    simd_float2 share() const { return {float(width) / color.width, float(height) / color.height}; }

    // The camera of an image that shows this view with a margin around it, and nothing of its jitter.
    DistantFrame widened(DistantFrame frame, simd_float2 jitter) const {
        for (auto &column : frame.clip.columns) column.xy = (column.xy - jitter * column.w) * share();
        return frame;
    }

    void configure(Compilation &pipelines, bool sky, uint flags) {
        pipelines.add(terrain, distantDescriptor(false, sky, flags));
        pipelines.add(water, distantDescriptor(true, sky, flags));
    }

    DistantRenderer(bool sky, uint flags) {
        Compilation pipelines;
        configure(pipelines, sky, flags);
        pipelines.finish();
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
        valid = false;
        split = 0;
    }

    void syncMeshes(const uint8_t *uploads, size_t uploadBytes, uint uploadCount,
                    const uint64_t *removals, uint removeCount) {
        bool affectsCached = false, affectsPending = false;
        auto inPending = [&](uint64_t key) {
            for (const auto &item : pending) if (item.key == key) return true;
            return false;
        };
        auto retire = [&](uint64_t key, const DistantMesh &mesh) {
            retired.push_back(mesh.buffer);
            if (std::binary_search(lastDrawnKeys.begin(), lastDrawnKeys.end(), key)) affectsCached = true;
            if (split && inPending(key)) affectsPending = true;
        };
        for (uint i = 0; i < removeCount; ++i) {
            auto it = meshes.find(removals[i]);
            if (it == meshes.end()) continue;
            retire(it->first, it->second);
            meshes.erase(it);
            realKeys.erase(removals[i]);
        }
        size_t offset = 0;
        for (uint i = 0; i < uploadCount; ++i) {
            if (offset + sizeof(DistantUploadHeader) > uploadBytes)
                throw std::runtime_error("Truncated Nacre distant upload header");
            DistantUploadHeader rec;
            memcpy(&rec, uploads + offset, sizeof(rec));
            offset += sizeof(rec);
            size_t expected = uint64_t(SeedGenGpu::distantPrefixBytes) + (uint64_t(rec.opaque) + rec.water) * 8ull;
            if (rec.bytes < expected || offset + rec.bytes > uploadBytes)
                throw std::runtime_error("Invalid Nacre distant mesh payload");
            Buffer buf = heaps.buffer(rec.bytes);
            memcpy(buf.contents, uploads + offset, rec.bytes);
            offset += rec.bytes;
            auto [it, inserted] = meshes.try_emplace(rec.key);
            if (!inserted) retire(rec.key, it->second);
            it->second = {buf, rec.opaque, rec.water};
            realKeys.insert(rec.key);
            ++uploadedMeshes;
        }
        stale |= affectsCached;
        if (affectsCached || affectsPending) split = 0;
    }

    void clearMeshes() {
        seedgen.clear();
        for (auto &[key, mesh] : meshes) retired.push_back(mesh.buffer);
        meshes.clear();
        realKeys.clear();
        pending.clear();
        lastDrawnKeys.clear();
        valid = false;
        split = 0;
    }

    void setSeedGenProgram(const void *bytes, size_t len) {
        seedgen.setProgram(bytes, len);
    }

    bool dispatchSeedGen(const void *jobs, size_t jobsBytes, const void *octaves, size_t octBytes, uint32_t count) {
        return seedgen.dispatch(jobs, jobsBytes, octaves, octBytes, count);
    }

    uint32_t pollSeedGen(SeedGenResult *outResults, uint32_t maxOut) {
        uint32_t written = 0;
        bool affectsCached = false, affectsPending = false;
        auto inPending = [&](uint64_t key) {
            for (const auto &item : pending) if (item.key == key) return true;
            return false;
        };
        seedgen.poll([&](const SeedGenResult &res, const uint8_t *meshBytes) {
            if (realKeys.find(res.key) == realKeys.end()) {
                if (res.totalBytes >= SeedGenGpu::distantPrefixBytes && (res.opaqueCount > 0 || res.waterCount > 0)) {
                    Buffer buf = heaps.buffer(res.totalBytes);
                    memcpy(buf.contents, meshBytes, res.totalBytes);
                    auto [it, inserted] = meshes.try_emplace(res.key);
                    if (!inserted) {
                        retired.push_back(it->second.buffer);
                        if (std::binary_search(lastDrawnKeys.begin(), lastDrawnKeys.end(), res.key)) affectsCached = true;
                        if (split && inPending(res.key)) affectsPending = true;
                    }
                    it->second = {buf, res.opaqueCount, res.waterCount};
                    ++uploadedMeshes;
                } else {
                    auto it = meshes.find(res.key);
                    if (it != meshes.end()) {
                        retired.push_back(it->second.buffer);
                        meshes.erase(it);
                        affectsCached = true;
                    }
                }
            }
            if (outResults && written < maxOut) {
                outResults[written++] = res;
            }
        });
        stale |= affectsCached;
        if (affectsCached || affectsPending) split = 0;
        return written;
    }

    void append(uint64_t address, uint first, uint count, uint fadeMeta = 0u) {
        constexpr uint limit = 32 * 512;
        for (uint offset = 0; offset < count; offset += limit)
            commands.push_back({address, first + offset, std::min(count - offset, limit), fadeMeta, 0u});
    }

    void collectOpaque(std::span<const uint64_t> keys) {
        commands.clear();
        for (uint64_t key : keys) {
            auto it = meshes.find(key);
            if (it == meshes.end() || !it->second.opaque) continue;
            append(it->second.buffer.gpuAddress, 0, it->second.opaque, 0u);
        }
    }

    void collectOpaqueItems(std::span<const DistantDrawItem> items) {
        commands.clear();
        for (const auto &item : items) {
            auto it = meshes.find(item.key);
            if (it == meshes.end() || !it->second.opaque) continue;
            append(it->second.buffer.gpuAddress, 0, it->second.opaque, item.fadeMeta);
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
        constants<MTLRenderStageObject>(simd_make_float4(camera.eyeTime.xyz + light.sun.xyz * 100000.f, 0.f), 1);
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

    // In seconds, for an eye that moves and for one that only turns.
    static constexpr float maxAge[] = {1.f / 20.f, 1.f / 24.f, 1.f / 30.f, 1.f / 30.f}, turningAge = 0.1f;

    // Shows the last image, moved along with the view. Returns false for a new one: at once if this one did not fit,
    // otherwise for the next frame, and then leaves the camera of that image in place of the current one. It is drawn
    // after the main pass, which would have to be interrupted for it.
    bool reuse(jlong host, const Renderer &renderer, uint64_t sequence, uint quality,
               DistantFrame &camera, simd_float2 jitter, uint64_t maskRevision, uint64_t openedRevision) {
        auto scene = renderer.color;
        // Near terrain that went away leaves a hole in the image.
        if (maskVersion < openedRevision) {
            valid = false;
            split = 0;
        }
        if (!color || !valid || lastDraw + 1 != sequence ||
            width != (scene.width + 1) / 2 || height != (scene.height + 1) / 2) return false;
        auto frame = camera;
        frame.settings.w = renderer.environment.settings.x;
        for (auto &column : frame.clip.columns) column.y = -column.y;
        auto bounds = corners(scene, jitter);
        DistantResolve display{{}, frame.transform, uint(simd_any(jitter != 0.f))};
        if (!project(frame, cached, bounds, display.clip)) return false;
        Recording recording(host, true);
        drainRetired();
        composite(recording, renderer, display);
        ++reused;

        // Where the camera will be some frames from now, if it goes on like this.
        auto after = [&](float frames) {
            auto next = frame;
            for (uint column = 0; column < 4; ++column) next.clip.columns[column] += frames * (frame.clip.columns[column] - shown.clip.columns[column]);
            next.eye.xyz += frames * (frame.eye.xyz - shown.eye.xyz);
            return next;
        };
        bool leaving = !project(after(2.f), cached, bounds, display.clip);
        double age = renderer.cadence.now - drawn;
        bool shadow = renderer.shadowDrawn, turning = simd_all(frame.eye.xyz == cached.eye.xyz), due;
        // Near terrain that came into view covers the image for the time being, and so do sections about to be replaced.
        // Two levels of detail that fade into each other have to go on.
        bool changed = stale || fading || maskVersion != maskRevision;
        float life = turning && !changed ? turningAge : maxAge[quality];
        if (split) {
            due = !shadow || lastWork != lastDraw || age >= 2.f * maxAge[quality];
        } else {
            // Keep the two terrain refreshes from routinely landing on the same frame.
            bool busy = shadow || renderer.backgroundDrawn;
            bool moved = simd_distance_squared(frame.eye.xyz, cached.eye.xyz) > 0.25f;
            due = leaving || (moved && age >= Cadence::period) || age > life + (busy ? 1.f / 60.f : 0.f);
        }
        if (due) {
            // The same camera again keeps still edges from flickering.
            anchored = turning && !leaving;
            auto next = cached;
            if (anchored) {
                for (auto &column : next.clip.columns) column.xy /= share();
            } else {
                // Halfway through its time the eye passes the place that it is for.
                next = frame;
                next.eye.xyz += 0.5f * Cadence::period / renderer.cadence.average * (frame.eye.xyz - shown.eye.xyz);
                if (!project(frame, widened(next, jitter), bounds, display.clip)) next.eye = frame.eye;
                next.clip = leading(frame.clip, shown.clip, 0.5f * life / renderer.cadence.average, [&](const simd_float4x4 &clip) {
                    next.clip = clip;
                    return project(frame, widened(next, jitter), bounds, display.clip);
                });
            }
            camera.clip = next.clip;
            camera.eye = next.eye;
            for (auto &column : camera.clip.columns) column.y = -column.y;
        }
        shown = frame;
        lastDraw = sequence;
        return !due;
    }

    // One image to draw, with the camera and the sections that were in view when it was asked for.
    struct Order {
        DistantFrame frame;
        simd_float2 jitter;
        uint64_t sequence;
        uint quality;
        vector<DistantDrawItem> items;
    };
    std::optional<Order> waiting;

    void draw(const Recording &recording, const Renderer &renderer, float time, uint64_t sequence, bool halfResolution, uint quality,
              uint64_t maskRevision, uint maskW, uint maskH, const uint8_t *maskFlags,
              DistantFrame frame, std::span<const DistantDrawItem> items, simd_float2 jitter) {
        drainRetired();
        Texture scene = renderer.color;
        if (items.empty() || !styleFaces || !styleMeta || !biomeColors || !atlas || !renderer.lightmap) return;
        bool direct = !halfResolution;
        uint nextWidth = direct ? scene.width : (scene.width + 1) / 2;
        uint nextHeight = direct ? scene.height : (scene.height + 1) / 2;
        if (width != nextWidth || height != nextHeight || bool(color) != halfResolution) {
            width = nextWidth;
            height = nextHeight;
            color = direct ? nil : target(colorFormat, width + marginX, height + marginY);
            distantDepth = direct ? nil : target(MTLPixelFormatDepth32Float, color.width, color.height);
            nextColor = nextDepth = nil;
            valid = false;
            fprintf(stderr, "NACRE_DISTANT_TARGET %ux%u direct=%d storage=%lux%lu\n", width, height, direct,
                (unsigned long)(direct ? width : color.width), (unsigned long)(direct ? height : color.height));
        }
        if (!nextMask || nextVersion != maskRevision) nextMask = imageData(MTLPixelFormatR8Uint, maskW, maskH, maskFlags, 1);
        nextVersion = maskRevision;
        frame.settings.y = float(direct);
        frame.settings.z = time;
        frame.settings.w = renderer.environment.settings.x;
        for (auto &column : frame.clip.columns) column.y = -column.y;
        Order order = {frame, jitter, sequence, quality, {items.begin(), items.end()}};
        if (halfResolution && lastDraw == sequence) {
            waiting = std::move(order);
            return;
        }
        DistantResolve display{{}, frame.transform, uint(simd_any(jitter != 0.f))};
        if (render(recording, renderer, order, display.clip) && !direct) composite(recording, renderer, display);
        shown = frame;
    }

    // Draws what this frame asked for but did not have to wait for.
    void deliver(const Recording &recording, const Renderer &renderer) {
        auto order = std::exchange(waiting, std::nullopt);
        simd_float4x4 map;
        if (order && order->sequence == lastDraw) render(recording, renderer, *order, map);
    }

    // Leaves the map from the screen to the new image, unless that is for the next frame.
    bool render(const Recording &recording, const Renderer &renderer, const Order &order, simd_float4x4 &map) {
        auto frame = order.frame;
        auto sequence = order.sequence;
        uint quality = order.quality;
        bool direct = !color, shadowDrawn = renderer.shadowDrawn, later = lastDraw == sequence;
        auto lastFrame = later ? sequence : sequence - 1;
        bool start = false, finish = false, again = later && anchored;
        double age = renderer.cadence.now - drawn;
        if (!direct && valid && lastDraw == lastFrame) {
            auto bounds = corners(renderer.color, order.jitter);
            const auto &seen = later ? shown : order.frame;
            bool completing = split && !(shadowDrawn && lastWork + 1 == sequence);
            finish = completing && !pending.empty() && project(seen, staged, bounds, map);
            start = !finish && later && !completing && !shadowDrawn && quality < 3 && age < 2.f * maxAge[quality];
        }
        if (!finish) {
            split = 0;
            sectionMask = nextMask;
            maskVersion = nextVersion;
        }
        std::span<const DistantDrawItem> activeItems = finish ? pending : order.items;
        collectOpaqueItems(activeItems);
        auto solidCount = commands.size();
        for (size_t index = activeItems.size(); index > 0; --index) {
            const auto &item = activeItems[index - 1];
            auto it = meshes.find(item.key);
            if (it != meshes.end() && it->second.water)
                append(it->second.buffer.gpuAddress, it->second.opaque, it->second.water, item.fadeMeta);
        }
        if (commands.empty()) {
            valid = false;
            return false;
        }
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
        if (!direct) {
            start = start && commands.size() > 1;
            if (finish) {
                frame = staged;
                std::swap(color, nextColor);
                std::swap(distantDepth, nextDepth);
                ++completed;
                split = 0;
            } else if (again) {
                frame.clip = cached.clip;
            } else {
                frame = widened(frame, order.jitter);
                map = matrix_identity_float4x4;
                map.columns[0].x = share().x;
                map.columns[1].y = share().y;
                map.columns[3].xy = -order.jitter * share();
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
                stagedTime = renderer.cadence.now;
                pending = order.items;
                end = split;
                ++started;
            } else {
                cached = frame;
                drawn = finish ? stagedTime : renderer.cadence.now;
                valid = true;
                stale = false;
                lastDrawnKeys.clear();
                lastDrawnKeys.reserve(activeItems.size());
                for (const auto &item : activeItems) lastDrawnKeys.push_back(item.key);
                std::sort(lastDrawnKeys.begin(), lastDrawnKeys.end());
                fading = std::any_of(activeItems.begin(), activeItems.end(), [](const auto &item) { return (item.fadeMeta & 15u) != 0u; });
                ++refreshed;
            }
            lastDraw = lastWork = sequence;
        }
        auto encoder = direct ? recording.main(renderer.color, renderer.depth, true, true) :
            begin(recording.command, start ? nextColor : color, start ? nextDepth : distantDepth, finish);
        encoder.label = @"Nacre distant";
        // Everything else it reads comes from the CPU. A barrier before the mesh stage would make that wait for all fragments.
        if (uploadedAtlas) [encoder barrierAfterQueueStages:MTLStageBlit beforeStages:MTLStageFragment
                                          visibilityOptions:MTL4VisibilityOptionDevice];
        [encoder setDepthStencilState:test];
        hold(test);
        constants<MTLRenderStageObject>(simd_make_float4(frame.eye.xyz, frame.curve.x), 1);
        constants<MTLRenderStageMesh>(frame);
        bindBuffer<MTLRenderStageMesh>(styleFaces, 1);
        bindBuffer<MTLRenderStageMesh>(styleMeta, 2);
        bindBuffer<MTLRenderStageMesh>(biomeColors, 3);
        constants<MTLRenderStageMesh>(renderer.environment, 5);
        bindTexture<MTLRenderStageMesh>(encoder, renderer.lightmap, 0);
        bindTexture<MTLRenderStageMesh>(encoder, sectionMask, 1);
        constants<MTLRenderStageFragment>(frame);
        bindBuffer<MTLRenderStageFragment>(styleFaces, 1);
        bindBuffer<MTLRenderStageFragment>(styleMeta, 2);
        bindBuffer<MTLRenderStageFragment>(biomeColors, 3);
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
        if (direct) recording.park();
        else [encoder endEncoding];
        return true;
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
