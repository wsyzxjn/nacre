#pragma once

struct PackedVertex { uint high, low, tint, uv, light; };
struct UploadHeader { Origin origin; uint bytes[3]; };
static_assert(sizeof(UploadHeader) == 24 && sizeof(PackedVertex) == 20);
using Quads = std::span<const PackedVertex>;
struct FaceRange {
    uint vertices, facing;
    bool operator==(const FaceRange &) const = default;
};
static_assert(sizeof(FaceRange) == 8);

struct RasterBatch {
    static constexpr uint maxQuads = 16384;
    MTLPackedFloat3 origin;
    uint facing;
    int16_t low[3], high[3];
    float movement;
    simd_uint2 span;
    uint64_t vertices;

    void fit(Quads points) {
        simd_uint3 minimum = {1023, 1023, 1023}, maximum = {};
        bool moving = false;
        for (const auto &vertex : points) {
            auto position = (simd_uint3(vertex.high) >> simd_uint3{0, 10, 20}) & 1023u;
            minimum = simd_min(minimum, position);
            maximum = simd_max(maximum, position);
            uint material = (vertex.light >> 19) & 31;
            moving |= material == 2 || material == 4 || material == 6;
        }
        movement = moving ? float(Landscape::windRange) : 0.f;
        int padding = moving ? 4 : 0;
        for (uint axis = 0; axis < 3; ++axis) {
            low[axis] = int(minimum[axis]) - padding;
            high[axis] = int(maximum[axis]) + 1 + padding;
        }
    }
};
static_assert(sizeof(RasterBatch) == 48 && offsetof(RasterBatch, span) == 32);

static constexpr size_t batchCount(size_t vertices) {
    constexpr size_t limit = 4 * RasterBatch::maxQuads;
    return (vertices + limit - 1) / limit;
}

static RasterBatch *emitBatches(RasterBatch *output, const Origin &origin, uint facing, Quads quads, uint first, uint end, uint64_t address) {
    MTLPackedFloat3 base(float(origin[0] - 8), float(origin[1] - 8), float(origin[2] - 8));
    for (uint count; first < end; first += count) {
        count = std::min(RasterBatch::maxQuads, end - first);
        RasterBatch batch = {base, facing, {}, {1024, 1024, 1024}, 0.f, {first, count}, address};
        batch.fit(quads.subspan(first * 4, count * 4));
        *output++ = batch;
    }
    return output;
}

// The high byte in Sodium's compact vertex is a local section index. Instance transforms
// place each BLAS, so that byte belongs exclusively to the ray material.
static constexpr uint rayLight(uint packed, bool translucent) {
    return (packed & 0x00ffffffu) | (uint(translucent) << 24);
}
static_assert(rayLight(0xffabcdefu, false) == rayLight(0x00abcdefu, false));
static_assert(rayLight(0xfeabcdefu, true) == 0x01abcdefu);

// The still surface of water, a square for every block and one more seen from below. Squares side by side with the same
// color and light become a single one, as triangles of a few pixels cost far more than their area.
struct StillWater {
    vector<PackedVertex> quads;
    uint above = 0; // quads that face up come first

    static bool facesUp(const PackedVertex *quad) {
        auto place = [&](uint corner) { return simd_int2{int(quad[corner].high & 1023u), int((quad[corner].high >> 20) & 1023u)}; };
        auto first = place(1) - place(0), second = place(2) - place(0);
        return first.y * second.x > first.x * second.y;
    }

