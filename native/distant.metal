struct DistantFrame {
    float4x4 clip, transform;
    float4 eye, shade, fog, ranges;
    int4 sections; // Minimum section XYZ, then the row count of each XZ slice.
    float4 settings;
    float4 curve;  // x = curvature strength (0.5 / R), y = flat radius, z = screenW, w = screenH
};

struct DistantResolve {
    float4x4 clip, transform;
    uint jittered;
};

struct DistantHeader {
    int originX;
    int originZ;
    float stride;
    int minY;
    int maxY;
    uint opaqueStart[6];
    uint opaqueEnd;
    uint totalQuads;
    uint twoSidedMask;
    uint pad0;
    uint pad1;
};

// The biomes of 34x34 columns: those of the tile and one more on each side.
constant constexpr uint DISTANT_BIOME_SIDE = 34u;
constant constexpr uint DISTANT_BIOME_BYTES = (DISTANT_BIOME_SIDE * DISTANT_BIOME_SIDE + 7u) & ~7u;
constant constexpr uint DISTANT_PREFIX_BYTES = 64u + DISTANT_BIOME_BYTES;
// Bit 31 of a side's second word. Generated trunks occupy one block inside a wider column.
constant constexpr uint DISTANT_TRUNK = 1u << 31u;

struct DistantFace {
    uint tileId;
    uint flags;
};

struct DistantStyleMeta {
    uint constantTint;
    uint overlayTile;
};

struct DistantCommand {
    device const DistantHeader *header;
    uint first, count;
    uint fadeMeta, pad;
};

struct DistantPayload {
    DistantCommand command;
    uint3 first, skip;
};

struct DistantPixel {
    float4 clip [[position, invariant]];
    float2 uv;
    float2 tileLocal; // Column coordinates [0..32] for the bilinear blend of biome colors.
    float3 relative;
    half3 light [[flat]];
    uint styleFace [[flat]];
    uint fadeMeta [[flat]];
    uint2 biomeAddr [[flat]];
};

using DistantGeometry = metal::mesh<DistantPixel, void, 128, 64, topology::triangle>;

inline float distantArcSin(float t) {
    if (t >= 0.5f) return sin(t);
    float t2 = t * t;
    return t * (1.f - t2 / 6.f * (1.f - t2 / 20.f * (1.f - t2 / 42.f * (1.f - t2 / 72.f))));
}

inline float distantArcOneMinusCos(float t) {
    if (t >= 0.5f) return 1.f - cos(t);
    float t2 = t * t;
    return 0.5f * t2 * (1.f - t2 / 12.f * (1.f - t2 / 30.f * (1.f - t2 / 56.f * (1.f - t2 / 90.f))));
}

inline float distantArcSinc(float t) {
    if (t >= 0.5f) return sin(t) / t;
    float t2 = t * t;
    return 1.f - t2 / 6.f * (1.f - t2 / 20.f * (1.f - t2 / 42.f * (1.f - t2 / 72.f)));
}

inline float distantArcOneMinusCosOverT(float t) {
    if (t >= 0.5f) return (1.f - cos(t)) / t;
    float t2 = t * t;
    return 0.5f * t * (1.f - t2 / 12.f * (1.f - t2 / 30.f * (1.f - t2 / 56.f * (1.f - t2 / 90.f))));
}

// SGVK-aligned spherical world curvature folding around camera eye.
inline float3 distantCurvePoint(float3 rel, float4 curve) {
    if (curve.x == 0.f) return rel;
    float2 o = sign(rel.xz) * max(abs(rel.xz) - curve.y, 0.f);
    float s = length(o);
    if (s <= 0.f) return rel;
    float radius = 0.5f / abs(curve.x);
    float2 dir = o / s;
    float theta = min(s / radius, 3.1f);
    float omc = distantArcOneMinusCos(theta);
    float e = rel.y;
    float sgn = curve.x >= 0.f ? 1.f : -1.f;
    float3 bent;
    bent.xz = (rel.xz - o) + dir * (s * distantArcSinc(theta) + sgn * e * distantArcSin(theta));
    bent.y = e * (1.f - omc) - sgn * s * distantArcOneMinusCosOverT(theta);
    return bent;
}

