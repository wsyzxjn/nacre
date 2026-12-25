#pragma once

// The head of what LightVolume uploads.
struct LightUpdate {
    static constexpr int filled = 1 << 16, replaced = 1 << 17, lamps = 1 << 18;
    int sections, flags, waterTop;
    int glassLow[3], glassHigh[3]; // around the stained glass not far from the eye, from the first cell of the volume on
    int unused[23];
    // Where the volume keeps the sections that came into reach or, if replaced, hold other blocks than before, and whether there
    // are lamps among them. The cells of those that are filled follow.
    int slots[608];
};
static_assert(sizeof(LightUpdate) == 2560);

struct LightField {
    // The volume wraps around. Probes and moving lamps only use the core in its middle.
    static constexpr uint span = 10, layers = 6, side = span * 16, core = 48;
    static constexpr simd_int3 counts = {span, layers, span}, size = counts * 16, inset = (size - int(core)) / 2;
    static constexpr uint sectionBytes = 16 * 16 * 16 * sizeof(uint), sectionCount = span * layers * span;
    static constexpr uint volumeBytes = sizeof(LightUpdate) + sectionCount * sectionBytes;
    static constexpr uint heightBytes = side * side * sizeof(float);
    // By their slots, which stay the same when the volume moves on.
    using Sections = std::bitset<sectionCount>;
    static constexpr uint steps = 16; // the last one only brings the older image up to date
    static constexpr uint arrivalBudget = 120, changeLimit = 64; // sections for each frame, in all its steps and in every one
    Texture cells, roof, radiance, scratch;
    std::array<Texture, 2> sources = {}; // the lamps behind the light in each cell, and what they were one step before
    ComputePipeline spread;
    simd_float4 origin = {};
    simd_float3 glassLow = {}, glassHigh = {};
    uint properties = 0;
    float waterTop = 0;
    uint revisions = 0, edits = 0; // of what the core can see, and of the blocks close to the eye
    std::vector<std::pair<vector<int>, Buffer>> uploads;
    // Those with lamps, and those whose light is on its way. Sections that have just come into reach start dark and only add to the
    // light of the others. Where blocks have changed, all that they may have lit starts over.
    Sections lamps, fresh, arrivals, changes;
    uint step = 0; // how many the arrivals have done

    static simd_int3 spot(uint slot) { return {int(slot % span), int(slot / span % layers), int(slot / (span * layers))}; }

    // Where the volume has the section of a slot, counted in sections.
    simd_int3 place(uint slot) const { return ((spot(slot) - simd_int(origin.xyz) / 16) % counts + counts) % counts; }

    simd_float3 corner(uint slot) const { return origin.xyz + simd_float(place(slot) * 16); }

    // Adds all sections that light from one may get to. It never passes the next one.
    void reach(Sections &result, uint slot) const {
        for (int index = 0; index < 27; ++index) {
            simd_int3 way = simd_int3{index % 3, index / 3 % 3, index / 9} - 1, next = place(slot) + way;
            if (simd_any(next < 0) || simd_any(next >= counts)) continue;
            next = (spot(slot) + way + counts) % counts;
            result.set(next.x + span * (next.y + layers * next.z));
        }
    }

    Sections around(const Sections &sections) const {
        Sections result;
        for (uint slot = 0; slot < sectionCount; ++slot) if (sections[slot]) reach(result, slot);
        return result;
    }

    // Whether the core has a part in any of them.
    bool close(const Sections &sections) const {
        for (uint slot = 0; slot < sectionCount; ++slot) {
            auto low = place(slot) * 16 - inset;
            if (sections[slot] && simd_all(low > -16) && simd_all(low < int(core))) return true;
        }
        return false;
    }

    void update(const LightUpdate *data, const float *heights, simd_float4 base, bool edited) {
        if (!data && cells) {
            cells = radiance = scratch = nil;
            sources = {};
            spread = nil;
            uploads.clear();
        }
        bool seen = edited || !data || simd_any(base.xyz != origin.xyz);
        origin = base;
        roof = imageData(MTLPixelFormatR32Float, side, side, heights, sizeof(float));
        edits += edited;
        properties = data ? data->flags : 0;
        Sections read;
        vector<int> filled;
        for (int index = 0; data && index < data->sections; ++index) {
            int entry = data->slots[index], slot = entry & 0xffff;
            if (entry & LightUpdate::filled) filled.push_back(slot);
            read.set(slot);
            lamps.set(slot, entry & LightUpdate::lamps);
            changes.set(slot, entry & LightUpdate::replaced);
            if (entry & LightUpdate::replaced) continue;
            fresh.set(slot);
            step = 0;
        }
        revisions += seen || close(around(read));
        if (!data) return;
        if (!step) arrivals |= around(fresh);
        waterTop = float(data->waterTop);
        for (uint axis = 0; axis < 3; ++axis) {
            glassLow[axis] = float(data->glassLow[axis]);
            glassHigh[axis] = float(data->glassHigh[axis]);
        }
        if (!cells) cells = volumeImage(MTLPixelFormatRGBA8Unorm, size.x, size.y, size.z);
        if (!filled.empty()) {
            auto blocks = upload(data + 1, filled.size() * sectionBytes);
            uploads.emplace_back(std::move(filled), blocks);
        }
    }