    explicit StillWater(Quads source) {
        constexpr uint block = 32u; // in steps of the upper ten bits
        for (bool up : {true, false}) {
            std::array<const PackedVertex *, 256> cells = {};
            auto same = [](const PackedVertex &a, const PackedVertex &b) { return a.tint == b.tint && a.light == b.light; };
            for (size_t first = 0; first < source.size(); first += 4) {
                auto quad = &source[first];
                if (facesUp(quad) != up) continue;
                simd_uint2 low = 1023u, high = 0u;
                bool even = true;
                for (uint corner = 0; corner < 4; ++corner) {
                    simd_uint2 place = {quad[corner].high & 1023u, (quad[corner].high >> 20) & 1023u};
                    low = simd_min(low, place);
                    high = simd_max(high, place);
                    even &= !(quad[corner].low & 0x3ff003ffu) && same(quad[corner], quad[0]);
                }
                simd_uint2 cell = low / block - 8u;
                if (even && simd_all(high - low == block) && simd_all(low % block == 0u) && simd_all(cell < 16u) && !cells[cell.x + 16 * cell.y])
                    cells[cell.x + 16 * cell.y] = quad;
                else quads.insert(quads.end(), quad, quad + 4);
            }
            for (uint row = 0; row < 16; ++row) for (uint column = 0; column < 16; ++column) {
                auto quad = cells[column + 16 * row];
                if (!quad) continue;
                auto joins = [&](uint x, uint z) { auto next = cells[x + 16 * z]; return next && same(*next, *quad); };
                uint width = 1, depth = 1;
                while (column + width < 16 && joins(column + width, row)) ++width;
                auto wide = [&](uint z) {
                    for (uint x = column; x < column + width; ++x) if (!joins(x, z)) return false;
                    return true;
                };
                while (row + depth < 16 && wide(row + depth)) ++depth;
                for (uint z = row; z < row + depth; ++z) std::fill_n(&cells[column + 16 * z], width, nullptr);
                for (uint corner = 0; corner < 4; ++corner) {
                    auto vertex = quad[corner];
                    if ((vertex.high & 1023u) != (column + 8) * block) vertex.high += (width - 1) * block;
                    if (((vertex.high >> 20) & 1023u) != (row + 8) * block) vertex.high += (depth - 1) * block << 20;
                    quads.push_back(vertex);
                }
            }
            if (up) above = uint(quads.size() / 4);
        }
    }
};

using BatchLayers = std::array<vector<uint64_t>, 2>;
using SectionVisibility = std::array<uint, 64 * 64>;

struct RawMesh {
    std::array<Quads, 3> layers;
    std::array<std::array<FaceRange, 7>, 2> segments = {};
    uint64_t raster = 0;
    std::array<uint, 3> ends = {};
    Buffer owner;
    Buffer sortedOwner;
    uint64_t sortedRaster = 0;
    uint sortedBatches = 0;
    simd_float3 sortedEye = {};
    vector<simd_float3> quadCenters;
    bool dirty = true;
    bool waterOnly = true;

    void appendBatches(BatchLayers &layers) const {
        uint batch = 0;
        for (uint layer = 0; layer < layers.size(); ++layer)
            while (batch < ends[layer])
                layers[layer].push_back(raster + batch++ * sizeof(RasterBatch));
    }

    bool matches(const RawMesh &other) const {
        if (segments != other.segments) return false;
        for (uint layer = 0; layer < 3; ++layer) {
            auto current = layers[layer], previous = other.layers[layer];
            if (current.size() != previous.size()) return false;
            if (!current.empty() && memcmp(current.data(), previous.data(), current.size_bytes())) return false;
        }
        return true;
    }

    static bool water(Quads points) {
        return std::all_of(points.begin(), points.end(), [](const auto &vertex) {
            uint material = (vertex.light >> 19) & 31;
            return material == 1 || material == 15;
        });
    }

    static simd_float3 decodeVertex(const PackedVertex &entry) {
        simd_float3 position;
        for (uint axis = 0; axis < 3; ++axis) {
            uint high = (entry.high >> (10 * axis)) & 1023;
            uint low = (entry.low >> (10 * axis)) & 1023;
            position[axis] = float((high << 10) | low) / 32768.f - 8.f;
        }
        return position;
    }