[[object]] void dispatchDistant(object_data DistantPayload &draw [[payload]], mesh_grid_properties grid,
                                uint index [[threadgroup_position_in_grid]], device const DistantCommand *commands [[buffer(0)]],
                                constant float4 &eye [[buffer(1)]], constant int3 &anchor [[buffer(4)]]) { // eye.w = curvature
    DistantCommand command = commands[index];
    device const DistantHeader &header = *command.header;
    uint end = command.first + command.count;
    uint3 first = 0, skip = 0;
    if (command.first < header.opaqueEnd) {
        uint opaqueLimit = min(end, header.opaqueEnd);
        float span = header.stride * 32.f;
        float3 minRel = float3(float(header.originX - anchor.x) - eye.x,
                               float(header.minY) - eye.y,
                               float(header.originZ - anchor.z) - eye.z);
        float3 maxRel = float3(minRel.x + span, float(header.maxY) - eye.y, minRel.z + span);
        // Axis order matches face pairs: 0=Y(DOWN/UP), 1=Z(NORTH/SOUTH), 2=X(WEST/EAST).
        bool3 above = maxRel.yzx < -0.002f;
        bool3 below = minRel.yzx > 0.002f;
        uint removed = 0;
        for (uint axis = 0; axis < 3; ++axis) {
            uint face = 2 * axis + uint(below[axis]);
            if (!(above[axis] || below[axis]) || (header.twoSidedMask & (1u << face))) continue;
            // Terrain that sinks with distance turns its undersides toward the eye.
            if (face == 0 && eye.w != 0.f) continue;
            uint begin = clamp(header.opaqueStart[face], command.first, opaqueLimit);
            uint limit = face == 5 ? opaqueLimit : clamp(header.opaqueStart[face + 1], command.first, opaqueLimit);
            first[axis] = begin - removed;
            skip[axis] = limit - begin;
            removed += limit - begin;
        }
        command.count -= removed;
    }
    draw.command = command;
    draw.first = first;
    draw.skip = skip;
    grid.set_threadgroups_per_grid(uint3((command.count + 31) / 32, 1, 1));
}

inline float distantDepth(float4 clip, constant float4x4 &transform) {
    float4 projected = transform * clip;
    return max(projected.z - projected.w * (4.f / 16777215.f),
               clip.z / 1048576.f + clip.w * (2.f / 16777215.f));
}

struct MountainPoint { float4 clip [[position]]; };
using MountainGeometry = metal::mesh<MountainPoint, void, 128, 64, topology::triangle>;

// Horizontal extents scale by stride; vertical extent is exact 1-block precision at ALL LODs!
inline float3 distantCornerOffset(uint face, uint2 bits, float w, float h, float stride) {
    if (face <= 1u) return float3(bits.x * w * stride, float(face), bits.y * h * stride);
    if (face <= 3u) return float3(bits.x * w * stride, bits.y * h, float(face & 1u) * stride);
    return float3(float(face & 1u) * stride, bits.y * h, bits.x * w * stride);
}

inline float3 distantCorner(float3 base, uint face, uint2 bits, float w, float h, float stride, float topInset, float sideInset) {
    float3 point = base + distantCornerOffset(face, bits, w, h, stride);
    point.y -= face == 1u ? topInset : (bits.y ? sideInset : 0.f);
    return point;
}

inline uint distantTreeHash(int x, int z) {
    uint h = uint(x) * 374761393u + uint(z) * 668265263u;
    h = (h ^ (h >> 13u)) * 1274126177u;
    return h ^ (h >> 16u);
}

inline int2 distantTreeOffset(uint hash) {
    return int2((hash >> 16u) & 3u, (hash >> 18u) & 3u);
}

struct DistantQuad {
    uint face;
    float lx, lz;
    float worldY;
    float w, h;
    uint fluidDepth;
    uint styleId, blockLight, skyLight, ao;
};

inline DistantQuad distantQuad(object_data const DistantPayload &draw, uint offset, bool keep) {
    uint index = draw.command.first + offset;
    uint3 skip = select(uint3(0), draw.skip, uint3(index) >= draw.first);
    auto basePtr = reinterpret_cast<device const uchar *>(draw.command.header);
    auto words = reinterpret_cast<device const uint2 *>(basePtr + DISTANT_PREFIX_BYTES);
    uint2 raw = keep ? words[index + skip.x + skip.y + skip.z] : uint2(0);
    uint lo = raw.x, hi = raw.y;
    DistantQuad quad = {
        (lo >> 22u) & 7u,
        float(lo & 31u),
        float((lo >> 5u) & 31u),
        float(int((lo >> 10u) & 0xFFFu) - 1024),
        float(((lo >> 25u) & 31u) + 1u),
        float((hi & 31u) + 1u),
        (lo >> 30u) & 3u,
        (hi >> 5u) & 0x3FFFu,
        (hi >> 19u) & 15u,
        (hi >> 23u) & 15u,
        (hi >> 27u) & 15u
    };
    if (hi & DISTANT_TRUNK) {
        // Use the very same root as the one-block grid, even when the crown covers a whole coarse column.
        device const DistantHeader &header = *draw.command.header;
        int stride = int(header.stride);
        int2 world = int2(header.originX, header.originZ) + int2(quad.lx, quad.lz) * stride;
        uint hash = distantTreeHash(world.x >> 2, world.y >> 2);
        int2 root = distantTreeOffset(hash) & (stride - 1);
        quad.w = 1.f / header.stride;
        quad.lx += float(root.x) * quad.w - (quad.face == 5u ? 1.f - quad.w : 0.f);
        quad.lz += float(root.y) * quad.w - (quad.face == 3u ? 1.f - quad.w : 0.f);
    }
    return quad;
}