    // Bounced light reads moving lamps only inside this volume. The others keep their slots, which the fog mask indexes.
    LocalLights reaching(const LocalLights &lights) const {
        auto result = lights;
        auto low = origin.xyz + simd_float(inset);
        for (uint index = 0; index < lights.count; ++index) {
            auto &source = result.sources[index];
            auto gap = simd_max(simd_max(low - source.position.xyz, source.position.xyz - low - float(core)), 0.f);
            if (simd_length_squared(gap) >= source.position.w * source.position.w) source = {};
        }
        return result;
    }

    bool sourced() const { return sources[0] && fresh.none() && (properties & Field::emission); }

    void prepare(Command command, bool light, bool shadows) {
        bool lit = light && cells && (properties & Field::emission);
        if (lit && (!spread || shadows != bool(sources[0]))) {
            spread = computePipeline(@"spreadLight", surfaceOptions(false, shadows ? blockShadows : 0u));
            for (auto texture : {&radiance, &scratch}) *texture = volumeImage(MTLPixelFormatRGBA8Unorm, size.x, size.y, size.z);
            for (auto &texture : sources) texture = shadows ? volumeImage(MTLPixelFormatRG32Uint, size.x, size.y, size.z) : nil;
            fresh.set();
            arrivals.set();
            changes.reset();
            step = 0;
        }
        lit = lit && (arrivals.any() || changes.any());
        if (uploads.empty() && !lit) return;
        auto encoder = computePass(command, @"Nacre block light", MTLStageBlit | MTLStageDispatch);
        uint work = 0; // in sections
        for (const auto &[slots, data] : uploads) {
            work += slots.size();
            hold(data);
            resident(data);
            resident(cells);
            for (size_t index = 0; index < slots.size(); ++index) {
                auto place = spot(slots[index]) * 16;
                [encoder copyFromBuffer:data sourceOffset:index * sectionBytes sourceBytesPerRow:16 * sizeof(uint)
                    sourceBytesPerImage:256 * sizeof(uint) sourceSize:MTLSizeMake(16, 16, 16) toTexture:cells
                    destinationSlice:0 destinationLevel:0 destinationOrigin:MTLOriginMake(place.x, place.y, place.z)
                    options:MTLBlitOptionNone];
            }
        }
        if (lit) {
            if (!uploads.empty()) betweenDispatches(encoder, MTLStageBlit);
            pipeline(encoder, spread);
            bindCompute(cells, 0);
            bool first = true;
            // One step, either of all light or back to that of the lamps themselves.
            auto advance = [&](const Sections &sections, bool dark) {
                std::array<uint, sectionCount> list;
                uint count = 0;
                for (uint slot = 0; slot < sectionCount; ++slot) {
                    if (!sections[slot]) continue;
                    auto kept = spot(slot), at = place(slot);
                    list[count++] = kept.x | kept.y << 4 | kept.z << 8 | at.x << 12 | at.y << 16 | at.z << 20 | uint(dark) << 24;
                }
                if (!count) return;
                if (!first) betweenDispatches(encoder);
                first = false;
                bindCompute(radiance, 1);
                bindCompute(scratch, 2);
                std::swap(radiance, scratch);
                if (shadows) {
                    bindCompute(sources[0], 3);
                    bindCompute(sources[1], 4);
                    std::swap(sources[0], sources[1]);
                }
                constants<computeStage>(list);
                [encoder dispatchThreads:MTLSizeMake(16, 16, 16 * count) threadsPerThreadgroup:MTLSizeMake(8, 4, 4)];
                work += count;
            };
            auto clear = [&](const Sections &sections) { for (uint image = 0; image < 2; ++image) advance(sections, true); };
            // After that, only the surroundings of lamps change.
            auto reached = around(lamps);
            if (arrivals.any()) {
                // They are further away than all that anyone sees of them, and may take a few frames.
                if (fresh.any()) clear(fresh | (arrivals & ~reached));
                fresh.reset();
                for (; step < steps && work < arrivalBudget; ++step) advance(arrivals & reached, false);
                if (step == steps) {
                    revisions += close(arrivals);
                    arrivals.reset();
                    step = 0;
                }
            }
            if (changes.any()) {
                // The closest ones first, and only as many as a frame can take.
                Sections next, region;
                for (int apart = 0; apart < int(span) / 2; ++apart) {
                    for (uint slot = 0; slot < sectionCount; ++slot) {
                        if (!changes[slot] || simd_reduce_max(simd_abs(2 * place(slot) + 1 - counts)) / 2 != apart) continue;
                        auto more = region;
                        reach(more, slot);
                        if (region.any() && more.count() > changeLimit) continue;
                        region = more;
                        next.set(slot);
                    }
                }
                clear(region);
                for (uint index = 0; index < steps; ++index) advance(region & reached, false);
                changes &= ~next;
                revisions += close(region);
            }
        }
        uploads.clear();
        [encoder barrierAfterStages:MTLStageBlit | MTLStageDispatch beforeQueueStages:MTLStageFragment | MTLStageDispatch
                  visibilityOptions:MTL4VisibilityOptionDevice];
        [encoder endEncoding];
    }

    void bind(Encoder encoder) const {
        bindTexture(encoder, properties & Field::emission ? radiance : cells, 11);
        bindTexture(encoder, cells, 12);
        bindTexture(encoder, roof, 13);
    }
};