    void prepareRaster(const Origin &origin, std::span<const uint8_t> bytes) {
        waterOnly = water(layers[2]);
        constexpr uint heightBits = 1023u << 10;
        bool still = waterOnly && std::all_of(layers[2].begin(), layers[2].end(), [&](const auto &vertex) {
            return !(((vertex.high ^ layers[2][0].high) | (vertex.low ^ layers[2][0].low)) & heightBits);
        });
        StillWater surface(still ? layers[2] : Quads{});
        size_t capacity = batchCount(layers[2].size()) + 2, extra = surface.quads.size() * sizeof(PackedVertex);
        for (auto &layer : segments)
            for (auto range : layer) capacity += batchCount(range.vertices);
        owner = allocate(bytes.size() + extra + capacity * sizeof(RasterBatch), true);
        auto contents = static_cast<uint8_t *>(owner.contents);
        memcpy(contents, bytes.data(), bytes.size());
        memcpy(contents + bytes.size(), surface.quads.data(), extra);
        raster = owner.gpuAddress + bytes.size() + extra;
        auto batches = reinterpret_cast<RasterBatch *>(contents + bytes.size() + extra), output = batches;
        auto cursor = static_cast<const PackedVertex *>(owner.contents);
        uint64_t address = owner.gpuAddress;
        for (uint layer = 0; layer < layers.size(); ++layer) {
            auto &quads = layers[layer];
            quads = {cursor, quads.size()};
            uint first = 0;
            auto emit = [&](FaceRange range) {
                if (range.vertices % 4 || range.facing > 6 || range.vertices > quads.size() - first * 4)
                    throw std::runtime_error("Invalid Sodium face range");
                uint end = first + range.vertices / 4;
                output = emitBatches(output, origin, range.facing, quads, first, end, address);
                first = end;
            };
            if (layer == 2 && still) {
                // One faces up and the other down, so the camera sees only one of them.
                auto place = owner.gpuAddress + bytes.size();
                uint count = uint(surface.quads.size() / 4);
                output = emitBatches(output, origin, 1, surface.quads, 0, surface.above, place);
                output = emitBatches(output, origin, 4, surface.quads, surface.above, count, place);
                first = uint(quads.size() / 4);
            } else if (layer == 2) {
                size_t quadCount = quads.size() / 4;
                if (quadCount > 1) {
                    quadCenters.resize(quadCount);
                    for (size_t quadIndex = 0; quadIndex < quadCount; ++quadIndex) {
                        simd_float3 sum = {};
                        for (uint corner = 0; corner < 4; ++corner)
                            sum += decodeVertex(quads[quadIndex * 4 + corner]);
                        quadCenters[quadIndex] = sum * 0.25f;
                    }
                }
                emit({uint(quads.size()), 6});
            }
            else for (auto range : segments[layer]) if (range.vertices) emit(range);
            if (first * 4 != quads.size()) throw std::runtime_error("Incomplete Sodium face ranges");
            ends[layer] = uint(output - batches);
            address += quads.size_bytes();
            cursor += quads.size();
        }
    }

    void sortQuads(const Origin &origin, simd_float3 eye) {
        auto quads = layers[2];
        size_t quadCount = quads.size() / 4;
        if (quadCount <= 1) return;
        vector<uint> order(quadCount);
        vector<float> distances(quadCount);
        for (size_t index = 0; index < quadCount; ++index) {
            order[index] = uint(index);
            distances[index] = simd_distance_squared(quadCenters[index], eye);
        }
        std::sort(order.begin(), order.end(), [&](uint left, uint right) {
            if (distances[left] != distances[right]) return distances[left] > distances[right];
            return left < right;
        });
        size_t vertexBytes = quads.size_bytes();
        Buffer buffer = allocate(vertexBytes + batchCount(quads.size()) * sizeof(RasterBatch), true);
        auto destVertices = static_cast<PackedVertex *>(buffer.contents);
        for (size_t index = 0; index < quadCount; ++index)
            memcpy(destVertices + index * 4, &quads[size_t(order[index]) * 4], 4 * sizeof(PackedVertex));
        auto destBatches = reinterpret_cast<RasterBatch *>(static_cast<uint8_t *>(buffer.contents) + vertexBytes);
        auto end = emitBatches(destBatches, origin, 6u, {destVertices, quads.size()}, 0, uint(quadCount), buffer.gpuAddress);
        sortedOwner = buffer;
        sortedRaster = buffer.gpuAddress + vertexBytes;
        sortedBatches = uint(end - destBatches);
        sortedEye = eye;
    }