[[mesh]] void emitMountain(MountainGeometry output, object_data const DistantPayload &draw [[payload]],
                           uint group [[threadgroup_position_in_grid]], uint lane [[thread_index_in_threadgroup]],
                           constant float4x4 &light [[buffer(0)]], constant float4 &eye [[buffer(1)]],
                           constant int3 &anchor [[buffer(4)]]) {
    uint offset = group * 32 + lane;
    uint count = min(32u, draw.command.count - group * 32);
    if (!lane) output.set_primitive_count(2 * count);
    if (lane >= count) return;
    DistantQuad quad = distantQuad(draw, offset, true);
    device const DistantHeader &header = *draw.command.header;
    float3 baseRel = float3(float(header.originX - anchor.x) + quad.lx * header.stride - eye.x,
                            quad.worldY - eye.y,
                            float(header.originZ - anchor.z) + quad.lz * header.stride - eye.z);
    for (uint corner = 0; corner < 4; ++corner) {
        uint2 bits = uint2(corner >> 1u, corner & 1u);
        float3 point = baseRel + distantCornerOffset(quad.face, bits, quad.w, quad.h, header.stride);
        output.set_vertex(4 * lane + corner, MountainPoint{light * float4(point, 1)});
    }
    constexpr uint indices[] = {0,1,2,2,1,3};
    for (uint element = 0; element < 6; ++element) output.set_index(6 * lane + element, 4 * lane + indices[element]);
}

inline float3 owningPoint(float3 point, uint face) {
    uint axis = (face / 2u + 1u) % 3u;
    point[axis] += (face & 1u) ? -0.015625f : 0.015625f;
    return point;
}

inline bool coveredQuad(float3 p0, float3 p3, uint face, constant DistantFrame &frame,
                        texture2d<uint, access::read> mask) {
    float3 start = owningPoint(min(p0, p3) + frame.eye.xyz, face);
    float3 end = owningPoint(max(p0, p3) + frame.eye.xyz, face);
    float2 guard = max(abs(frame.eye.xz), max(abs(start.xz), abs(end.xz))) * 0x1p-18f + 1.f / 64.f;
    int y = int(floor(start.y / 16.f)) - frame.sections.y;
    int slice = y * frame.sections.w;
    if (slice < 0 || slice >= int(mask.get_height()) || int(floor(end.y / 16.f)) - frame.sections.y != y)
        return false;
    int2 low = int2(floor((start.xz - guard) / 16.f)) - frame.sections.xz;
    int2 high = int2(floor((end.xz + guard) / 16.f)) - frame.sections.xz;
    if (any(low < 0) || high.x >= int(mask.get_width()) || high.y >= frame.sections.w || any(high - low > 1))
        return false;
    low.y += slice;
    high.y += slice;
    uint4 flags = uint4(mask.read(uint2(low)).r, mask.read(uint2(high)).r,
                        mask.read(uint2(low.x, high.y)).r, mask.read(uint2(high.x, low.y)).r);
    return all(flags == 1);
}

