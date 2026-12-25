struct DistantFrame {
    float4x4 clip, transform;
    float4 eye, shade, fog, ranges;
    int4 sections; // Minimum section XYZ, then the row count of each XZ slice.
    float4 settings;
};

struct DistantResolve {
    float4x4 clip, transform;
    uint jittered;
};

struct DistantHeader {
    float4 originScale;
    uint opaqueStart[6];
    uint opaqueEnd;
    uint totalQuads;
    uint minBounds;
    uint maxBounds;
    uint twoSidedMask;
    uint pad;
};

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
};

struct DistantPayload {
    DistantCommand command;
    uint3 first, skip;
};

struct DistantPixel {
    float4 clip [[position, invariant]];
    float2 uv;
    float3 relative;
    half3 tint [[flat]];
    half3 light [[flat]];
    uint styleFace [[flat]];
};

using DistantGeometry = metal::mesh<DistantPixel, void, 128, 64, topology::triangle>;

[[object]] void dispatchDistant(object_data DistantPayload &draw [[payload]], mesh_grid_properties grid,
                               uint index [[threadgroup_position_in_grid]], device const DistantCommand *commands [[buffer(0)]],
                               constant float4 &eye [[buffer(1)]], constant int3 &anchor [[buffer(4)]]) {
    DistantCommand command = commands[index];
    device const DistantHeader &header = *command.header;
    uint end = command.first + command.count;
    uint3 first = 0, skip = 0;
    if (command.first < header.opaqueEnd) {
        uint opaqueLimit = min(end, header.opaqueEnd);
        float scale = header.originScale.w;
        uint3 lowerXYZ = uint3(header.minBounds & 255u, (header.minBounds >> 8u) & 255u, (header.minBounds >> 16u) & 255u);
        uint3 upperXYZ = uint3(header.maxBounds & 255u, (header.maxBounds >> 8u) & 255u, (header.maxBounds >> 16u) & 255u);
        // Axis order matches face pairs: 0=Y(DOWN/UP), 1=Z(NORTH/SOUTH), 2=X(WEST/EAST).
        float3 origin = (anchored(header.originScale.xyz, anchor) - eye.xyz).yzx;
        bool3 above = origin + float3(upperXYZ.yzx) * scale < -0.002f;
        bool3 below = origin + float3(lowerXYZ.yzx) * scale > 0.002f;
        uint removed = 0;
        for (uint axis = 0; axis < 3; ++axis) {
            uint face = 2 * axis + uint(below[axis]);
            if (!(above[axis] || below[axis]) || (header.twoSidedMask & (1u << face))) continue;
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

inline float3 distantCornerOffset(uint face, uint2 bits, float w, float h) {
    if (face <= 1u) return float3(bits.x * w, float(face), bits.y * h);
    if (face <= 3u) return float3(bits.x * w, bits.y * h, float(face & 1u));
    return float3(float(face & 1u), bits.y * h, bits.x * w);
}

// Sink the water or path top, and the upper edge of the side below it.
inline float3 distantCorner(float3 base, uint face, uint2 bits, float w, float h, float scale, float topInset, float sideInset) {
    float3 point = base + distantCornerOffset(face, bits, w, h) * scale;
    point.y -= face == 1u ? topInset : bits.y ? sideInset : 0.f;
    return point;
}

struct DistantQuad {
    uint lo, hi, face;
    float3 voxel;
    float w, h;
};

inline DistantQuad distantQuad(object_data const DistantPayload &draw, uint offset, bool keep) {
    uint index = draw.command.first + offset;
    uint3 skip = select(uint3(0), draw.skip, uint3(index) >= draw.first);
    auto words = reinterpret_cast<device const uint2 *>(draw.command.header + 1);
    uint2 raw = keep ? words[index + skip.x + skip.y + skip.z] : uint2(0);
    uint lo = raw.x;
    return {lo, raw.y, (lo >> 25u) & 7u, float3(lo & 31u, (lo >> 5u) & 31u, (lo >> 10u) & 31u),
            float(((lo >> 15u) & 31u) + 1u), float(((lo >> 20u) & 31u) + 1u)};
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
    float4 section = draw.command.header->originScale;
    for (uint corner = 0; corner < 4; ++corner) {
        uint2 bits = uint2(corner >> 1u, corner & 1u);
        float3 point = anchored(section.xyz, anchor) - eye.xyz
                     + (quad.voxel + distantCornerOffset(quad.face, bits, quad.w, quad.h)) * section.w;
        output.set_vertex(4 * lane + corner, MountainPoint{light * float4(point, 1)});
    }
    constexpr uint indices[] = {0,1,2,2,1,3};
    for (uint element = 0; element < 6; ++element) output.set_index(6 * lane + element, 4 * lane + indices[element]);
}

// A face on a section boundary belongs to the voxel behind it, including tops at Y = 16n.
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
    float4 section = draw.command.header->originScale;
    uint lo = quad.lo, hi = quad.hi, face = quad.face;
    float w = quad.w, h = quad.h;
    uint waterDepth = (lo >> 28u) & 3u;
    uint styleId = hi & 0x3FFFu;
    uint biomeId = (hi >> 14u) & 0xFFu;
    uint blockLight = (hi >> 22u) & 15u;
    uint skyLight = (hi >> 26u) & 15u;

    DistantFace faceInfo = keep ? faces[styleId * 6u + face] : DistantFace{0u, 0u};
    uint fFlags = faceInfo.flags;
    bool waterSurface = (fFlags & 32u) != 0u;
    bool doubleSided = (fFlags & 128u) != 0u;
    uint topInset = (fFlags >> 14u) & 15u;
    float scale = section.w;
    float insetBlocks = 0.f;
    if (face == 1u) {
        if (waterSurface) {
            if (scale == 1.f) {
                insetBlocks = (float(3u - waterDepth) * 2.f + 1.f) / 9.f;
            } else {
                insetBlocks = min(float(3u - waterDepth) * 0.25f * scale + (1.f / 9.f), scale * 0.9f);
            }
        } else if (topInset > 0u && scale == 1.f) {
            insetBlocks = float(topInset) / 16.f;
        }
    }

    float sideInset = face >= 2u && scale == 1.f && h == 1.f ? float(topInset) / 16.f : 0.f;
    float3 baseRel = anchored(section.xyz, anchor) - frame.eye.xyz + quad.voxel * scale;
    float3 p0 = distantCorner(baseRel, face, uint2(0u, 0u), w, h, scale, insetBlocks, sideInset);
    float3 p3 = distantCorner(baseRel, face, uint2(1u, 1u), w, h, scale, insetBlocks, sideInset);

    if (keep && !doubleSided) {
        float plane = (face <= 1u) ? p0.y : (face <= 3u ? p0.z : p0.x);
        if ((face & 1u) ? plane > 0.002f : plane < -0.002f) keep = false;
    }

    float3 centre = 0.5f * (p0 + p3);
    float3 extentVec = abs(p3 - p0);
    float radius = extentVec.x + extentVec.y + extentVec.z + scale * 0.5f;
    float4 projected = frame.clip * float4(centre, 1);
    float2 extent = float2(length(float3(frame.clip[0].x, frame.clip[1].x, frame.clip[2].x)),
                           length(float3(frame.clip[0].y, frame.clip[1].y, frame.clip[2].y)));
    if (projected.w < -radius || any(abs(projected.xy) > projected.w + radius * (extent + 1.f))) keep = false;
    if (keep && coveredQuad(p0, p3, face, frame, mask)) keep = false;

    uint slot = simd_prefix_exclusive_sum(uint(keep));
    uint total = simd_sum(uint(keep));
    if (!lane) output.set_primitive_count(total * 2);
    if (!keep) return;

    uint tintKind = fFlags & 7u;
    uint tintRgb = 0xFFFFFFu;
    if (tintKind >= 1u && tintKind <= 4u) {
        tintRgb = biomes[biomeId][tintKind - 1u];
    } else if (tintKind == 5u) {
        tintRgb = styles[styleId].constantTint;
    }
    half3 tintColor = half3((uint3(tintRgb) >> uint3(16u, 8u, 0u)) & 255u) / 255.h;

    bool noShade = (fFlags & 256u) != 0u;
    uint shadeIdx = (face <= 1u) ? face : ((face <= 3u) ? 2u : 3u);
    half dirShade = noShade ? 1.h : half(frame.shade[shadeIdx]);
    uint ao = ((lo >> 30u) & 3u) | (((hi >> 30u) & 3u) << 2u);
    half aoFactor = noShade ? 1.h : half(1.f - 0.16f * (float(ao) / 15.f));
    half3 illumination = lightmap.read(uint2(blockLight, skyLight)).rgb;
    if (blockLights && blockLight && !waterSurface) {
        half3 dark = lightmap.read(uint2(0, skyLight)).rgb, ambient = dark * dark, block = max(illumination * illumination - ambient, 0.h);
        half4 lamp = commonLamp(half(blockLight) / 15.h, light);
        illumination = sqrt(ambient + lampContribution(block, 1.h, lamp, 0.h, half(skyLight) / 15.h * half(light.sunlight.w)));
    }
    illumination *= dirShade * aoFactor;
    uint styleFace = styleId | (face << 16u) | (skyLight << 20u);

    for (uint corner = 0; corner < 4; ++corner) {
        uint2 bits = uint2(corner >> 1u, corner & 1u);
        float3 point = distantCorner(baseRel, face, bits, w, h, scale, insetBlocks, sideInset);
        bool2 flipped = bool2(face == 2u || face == 5u, face > 1u);
        float2 uv = select(float2(bits), 1.f - float2(bits), flipped) * float2(w, h);
        float4 clip = frame.clip * float4(point, 1);
        if (frame.settings.y != 0.f) clip.z = distantDepth(clip, frame.transform);
        DistantPixel pixel = {clip, uv, point, tintColor, illumination, styleFace};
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

fragment half4 shadeDistant(DistantPixel input [[stage_in]], constant DistantFrame &frame [[buffer(0)]],
                            device const DistantFace *faces [[buffer(1)]],
                            device const DistantStyleMeta *styles [[buffer(2)]],
                            depth2d<float> mountains [[texture(16), function_constant(mountainShadows)]],
                            constant Environment &light [[buffer(5)]],
                            texture2d<half> atlas [[texture(0)]], texture2d<uint, access::read> mask [[texture(1)]],
                            texture2d<half> waves [[texture(2)]],
                            texture2d<half> cloudLayers [[texture(7)]], texture2d<half> cloudShade [[texture(8)]],
                            texture2d<half> panorama [[texture(6), function_constant(customTexture)]]) {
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

    float farFog = saturate((distance - frame.ranges.x) / max(frame.ranges.y - frame.ranges.x, 0.0001f));
    float midFog = 0.f;
    if (frame.ranges.w > frame.ranges.z) {
        float midDist = max(0.f, distance - frame.ranges.z);
        float rainBoost = 1.f + 0.85f * light.weather.x;
        float depthScale = clamp((frame.ranges.w - frame.ranges.z) * 0.28f, 220.f, 480.f);
        midFog = (1.f - exp(-midDist * rainBoost * light.look.sky.y / depthScale)) * 0.78f;
    }
    float rangeFog = saturate(max(farFog, midFog) * frame.fog.a);
    float3 fallbackHaze = frame.fog.rgb * frame.fog.rgb;
    bool physicalAir = atmospheric && light.haze.w != 0.f && !light.settings.x;
    float3 horizonHaze = fallbackHaze;
    if (light.haze.w && !light.settings.x && rangeFog > 0.001f) {
        float alignment = dot(input.relative / distance, light.sun.xyz);
        float3 horizon = skyLight(0.f, alignment, light);
        if (customTexture) horizon = daylightSky(input.relative / distance, light, panorama);
        horizonHaze = mix(fallbackHaze, horizon, smoothstep(0.f, 1.f, rangeFog) * light.sun.w);
    }
    float skylight = float(skyBits) / 15.f;
    float illumination = projectClouds ? cloudLight(point, skylight, light, cloudShade) : 1.f;
    if (mountainShadows) illumination *= 1.f - 0.49f * mountainCover(input.relative, light, mountains, 0.f) * skylight;

    if (surface) {
        float3 base = waterBase(input.tint * input.light, light);
        float2 change = swell(point.xz, frame.settings.z, waves) * (0.11f * (1.f - smoothstep(192.f, 512.f, distance)));
        float3 waterColor = openWater(point, input.relative / distance, base, skylight, change, light, panorama, cloudLayers) * illumination;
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
    float2 localUv = clamp(fract(max(input.uv, 0.f)), 0.5f / 16.f, 15.5f / 16.f);
    float2 uv = (tileOrigin + localUv) * tileScale;
    float2 gradX = dfdx(input.uv) * tileScale;
    float2 gradY = dfdy(input.uv) * tileScale;

    half4 color = atlas.sample(tiles, uv, gradient2d(gradX, gradY));
    bool cutout = (fFlags & 8u) != 0u;
    bool translucent = (fFlags & 16u) != 0u;
    bool emissive = (fFlags & 64u) != 0u;
    bool hasOverlay = (fFlags & 512u) != 0u;
    uint tintKind = fFlags & 7u;

    if (translucent || cutout) {
        half4 mip0 = atlas.sample(tiles, uv, level(0.f));
        if ((translucent && mip0.a <= 0.01h) || (!translucent && cutout && mip0.a <= 0.1h)) discard_fragment();
    }
    if (!translucent) color.a = 1.h;

    if (hasOverlay) {
        uint ovTile = styles[styleId].overlayTile;
        float2 ovOrigin = float2(ovTile & 63u, ovTile >> 6u);
        float2 ovUv = (ovOrigin + localUv) * tileScale;
        half4 ov = atlas.sample(tiles, ovUv, gradient2d(gradX, gradY));
        color.rgb = mix(color.rgb, ov.rgb * input.tint, ov.a);
    } else if (tintKind != 0u) {
        color.rgb *= input.tint;
    }

    half3 albedo = color.rgb;
    color.rgb *= input.light;
    if (light.settings.x) return color;

    float3 lit = float3(color.rgb * color.rgb) * illumination;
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