    Mesh decode(Scene &scene) const {
        Mesh mesh;
        mesh.faces = {uint(layers[0].size() / 4), uint(layers[1].size() / 4)};
        for (size_t point = 0; point < layers[2].size(); point += 4)
            mesh.faces[1] += !water(layers[2].subspan(point, 4));
        uint count = mesh.faces[0] + mesh.faces[1];
        if (!count) return mesh;
        mesh.vertices = scene.vertexHeaps.buffer(count * 4ull * sizeof(Vertex));
        auto output = static_cast<Vertex *>(mesh.vertices.contents);
        auto emitQuad = [&](const PackedVertex *quad, bool translucent) {
            for (uint corner = 0; corner < 4; ++corner) {
                const auto &entry = quad[corner];
                auto position = decodeVertex(entry);
                memcpy(output->position, &position, sizeof(output->position));
                output->tint = entry.tint;
                output->uv = entry.uv;
                output->light = rayLight(entry.light, translucent);
                ++output;
            }
        };
        for (uint layer = 0; layer < 3; ++layer)
            for (size_t point = 0; point < layers[layer].size(); point += 4)
                if (layer < 2 || !water(layers[2].subspan(point, 4))) emitQuad(&layers[layer][point], layer == 2);
        return mesh;
    }
};

static float boxDistance(simd_float3 corner, simd_float3 eye) {
    auto distance = simd_max(simd_abs(corner + 8.f - eye) - 8.f, simd_float3{});
    return simd_dot(distance, distance);
}

using Allocations = vector<__unsafe_unretained id<MTLAllocation>>;

static id<MTLResidencySet> rasterResidency(const Allocations &allocations) {
    if (allocations.empty()) return nil;
    auto desc = [MTLResidencySetDescriptor new];
    desc.initialCapacity = allocations.size();
    NSError *error = nil;
    auto set = [device newResidencySetWithDescriptor:desc error:&error];
    check(set, error);
    [set addAllocations:allocations.data() count:allocations.size()];
    [set commit];
    return set;
}

struct RasterColumn {
    // The map keeps its nodes stable. All columns affected by uploads or
    // removals are rebuilt before either layer is published.
    struct Section {
        Origin origin;
        RawMesh *mesh;
    };
    id<MTLResidencySet> residency;
    BatchLayers layers;
    vector<Section> terrain, translucent;

    void rebuild(std::map<Origin, RawMesh> &sources, int coordinate, int width) {
        Allocations allocations;
        terrain.clear();
        translucent.clear();
        for (auto &layer : layers) layer.clear();
        auto entry = sources.lower_bound({coordinate, INT32_MIN, INT32_MIN});
        for (; entry != sources.end() && entry->first[0] < coordinate + width; ++entry) {
            auto &source = entry->second;
            allocations.push_back(source.owner);
            source.appendBatches(layers);
            if (source.ends[1]) terrain.push_back({entry->first, &source});
            if (!source.layers[2].empty()) translucent.push_back({entry->first, &source});
        }
        residency = rasterResidency(allocations);
    }
};