[[mesh]] void emitDistant(DistantGeometry output, object_data const DistantPayload &draw [[payload]],
                          uint group [[threadgroup_position_in_grid]], uint lane [[thread_index_in_threadgroup]],
                          constant DistantFrame &frame [[buffer(0)]],
                          device const DistantFace *faces [[buffer(1)]],
                          device const DistantStyleMeta *styles [[buffer(2)]],
                          device const uint4 *biomes [[buffer(3)]], constant int3 &anchor [[buffer(4)]],
                          constant Environment &light [[buffer(5)]],
                          texture2d<half, access::read> lightmap [[texture(0)]],
                          texture2d<uint, access::read> mask [[texture(1)]]) {
    uint offset = group * 32 + lane;
    bool keep = offset < draw.command.count;
    DistantQuad quad = distantQuad(draw, offset, keep);
    device const DistantHeader &header = *draw.command.header;
    device const uchar *biomeGrid = reinterpret_cast<device const uchar *>(draw.command.header) + sizeof(DistantHeader);
    uint2 biomeAddr = as_type<uint2>(reinterpret_cast<ulong>(biomeGrid));
    uint face = quad.face;
    float w = quad.w, h = quad.h;
    float stride = header.stride;

    DistantFace faceInfo = keep ? faces[quad.styleId * 6u + face] : DistantFace{0u, 0u};
    uint fFlags = faceInfo.flags;
    bool waterSurface = (fFlags & 32u) != 0u;
    bool doubleSided = (fFlags & 128u) != 0u;
    uint topInset = (fFlags >> 14u) & 15u;
    float insetBlocks = 0.f;
    if (face == 1u) {
        if (waterSurface) {
            insetBlocks = (float(3u - quad.fluidDepth) * 2.f + 1.f) / 9.f;
        } else if (topInset > 0u && stride == 1.f) {
            insetBlocks = float(topInset) / 16.f;
        }
    }
    float sideInset = face >= 2u && stride == 1.f && h == 1.f ? float(topInset) / 16.f : 0.f;

    float3 baseRel = float3(float(header.originX - anchor.x) + quad.lx * stride - frame.eye.x,
                            quad.worldY - frame.eye.y,
                            float(header.originZ - anchor.z) + quad.lz * stride - frame.eye.z);
    float3 p0 = distantCorner(baseRel, face, uint2(0u, 0u), w, h, stride, insetBlocks, sideInset);
    float3 p1 = distantCorner(baseRel, face, uint2(0u, 1u), w, h, stride, insetBlocks, sideInset);
    float3 p2 = distantCorner(baseRel, face, uint2(1u, 0u), w, h, stride, insetBlocks, sideInset);
    float3 p3 = distantCorner(baseRel, face, uint2(1u, 1u), w, h, stride, insetBlocks, sideInset);

    if (keep && !doubleSided && (face != 0u || frame.curve.x == 0.f)) {
        float plane = (face <= 1u) ? p0.y : (face <= 3u ? p0.z : p0.x);
        if ((face & 1u) ? plane > 0.002f : plane < -0.002f) keep = false;
    }

    if (keep && coveredQuad(p0, p3, face, frame, mask)) keep = false;

    float3 cp0 = distantCurvePoint(p0, frame.curve);
    float3 cp1 = distantCurvePoint(p1, frame.curve);
    float3 cp2 = distantCurvePoint(p2, frame.curve);
    float3 cp3 = distantCurvePoint(p3, frame.curve);

    float4 c0 = frame.clip * float4(cp0, 1.f);
    float4 c1 = frame.clip * float4(cp1, 1.f);
    float4 c2 = frame.clip * float4(cp2, 1.f);
    float4 c3 = frame.clip * float4(cp3, 1.f);

    // Frustum culling before rasterization.
    if (keep) {
        if (c0.w <= 0.001f && c1.w <= 0.001f && c2.w <= 0.001f && c3.w <= 0.001f) keep = false;
        if (keep && c0.w > 0.001f && c1.w > 0.001f && c2.w > 0.001f && c3.w > 0.001f) {
            if (c0.x < -c0.w && c1.x < -c1.w && c2.x < -c2.w && c3.x < -c3.w) keep = false;
            if (c0.x >  c0.w && c1.x >  c1.w && c2.x >  c2.w && c3.x >  c3.w) keep = false;
            if (c0.y < -c0.w && c1.y < -c1.w && c2.y < -c2.w && c3.y < -c3.w) keep = false;
            if (c0.y >  c0.w && c1.y >  c1.w && c2.y >  c2.w && c3.y >  c3.w) keep = false;
        }
    }

    uint slot = simd_prefix_exclusive_sum(uint(keep));
    uint total = simd_sum(uint(keep));
    if (!lane) output.set_primitive_count(total * 2);
    if (!keep) return;

    bool noShade = (fFlags & 256u) != 0u;
    uint shadeIdx = (face <= 1u) ? face : ((face <= 3u) ? 2u : 3u);
    half dirShade = noShade ? 1.h : half(frame.shade[shadeIdx]);
    half aoFactor = noShade ? 1.h : half(1.f - 0.24f * (float(quad.ao) / 15.f));
    half3 illumination = lightmap.read(uint2(quad.blockLight, quad.skyLight)).rgb;
    if (blockLights && quad.blockLight && !waterSurface) {
        half3 dark = lightmap.read(uint2(0, quad.skyLight)).rgb;
        half3 ambient = dark * dark;
        half3 block = max(illumination * illumination - ambient, 0.h);
        half4 lamp = commonLamp(half(quad.blockLight) / 15.h, light);
        illumination = sqrt(ambient + lampContribution(block, 1.h, lamp, 0.h, half(quad.skyLight) / 15.h * half(light.sunlight.w)));
    }
    illumination *= dirShade * aoFactor;
    uint styleFace = quad.styleId | (face << 16u) | (quad.skyLight << 20u);

    float3 pts[4] = {cp0, cp1, cp2, cp3};
    float4 clips[4] = {c0, c1, c2, c3};
    for (uint corner = 0; corner < 4; ++corner) {
        uint2 bits = uint2(corner >> 1u, corner & 1u);
        bool2 flipped = bool2(face == 2u || face == 5u, face > 1u);
        float2 uv = select(float2(bits), 1.f - float2(bits), flipped) * float2(w * stride, face <= 1u ? h * stride : h);
        float2 tileLocal;
        if (face <= 1u) tileLocal = float2(quad.lx + bits.x * w, quad.lz + bits.y * h);
        else if (face <= 3u) tileLocal = float2(quad.lx + bits.x * w, quad.lz + float(face & 1u));
        else tileLocal = float2(quad.lx + float(face & 1u), quad.lz + bits.x * w);
        float4 clip = clips[corner];
        if (frame.settings.y != 0.f) clip.z = distantDepth(clip, frame.transform);
        DistantPixel pixel = {clip, uv, tileLocal, pts[corner], illumination, styleFace, draw.command.fadeMeta, biomeAddr};
        output.set_vertex(slot * 4 + corner, pixel);
    }
    constexpr uint pattern[] = {1, 2, 0, 1, 3, 2};
    for (uint idx = 0; idx < 6; ++idx)
        output.set_index(slot * 6 + idx, slot * 4 + pattern[idx]);
}