struct Stream {
    Scene scene;
    Stream(Texture waves, Texture clouds, Texture blue) : scene(waves, clouds, blue) {}
    std::map<Origin, RawMesh> sources;
    std::map<int, RasterColumn> columns;
    int columnWidth = 16;
    id<MTLResidencySet> sortedResidency = nil;
    NSUInteger rasterBytes = 0;
    vector<Origin> modified, upcoming;
    vector<RasterColumn::Section> translucent;
    Origin sortedCamSection = {INT32_MAX, INT32_MAX, INT32_MAX};
    bool translucentDirty = true, sortedResidencyDirty = false;
    simd_float3 previous = {}, center = {}, forecast = {};
    bool initialized = false;
    SectionVisibility visibility = {};
    float visibleY = 0, visibleRange = 0;
    BatchLayers visibleBatches;
    struct VisibleSection { float distance; const RawMesh *mesh; };
    vector<VisibleSection> front;
    static constexpr uint prefetchFaces = 8192;
    static constexpr float radius = 128.f;

    void update(const Origin &origin, RawMesh incoming, std::span<const uint8_t> bytes) {
        auto entry = sources.find(origin);
        if (bytes.empty() && entry == sources.end()) return;
        if (entry != sources.end()) {
            if (entry->second.matches(incoming)) return;
            hold(entry->second.sortedOwner);
        }
        if (bytes.empty()) {
            sources.erase(entry);
        } else {
            incoming.prepareRaster(origin, bytes);
            sources.insert_or_assign(origin, std::move(incoming));
        }
        modified.push_back(origin);
    }

    void consume(std::span<const uint8_t> input, uint count) {
        for (uint record = 0; record < count; ++record) {
            if (input.size() < sizeof(UploadHeader)) throw std::runtime_error("Missing upload header");
            UploadHeader header;
            memcpy(&header, input.data(), sizeof(header));
            input = input.subspan(sizeof(header));
            RawMesh raw;
            for (uint layer = 0; layer < raw.segments.size(); ++layer) {
                if (!header.bytes[layer]) continue;
                auto &segments = raw.segments[layer];
                if (input.size() < sizeof(segments)) throw std::runtime_error("Missing Sodium face ranges");
                memcpy(segments.data(), input.data(), sizeof(segments));
                input = input.subspan(sizeof(segments));
            }
            auto source = input;
            for (uint layer = 0; layer < 3; ++layer) {
                uint bytes = header.bytes[layer];
                if (bytes > input.size() || bytes % (4 * sizeof(PackedVertex)))
                    throw std::runtime_error("Invalid quad span");
                raw.layers[layer] = {reinterpret_cast<const PackedVertex *>(input.data()), bytes / sizeof(PackedVertex)};
                input = input.subspan(bytes);
            }
            update(header.origin, std::move(raw), source.first(source.size() - input.size()));
        }
        if (!input.empty()) throw std::runtime_error("Trailing upload data");
    }

    void publishTranslucent(simd_float3 eye) {
        if (!translucentDirty && initialized && simd_all(eye == previous)) return;
        Origin camSection;
        for (uint axis = 0; axis < 3; ++axis)
            camSection[axis] = int(std::floor(eye[axis] / 16.f)) + (scene.anchor[axis] >> 4);
        if (camSection != sortedCamSection) translucentDirty = true;
        for (const auto &[origin, mesh] : translucent) {
            auto &source = *mesh;
            if (source.quadCenters.empty()) continue;
            auto local = eye - scene.place(origin);
            float distSq = boxDistance({}, local);
            if (source.sortedOwner && distSq > 112.f * 112.f) continue;
            float limit = source.waterOnly ? std::max(0.5f, std::sqrt(distSq) * 0.08f)
                                           : std::max(0.25f, std::sqrt(distSq) * 0.04f);
            if (!source.sortedOwner || simd_distance_squared(local, source.sortedEye) >= limit * limit) {
                hold(source.sortedOwner);
                source.sortQuads(origin, local);
                translucentDirty = true;
                sortedResidencyDirty = true;
            }
        }
        if (translucentDirty) {
            struct Entry {
                Origin origin;
                const RawMesh *source;
                int l1;
                float distSq;
            };
            vector<Entry> ordered;
            ordered.reserve(translucent.size());
            size_t totalBatches = 0;
            for (const auto &[origin, mesh] : translucent) {
                auto &source = *mesh;
                uint count = source.sortedOwner ? source.sortedBatches : (source.ends[2] - source.ends[1]);
                int secX = origin[0] >> 4, secY = origin[1] >> 4, secZ = origin[2] >> 4;
                int l1 = std::abs(secX - camSection[0]) + std::abs(secY - camSection[1]) + std::abs(secZ - camSection[2]);
                ordered.push_back({origin, &source, l1, simd_distance_squared(scene.place(origin) + 8.f, eye)});
                totalBatches += count;
            }
            std::sort(ordered.begin(), ordered.end(), [](const Entry &left, const Entry &right) {
                if (left.l1 != right.l1) return left.l1 > right.l1;
                if (left.distSq != right.distSq) return left.distSq > right.distSq;
                return left.origin < right.origin;
            });
            hold(scene.batches[2]);
            scene.transparent.clear();
            scene.batches[2] = totalBatches ? allocate(totalBatches * sizeof(uint64_t), true) : nil;
            if (scene.batches[2]) {
                auto output = static_cast<uint64_t *>(scene.batches[2].contents);
                for (const auto &entry : ordered) {
                    const auto &source = *entry.source;
                    if (source.sortedOwner) {
                        TransparentRun::append(scene.transparent, source.sortedBatches, source.waterOnly);
                        for (uint batch = 0; batch < source.sortedBatches; ++batch)
                            *output++ = source.sortedRaster + batch * sizeof(RasterBatch);
                    } else {
                        uint count = source.ends[2] - source.ends[1];
                        TransparentRun::append(scene.transparent, count, source.waterOnly);
                        for (uint batch = source.ends[1]; batch < source.ends[2]; ++batch)
                            *output++ = source.raster + batch * sizeof(RasterBatch);
                    }
                }
            }
            sortedCamSection = camSection;
            translucentDirty = false;
        }
        if (sortedResidencyDirty) {
            hold(sortedResidency);
            Allocations allocations;
            allocations.reserve(translucent.size());
            for (const auto &entry : translucent)
                if (entry.mesh->sortedOwner) allocations.push_back(entry.mesh->sortedOwner);
            sortedResidency = rasterResidency(allocations);
            sortedResidencyDirty = false;
        }
    }

    // Metal allows 32 residency sets per command buffer. Leave room for the frame, the drawable
    // and sorted transparency, even when both terrain passes use the same command buffer.
    static constexpr int maxColumns = 14;

    void invalidateColumns() {
        // Group adjacent X columns without changing the traversal order. Align to world coordinates
        // so a moving camera only invalidates groups with actual uploads or removals.
        int extent = sources.empty() ? 0 : sources.rbegin()->first[0] - sources.begin()->first[0];
        int width = 16;
        while (extent > (maxColumns - 1) * width) width *= 2;
        if (columnWidth != width) {
            columnWidth = width;
            columns.clear();
            for (const auto &entry : sources) columns.try_emplace(entry.first[0] & -width);
        } else {
            for (const auto &origin : modified) columns[origin[0] & -width].residency = nil;
        }
    }