inline bool distantCovered(float3 world, constant DistantFrame &frame, texture2d<uint, access::read> mask,
                           bool waterSurface) {
    int3 section = int3(floor(world / 16.f));
    int3 cell = section - frame.sections.xyz;
    if (any(cell < 0) || cell.x >= int(mask.get_width()) || cell.z >= frame.sections.w) return false;
    int row = cell.y * frame.sections.w + cell.z;
    if (row >= int(mask.get_height())) return false;
    uint flags = mask.read(uint2(cell.x, row)).r;
    if (flags <= 1u) return flags == 1u;
    if (waterSurface) return false;
    float2 local = world.xz - float2(section.xz) * 16.f;
    float edge = 16.f;
    if (flags & 2) edge = min(edge, local.x);
    if (flags & 4) edge = min(edge, 16.f - local.x);
    if (flags & 8) edge = min(edge, local.y);
    if (flags & 16) edge = min(edge, 16.f - local.y);
    return edge >= frame.settings.x;
}

inline half3 distantDecodeBiome(device const uint4 *biomes, uint b, uint idx) {
    uint rgb = biomes[b][idx];
    return half3((uint3(rgb) >> uint3(16u, 8u, 0u)) & 255u) / 255.h;
}

inline half3 distantBiomeTint(device const uchar *grid, float2 tileLocal, uint tintKind, device const uint4 *biomes) {
    // Blends the biome colors of the 2x2 nearest columns, across the edge of the tile as well.
    float2 p = clamp(tileLocal, 0.f, 32.f) + 0.5f;
    uint2 cell = uint2(p);
    float2 f = p - float2(cell);
    device const uchar *row = grid + cell.y * DISTANT_BIOME_SIDE + cell.x;
    uint b00 = row[0];
    uint b10 = row[1];
    uint b01 = row[DISTANT_BIOME_SIDE];
    uint b11 = row[DISTANT_BIOME_SIDE + 1u];
    uint idx = tintKind - 1u;
    if (b00 == b10 && b00 == b01 && b00 == b11) return distantDecodeBiome(biomes, b00, idx);
    half3 c0 = mix(distantDecodeBiome(biomes, b00, idx), distantDecodeBiome(biomes, b10, idx), half(f.x));
    half3 c1 = mix(distantDecodeBiome(biomes, b01, idx), distantDecodeBiome(biomes, b11, idx), half(f.x));
    return mix(c0, c1, half(f.y));
}