    // Only the main view obeys Sodium's visibility mask. Keep the original
    // complete lists for shadows, and leave transparency sorting independent.
    bool publishRaster(simd_float3 eye, const SectionVisibility &mask, float range) {
        bool changed = !modified.empty();
        if (changed) {
            invalidateColumns();
            std::array<size_t, 2> counts = {};
            rasterBytes = 0;
            translucent.clear();
            for (auto &[coordinate, column] : columns) {
                if (!column.residency) column.rebuild(sources, coordinate, columnWidth);
                rasterBytes += column.residency.allocatedSize;
                translucent.insert(translucent.end(), column.translucent.begin(), column.translucent.end());
                for (uint layer = 0; layer < 2; ++layer) counts[layer] += column.layers[layer].size();
            }
            std::erase_if(columns, [](const auto &entry) { return !entry.second.residency; });
            for (uint layer = 0; layer < 2; ++layer) {
                auto &buffer = scene.shadowBatches[layer];
                hold(buffer);
                buffer = counts[layer] ? allocate(counts[layer] * sizeof(uint64_t), true) : nil;
                if (!buffer) continue;
                auto output = static_cast<uint64_t *>(buffer.contents);
                for (const auto &[coordinate, column] : columns) {
                    const auto &source = column.layers[layer];
                    output = std::copy(source.begin(), source.end(), output);
                }
            }
            translucentDirty = true;
            sortedResidencyDirty = true;
        }
        bool refresh = changed || visibleY != eye.y || visibleRange != range || visibility != mask;
        if (refresh) {
            visibility = mask;
            visibleY = eye.y;
            visibleRange = range;
            for (auto &layer : visibleBatches) layer.clear();
            front.clear();
            for (const auto &[coordinate, column] : columns) {
                for (const auto &[origin, mesh] : column.terrain) {
                    // WorldAnchor is a multiple of the 64-section mask on both axes.
                    uint x = (uint(origin[0]) >> 4) & 63u, z = (uint(origin[2]) >> 4) & 63u;
                    uint bit = 1u << ((uint(origin[1]) >> 4) & 31u);
                    if ((mask[x + z * 64] & bit) || eye.y - float(origin[1]) >= range)
                        front.push_back({simd_distance_squared(scene.place(origin) + 8.f, eye), mesh});
                }
            }
            // As with the distant bricks, submit occluders first. Break
            // distance ties in the original order and keep shadows independent.
            std::stable_sort(front.begin(), front.end(), [](const auto &a, const auto &b) {
                return a.distance < b.distance;
            });
            scene.reaches.clear();
            scene.reachEye = eye;
            for (const auto &section : front) {
                scene.reaches.push_back({std::sqrt(section.distance), {uint(visibleBatches[0].size()), uint(visibleBatches[1].size())}});
                section.mesh->appendBatches(visibleBatches);
            }
            for (uint layer = 0; layer < visibleBatches.size(); ++layer) {
                const auto &list = visibleBatches[layer];
                scene.batches[layer] = list.empty() ? nil : upload(list);
            }
        }
        publishTranslucent(eye);
        return refresh;
    }

    void useRaster(Command command) const {
        for (const auto &[coordinate, column] : columns) {
            [command useResidencySet:column.residency];
            hold(column.residency);
        }
        if (sortedResidency) {
            [command useResidencySet:sortedResidency];
            hold(sortedResidency);
        }
    }

    bool changesShadow(const View &view, const Environment &light) const {
        if (modified.empty() || !light.settings.y) return false;
        auto rows = simd_transpose(light.light);
        auto projectX = rows.columns[0].xyz, projectY = rows.columns[1].xyz;
        float limitX = 1.f + 16.f * simd_reduce_add(simd_abs(projectX));
        float limitY = 1.f + 16.f * simd_reduce_add(simd_abs(projectY));
        for (const auto &origin : modified) {
            auto relative = scene.place(origin) + 8.f - view.eyeTime.xyz;
            if (std::abs(simd_dot(projectX, relative) + rows.columns[0].w) <= limitX &&
                std::abs(simd_dot(projectY, relative) + rows.columns[1].w) <= limitY) return true;
        }
        return false;
    }

    // The box around what has changed within some distance of the eye, with its low end above the high one if nothing has.
    std::pair<simd_float3, simd_float3> changes(simd_float3 eye, float reach) const {
        simd_float3 low = INFINITY, high = -INFINITY;
        for (const auto &origin : modified) {
            auto place = scene.place(origin);
            if (boxDistance(place, eye) > reach * reach) continue;
            low = simd_min(low, place);
            high = simd_max(high, place + 16.f);
        }
        return {low, high};
    }