// SGVK-aligned anisotropic atlas sampling (up to 4 taps along major screen-space footprint axis).
inline half4 distantSampleAniso(texture2d<half> atlas, float2 tileOrigin, float2 tileScale,
                                float2 rawUv, float2 dux, float2 duy) {
    constexpr sampler tiles(coord::normalized, address::clamp_to_edge, filter::nearest, mip_filter::linear);
    float lx = dot(dux, dux);
    float ly = dot(duy, duy);
    float major = sqrt(max(lx, ly));
    float minor = sqrt(min(lx, ly));
    float ratio = major / max(minor, 1e-4f);
    if (ratio < 1.5f || major < 0.08f) {
        float2 localUv = clamp(fract(max(rawUv, 0.f)), 0.5f / 16.f, 15.5f / 16.f);
        return atlas.sample(tiles, (tileOrigin + localUv) * tileScale, gradient2d(dux * tileScale, duy * tileScale));
    }
    int taps = int(clamp(ceil(ratio), 2.f, 4.f));
    float2 along = (lx >= ly ? dux : duy);
    float invTaps = 1.f / float(taps);
    float2 gX = dux * tileScale * (lx >= ly ? invTaps : 1.f);
    float2 gY = duy * tileScale * (lx >= ly ? 1.f : invTaps);
    half4 sum = half4(0.h);
    for (int i = 0; i < taps; ++i) {
        float t = (float(i) + 0.5f) * invTaps - 0.5f;
        float2 localUv = clamp(fract(rawUv + along * t), 0.5f / 16.f, 15.5f / 16.f);
        sum += atlas.sample(tiles, (tileOrigin + localUv) * tileScale, gradient2d(gX, gY));
    }
    return sum * half(invTaps);
}