    simd_float3 predict(simd_float3 eye, simd_float3 cell) const {
        auto velocity = eye - previous;
        if (!initialized || simd_length_squared(velocity) >= 256.f) return cell;
        if (simd_all(velocity == 0.f)) return forecast;
        float earliest = INFINITY;
        simd_float3 next = cell;
        for (uint axis = 0; axis < 3; ++axis) {
            if (!velocity[axis]) continue;
            float side = std::copysign(8.f, velocity[axis]);
            float crossing = (cell[axis] + side - eye[axis]) / velocity[axis];
            if (crossing < earliest) {
                next = cell;
                next[axis] += 2 * side;
                earliest = crossing;
            }
        }
        return next;
    }

    void relocate(const Origin &anchor) {
        if (scene.anchor == anchor) return;
        scene.anchor = anchor;
        initialized = false;
    }

    size_t advance(Command command, const View &view) {
        auto eye = view.eyeTime.xyz;
        auto cell = __builtin_elementwise_floor(eye / 16.f) * 16.f + 8.f;
        auto nextCell = predict(eye, cell);
        bool rescan = !initialized || simd_any(center != cell) || simd_any(forecast != nextCell);
        bool publish = !initialized, top = !initialized;
        initialized = true;
        previous = eye;
        center = cell;
        forecast = nextCell;
        if (!rescan && modified.empty() && upcoming.empty()) return 0;
        Builds builds;
        auto &meshes = scene.meshes;
        auto remove = [&](const Origin &origin, bool erased) {
            auto entry = meshes.find(origin);
            if (entry == meshes.end()) return;
            auto &mesh = entry->second;
            if (mesh.active) {
                publish = true;
                top |= mesh.structure != nil;
                mesh.active = false;
            }
            // One section beyond the range stays built, as the camera may turn back.
            constexpr float limit = radius + 16.f;
            auto place = scene.place(origin);
            if (erased || std::min(boxDistance(place, center), boxDistance(place, forecast)) > limit * limit) meshes.erase(entry);
        };
        auto visit = [&](const Origin &origin, RawMesh &source) {
            auto corner = scene.place(origin);
            if (boxDistance(corner, center) > radius * radius) {
                if (boxDistance(corner, forecast) <= radius * radius &&
                    (source.dirty || !meshes.contains(origin))) upcoming.push_back(origin);
                return;
            }
            auto [entry, inserted] = meshes.try_emplace(origin);
            auto &mesh = entry->second;
            // Attribute-only edits republish addresses without rebuilding the top-level structure.
            publish |= !mesh.active || source.dirty;
            top |= !mesh.active;
            if (inserted || source.dirty) {
                auto next = source.decode(scene);
                if (!inserted && next.sameGeometry(mesh)) next.structure = mesh.structure;
                else top = true;
                mesh = std::move(next);
                source.dirty = false;
            }
            mesh.active = true;
            scene.prepare(mesh, builds);
        };
        if (rescan) {
            upcoming.clear();
            for (auto entry = meshes.begin(); entry != meshes.end();) {
                auto origin = (entry++)->first;
                bool erased = !sources.contains(origin);
                if (erased || boxDistance(scene.place(origin), center) > radius * radius) remove(origin, erased);
            }
            for (auto &[origin, source] : sources) visit(origin, source);
        } else {
            for (const auto &origin : modified) {
                auto entry = sources.find(origin);
                if (entry == sources.end()) remove(origin, true);
                else visit(origin, entry->second);
            }
        }
        modified.clear();
        while (!upcoming.empty() && builds.faces < prefetchFaces) {
            auto origin = upcoming.back();
            upcoming.pop_back();
            auto entry = sources.find(origin);
            if (entry == sources.end()) continue;
            auto &source = entry->second;
            if (!source.dirty && meshes.contains(origin)) continue;
            auto &mesh = meshes[origin];
            mesh = source.decode(scene);
            source.dirty = false;
            scene.prepare(mesh, builds);
        }
        scene.encode(command, builds, publish ? scene.publish(top) : nil);
        return builds.offsets.size();
    }
};