fragment half4 shadeDistant(DistantPixel input [[stage_in]], constant DistantFrame &frame [[buffer(0)]],
                            device const DistantFace *faces [[buffer(1)]],
                            device const DistantStyleMeta *styles [[buffer(2)]],
                            device const uint4 *biomes [[buffer(3)]],
                            depth2d<float> mountains [[texture(16), function_constant(mountainShadows)]],
                            constant Environment &light [[buffer(5)]],
                            texture2d<half> atlas [[texture(0)]], texture2d<uint, access::read> mask [[texture(1)]],
                            texture2d<half> waves [[texture(2)]],
                            texture2d<half> cloudLayers [[texture(7)]], texture2d<half> cloudShade [[texture(8)]],
                            texture2d<half> panorama [[texture(6), function_constant(customTexture)]]) {
    // Parents and children use complementary entries of the same Bayer pattern.
    uint fadeStep = input.fadeMeta & 15u;
    if (fadeStep != 0u) {
        uint2 p = uint2(input.clip.xy) & 3u;
        uint v = p.x ^ p.y;
        uint bayer = ((v & 1u) << 3u) | ((p.y & 1u) << 2u) | (v & 2u) | ((p.y & 2u) >> 1u);
        bool fadeIn = (input.fadeMeta & 16u) != 0u;
        if (fadeIn ? (bayer >= fadeStep) : (bayer < fadeStep)) discard_fragment();
    }

    uint styleFace = input.styleFace;
    uint styleId = styleFace & 0xFFFFu;
    uint face = (styleFace >> 16u) & 7u;
    uint skyBits = (styleFace >> 20u) & 15u;

    DistantFace faceInfo = faces[styleId * 6u + face];
    uint fFlags = faceInfo.flags;
    bool waterSurface = (fFlags & 32u) != 0u;

    float distance = length(input.relative);
    float3 point = input.relative + frame.eye.xyz;
    bool surface = waterSurface && face == 1u && input.relative.y < 0.f && light.haze.w && !light.settings.x;
    if (distantCovered(owningPoint(point, face), frame, mask, surface && distance >= waterRange(light)))
        discard_fragment();

    uint tintKind = fFlags & 7u;
    half3 tintColor = half3(1.h);
    if (tintKind >= 1u && tintKind <= 4u) {
        device const uchar *biomeGrid = reinterpret_cast<device const uchar *>(as_type<ulong>(input.biomeAddr));
        tintColor = distantBiomeTint(biomeGrid, input.tileLocal, tintKind, biomes);
    } else if (tintKind == 5u) {
        uint rgb = styles[styleId].constantTint;
        tintColor = half3((uint3(rgb) >> uint3(16u, 8u, 0u)) & 255u) / 255.h;
    }

    float farFog = saturate((distance - frame.ranges.x) / max(frame.ranges.y - frame.ranges.x, 0.0001f));
    float midFog = 0.f;
    if (frame.ranges.w > frame.ranges.z) {
        // Near terrain ends at this distance from the eye on the map, whatever the height of the eye.
        float midDist = max(0.f, length(input.relative.xz) - frame.ranges.z);
        float rainBoost = 1.f + 0.85f * light.weather.x;
        float depthScale = clamp((frame.ranges.w - frame.ranges.z) * 0.28f, 220.f, 480.f);
        midFog = (1.f - exp(-midDist * rainBoost * light.look.sky.y / depthScale)) * 0.78f;
        // Near sections can reach an extra chunk past the nominal radius. Keep both sides of a lake
        // on the same aerial lighting there, then ease into the extra haze over the next three chunks.
        midFog *= smoothstep(16.f, 4.f * 16.f, midDist);
    }
    float rangeFog = saturate(max(farFog, midFog) * frame.fog.a);
    float3 fallbackHaze = frame.fog.rgb * frame.fog.rgb;
    bool physicalAir = atmospheric && light.haze.w != 0.f && !light.settings.x;
    float3 horizonHaze = fallbackHaze;
    if (light.haze.w && !light.settings.x && rangeFog > 0.001f) {
        float alignment = dot(input.relative / max(distance, 1e-4f), light.sun.xyz);
        float3 horizon = skyLight(0.f, alignment, light);
        if (customTexture) horizon = daylightSky(input.relative / max(distance, 1e-4f), light, panorama);
        horizonHaze = mix(fallbackHaze, horizon, smoothstep(0.f, 1.f, rangeFog) * light.sun.w);
    }
    float skylight = float(skyBits) / 15.f;
    float illumination = projectClouds ? cloudLight(point, skylight, light, cloudShade) : 1.f;
    if (mountainShadows) illumination *= 1.f - mountainCover(input.relative, light, mountains, 0.f) * (surface ? 0.49f * skylight : 1.f);

    if (surface) {
        float3 base = waterBase(tintColor * input.light, light);
        float2 change = swell(point.xz, frame.settings.z, waves) * (farSwell * (1.f - smoothstep(192.f, 512.f, distance)));
        float3 waterColor = openWater(point, input.relative / max(distance, 1e-4f), base, skylight, change,
                                      illumination, light, panorama, cloudLayers);
        if (physicalAir) {
            waterColor = applyAerial(waterColor, input.relative, distance, 0.f, fallbackHaze, light);
            if (rangeFog > 0.f) waterColor = mix(waterColor, horizonHaze, rangeFog);
        } else {
            float amount = max(airHaze(distance, frame.eye.w, light), rangeFog);
            waterColor = mix(waterColor, horizonHaze, amount);
        }
        return half4(half3(sqrt(max(waterColor, 0.f))), 1.h);
    }

    constexpr sampler tiles(coord::normalized, address::clamp_to_edge, filter::nearest, mip_filter::linear);
    float2 tileScale = 16.f / float2(atlas.get_width(), atlas.get_height());
    float2 tileOrigin = float2(faceInfo.tileId & 63u, faceInfo.tileId >> 6u);
    float2 dux = dfdx(input.uv);
    float2 duy = dfdy(input.uv);
    float2 localUv = clamp(fract(max(input.uv, 0.f)), 0.5f / 16.f, 15.5f / 16.f);
    float2 uv = (tileOrigin + localUv) * tileScale;

    half4 color = distantSampleAniso(atlas, tileOrigin, tileScale, input.uv, dux, duy);
    bool cutout = (fFlags & 8u) != 0u;
    bool translucent = (fFlags & 16u) != 0u;
    bool emissive = (fFlags & 64u) != 0u;
    bool hasOverlay = (fFlags & 512u) != 0u;
    bool isLeaves = (fFlags & 0x40000u) != 0u;

    if (isLeaves) {
        // Close enough to tell the texels apart, gaps show darker leaves further inside. The mips have that darkness already.
        float detail = saturate(2.f - 16.f * sqrt(max(dot(dux, dux), dot(duy, duy))));
        if (detail > 0.f) {
            half4 front = atlas.sample(tiles, uv, level(0.f));
            if (front.a < 0.5h) {
                float3 dir = normalize(input.relative);
                float2 along = face < 2u ? dir.xz : float2(face < 4u ? dir.x : dir.z, -dir.y);
                if (face == 2u || face == 5u) along.x = -along.x;
                along /= max(abs(dir[(face / 2u + 1u) % 3u]), 0.25f);
                float2 uv1 = (tileOrigin + clamp(fract(input.uv + along * 0.5f), 0.5f / 16.f, 15.5f / 16.f)) * tileScale;
                half4 s1 = atlas.sample(tiles, uv1, level(0.f));
                if (s1.a >= 0.5h) {
                    front.rgb = s1.rgb * 0.85h;
                } else {
                    float2 uv2 = (tileOrigin + clamp(fract(input.uv + along), 0.5f / 16.f, 15.5f / 16.f)) * tileScale;
                    half4 s2 = atlas.sample(tiles, uv2, level(0.f));
                    half4 avg = atlas.sample(tiles, (tileOrigin + 0.5f) * tileScale, level(4.f));
                    front.rgb = s2.a >= 0.5h ? s2.rgb * 0.70h : avg.rgb * 0.55h;
                }
            }
            color.rgb = mix(color.rgb, front.rgb, half(detail));
        }
        color.a = 1.h;
    } else if (translucent || cutout) {
        half4 mip0 = atlas.sample(tiles, uv, level(0.f));
        if ((translucent && mip0.a <= 0.01h) || (!translucent && cutout && mip0.a <= 0.1h)) discard_fragment();
    }
    if (!translucent) color.a = 1.h;

    if (hasOverlay) {
        uint ovTile = styles[styleId].overlayTile;
        float2 ovOrigin = float2(ovTile & 63u, ovTile >> 6u);
        float2 ovUv = (ovOrigin + localUv) * tileScale;
        half4 ov = atlas.sample(tiles, ovUv, gradient2d(dux * tileScale, duy * tileScale));
        color.rgb = mix(color.rgb, ov.rgb * tintColor, ov.a);
    } else if (tintKind != 0u) {
        color.rgb *= tintColor;
    }

    half3 albedo = color.rgb;
    color.rgb *= input.light;
    if (light.settings.x) return color;

    half3 diffuse = color.rgb * color.rgb;
    if (light.haze.w) {
        // Distant faces are ordered -Y, +Y, -Z, +Z, -X, +X.
        half side = (face & 1u) ? 1.h : -1.h;
        half angle = half(light.sun[(face / 2u + 1u) % 3u]) * side;
        half share = isLeaves ? 0.5h + 0.5h * abs(angle) : max(0.h, angle);
        diffuse = expose(diffuse, dayExposure(face < 2u ? side : 0.h, share, half(skylight), half(illumination),
                                              !(fFlags & 256u), light));
    }
    float3 lit = float3(diffuse);
    if (emissive) {
        float boost = (float((fFlags >> 10u) & 15u) / 15.f) * light.look.material.w;
        lit = max(lit, float3(albedo * albedo) * boost);
    }
    if (physicalAir) {
        lit = applyAerial(lit, input.relative, distance, 0.f, fallbackHaze, light);
        if (rangeFog > 0.f) lit = mix(lit, horizonHaze, rangeFog);
    } else if (otherWorld && light.haze.w == 0.f) {
        lit = applyAerial(lit, input.relative, distance, rangeFog, fallbackHaze, light);
    } else {
        float amount = max(airHaze(distance, frame.eye.w, light), rangeFog);
        lit = mix(lit, horizonHaze, amount);
    }
    color.rgb = half3(sqrt(max(lit, 0.f)));
    return color;
}

struct DistantResult {
    half4 color [[color(0)]];
    float depth [[depth(any)]];
};

fragment DistantResult compositeDistant(ScreenPosition input [[stage_in]], constant DistantResolve &frame [[buffer(0)]],
                                       texture2d<half> color [[texture(0)]], depth2d<float> depth [[texture(1)]]) {
    float4 mapped = frame.clip * float4(input.uv * float2(2, -2) + float2(-1, 1), 0, 1);
    float2 uv = mapped.xy / mapped.w * float2(0.5f, -0.5f) + 0.5f;
    float value = depth.sample(texel, uv);
    float4 axis = frame.clip[2];
    if (any(abs(axis.xy) > 1.e-5f) || abs(axis.w) > 1.e-5f) {
        float estimate = (value * mapped.w - mapped.z) / (axis.z - value * axis.w);
        float4 point = mapped + axis * estimate;
        uv = point.xy / point.w * float2(0.5f, -0.5f) + 0.5f;
        value = depth.sample(texel, uv);
    }
    if (value <= 0.f) discard_fragment();
    value = (value * mapped.w - mapped.z) / (axis.z - value * axis.w);
    half4 centre = color.sample(texel, uv);
    half4 filtered = color.sample(smoothEdge, uv);
    if (centre.a >= 1.h && filtered.a > 0.h)
        centre = frame.jittered ? filtered : half4(filtered.rgb / filtered.a, 1.h);
    float4 clip = float4(input.uv * 2.f - 1.f, value, 1);
    return {centre, distantDepth(clip, frame.transform)};
}
