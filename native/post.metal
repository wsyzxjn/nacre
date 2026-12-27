struct Resolve {
    float4x4 reprojection;
    float4x4 inverse;
    float4x4 cloudReprojection;
    float4x4 shadeMap;
    float3x3 cloudMap, fogMap, glowMap;
    float4 size;
    float4 sun;
    float4 color, effects;
    float2 water, wind;
    float4 cloud, solar, white;
    float4 eyeTime, weather, waterTint, tone;
};

struct ScreenPosition {
    float4 position [[position]];
    float2 uv;
};

vertex ScreenPosition screen(uint index [[vertex_id]]) {
    float2 point = float2(index == 1 ? 3 : -1, index == 2 ? 3 : -1);
    return {float4(point, 0, 1), point * float2(0.5f, -0.5f) + 0.5f};
}

constexpr sampler smoothEdge(coord::normalized, address::clamp_to_edge, filter::linear);

struct TerrainSample {
    half4 color [[color(0)]];
    float depth [[depth(any)]];
    half4 geometry [[color(1), function_constant(writeGuides)]];
    half4 albedo [[color(2), function_constant(writeGuides)]];
    half4 receiver [[color(3), function_constant(dynamicLight)]];
};
fragment TerrainSample restoreTerrain(ScreenPosition input [[stage_in]], texture2d<half, access::read> color [[texture(0)]],
                                      depth2d<float, access::read> depth [[texture(1)]],
                                      texture2d<half, access::read> geometry [[texture(9), function_constant(writeGuides)]],
                                      texture2d<half, access::read> albedo [[texture(10), function_constant(writeGuides)]],
                                      texture2d<half, access::read> receiver [[texture(8), function_constant(dynamicLight)]]) {
    uint2 pixel = uint2(input.position.xy);
    TerrainSample r = {};
    r.color = color.read(pixel);
    r.depth = depth.read(pixel);
    if (writeGuides) {
        r.geometry = geometry.read(pixel);
        r.albedo = albedo.read(pixel);
    }
    if (dynamicLight) r.receiver = receiver.read(pixel);
    return r;
}

struct LightFrame {
    float4x4 previous;
    float4 offset;
    float4 sampling;
    // y: 1 for a light change, 2 after a field edit, 3 for a moving emitter.
    // z: flags, see below.
    uint4 progress;
    // The surroundings of blocks that have just changed, where the shadows of lamps have to follow at once.
    float4 changedLow, changedHigh;
};

constant bool indirectLight = (effects & Feature::indirectLight) != 0;
constant bool nativeSvgf = multiBounce && !photo && !denoiseRays;
constant bool bounceHistory = indirectLight && !denoiseRays && !nativeSvgf;
constant bool readHistory = bounceHistory || nativeSvgf;
constant bool readGuides = multiBounce || glossy || blockShadowing;
constant bool needsLightmap = dynamicLight || blockLights || blockShadowing;
constant bool compositeAlbedo = multiBounce || glossy || (dynamicLight && writeGuides);
constant bool castShadows = (effects & Feature::entityShadows) != 0;
// For traceLight, whether there is a history of the bounced light and whether to include the shadows of entities.
constant uint pastBounce = 1u, withCasts = 2u;
// For applyLight, what belongs to this frame and not to that of the last trace.
constant uint freshMirrors = 1u, freshCasts = 2u, directLight = 4u;

struct LightSamples {
    half4 depthBounce [[color(0)]];
    half4 shadowDirect [[color(1)]];
    half4 svgfGeo [[color(2), function_constant(nativeSvgf)]];
    half2 svgfMoments [[color(3), function_constant(nativeSvgf)]];
};

inline float3 positionAt(float2 uv, float depth, constant View &view) {
    float4 near = view.inverse * float4(uv * float2(2, -2) + float2(-1, 1), depth, 1);
    return near.xyz / max(1.e-6f, near.w);
}

inline bool matchesTerrain(half signedDistance, float distance) {
    float recorded = abs(float(signedDistance));
    return recorded > 0.f && abs(recorded - distance) < 0.005f + distance * 0.001f;
}

inline float3 derivativeAt(float2 uv, float2 step, float3 point, depth2d<float> depth, constant View &view) {
    float3 left = point - positionAt(uv - step, depth.sample(texel, uv - step, level(0)), view);
    float3 right = positionAt(uv + step, depth.sample(texel, uv + step, level(0)), view) - point;
    return dot(left, left) < dot(right, right) ? left : right;
}

inline float3 accumulateBounce(float3 incoming, float3 point, constant LightFrame &frame, texture2d<half> history) {
    if (photo && frame.progress.x <= 1u) return incoming;
    if (!frame.offset.w) return incoming;
    float3 relative = point + frame.offset.xyz;
    float4 projected = frame.previous * float4(relative, 1.f);
    if (projected.w <= 0.f || any(abs(projected.xy) >= projected.w)) return incoming;
    float2 prior = projected.xy / projected.w * float2(0.5f, -0.5f) + 0.5f;
    float distance = projected.w;
    float tolerance = 0.009f * distance + 0.015f;
    half4 center = history.sample(texel, prior, level(0));
    if (abs(float(center.r) - distance) >= tolerance) return incoming;
    if (photo) return mix(float3(center.gba), incoming, 1.f / float(frame.progress.x));
    half4 sum = half4(center.gba, 1.h) * 4.h;
    constexpr int2 offsets[] = {int2(-1,0), int2(1,0), int2(0,-1), int2(0,1)};
    for (uint index = 0; index < 4; ++index) {
        half4 nearby = history.sample(texel, prior, level(0), offsets[index]);
        if (abs(float(nearby.r) - distance) < tolerance) sum += half4(nearby.gba, 1.h);
    }
    return mix(incoming, float3(sum.rgb / sum.a), 0.90f);
}

fragment half4 probeLamp(ScreenPosition input [[stage_in]], instance_acceleration_structure scene [[buffer(1)]],
                         Table table [[buffer(4)]], constant Environment &light [[buffer(5)]],
                         constant LocalLights &sources [[buffer(6)]], texture3d<half, access::read> cells [[texture(12)]]) {
    int2 index = int2(input.position.xy);
    int3 cell = int3(light.fieldOrigin.xyz) + coreInset + int3(index.x % coreSide, index.y, index.x / coreSide);
    if (cellType(cells.read(fieldPlace(cell))) == 1u) return 0.h;
    float3 origin = float3(cell) + 0.5f;
    float3 illumination = 0;
    uint visible = 0;
    for (uint sourceIndex = 0; sourceIndex < sources.count; ++sourceIndex) {
        LocalSource source = sources.sources[sourceIndex];
        float3 delta = source.position.xyz - origin;
        float distance = length(delta);
        if (distance >= source.position.w) continue;
        float3 direction = delta / max(0.0001f, distance);
        float3 visibility = localVisibility(origin, direction, distance, 0.f, float2(index), scene, table, light, cells, false,
                                            (light.surface.y & Feature::coloredBlocks) != 0);
        if (any(visibility > 0.f)) visible |= 1u << sourceIndex;
        float3 energy = source.color.rgb * visibility * localLevel(delta, source.position.w);
        illumination = max(illumination, energy * energy * 0.57f);
    }
    return half4(half3(sqrt(saturate(illumination))), half(visible) / 255.h);
}

struct ProbeParams {
    float4 prevOrigin, camera;
    uint4 flags;
};

inline void clearProbe(texture2d<half, access::write> probes, texture2d<half, access::write> moments, uint2 tile, uint lane) {
    for (uint idx = lane; idx < 36u; idx += 32u) {
        uint2 pos = tile + uint2(idx % 6u, idx / 6u);
        probes.write(half4(0.h), pos);
        moments.write(half4(0.h), pos);
    }
}

kernel void probeLight(constant ProbeParams &params [[buffer(0)]],
                       instance_acceleration_structure scene [[buffer(1)]],
                       device const Geometry *bases [[buffer(3)]], Table table [[buffer(4)]],
                       constant Environment &light [[buffer(5)]],
                       constant LocalLights &sources [[buffer(6)]],
                       texture2d<half> atlas [[texture(0)]], depth2d<float> shadows [[texture(3)]],
                       texture2d<half> lightmap [[texture(4)]],
                       texture3d<half> field [[texture(11)]], texture3d<half, access::read> cells [[texture(12)]],
                       texture2d<half> prevProbes [[texture(17)]], texture2d<half> prevMoments [[texture(18)]],
                       texture2d<half> lamps [[texture(19)]],
                       texture2d<half, access::write> outProbes [[texture(20)]],
                       texture2d<half, access::write> outMoments [[texture(21)]],
                       uint2 group [[threadgroup_position_in_grid]], uint lane [[thread_index_in_threadgroup]]) {
    constexpr uint side = coreSide / 2;
    uint3 probeIdx = uint3(group.x % side, group.y, group.x / side);
    int3 cell = int3(light.fieldOrigin.xyz) + coreInset + int3(probeIdx) * 2;
    uint2 tileBase = uint2((probeIdx.x + probeIdx.z * side) * 6u, probeIdx.y * 6u);
    bool solid = cellType(cells.read(fieldPlace(cell))) == 1u;
    if (solid) return clearProbe(outProbes, outMoments, tileBase, lane);
    float3 origin = float3(cell) + 0.5f;
    float axisY = 1.f - 2.f * (float(lane) + 0.5f) / 32.f;
    float ringRadius = sqrt(max(0.f, 1.f - axisY * axisY));
    float azimuth = float(lane) * 2.39996323f + float((probeIdx.x * 7u + probeIdx.y * 13u + probeIdx.z * 23u) & 15u) * 0.392699f;
    float3 direction = float3(cos(azimuth) * ringRadius, axisY, sin(azimuth) * ringRadius);
    intersector<triangle_data, instancing> tracer;
    tracer.assume_geometry_type(geometry_type::triangle);
    auto hit = tracer.intersect(ray(origin, direction, 0.01f, 48.f), scene, 255, table);
    bool hitAny = hit.type != intersection_type::none;
    bool backface = hitAny && hit.geometry_id == 0u && !hit.triangle_front_facing;
    uint backCount = simd_sum(uint(backface));
    if (backCount >= 8u) return clearProbe(outProbes, outMoments, tileBase, lane);
    float hitDist = 3.6f;
    float3 rayRad = 0.f;
    float raySky = 0.f;
    if (!hitAny) {
        raySky = float(direction.y > 0.f);
        if (direction.y > 0.f && light.haze.w) {
            float3 skyVal = skyLight(direction.y, clamp(dot(direction, light.sun.xyz), -1.f, 1.f), light)
                          * (0.08f + 0.66f * light.sun.w);
            if (light.surface.z & Field::glass)
                skyVal *= throughMedia(origin, direction, 48.f, light, cells, false);
            rayRad = skyVal;
        }
    } else if (backface) {
        hitDist = min(3.6f, max(0.05f, hit.distance * 0.2f));
    } else {
        hitDist = min(3.6f, max(0.05f, hit.distance));
        auto vertices = bases[hit.instance_id].layer[hit.geometry_id];
        auto base = vertices + 4u * (hit.primitive_id / 2u);
        float3 hitNormal = facingNormal(base, hit.primitive_id, direction);
        float3 hitPos = origin + direction * hit.distance + hitNormal * 0.015f;
        Surface surf = interpolate(vertices, hit.primitive_id, hit.triangle_barycentric_coord);
        float3 pigment = float3(atlas.sample(texel, surf.uv, level(0)).rgb * surf.tint);
        float3 lighting = float3(lightmap.sample(lightSampler, float2(surf.lightUV), level(0)).rgb);
        half4 lamp = blockLight(hitPos, hitNormal, light, field);
        float3 irradiance = lighting * lighting * mix(float3(1.f), float3(coloredLamp(lamp)), saturate(float(lamp.w) * 2.f));
        if (params.flags.y && sources.count)
            irradiance += bounceLamps(lamps, hitPos, hitNormal, light);
        uint material = (base[0].light >> 19) & 31u;
        if (material == 5u) irradiance = max(irradiance, float3(light.look.material.w));
        irradiance += beamIrradiance(skyBeam(light), hitPos, hitNormal, hitPos - params.camera.xyz + hitNormal * 0.085f, params.flags.z,
                                     0.015f, 48.f, scene, table, light, cells, shadows);
        if (params.flags.x) {
            float4 prev = gatherProbesAt(prevProbes, prevMoments, cells, hitPos, hitNormal, direction, params.prevOrigin, light.fieldOrigin);
            irradiance += 0.58f * prev.rgb;
        }
        float3 media = throughMedia(origin, direction, hit.distance, light, cells, false);
        rayRad = pigment * pigment * irradiance * media * (1.f - 0.6f * smoothstep(1.f, 12.f, hit.distance));
    }
    threadgroup float4 rayRadSky[32];
    threadgroup float4 rayDirDist[32];
    rayRadSky[lane] = float4(rayRad, raySky);
    rayDirDist[lane] = float4(direction, hitDist);
    threadgroup_barrier(mem_flags::mem_threadgroup);
    threadgroup half4 tileIrr[6][6];
    threadgroup half2 tileMom[6][6];
    if (lane < 16u) {
        uint texX = lane & 3u, texY = lane >> 2u;
        float3 texDir = octDecode((float2(float(texX), float(texY)) + 0.5f) / 4.f * 2.f - 1.f);
        float4 sum = 0.f;
        float sumW = 0.f;
        for (uint rayIdx = 0; rayIdx < 32u; ++rayIdx) {
            float weight = max(0.f, dot(texDir, rayDirDist[rayIdx].xyz));
            sum += rayRadSky[rayIdx] * weight;
            sumW += weight;
        }
        tileIrr[texY + 1u][texX + 1u] = half4(sum / max(sumW, 1.e-4f));
    } else {
        uint localIdx = lane - 16u;
        uint texX = localIdx & 3u, texY = localIdx >> 2u;
        float3 texDir = octDecode((float2(float(texX), float(texY)) + 0.5f) / 4.f * 2.f - 1.f);
        float sumD = 0.f, sumD2 = 0.f, sumW = 0.f;
        for (uint rayIdx = 0; rayIdx < 32u; ++rayIdx) {
            float4 dirDist = rayDirDist[rayIdx];
            float weight = powr(max(0.f, dot(texDir, dirDist.xyz)), 16.f);
            sumD += dirDist.w * weight;
            sumD2 += dirDist.w * dirDist.w * weight;
            sumW += weight;
        }
        float invW = 1.f / max(sumW, 1.e-4f);
        tileMom[texY + 1u][texX + 1u] = half2(half(sumD * invW), half(sumD2 * invW));
    }
    threadgroup_barrier(mem_flags::mem_threadgroup);
    if (lane < 4u) {
        uint edge = lane;
        tileIrr[0u][edge + 1u] = tileIrr[1u][4u - edge];
        tileMom[0u][edge + 1u] = tileMom[1u][4u - edge];
        tileIrr[5u][edge + 1u] = tileIrr[4u][4u - edge];
        tileMom[5u][edge + 1u] = tileMom[4u][4u - edge];
        tileIrr[edge + 1u][0u] = tileIrr[4u - edge][1u];
        tileMom[edge + 1u][0u] = tileMom[4u - edge][1u];
        tileIrr[edge + 1u][5u] = tileIrr[4u - edge][4u];
        tileMom[edge + 1u][5u] = tileMom[4u - edge][4u];
    } else if (lane == 4u) {
        tileIrr[0u][0u] = tileIrr[4u][4u]; tileMom[0u][0u] = tileMom[4u][4u];
        tileIrr[5u][0u] = tileIrr[1u][4u]; tileMom[5u][0u] = tileMom[1u][4u];
        tileIrr[0u][5u] = tileIrr[4u][1u]; tileMom[0u][5u] = tileMom[4u][1u];
        tileIrr[5u][5u] = tileIrr[1u][1u]; tileMom[5u][5u] = tileMom[1u][1u];
    }
    threadgroup_barrier(mem_flags::mem_threadgroup);
    for (uint idx = lane; idx < 36u; idx += 32u) {
        uint localX = idx % 6u, localY = idx / 6u;
        uint2 pos = tileBase + uint2(localX, localY);
        outProbes.write(tileIrr[localY][localX], pos);
        outMoments.write(half4(tileMom[localY][localX], 0.h, 1.h), pos);
    }
}

template<class T> inline T svgfLuma(vec<T, 3> color) {
    return dot(color, vec<T, 3>(0.2126f, 0.7152f, 0.0722f));
}

inline half svgfWeight(half cosine, half depthGap, half lumaGap) {
    half facing = saturate((cosine - 0.85h) * 6.6667h);
    return (facing * facing) * (1.h / (1.h + depthGap * depthGap)) * (1.h / (1.h + lumaGap * lumaGap));
}

inline float sourceWeight(uint source) {
    float level = max(float(source / sourceLevel) - 1.f, 0.5f) / 15.f;
    float brightness = level / (4.f - 3.f * level);
    return brightness * brightness;
}

// Lamps that touch are one large light, like a lake of lava. This picks a part of it, starting from the one closest to a cell.
// Going on along the side that faces the cell, each lamp counts for about 0.6 times as much as the one before.
inline int3 partOfLight(int3 lamp, uint2 own, int3 cell, uint side, uint3 random, texture3d<uint, access::read> sources) {
    int3 first = lamp;
    for (uint turn = 1; turn < 3; ++turn) {
        uint axis = (side / 2u + turn) % 3u;
        bool level = lamp[axis] == cell[axis];
        // The nearest lamp has as many steps on both sides only if it is level with the cell.
        float reach = log(max(float(random[turn]), 1.f) * (1.f / 4294967296.f)) * (1.f / log(0.6f)) + (level ? 0.4368f : 0.f);
        uint way = axis * 2u + ((level ? (random.x >> turn) & 1u : lamp[axis] > cell[axis]) ? 0u : 1u);
        if (!lampsBeside(own.y, way)) way ^= 1u;
        // Past the end it starts again, which leaves the shares of the others as they are.
        int steps = min(int(reach), 15) % int(lampsBeside(own.y, way) + 1u);
        if (!steps) continue;
        lamp += neighborCells[way] * steps;
        own = sources.read(fieldPlace(lamp)).rg;
    }
    // Some parts are covered.
    return (own.x >> (sourceBits + side)) & 1u ? lamp : first;
}

// Whether one of the lamps whose light arrives at a point is in sight of it. Negative where no lamp is known.
inline float blockVisibility(float3 origin, float3 normal, float3 world, float2 pixel, float phase, constant Environment &light,
                             texture3d<uint, access::read> sources, instance_acceleration_structure scene, Table table) {
    auto mixed = [](uint3 h) {
        h.x += h.y * h.z; h.y += h.z * h.x; h.z += h.x * h.y;
        return h;
    };
    uint3 h = mixed(uint3(uint2(pixel), uint(phase)) * 1664525u + 1013904223u);
    h = mixed(h ^ (h >> 16u));
    uint h4 = (h.x ^ (h.y * 0x9e3779b9u)) * 747796405u + 2891336453u;
    h4 = ((h4 >> ((h4 >> 28u) + 4u)) ^ h4) * 277803737u;
    h4 ^= h4 >> 22u;
    float4 random = float4(h.x, h.y, h.z, h4) * (1.f / 4294967296.f);
    // Picks one of the cells around the point as often as an interpolation between them would weigh it.
    h = mixed(h ^ (h >> 16u));
    float3 receiver = world + normal * 0.47f;
    auto inside = [&](int3 cell) {
        int3 index = cell - int3(light.fieldOrigin.xyz);
        return all(index >= 0) && all(index < fieldSize);
    };
    auto known = [&](int3 cell) { return inside(cell) ? unpackSources(sources.read(fieldPlace(cell)).rg) : 0u; };
    int3 low = int3(floor(receiver - 0.5f)), cell = int3(floor(receiver - 0.5f + float3(h) * (1.f / 4294967296.f)));
    uint3 lamps = known(cell);
    if (!lamps.x) lamps = known(cell = int3(floor(receiver)));
    // Smooth light still reaches into the corners of the cells beyond.
    for (int index = 0; !lamps.x && index < 8; ++index) lamps = known(cell = low + ((int3(index) >> int3(0, 1, 2)) & 1));
    if (!lamps.x) return -1.f;
    // Those that touch a brighter one are a part of the same light.
    auto touch = [](uint one, uint other) {
        int3 apart = abs(sourceOffset(one) - sourceOffset(other));
        return apart.x + apart.y + apart.z <= 1;
    };
    float3 weights = float3(sourceWeight(lamps.x), sourceWeight(lamps.y), sourceWeight(lamps.z));
    if (!lamps.y || touch(lamps.x, lamps.y)) weights.y = 0.f;
    if (!lamps.z || touch(lamps.x, lamps.z) || touch(lamps.y, lamps.z)) weights.z = 0.f;
    float target = random.x * (weights.x + weights.y + weights.z);
    uint choice = 0u;
    while (choice < 2u && target >= weights[choice]) target -= weights[choice++];
    if (weights[choice] <= 0.f) choice = 0u;
    float share = weights[choice] > 0.f ? target / weights[choice] : 0.5f;
    int3 lamp = cell + sourceOffset(lamps[choice]);
    // When the volume moves on, the light of a lamp stays for a while after the lamp itself has left.
    uint2 own = inside(lamp) ? sources.read(fieldPlace(lamp)).rg : 0u;
    if (!lampItself(own.x)) own = uint2(63u << sourceBits | 2u << sourceSize, 0u);
    float3 relative = origin - (float3(lamp) + 0.5f);
    uint3 sides = uint3(0, 2, 4) + uint3(relative < 0.f), open = (uint3(own.x) >> (sourceBits + sides)) & 1u;
    float3 facing = float3(open) * (abs(relative) - 0.5f);
    uint front = facing.x >= max(facing.y, facing.z) ? 0u : facing.y >= facing.z ? 1u : 2u;
    if (facing[front] > 0.f) {
        int3 part = partOfLight(lamp, own, cell, sides[front], mixed(h ^ (h >> 16u)), sources);
        if (any(part != lamp)) {
            relative -= float3(part - lamp);
            open = uint3(uint3(0, 1, 2) == front);
        }
    }
    float3 gap = abs(relative) - 0.5f;
    if (all(gap < 0.01f)) return 1.f;
    float radius = float(((own.x >> sourceSize) & 7u) + 1u) / 24.f;
    float3 offset = (2.f * random.yzw - 1.f) * radius - relative;
    float3 entry = gap / max(abs(offset), 1.e-6f);
    uint axis = entry.x >= entry.y && entry.x >= entry.z ? 0u : entry.y >= entry.z ? 1u : 2u;
    float fraction = entry[axis];
    if (!open[axis]) {
        float3 squared = dot(relative, relative) + 0.25f - abs(relative);
        facing = float3(open) * max(gap, 0.f) * rsqrt(max(squared, 1.e-8f));
        float sum = facing.x + facing.y + facing.z;
        if (sum <= 0.f) return 0.f;
        float pick = min(share, 1.f) * sum;
        axis = pick <= facing.x ? 0u : pick <= facing.x + facing.y ? 1u : 2u;
        offset[axis] = copysign(0.5f, relative[axis]) - relative[axis];
        fraction = 1.f;
    }
    float span = length(offset);
    float reach = span * fraction - 0.02f;
    if (reach <= 0.03f) return 1.f;
    return float(!obstructed(ray(origin, offset / span, 0.01f, reach), scene, table));
}

// How much each of the four samples around a place counts, by how close it is and how well its depth matches. The depths are
// shares of the range.
inline half4 surfaceShares(half4 depths, float2 position, float eyeDepth) {
    half2 far = half2(fract(position - 0.5f));
    half4 weights = half4(1.h - far.x, far.x, far.x, 1.h - far.x) * half4(far.y, far.y, 1.h - far.y, 1.h - far.y);
    half4 gap = half4(abs(float4(depths) * float(Lamps::reach) - eyeDepth) / (0.025f * eyeDepth + 0.02f)), square = gap * gap;
    weights = select(weights / (1.h + min(square, 100.h) * min(square, 100.h)), half4(0.h), depths <= 0.h);
    half total = dot(weights, half4(1.h));
    if (total > 1.e-3h) return weights / total;
    half4 closest = half4(gap == min(min(gap.x, gap.y), min(gap.z, gap.w)));
    return closest / dot(closest, half4(1.h));
}

// The passes for the shadows of placed lamps only look at the blocks of 8 × 8 pixels that their light gets to. What they share
// with the last frame begins with the size of a dispatch over the list of these blocks and the last frame with a shadow in any of
// them. That is there twice, for frames that take turns. After the size of the grid follow, also twice, the last frame in which
// each block was listed and the list itself.
constant uint shadowSeen = 3u, shadowGrid = 8u, shadowBlocks = 10u;

inline float blockShare(half packed, texture2d<half> lightmap) {
    float2 levels = unpackLightLevels(packed);
    if (levels.x <= 0.f) return 0.f;
    half3 lit = sampleLighting(lightmap, levels.x, levels.y);
    half3 dark = sampleLighting(lightmap, 0.f, levels.y);
    return 1.f - float(brightest(dark * dark)) / max(float(brightest(lit * lit)), 1.e-4f);
}

// Smooths the visibility along surfaces. Together with the filter of the texture this spreads each sample over 0.75 pixels. The
// other image tells by how much the shadows darken what the lightmap has lit.
kernel void smoothBlockShadow(constant LightFrame &frame [[buffer(2)]], device const uint *shadowState [[buffer(14)]],
                              constant uint4 &shadowInfo [[buffer(15)]],
                              texture2d<float, access::read> traced [[texture(0)]],
                              texture2d<float, access::write> smooth [[texture(1)]], texture2d<float, access::write> shade [[texture(2)]],
                              texture2d<half> lightmap [[texture(4)]], texture2d<half> geometry [[texture(9)]],
                              uint2 group [[threadgroup_position_in_grid]], uint2 inBlock [[thread_position_in_threadgroup]]) {
    uint across = shadowState[shadowGrid], total = across * shadowState[shadowGrid + 1u];
    device const uint *marks = shadowState + shadowBlocks + 2u * shadowInfo.x * total;
    uint block = marks[total + group.x];
    uint2 gid = uint2(block % across, block / across) * 8u + inBlock;
    int2 limit = int2(smooth.get_width(), smooth.get_height()) - 1, here = int2(gid);
    if (any(here > limit)) return;
    float4 center = traced.read(gid);
    float eyeDepth = center.b * float(Lamps::reach), tolerance = 0.025f * eyeDepth + 0.02f, sum = center.r, weights = 1.f;
    for (int index = 0; center.a > 0.f && index < 9; ++index) {
        int2 offset = int2(index % 3, index / 3) - 1;
        if (all(offset == 0)) continue;
        uint2 beside = uint2(clamp(here + offset, int2(0), limit)), away = beside >> 3u;
        if (marks[away.x + away.y * across] != shadowInfo.y) continue;
        float4 other = traced.read(beside);
        float ratio = abs(other.b * float(Lamps::reach) - eyeDepth) / tolerance;
        float weight = other.b <= 0.f ? 0.f : (any(offset == 0) ? 0.324f : 0.105f) / (1.f + ratio * ratio * ratio * ratio);
        sum += other.r * weight;
        weights += weight;
    }
    float visible = mix(1.f, sum / weights, center.a);
    half3 share = 1.h;
    if (visible < 0.998f) {
        float2 uv = (floor((float2(gid) + 0.5f) / float2(limit + 1) / frame.sampling.xy) + 0.5f) * frame.sampling.xy;
        float2 levels = unpackLightLevels(geometry.sample(texel, uv, level(0)).z);
        float sky = otherWorld ? 0.f : levels.y;
        half3 lit = sampleLighting(lightmap, levels.x, sky), dark = sampleLighting(lightmap, 0.f, sky);
        half3 full = lit * lit, ambient = dark * dark;
        share = sqrt(saturate((ambient + half(visible) * max(full - ambient, 0.h)) / max(full, half3(1.e-4h))));
    }
    smooth.write(float4(visible, center.b, 0.f, 0.f), gid);
    shade.write(float4(float3(share), 1.f), gid);
}

// Clears the blocks that only the last frame has written.
kernel void clearBlockShadow(device const uint *shadowState [[buffer(14)]], constant uint4 &shadowInfo [[buffer(15)]],
                             texture2d<float, access::write> smooth [[texture(1)]],
                             uint2 group [[threadgroup_position_in_grid]], uint2 inBlock [[thread_position_in_threadgroup]]) {
    uint across = shadowState[shadowGrid], total = across * shadowState[shadowGrid + 1u];
    uint block = shadowState[shadowBlocks + (3u - 2u * shadowInfo.x) * total + group.x];
    if (shadowState[shadowBlocks + 2u * shadowInfo.x * total + block] == shadowInfo.y) return;
    uint2 gid = uint2(block % across, block / across) * 8u + inBlock;
    if (gid.x < smooth.get_width() && gid.y < smooth.get_height()) smooth.write(float4(1.f, 0.f, 0.f, 0.f), gid);
}

kernel void traceBlockShadow(constant View &view [[buffer(0)]],
                             instance_acceleration_structure scene [[buffer(1)]],
                             constant LightFrame &frame [[buffer(2)]],
                             Table table [[buffer(4)]], constant Environment &light [[buffer(5)]],
                             device atomic_uint *shadowState [[buffer(14)]],
                             constant uint4 &shadowInfo [[buffer(15)]],
                             depth2d<float> depth [[texture(1)]],
                             texture2d<half> lightmap [[texture(4)]],
                             texture2d<half> geometry [[texture(9)]],
                             texture3d<uint, access::read> sources [[texture(11)]],
                             texture2d<float, access::read> prevShadow [[texture(23)]],
                             texture2d<float, access::write> outShadow [[texture(24)]],
                             uint2 group [[threadgroup_position_in_grid]], uint2 inBlock [[thread_position_in_threadgroup]]) {
    uint width = outShadow.get_width(), height = outShadow.get_height();
    auto state = [&](uint place) { return atomic_load_explicit(&shadowState[place], memory_order_relaxed); };
    uint across = state(shadowGrid), blocks = across * state(shadowGrid + 1u);
    uint entry = state(shadowBlocks + (2u * shadowInfo.x + 1u) * blocks + group.x);
    uint2 block = uint2(entry % across, entry / across), gid = block * 8u + inBlock;
    if (gid.x >= width || gid.y >= height) return;
    float2 pixelPos = float2(gid) + 0.5f;
    float2 inputUv = pixelPos / float2(width, height);
    float2 texelSize = frame.sampling.xy;
    float2 uv = (floor(inputUv / texelSize) + 0.5f) * texelSize;
    float sample = depth.sample(texel, uv, level(0));
    float4 projected = view.inverse * float4(uv * float2(2, -2) + float2(-1, 1), sample, 1);
    float eyeDepth = 1.f / max(projected.w, 1.e-6f);
    float3 point = projected.xyz * eyeDepth;
    float distance = length(point);
    float shown = lampRange(point);
    if (sample <= 0.f || shown <= 0.f) {
        outShadow.write(float4(1.f, 0.f, 0.f, 0.f), gid);
        return;
    }
    shown = max(shown, 1.f / 65535.f);
    float depthNorm = clamp(eyeDepth / float(Lamps::reach), 1.f / 65535.f, 1.f);
    half4 surface = geometry.sample(texel, uv, level(0));
    if (!matchesTerrain(surface.w, distance) || surface.z < 16.h || surface.z >= emissiveLevels
        || blockShare(surface.z, lightmap) <= 0.02f) {
        outShadow.write(float4(1.f, 0.f, depthNorm, 0.f), gid);
        return;
    }
    float3 normal = octDecode(float2(surface.xy));
    if (dot(normal, point) > 0.f) normal = -normal;
    float3 origin = view.eyeTime.xyz + point + normal * 0.008f;
    float prior = 0.f, length = 0.f, total = 0.f;
    if (shadowInfo.z != 0u && !(photo && frame.progress.x <= 1u)) {
        float4 prevClip = frame.previous * float4(point + frame.offset.xyz, 1.f);
        if (prevClip.w > 0.f && all(abs(prevClip.xy) < prevClip.w)) {
            float2 position = (prevClip.xy / prevClip.w * float2(0.5f, -0.5f) + 0.5f + inputUv - uv)
                            * float2(width, height) - 0.5f;
            int2 base = int2(floor(position));
            float2 fraction = position - float2(base);
            float tolerance = 0.022f * prevClip.w + 0.035f;
            for (int dy = 0; dy <= 1; ++dy) {
                for (int dx = 0; dx <= 1; ++dx) {
                    float weight = (dx ? fraction.x : 1.f - fraction.x) * (dy ? fraction.y : 1.f - fraction.y);
                    int2 tap = base + int2(dx, dy);
                    if (weight < 1.e-3f || any(uint2(tap) >= uint2(width, height))) continue;
                    uint2 before = uint2(tap) >> 3u;
                    if (state(shadowBlocks + 2u * (shadowInfo.x ^ 1u) * blocks + before.x + before.y * across) != shadowInfo.z) continue;
                    float4 past = prevShadow.read(uint2(tap));
                    if (past.a <= 0.f || abs(past.b * float(Lamps::reach) - prevClip.w) >= tolerance) continue;
                    prior += past.r * weight;
                    length += past.g * 256.f * weight;
                    total += weight;
                }
            }
        }
    }
    float past = total > 0.01f ? length / total : 0.f;
    float3 world = view.eyeTime.xyz + point;
    if (all(world > frame.changedLow.xyz) && all(world < frame.changedHigh.xyz)) past = min(past, 1.f);
    uint period = !photo && past >= 12.f ? 4u : 1u;
    bool traced = period == 1u || (((block.x & 1u) * 2u + (block.y & 1u) * 3u + uint(frame.sampling.z)) & 3u) == 0u;
    float4 result = float4(1.f, 0.f, depthNorm, 0.f);
    if (!traced) {
        result = float4(saturate(prior / total), saturate(past / 256.f), depthNorm, shown);
    } else {
        // The next trace may be a few frames away. A place that has just come into view starts with several rays, or its noise
        // would last for that much longer.
        uint rays = photo ? 1u : past < 1.f ? 4u : past < 7.f ? 2u : 1u;
        float phase = floor(frame.sampling.z / float(period)), visible = 0.f, found = 0.f;
        for (uint index = 0; index < rays; ++index) {
            float seen = blockVisibility(origin, normal, world, pixelPos, phase + 256.f * float(index),
                                         light, sources, scene, table);
            if (seen < 0.f) break;
            visible += seen;
            found += 1.f;
        }
        if (found > 0.f) {
            visible /= found;
            float count = total > 0.01f ? min(past + found, photo ? 256.f : 24.f) : found;
            if (total > 0.01f) visible = mix(prior / total, visible, found / count);
            result = float4(saturate(visible), saturate(count / 256.f), depthNorm, shown);
        }
    }
    if (result.r < 0.998f) {
        if (simd_is_first())
            atomic_store_explicit(&shadowState[4u * shadowInfo.x + shadowSeen], shadowInfo.y, memory_order_relaxed);
    }
    outShadow.write(result, gid);
}

fragment LightSamples traceLight(ScreenPosition input [[stage_in]], constant View &view [[buffer(0)]],
                                instance_acceleration_structure scene [[buffer(1)]],
                                constant LightFrame &frame [[buffer(2)]], device const Geometry *bases [[buffer(3)]],
                                Table table [[buffer(4)]], constant Environment &light [[buffer(5)]],
                                primitive_acceleration_structure models [[buffer(7), function_constant(useModels)]],
                                ModelTable modelTable [[buffer(9), function_constant(useModels)]],
                                constant ModelBounds &bounds [[buffer(10), function_constant(useModels)]],
                                depth2d<float> outline [[texture(15), function_constant(useModels)]],
                                device atomic_uint *shadowState [[buffer(13), function_constant(blockShadowing)]],
                                constant uint4 &shadowInfo [[buffer(14), function_constant(blockShadowing)]],
                                constant LocalLights &lights [[buffer(6)]], texture2d<half> atlas [[texture(0)]],
                                depth2d<float> depth [[texture(1)]],
                                texture2d<half> history [[texture(2), function_constant(readHistory)]],
                                texture3d<half> field [[texture(11), function_constant(multiBounce)]],
                                texture3d<half, access::read> cells [[texture(12), function_constant(readMedia)]],
                                texture2d<half> probes [[texture(17), function_constant(cachedBounce)]],
                                texture2d<half> probeMoments [[texture(20), function_constant(cachedBounce)]],
                                texture2d<half> lamps [[texture(19), function_constant(cachedLamps)]],
                                texture2d<half, access::read> prevGeo [[texture(21), function_constant(nativeSvgf)]],
                                texture2d<half, access::read> prevMoments [[texture(22), function_constant(nativeSvgf)]],
                                texture2d<half> geometry [[texture(9), function_constant(readGuides)]],
                                texture2d<half> albedo [[texture(10), function_constant(readGuides)]],
                                depth2d<float> shadows [[texture(3)]], texture2d<half> lightmap [[texture(4)]]) {
    float2 texelSize = frame.sampling.xy;
    float2 uv = (floor(input.uv / texelSize) + 0.5f) * texelSize;
    float sample = depth.sample(texel, uv, level(0));
    float4 projected = view.inverse * float4(uv * float2(2, -2) + float2(-1, 1), sample, 1);
    float eyeDepth = 1.f / max(projected.w, 1.e-6f);
    float3 point = projected.xyz * eyeDepth;
    float distance = length(point);
    bool lampShadows = blockShadowing && shadowInfo.w && lampRange(point) > 0.f;
    if (sample <= 0.f || (distance >= frame.sampling.w && !lampShadows)) return {};
    half4 surface = 0;
    if (readGuides) surface = geometry.sample(texel, uv, level(0));
    bool terrain = readGuides && matchesTerrain(surface.w, distance);
    // The shadows of placed lamps get further than all other light. This lists the blocks for their passes.
    if (lampShadows && terrain && surface.z >= 16.h && surface.z < emissiveLevels && blockShare(surface.z, lightmap) > 0.02f) {
        uint across = atomic_load_explicit(&shadowState[shadowGrid], memory_order_relaxed);
        uint total = across * atomic_load_explicit(&shadowState[shadowGrid + 1u], memory_order_relaxed);
        uint2 at = uint2(input.position.xy) >> 3u;
        uint block = at.x + at.y * across, marks = shadowBlocks + 2u * shadowInfo.x * total;
        if (atomic_load_explicit(&shadowState[marks + block], memory_order_relaxed) != shadowInfo.y
            && atomic_exchange_explicit(&shadowState[marks + block], shadowInfo.y, memory_order_relaxed) != shadowInfo.y) {
            uint next = atomic_fetch_add_explicit(&shadowState[4u * shadowInfo.x], 1u, memory_order_relaxed);
            atomic_store_explicit(&shadowState[marks + total + next], block, memory_order_relaxed);
        }
    }
    if (distance >= frame.sampling.w) return {};
    float3 normal;
    if (terrain) normal = blockShadowing ? octDecode(float2(surface.xy)) : normalize(float3(surface.xyz));
    else {
        float3 axis = cross(derivativeAt(uv, float2(texelSize.x,0), point, depth, view),
                            derivativeAt(uv, float2(0,texelSize.y), point, depth, view));
        if (dot(axis, axis) < 1.e-18f) return {};
        normal = normalize(axis);
    }
    if (dot(normal, point) > 0.f) normal = -normal;
    float3 origin = view.eyeTime.xyz + point + normal * 0.008f;
    float roughness = 0.8f, metal = 0.f;
    if (terrain && distance < 40.f) {
        uint tag = uint(round(albedo.sample(texel, uv, level(0)).w * 255.h));
        roughness = float(tag & 63u) / 63.f;
        metal = float((tag >> 6) & 1u);
    }
    float3 direct = 0, indirect = 0;
    float extra = 0;
    if (dynamicLight && distance < light.localRange)
        direct = directLights(origin, normal, terrain, input.position.xy, lights, scene, table, light, cells, softShadows, blockLights,
                              view.eyeTime.xyz, models, modelTable, useModels && localShadows, terrain ? roughness : 1.f, metal);
    bool dayDir = light.sun.y > 0.015f && light.sunlight.w > 0.01f;
    bool moonDir = light.sun.y < -0.015f && light.moonlight.w > 0.01f;
    if ((useModels || (effects & (Feature::rayShadows | Feature::indirectLight))) && distance < (useModels ? 48.f : 24.f) &&
        light.settings.y > 0.f && (dayDir || moonDir)) {
        float3 lightDir = moonDir ? -light.sun.xyz : light.sun.xyz;
        float3 receiver = (light.light * float4(point + normal * 0.095f, 1)).xyz;
        float visibility = sunlight(shadows, receiver, distance, light.look.lighting.z);
        float cosine = dot(normal, lightDir);
        if ((effects & Feature::rayShadows) && distance < 24.f && cosine > 0.03f && visibility > 0.01f) {
            constexpr float reach = 2.5f;
            intersector<triangle_data, instancing> tracer;
            tracer.assume_geometry_type(geometry_type::triangle);
            auto hit = tracer.intersect(ray(origin, lightDir, 0.01f, reach), scene, 255, table);
            if (hit.type != intersection_type::none) {
                float contact = 1.f - smoothstep(0.25f, reach, hit.distance);
                extra = visibility * contact * (1.f - smoothstep(16.f, 24.f, distance));
                visibility -= extra;
            }
        }
        if (useModels && (frame.progress.z & withCasts) && cosine > 0.03f && visibility > 0.01f) {
            float cast = visibility * modelShadow(point + normal * 0.008f, lightDir, distance, light, outline, models, modelTable, bounds);
            extra += cast;
            visibility -= cast;
        }
        if (dayDir && indirectLight && !multiBounce && distance < 18.f) {
            float strength = (1.f - visibility * smoothstep(0.f, 0.38f, cosine)) * light.sunlight.w
                           * (1.f - smoothstep(12.f, 18.f, distance));
            if (strength > 0.001f) {
                indirect = bounceLight(origin, normal, input.position.xy, frame.sampling.z,
                                       scene, bases, atlas, lightmap, table) * strength;
                if (bounceHistory) indirect = accumulateBounce(indirect, point, frame, history);
            }
        }
    }
    LightSamples output = {};
    if (multiBounce && distance < 24.f) {
        float strength = (1.f - smoothstep(16.f, 24.f, distance)) * 0.28f;
        float3 sumColor = 0.f;
        float2 sumMom = 0.f;
        float sumLen = 0.f;
        float sumW = 0.f;
        bool traced = true;
        uint period = 1u;
        if (nativeSvgf) {
            if (frame.offset.w > 0.5f && (frame.progress.z & pastBounce)) {
                float3 relative = point + frame.offset.xyz;
                float4 prevClip = frame.previous * float4(relative, 1.f);
                if (prevClip.w > 0.f && all(abs(prevClip.xy) < prevClip.w)) {
                    uint width = history.get_width(), height = history.get_height();
                    float2 size = float2(width, height);
                    float2 priorUV = prevClip.xy / prevClip.w * float2(0.5f, -0.5f) + 0.5f;
                    float projDepth = prevClip.w;
                    float2 prevPos = (priorUV + input.uv - uv) * size - 0.5f;
                    int2 base = int2(floor(prevPos));
                    float2 frac = prevPos - float2(base);
                    float tolerance = 0.022f * projDepth + 0.035f;
                    half3 normH = half3(normal);
                    for (int dy = 0; dy <= 1; ++dy) {
                        for (int dx = 0; dx <= 1; ++dx) {
                            float w = (dx ? frac.x : 1.f - frac.x) * (dy ? frac.y : 1.f - frac.y);
                            if (w < 1.e-3f) continue;
                            int2 tap = base + int2(dx, dy);
                            if (any(uint2(tap) >= uint2(width, height))) continue;
                            half4 pg = prevGeo.read(uint2(tap));
                            if (pg.a < 0.5h) continue;
                            if (dot(octDecode(pg.rg * 2.h - 1.h), normH) < 0.85h) continue;
                            half4 prevSample = history.read(uint2(tap));
                            if (abs(float(prevSample.r) - projDepth) >= tolerance) continue;
                            sumColor += float3(prevSample.gba) * w;
                            sumMom += float2(prevMoments.read(uint2(tap)).rg) * w;
                            sumLen += float(pg.b) * 24.f * w;
                            sumW += w;
                        }
                    }
                }
            }
            uint2 block = uint2(input.position.xy) >> 3u;
            if (sumW > 0.01f && frame.progress.w == 0u) {
                if (frame.progress.y == 3u && sumLen >= 2.f * sumW) period = 2u;
                if (frame.progress.y == 0u)
                    period = sumLen >= 12.f * sumW ? 4u : sumLen >= 4.f * sumW ? 2u : 1u;
            }
            uint slot = period == 4u ? (block.x & 1u) * 2u + (block.y & 1u) * 3u : block.x + block.y;
            traced = ((slot + uint(frame.sampling.z)) & (period - 1u)) == 0u;
        }
        if (traced) {
            float phase = floor(frame.sampling.z / float(period));
            indirect = tracePaths(origin, normal, input.position.xy, phase, pathLight ? 5 : 1,
                                  scene, bases, atlas, lightmap, table, light, field, lights, normalize(point), roughness, metal,
                                  probes, probeMoments, cells, lamps, shadows, view.eyeTime.xyz, models, modelTable);
            indirect *= strength;
        }
        if (bounceHistory) indirect = accumulateBounce(indirect, point, frame, history);
        if (nativeSvgf) {
            float rawLuma = svgfLuma(indirect);
            float3 accum = indirect;
            float2 moments = float2(rawLuma, rawLuma * rawLuma);
            float histLen = 1.f;
            if (sumW > 0.01f) {
                float invW = 1.f / sumW;
                if (traced) {
                    histLen = min(sumLen * invW + 1.f, 24.f);
                    float alpha = max(1.f / histLen, 0.05f);
                    if (frame.progress.y != 0u) {
                        histLen = min(histLen, 3.f);
                        alpha = max(alpha, 0.35f);
                    } else if (frame.progress.w != 0u) {
                        histLen = min(histLen, 8.f);
                        alpha = max(alpha, 0.125f);
                    }
                    accum = mix(sumColor * invW, indirect, alpha);
                    moments = mix(sumMom * invW, float2(rawLuma, rawLuma * rawLuma), max(alpha, 0.15f));
                } else {
                    histLen = sumLen * invW;
                    accum = sumColor * invW;
                    moments = sumMom * invW;
                }
            }
            indirect = accum;
            output.svgfGeo = half4(half2(octEncode(normal) * 0.5f + 0.5f), half(saturate(histLen / 24.f)), 1.h);
            output.svgfMoments = half2(moments);
        }
    }
    output.depthBounce = half4(half(eyeDepth), half3(indirect));
    output.shadowDirect = half4(half(extra), half3(direct));
    return output;
}

// Where entities may cast a shadow. A shader that traces rays is slow even for pixels that need none, so this comes first and
// leaves a depth that keeps it away from them.
struct MarkPosition {
    float4 position [[position]];
    float2 uv [[center_no_perspective]];
    float3 place [[center_no_perspective]]; // on the sun map, without what the depth adds
};

struct Mark { float depth [[depth(any)]]; };

vertex MarkPosition markScreen(uint index [[vertex_id]], constant float4x4 &onSunMap [[buffer(0)]]) {
    float2 point = float2(index == 1 ? 3 : -1, index == 2 ? 3 : -1);
    float4 clip = float4(point, 0, 1);
    return {clip, point * float2(0.5f, -0.5f) + 0.5f, (onSunMap * clip).xyw};
}

fragment Mark markCast(MarkPosition input [[stage_in]], constant float4x4 &onSunMap [[buffer(1)]],
                       constant ModelBounds &bounds [[buffer(10)]], depth2d<float> depth [[texture(1)]]) {
    float sample = depth.sample(texel, input.uv, level(0));
    float3 place = input.place + onSunMap[2].xyw * sample;
    return {float(place.z * 48.f > 1.f && shadowed(place.xy / place.z, bounds))};
}

// The shadows of the player and of other entities in the light of the sun or the moon. While the eye moves, so does that of
// the player, and its sharp edges cannot wait like the rest of the light.
fragment half4 traceCast(ScreenPosition input [[stage_in]], constant View &view [[buffer(0)]],
                         constant LightFrame &frame [[buffer(2)]], constant Environment &light [[buffer(5)]],
                         primitive_acceleration_structure models [[buffer(7)]], ModelTable modelTable [[buffer(9)]],
                         constant ModelBounds &bounds [[buffer(10)]], depth2d<float> depth [[texture(1)]],
                         depth2d<float> shadows [[texture(3)]], depth2d<float> outline [[texture(15)]], texture2d<half> geometry [[texture(9), function_constant(readGuides)]]) {
    float2 uv = (floor(input.uv / frame.sampling.xy) + 0.5f) * frame.sampling.xy;
    float sample = depth.sample(texel, uv, level(0));
    float3 point = positionAt(uv, sample, view);
    float distance = length(point);
    half4 surface = 0.h;
    if (readGuides) surface = geometry.sample(texel, uv, level(0));
    float3 normal;
    if (readGuides && matchesTerrain(surface.w, distance)) {
        normal = blockShadowing ? octDecode(float2(surface.xy)) : normalize(float3(surface.xyz));
    } else {
        float3 axis = cross(derivativeAt(uv, float2(frame.sampling.x, 0), point, depth, view),
                            derivativeAt(uv, float2(0, frame.sampling.y), point, depth, view));
        if (dot(axis, axis) < 1.e-18f) return 0.h;
        normal = normalize(axis);
    }
    if (dot(normal, point) > 0.f) normal = -normal;
    float3 direction = light.sun.y < 0.f ? -light.sun.xyz : light.sun.xyz;
    if (dot(normal, direction) <= 0.03f) return 0.h;
    float3 receiver = (light.light * float4(point + normal * 0.095f, 1)).xyz;
    float cast = modelShadow(point + normal * 0.008f, direction, distance, light, outline, models, modelTable, bounds);
    return cast > 0.f ? half4(half(cast * sunlight(shadows, receiver, distance, light.look.lighting.z))) : 0.h;
}

// What smooth and wet surfaces reflect.
struct Mirrored {
    half4 color [[color(0)]]; // and how close it is to the surface: 1 there and 0.5 one block away
    half4 place [[color(1)]]; // of what is reflected, relative to the eye, and how much of the reflection shows
};

constant float skyDistance = 500.f; // and up to 1000 more, by how much of the sky the surface shows

fragment Mirrored traceMirror(ScreenPosition input [[stage_in]], constant View &view [[buffer(0)]],
                           instance_acceleration_structure scene [[buffer(1)]], constant LightFrame &frame [[buffer(2)]],
                           device const Geometry *bases [[buffer(3)]], Table table [[buffer(4)]],
                           constant Environment &light [[buffer(5)]],
                           primitive_acceleration_structure models [[buffer(7), function_constant(useModels)]],
                           device const ModelMaterial *materials [[buffer(8), function_constant(useModels)]],
                           ModelTable modelTable [[buffer(9), function_constant(useModels)]],
                           constant ModelBounds &bounds [[buffer(10), function_constant(useModels)]],
                           texture2d<half> atlas [[texture(0)]], depth2d<float> depth [[texture(1)]],
                           texture2d<half> lightmap [[texture(4)]], texture2d<half> geometry [[texture(9)]],
                           texture2d<half> albedo [[texture(10)]], texture2d<half> source [[texture(18)]]) {
    float2 cell = float2(dfdx(input.uv.x), dfdy(input.uv.y));
    float2 uv = (floor(input.uv / frame.sampling.xy) + 0.5f) * frame.sampling.xy;
    half4 pigment = albedo.sample(texel, uv, level(0));
    uint tag = uint(round(pigment.w * 255.h));
    float roughness = float(tag & 63u) / 63.f, metal = float((tag >> 6) & 1u);
    if (roughness >= 0.58f) return {};
    float sample = depth.sample(texel, uv, level(0));
    float3 point = positionAt(uv, sample, view);
    float distance = length(point);
    if (sample <= 0.f || distance >= 40.f) return {};
    half4 surface = geometry.sample(texel, uv, level(0));
    if (!matchesTerrain(surface.w, distance)) return {};
    float3 normal = blockShadowing ? octDecode(float2(surface.xy)) : normalize(float3(surface.xyz));
    if (dot(normal, point) > 0.f) normal = -normal;
    float3 incident = normalize(point);
    float facing = 1.f - saturate(dot(-incident, normal));
    float puddle = float(surface.w < 0.h);
    float fresnel = mix(mix(0.04f, 0.8f, metal), 1.f, powr(facing, 5.f));
    float amount = (1.f - smoothstep(24.f, 40.f, distance)) * (1.f - smoothstep(0.32f, 0.58f, roughness));
    amount *= (0.56f + 0.18f * puddle) * (fresnel + puddle * 0.12f) * light.look.material.z;
    if (amount < 0.5f / 255.f) return {}; // the target would round it away
    // Each pixel follows the ray through another one of those it covers. Together they also find what is thinner than one of them.
    // The ray starts there if that shows the same face of a block. Behind its edge it could start inside of another one. Where a
    // texture has steep relief, the face is not clear.
    float2 within = fract(floor(input.position.xy) * float2(0.7548776662f, 0.5698402910f)
                        + floor(input.position.yx) * float2(0.5698402910f, 0.7548776662f)) - 0.5f;
    float2 beside = (floor((input.uv + within * cell) / frame.sampling.xy) + 0.5f) * frame.sampling.xy;
    float3 place = positionAt(beside, depth.sample(texel, beside, level(0)), view), face = trunc(normal * 1.05f);
    half4 other = geometry.sample(texel, beside, level(0));
    float3 upright = blockShadowing ? octDecode(float2(other.xy)) : normalize(float3(other.xyz));
    bool same = abs(dot(upright, face)) > 0.95f && abs(dot(place - point, face)) < 0.002f;
    float3 spot = same ? place : point, direction = reflect(normalize(place), normal);
    // One that leaves the face does not meet it again. It starts just in front of the place, not inside of what stands there.
    bool leaves = dot(direction, face) > 0.f;
    float3 origin = view.eyeTime.xyz + spot * (leaves ? 0.9999f : 1.f) + normal * 0.008f;
    Seen seen = traceOptics(ray(origin, direction, leaves ? 0.f : 0.01f, 48.f), view.eyeTime.xyz, scene, bases, atlas, lightmap,
                            table, models, materials, modelTable, bounds, false);
    half4 layers = seen.layers;
    half3 mirror = layers.rgb;
    half brightness = 1.h;
    if (layers.a < 1.h) {
        float3 haze = otherWorld && !light.haze.w ? nonOverworldSky(direction, light, false) : light.haze.rgb * light.haze.rgb;
        float3 overcast = light.haze.w ? mix(haze, skyLight(direction.y, dot(direction, light.sun.xyz), light), light.sun.w) : haze;
        brightness = saturate(2.5h * brightest(source.sample(texel, uv, level(0)).rgb));
        mirror += half3(sqrt(mix(haze, overcast, saturate(direction.y)))) * (brightness * (1.h - layers.a));
    }
    if (layers.a < 0.5h) seen.distance = skyDistance + 1000.f * float(brightness);
    return {half4(mirror, half(max(1.f / (1.f + seen.distance), 1.f / 255.f))),
            half4(half3(spot + direction * seen.distance), half(saturate(amount)))};
}

// Blurs the reflections along one axis of the screen by as much as the surface is rough, first across and then upright. A
// sample counts for the directions it stands for, if they are within the lobe of the pixel. So reflections are sharp where
// something touches the surface and get softer from there on, without any noise.
fragment half4 softenMirror(ScreenPosition input [[stage_in]], constant View &view [[buffer(0)]],
                            constant LightFrame &frame [[buffer(2)]], constant int2 &axis [[buffer(3)]],
                            depth2d<float> depth [[texture(1)]], texture2d<half, access::read> mirrors [[texture(5)]],
                            texture2d<half, access::read> places [[texture(6)]], texture2d<half> geometry [[texture(9)]],
                            texture2d<half> albedo [[texture(10)]]) {
    int2 pixel = int2(input.position.xy);
    half4 center = mirrors.read(uint2(pixel));
    if (center.a == 0.h) return 0.h;
    int2 size = int2(mirrors.get_width(), mirrors.get_height());
    float2 uv = (floor(input.uv / frame.sampling.xy) + 0.5f) * frame.sampling.xy;
    float roughness = float(uint(round(albedo.sample(texel, uv, level(0)).w * 255.h)) & 63u) / 63.f, lobe = 0.45f * roughness * roughness;
    float3 ahead = normalize(positionAt(uv, 1.f, view)), next = normalize(positionAt(uv + float2(axis) / float2(size), 1.f, view));
    // By how much the reflection turns from one pixel to the next.
    float turn = length(next - ahead);
    if (1.5f * lobe > turn && center.a < 0.97h) {
        float3 point = positionAt(uv, depth.sample(texel, uv, level(0)), view);
        half4 surface = geometry.sample(texel, uv, level(0));
        float3 normal = blockShadowing ? octDecode(float2(surface.xy)) : normalize(float3(surface.xyz));
        if (dot(normal, ahead) > 0.f) normal = -normal;
        float3 mirror = reflect(ahead, normal);
        float sky = length(float3(places.read(uint2(pixel)).xyz) - point) - skyDistance;
        // How far the next pixel is on the same plane.
        float3 shift = next * (dot(point, normal) / min(dot(next, normal), -1.e-3f)) - point;
        // The lobe spreads along the surface and never gets below it. So directions are compared where they are as high above it
        // as the one of the mirror.
        float move = length(shift), height = dot(mirror, normal);
        turn = move / length(point);
        auto angle = [&](float distance) { return move / max(distance, 1.e-3f) + turn; };
        // What the pixel shows itself hides all that is further away, except beside it.
        float own = angle(1.f / float(center.a) - 1.f), total = own, closeness = float(center.a) * total;
        float3 sum = float3(center.rgb * center.rgb) * total;
        // Further out, a sample stands for more of the pixels around it.
        constexpr int offsets[] = {1, 2, 4, 7, 11};
        constexpr float spans[] = {1.f, 1.5f, 2.5f, 3.5f, 3.5f};
        for (uint index = 0; index < 5 && float(offsets[index]) * own < 1.5f * lobe; ++index) {
            for (int side = -1; side <= 1; side += 2) {
                int2 other = pixel + axis * (side * offsets[index]);
                half4 color = all(other >= 0) && all(other < size) ? mirrors.read(uint2(other)) : 0.h;
                if (color.a == 0.h) continue;
                float3 toward = float3(places.read(uint2(other)).xyz) - point;
                float distance = length(toward), rise = dot(toward, normal), width = angle(1.f / float(color.a) - 1.f);
                if (rise <= 0.f) continue;
                // How much more of the sky the surface shows here than there. Much darker places do not count.
                float brighter = min(sky, distance - skyDistance) > -100.f ? max(sky, 0.f) / max(distance - skyDistance, 10.f) : 1.f;
                // After the first pass a sample may show something closer than what its own ray has met.
                float gap = max(length(toward * (height / rise) - mirror) * width / angle(distance), float(offsets[index]) * own);
                float weight = saturate(1.5f - gap / lobe) * saturate(3.f - 2.f * brighter) * width * spans[index];
                sum += float3(color.rgb * color.rgb) * (weight * brighter * brighter);
                closeness += float(color.a) * weight;
                total += weight;
            }
        }
        center = half4(half3(sqrt(sum / total)), half(max(closeness / total, 1.f / 255.f)));
    }
    return half4(center.rgb, axis.x ? center.a : places.read(uint2(pixel)).w);
}

struct TileLight {
    half4 depthBounce [[color(0)]];
};

kernel void lightingGuides(texture2d<half, access::read> samples [[texture(0)]], depth2d<float> depth [[texture(1)]],
                           texture2d<half> geometry [[texture(2)]], texture2d<half> albedo [[texture(3)]],
                           texture2d<half, access::write> color [[texture(4)]], texture2d<float, access::write> guideDepth [[texture(5)]],
                           texture2d<half, access::write> motion [[texture(6)]], texture2d<half, access::write> normals [[texture(7)]],
                           texture2d<half, access::write> diffuse [[texture(8)]], texture2d<half, access::write> reflection [[texture(9)]],
                           texture2d<half, access::write> roughness [[texture(10)]], constant View &view [[buffer(0)]],
                           constant View &last [[buffer(1)]], constant Motion &actors [[buffer(2)]],
                           constant float2 &previousJitter [[buffer(3)]], uint2 index [[thread_position_in_grid]]) {
    float2 size = float2(samples.get_width(), samples.get_height());
    float2 step = 1.f / float2(depth.get_width(), depth.get_height());
    float2 uv = (floor((float2(index) + 0.5f) / (size * step)) + 0.5f) * step;
    float sample = depth.sample(texel, uv, level(0));
    float3 point = positionAt(uv, sample, view);
    float distance = length(point);
    half4 surface = geometry.sample(texel, uv, level(0));
    half4 pigment = albedo.sample(texel, uv, level(0));
    float3 normal = blockShadowing ? octDecode(float2(surface.xy)) : float3(surface.xyz);
    float3 movement = 0;
    uint tag = uint(round(pigment.w * 255.h));
    if (sample <= 0.f || distance > 64.f) {
        normal = float3(0,1,0);
        pigment = 0;
        tag = 63;
    } else if (!matchesTerrain(surface.w, distance)) {
        float3 axis = cross(derivativeAt(uv, float2(step.x, 0), point, depth, view),
                            derivativeAt(uv, float2(0, step.y), point, depth, view));
        normal = dot(axis, axis) > 1.e-17f ? normalize(axis) : -normalize(point);
        if (dot(normal, point) > 0.f) normal = -normal;
        pigment = half4(0.38h);
        tag = 50;
        for (uint object = 0; object < actors.count; ++object) {
            MovingObject entry = actors.objects[object];
            float3 offset = point + view.eyeTime.xyz - entry.position.xyz;
            if (all(abs(offset.xz) < abs(entry.position.w) * 0.68f) && offset.y > -0.08f && offset.y < entry.change.w + 0.1f) {
                movement = entry.change.xyz;
                break;
            }
        }
    } else if (tag & 128u) {
        float3 phase = (point + view.eyeTime.xyz) * 0.64f;
        float3 now = sin(phase + view.eyeTime.w * 1.35f);
        float3 before = sin(phase + last.eyeTime.w * 1.35f);
        movement.xz = (before.xy * before.z - now.xy * now.z) * 0.066f;
    }
    float4 prior = last.clip * float4(point + (view.eyeTime.xyz - last.eyeTime.xyz) + movement, 1.f);
    float2 shift = (float2(actors.jitterX, actors.jitterY) - previousJitter) * 0.5f;
    float2 velocity = prior.w > 0.f ? (prior.xy / prior.w * float2(0.5f, -0.5f) + 0.5f - uv + shift) * size : float2(0);
    half metal = half((tag >> 6) & 1u);
    half3 base = mix(half3(0.04h), pigment.rgb, metal);
    half fresnel = half(powr(1.f - saturate(dot(normal, -point / max(distance, 0.0001f))), 5.f));
    color.write(half4(samples.read(index).gba, 1.h), index);
    guideDepth.write(float4(sample), index);
    motion.write(half4(half2(clamp(velocity, -size, size)), 0.h, 0.h), index);
    normals.write(half4(half3(normal), 1.h), index);
    diffuse.write(half4(pigment.rgb * (1.h - metal), 1.h), index);
    reflection.write(half4(mix(base, half3(1.h), fresnel), 1.h), index);
    roughness.write(half4(half(tag & 63u) / 63.h), index);
}

kernel void seedBounce(imageblock<TileLight, imageblock_layout_implicit> tile,
                       ushort2 pixel [[thread_position_in_threadgroup]], ushort2 size [[threads_per_threadgroup]]) {
    half4 center = tile.read(pixel).depthBounce;
    bool near = center.r > 0.h && center.r < 18.h;
    if (near) {
        half4 sum = half4(center.gba, 1.h) * 2.h;
        half tolerance = center.r * 0.009h + 0.015h;
        for (short row = -1; row <= 1; ++row) {
            for (short column = -1; column <= 1; ++column) {
                ushort2 coord = ushort2(short2(pixel) + short2(column, row));
                if (!(row || column) || any(coord >= size)) continue;
                half4 neighbor = tile.read(coord).depthBounce;
                if (abs(neighbor.r - center.r) < tolerance) sum += half4(neighbor.gba, 1.h);
            }
        }
        center.gba = sum.rgb / sum.a;
    }
    threadgroup_barrier(mem_flags::mem_threadgroup_imageblock);
    if (near) tile.write(TileLight{center}, pixel);
}

fragment half4 svgfStep1(ScreenPosition input [[stage_in]],
                         texture2d<half, access::read> src [[texture(0)]],
                         texture2d<half, access::read> geo [[texture(1)]],
                         texture2d<half, access::read> moments [[texture(2)]]) {
    uint2 coord = uint2(input.position.xy);
    uint width = src.get_width(), height = src.get_height();
    half4 centerGeo = geo.read(coord);
    half4 center = src.read(coord);
    if (!quad_any(centerGeo.a > 0.5h)) return center;
    half2 cm = centerGeo.a > 0.5h ? moments.read(coord).rg : half2(0.h);
    float v0 = max(0.f, float(cm.y) - float(cm.x) * float(cm.x));
    float variance = (v0 * 2.f + quad_shuffle_xor(v0, 1) + quad_shuffle_xor(v0, 2) + quad_shuffle_xor(v0, 3)) * 0.2f;
    half centerLuma = svgfLuma(center.gba);
    float l0 = float(centerLuma);
    float lx = quad_shuffle_xor(l0, 1);
    float ly = quad_shuffle_xor(l0, 2);
    float ld = quad_shuffle_xor(l0, 3);
    float qMean = (l0 + lx + ly + ld) * 0.25f;
    float qVar = max(0.02f, (l0 * l0 + lx * lx + ly * ly + ld * ld) * 0.25f - qMean * qMean);
    if (centerGeo.a < 0.5h) return center;
    int2 icoord = int2(coord);
    uint2 dims = uint2(width, height);
    half3 centerNorm = octDecode(centerGeo.rg * 2.h - 1.h);
    float centerDepth = float(center.r);
    float histLen = float(centerGeo.b) * 24.f;
    if (histLen < 4.f) variance = max(variance, qVar);
    float sigmaL = histLen < 4.f ? 5.5f : 3.2f;
    half invLumaDenom = half(1.f / (sigmaL * sqrt(max(variance, 1.e-5f)) + 0.008f));
    float invDepthDenom = 1.f / (0.024f * centerDepth + 0.02f);
    half3 sum = center.gba * 4.h;
    half sumW = 4.h;
    constexpr int2 cross4[4] = {int2(-1, 0), int2(1, 0), int2(0, -1), int2(0, 1)};
    float4 crossDepth = float4(centerDepth);
    bool geoEdge = false;
    for (uint idx = 0u; idx < 4u; ++idx) {
        int2 tap = icoord + cross4[idx];
        if (any(uint2(tap) >= dims)) continue;
        half4 ng = geo.read(uint2(tap));
        if (ng.a < 0.5h) {
            if (centerDepth < 23.2f) geoEdge = true;
            continue;
        }
        half nCos = dot(centerNorm, octDecode(ng.rg * 2.h - 1.h));
        if (nCos < 0.85h) {
            geoEdge = true;
            continue;
        }
        half4 ns = src.read(uint2(tap));
        float nz = float(ns.r);
        crossDepth[idx] = nz;
        half w = 2.h * svgfWeight(nCos, half(abs(nz - centerDepth) * invDepthDenom), abs(centerLuma - svgfLuma(ns.gba)) * invLumaDenom);
        sum += ns.gba * w;
        sumW += w;
    }
    if (!geoEdge) {
        float edgeTol = 0.045f * centerDepth + 0.045f;
        if (abs((crossDepth.x - centerDepth) + (crossDepth.y - centerDepth)) > edgeTol ||
            abs((crossDepth.z - centerDepth) + (crossDepth.w - centerDepth)) > edgeTol)
            geoEdge = true;
    }
    constexpr int2 diag4[4] = {int2(-1, -1), int2(1, -1), int2(-1, 1), int2(1, 1)};
    for (uint idx = 0u; idx < 4u; ++idx) {
        int2 tap = icoord + diag4[idx];
        if (any(uint2(tap) >= dims)) continue;
        half4 tg = geo.read(uint2(tap));
        if (tg.a < 0.5h) continue;
        half nCos = dot(centerNorm, octDecode(tg.rg * 2.h - 1.h));
        if (nCos <= 0.85h) continue;
        half4 ns = src.read(uint2(tap));
        half w = svgfWeight(nCos, half(abs(float(ns.r) - centerDepth) * invDepthDenom), abs(centerLuma - svgfLuma(ns.gba)) * invLumaDenom);
        sum += ns.gba * w;
        sumW += w;
    }
    return half4(geoEdge ? -center.r : center.r, sum / sumW);
}

fragment half4 svgfStep3(ScreenPosition input [[stage_in]],
                         texture2d<half, access::read> src [[texture(0)]],
                         texture2d<half, access::read> geo [[texture(1)]],
                         texture2d<half, access::read> moments [[texture(2)]]) {
    uint2 coord = uint2(input.position.xy);
    uint2 dims = uint2(src.get_width(), src.get_height());
    half4 centerGeo = geo.read(coord);
    half4 center = src.read(coord);
    if (!quad_any(centerGeo.a > 0.5h)) return center;
    float centerDepth = abs(float(center.r));
    float slopeX = min(abs(dfdx(centerDepth)), 0.12f * max(centerDepth, 0.1f));
    float slopeY = min(abs(dfdy(centerDepth)), 0.12f * max(centerDepth, 0.1f));
    if (centerGeo.a < 0.5h) return center;
    int2 icoord = int2(coord);
    half3 centerNorm = octDecode(centerGeo.rg * 2.h - 1.h);
    float histLen = float(centerGeo.b) * 24.f;
    half centerLuma = svgfLuma(center.gba);
    half2 cm = moments.read(coord).rg;
    float variance = histLen < 4.f ? 0.03f : max(0.f, float(cm.y) - float(cm.x) * float(cm.x));
    constexpr int step = 3;
    float sigmaL = histLen < 4.f ? 4.2f : 2.3f;
    half invLumaDenom = half(1.f / (sigmaL * sqrt(max(variance, 1.e-5f)) + 0.008f));
    float invDepthDenom = 1.f / (0.014f * centerDepth + 0.015f);
    half3 sum = center.gba * 4.h;
    half sumW = 4.h;
    for (int dy = -1; dy <= 1; ++dy) {
        for (int dx = -1; dx <= 1; ++dx) {
            if (dx == 0 && dy == 0) continue;
            int2 tap = icoord + int2(dx, dy) * step;
            if (any(uint2(tap) >= dims)) continue;
            half4 tg = geo.read(uint2(tap));
            if (tg.a < 0.5h) continue;
            half nCos = dot(centerNorm, octDecode(tg.rg * 2.h - 1.h));
            if (nCos <= 0.85h) continue;
            half4 tapSample = src.read(uint2(tap));
            float expectedZ = abs(float(dx * step)) * slopeX + abs(float(dy * step)) * slopeY;
            float errZ = max(0.f, abs(abs(float(tapSample.r)) - centerDepth) - expectedZ * 1.15f);
            half kw = (dx == 0 ? 2.h : 1.h) * (dy == 0 ? 2.h : 1.h);
            half w = kw * svgfWeight(nCos, half(errZ * invDepthDenom), abs(centerLuma - svgfLuma(tapSample.gba)) * invLumaDenom);
            sum += tapSample.gba * w;
            sumW += w;
        }
    }
    return half4(center.r, sum / sumW);
}

constant float2 ringAround[4] = {{1.f, 0.4f}, {-0.4f, 1.f}, {-1.f, -0.4f}, {0.4f, -1.f}};

// The opaque scene, on its way to the image that the water is drawn over.
struct LitScene {
    half4 color [[color(0)]];
    float depth [[depth(any)]];
};

inline LitScene litScene(half3 color, float depth) {
    return {half4(color, 1.h), depth};
}

fragment LitScene copyScene(ScreenPosition input [[stage_in]], texture2d<half, access::read> scene [[texture(0)]],
                            depth2d<float, access::read> source [[texture(3)]]) {
    uint2 pixel = uint2(input.position.xy);
    return litScene(scene.read(pixel).rgb, source.read(pixel));
}

fragment LitScene applyLight(ScreenPosition input [[stage_in]], texture2d<half, access::read> scene [[texture(0)]],
                             constant View &view [[buffer(0)]], constant LightFrame &frame [[buffer(2)]],
                             constant Environment &light [[buffer(5)]],
                             constant uint *shadowState [[buffer(13), function_constant(blockShadowing)]],
                             constant uint4 &shadowInfo [[buffer(14), function_constant(blockShadowing)]],
                             texture2d<half> history [[texture(1)]], texture2d<half> local [[texture(2)]],
                             texture2d<half> denoised [[texture(4), function_constant(denoiseRays)]],
                             texture2d<half> mirrors [[texture(5), function_constant(glossy)]],
                             texture2d<half> svgfGeo [[texture(6), function_constant(nativeSvgf)]],
                             texture3d<half> field [[texture(7), function_constant(blockLights)]],
                             texture2d<half, access::read> receiver [[texture(8), function_constant(dynamicLight)]],
                             texture2d<half, access::read> geometry [[texture(9), function_constant(compositeGuides)]],
                             texture2d<half, access::read> albedo [[texture(10), function_constant(compositeAlbedo)]],
                             texture2d<half> blockShadow [[texture(11), function_constant(blockShadowing)]],
                             texture2d<half> blockShade [[texture(14), function_constant(blockShadowing)]],
                             texture2d<half> lightmap [[texture(12), function_constant(needsLightmap)]],
                             texture2d<half> casts [[texture(13), function_constant(castShadows)]],
                             depth2d<float, access::read> source [[texture(3)]]) {
    uint2 fullPix = uint2(input.position.xy);
    float depth = source.read(fullPix);
    half4 previous = scene.read(fullPix);
    half surfaceAlpha = previous.a;
    float4 position = view.inverse * float4(input.uv * float2(2, -2) + float2(-1, 1), depth, 1);
    float inverseW = position.w;
    // The rays only get to what is within some distance of the eye, which is more than the depth except in the middle of the screen.
    auto within = [&](float range) { return length_squared(position.xyz) < range * range * inverseW * inverseW; };
    // The alpha of the terrain within reach holds its block light.
    bool hasBlockShadows = blockShadowing && surfaceAlpha > 0.h && surfaceAlpha < emissiveAlpha && within(Lamps::reach)
                        && (light.surface.z & Field::emission) && shadowState[4u * shadowInfo.x + shadowSeen] == shadowInfo.y;
    bool beyond = !within(max(frame.sampling.w - 0.25f, 0.f)); // the eye may have moved a bit since then
    if (depth <= 0.f || (beyond && !hasBlockShadows)) return litScene(previous.rgb, depth);
    // Where this point was when the light was last traced, and its reciprocal depth there.
    float2 uv = input.uv;
    float tracedW = inverseW;
    if (frame.offset.w > 0.f) {
        float4 traced = frame.previous * float4(uv * float2(2, -2) + float2(-1, 1), depth, 1);
        uv = traced.xy / traced.w * float2(0.5f, -0.5f) + 0.5f;
        tracedW = inverseW / traced.w;
    }
    half4 fullSurf = 0;
    bool hasFullSurf = false;
    half placedVisibility = 1.h;
    if (hasBlockShadows) {
        half2 smooth = blockShadow.sample(smoothEdge, uv, level(0)).rg;
        placedVisibility = smooth.x;
        float eyeDepth = 1.f / max(tracedW, 1.e-6f);
        if (smooth.x < 0.998h && abs(float(smooth.y) * float(Lamps::reach) - eyeDepth) <= 0.0125f * eyeDepth + 0.01f) {
            previous.rgb *= blockShade.sample(smoothEdge, uv, level(0)).rgb;
        } else if (smooth.x < 0.998h) {
            // On the edge of a surface the samples around the place have other depths.
            half4 shares = surfaceShares(blockShadow.gather(smoothEdge, uv, int2(0), component::y),
                                         uv * float2(blockShadow.get_width(), blockShadow.get_height()), eyeDepth);
            placedVisibility = dot(blockShadow.gather(smoothEdge, uv), shares);
            previous.rgb *= half3(dot(blockShade.gather(smoothEdge, uv), shares),
                                  dot(blockShade.gather(smoothEdge, uv, int2(0), component::y), shares),
                                  dot(blockShade.gather(smoothEdge, uv, int2(0), component::z), shares));
        }
    }
    if (beyond) return litScene(previous.rgb, depth);
    half4 bounce = history.sample(smoothEdge, uv, level(0));
    float tolerance = 0.04f + 0.035f * tracedW;
    bool edge = (nativeSvgf && bounce.r < 0.h)
             || abs(1.f - tracedW * float(bounce.r)) > (nativeSvgf ? 0.032f + 0.03f * tracedW : tolerance);
    bool fallback = edge;
    half4 edgeLight = 0.h;
    half edgeWeight = 0.h;
    bool direct = frame.progress.z & directLight;
    if (nativeSvgf && edge && within(24.5f)) {
        // Weigh the four samples around the pixel by how well they match its depth and normal.
        float2 size = float2(history.get_width(), history.get_height()), corner = floor(uv * size - 0.5f) + 0.5f;
        half2 far = half2(uv * size - corner);
        float2 middle = (corner + 0.5f) / size;
        float eyeDepth = 1.f / max(tracedW, 1.e-6f), distance = length(position.xyz) / max(inverseW, 1.e-6f);
        half4 depths = abs(history.gather(smoothEdge, middle));
        half4 gap = half4((float4(depths) - eyeDepth) / (0.025f * eyeDepth + 0.02f));
        half4 weights = half4(1.h - far.x, far.x, far.x, 1.h - far.x) * half4(far.y, far.y, 1.h - far.y, 1.h - far.y);
        weights /= 1.h + min(gap * gap, 1.e4h);
        if (!hasFullSurf) {
            fullSurf = geometry.read(fullPix);
            hasFullSurf = true;
        }
        if (matchesTerrain(fullSurf.w, distance)) {
            half3 normal = blockShadowing ? octDecode(fullSurf.xy) : normalize(fullSurf.xyz);
            // octDecode for four at once.
            half4 x = svgfGeo.gather(smoothEdge, middle) * 2.h - 1.h, y = svgfGeo.gather(smoothEdge, middle, int2(0), component::y) * 2.h - 1.h;
            half4 z = 1.h - abs(x) - abs(y), fold = max(-z, 0.h);
            x -= copysign(fold, x);
            y -= copysign(fold, y);
            half4 facing = saturate(((x * normal.x + y * normal.y + z * normal.z) * rsqrt(x * x + y * y + z * z) - 0.8h) * 5.h);
            weights *= facing * facing;
        }
        weights = select(weights, half4(0.h), weights <= 1.e-4h || depths <= 0.h);
        // Each row takes one bilinear lookup at the point that gives its two samples their weights.
        auto gathered = [&](texture2d<half> image, half4 share, half total) {
            half2 rows = half2(share.w + share.z, share.x + share.y);
            float2 across = (corner.x + float2(half2(share.z, share.y) / max(rows, 1.e-4h))) / size.x;
            float2 down = (corner.y + float2(0.f, 1.f)) / size.y;
            return (image.sample(smoothEdge, float2(across.x, down.x), level(0)) * rows.x +
                    image.sample(smoothEdge, float2(across.y, down.y), level(0)) * rows.y) / total;
        };
        half total = dot(weights, half4(1.h));
        if (total > 1.e-3h) {
            bounce = half4(half(eyeDepth), gathered(history, weights, total).gba);
            fallback = false;
        }
        // Keep direct light on the same surface as the bounce. A nearest sample can be across a silhouette.
        weights = select(weights, half4(0.h), abs(gap) >= 2.h);
        edgeWeight = dot(weights, half4(1.h));
        if (direct && edgeWeight > 1.e-3h) edgeLight = gathered(local, weights, edgeWeight);
    }
    if (fallback) {
        bounce = history.sample(texel, uv, level(0));
        float gap = abs(1.f - tracedW * abs(float(bounce.r)));
        if (gap > tolerance) {
            if (frame.offset.w <= 0.f) return litScene(previous.rgb, depth);
            // Newly exposed since the last trace. Borrow from the closest depth around it.
            gap = 0.12f;
            float2 center = uv, step = 1.f / float2(history.get_width(), history.get_height());
            for (uint index = 0; index < 12; ++index) {
                float2 place = center + ringAround[index & 3u] * step * float(2u << (index >> 2u));
                half4 candidate = history.sample(texel, place, level(0));
                float other = abs(1.f - tracedW * abs(float(candidate.r)));
                if (other >= gap) continue;
                gap = other;
                bounce = candidate;
                uv = place;
            }
            if (gap >= 0.12f) return litScene(previous.rgb, depth);
        }
    }
    half4 lights = !direct ? 0.h : edgeWeight > 1.e-3h ? edgeLight :
                   edge ? local.sample(texel, uv, level(0)) : local.sample(smoothEdge, uv, level(0));
    if (castShadows && (frame.progress.z & freshCasts)) {
        half cast = edge ? casts.sample(texel, input.uv, level(0)).r : casts.sample(smoothEdge, input.uv, level(0)).r;
        lights.r += cast * (1.h - lights.r);
    }
    if (denoiseRays) bounce.gba = saturate(edge ? denoised.sample(texel, uv, level(0)).rgb
                                              : denoised.sample(smoothEdge, uv, level(0)).rgb);
    bool lit = dynamicLight && any(lights.gba > 0.h);
    half4 mirror = 0;
    if (glossy) {
        float2 place = frame.progress.z & freshMirrors ? input.uv : uv;
        mirror = edge ? mirrors.sample(texel, place, level(0)) : mirrors.sample(smoothEdge, place, level(0));
    }
    if (!lit && !(indirectLight && any(bounce.gba > 0.h)) && lights.r == 0.h && mirror.a == 0.h) return litScene(previous.rgb, depth);
    half3 color = previous.rgb * previous.rgb;
    half peak = brightest(previous.rgb);
    half sky = 1.h;
    if (lit && surfaceAlpha < emissiveAlpha) {
        half existing = (surfaceAlpha / blockAlphaScale) * placedVisibility;
        half level = brightest(lights.gba);
        half4 material = receiver.read(fullPix);
        sky = material.r;
        if (level > existing) {
            half3 bright = sampleLighting(lightmap, level, sky);
            half3 base = sampleLighting(lightmap, existing, sky);
            half3 pigment = writeGuides ? albedo.read(fullPix).rgb : material.gba * material.gba;
            half3 delta = max(bright * bright - base * base, 0.h) * pigment;
            half3 ambient = base * base * pigment;
            half4 lamp = half4(lights.gba, level);
            half day = sky * half(light.sunlight.w);
            color = fillShadow(color, ambient, shadowFill(lamp, level, surfaceAlpha / blockAlphaScale, day));
            color = illuminateSurface(color, ambient, lampContribution(delta, pigment, lamp, existing, day));
        }
    } else if (lit && surfaceAlpha > emissiveAlpha) {
        // Entity passes do not write the terrain material buffer.
        half level = clamp(1.4h * peak, 0.25h, 1.h);
        half response = lightResponse(peak / level, level);
        half3 tint = previous.rgb / max(peak, 1.h / 255.h);
        half3 direct = lights.gba * tint * response;
        color += direct * direct * saturate(1.h - brightest(color));
    }
    if (lights.r > 0.h) {
        bool moonlit = light.sun.y < -0.015f;
        half daylight = half(light.sunlight.w);
        half3 shadow = moonlit
            ? half3(0.56h, 0.50h, 0.40h) * half(light.moonlight.w * 0.85f)
            : half3(0.66h, 0.58h, 0.45h) * half(0.13f + 0.87f * light.sunlight.w) * half(smoothstep(0.015f, 0.06f, light.sun.y));
        half4 lamp = lit ? half4(lights.gba, brightest(lights.gba)) : half4(0.h);
        if (blockLights && (light.surface.z & Field::emission) && inverseW * float(Lamps::reach) > 1.f) {
            float eyeD = 1.f / max(inverseW, 1.e-6f);
            float3 relative = position.xyz * eyeD;
            float fullDist = length(relative);
            if (fullDist < Lamps::reach) {
                float3 normal = -relative / max(fullDist, 1.e-4f);
                if (compositeGuides) {
                    if (!hasFullSurf) {
                        fullSurf = geometry.read(fullPix);
                        hasFullSurf = true;
                    }
                    if (matchesTerrain(fullSurf.w, fullDist)) {
                        if (blockShadowing && fullSurf.z < emissiveLevels) sky = half(unpackLightLevels(fullSurf.z).y);
                        normal = blockShadowing ? octDecode(float2(fullSurf.xy)) : normalize(float3(fullSurf.xyz));
                        if (dot(normal, relative) > 0.f) normal = -normal;
                    }
                }
                half4 placed = blockLight(view.eyeTime.xyz + relative, normal, light, field) * (placedVisibility * half(lampRange(relative)));
                if (placed.w > lamp.w) lamp = placed;
            }
        }
        half share = 1.h;
        if (needsLightmap && lamp.w > 0.h) {
            half3 base = sampleLighting(lightmap, 0.f, sky);
            half3 bright = sampleLighting(lightmap, lamp.w, sky);
            half3 delta = max(bright * bright - base * base, 0.h);
            share = skyShare(base * base, lampContribution(delta, half3(1.h), lamp, 0.h, sky * daylight));
        }
        // The stored color already contains both sources. Account for the
        // directional fraction and its reduced contrast under local light.
        half3 filled = shadowFill(lamp, lamp.w, 0.h, sky * daylight);
        color *= 1.h - shadow * lights.r * share * share * (1.h - filled);
    }
    bool known = multiBounce && surfaceAlpha <= emissiveAlpha && any(bounce.gba > 0.h);
    half4 surface = known || (glossy && mirror.a > 0.h) ? albedo.read(fullPix) : 0.h;
    if (indirectLight) {
        half3 pigment = previous.rgb / max(0.5h, 1.4h * peak);
        color += bounce.gba * (known ? surface.rgb : 1.4h * pigment * pigment) * saturate(1.h - color);
    }
    if (glossy) {
        // Metals color what they reflect.
        bool metal = (uint(round(surface.w * 255.h)) >> 6) & 1u;
        color = mix(color, mirror.rgb * mirror.rgb * (metal ? surface.rgb : half3(1.h)), mirror.a);
    }
    return litScene(sqrt(saturate(color)), depth);
}

struct CloudMaps {
    half4 layers [[color(0)]];
    half shade [[color(1)]];
};

constant float mistRange = 144.f;

kernel void integrateFog(depth2d<float> shadows [[texture(0)]], depth2d<float> mountains [[texture(1)]],
                         texture3d<half> field [[texture(2)]], texture3d<half> noise [[texture(3)]],
                         texture3d<half, access::write> fog [[texture(4)]], texture2d<half> cloudShade [[texture(5)]],
                         texture3d<half, access::read> cells [[texture(6)]], texture2d<float> roof [[texture(7)]],
                         texture2d<half, access::read> lamps [[texture(8)]],
                         texture2d<half, access::read> blueNoise [[texture(9)]],
                         constant View &view [[buffer(0)]],
                         constant Environment &light [[buffer(1)]], constant LocalLights &sources [[buffer(2)]],
                         uint2 pixel [[thread_position_in_grid]]) {
    float2 size = float2(fog.get_width(), fog.get_height());
    float2 uv = (float2(pixel) + 0.5f) / size;
    float4 far = view.inverse * float4(uv * float2(2, -2) + float2(-1, 1), 0, 1);
    float3 direction = normalize(far.xyz * view.inverse[2].w - view.inverse[2].xyz * far.w);
    bool moonActive = light.sun.y < -0.015f && light.moonlight.w > 0.01f;
    float3 beamDir = moonActive ? -light.sun.xyz : light.sun.xyz;
    bool wet = light.settings.x > 0.f;
    if (wet) beamDir = -refract(-beamDir, float3(0, 1, 0), 0.75f);
    float cosine = clamp(dot(direction, beamDir), -1.f, 1.f);
    float phase = 0.24f + 0.18f / powr(1.4225f - 1.3f * cosine, 1.5f);
    float3 incoming = (moonActive ? light.moonlight.rgb * (light.moonlight.w * 0.22f)
                                  : light.sunlight.rgb * light.sunlight.w) * phase * light.look.effects.y;
    float3 base = light.haze.rgb * light.haze.rgb * (wet ? 0.2f : 0.46f);
    // Air perspective already accounts for the daytime sky. Resolve only the
    // extra ground mist here, keeping the denser bank at dusk and in rain.
    float clearDay = light.skyFactors.x * light.sun.w;
    float mist = mix(0.00036f, 0.00008f, clearDay);
    float groundMist = (0.68f + 0.56f * light.climate.y)
                     * (mix(0.00155f, 0.00060f, clearDay) + 0.0036f * light.skyFactors.y);
    float3 sum = 0;
    float transmittance = 1.f;
    float length = 0;
    uint count = fog.get_depth();
    // Adjacent underwater columns must sample the same depths to keep shafts coherent.
    float offset = wet ? 0.5f : 0.18f + 0.64f * float(blueNoise.read(pixel & 127u).r);
    fog.write(half4(0,0,0,1), uint3(pixel, 0));
    for (uint slice = 1; slice < count; ++slice) {
        float step = float(slice) / float(count - 1);
        float limit = step * step * mistRange;
        float span = limit - length;
        float distance = length + span * offset;
        length = limit;
        float3 point = direction * distance;
        float3 world = view.eyeTime.xyz + point;
        float density;
        float3 scatter = base;
        if (wet) {
            density = 0.013f * exp(-distance * 0.045f);
        } else if (light.haze.w) {
            float valley = exp(-max(0.f, world.y - 63.f) * 0.078f);
            half2 turb = noise.sample(repeatLinear, (world - float3(light.clouds.x, 0, light.clouds.y)) / 64.f, level(0)).rg;
            float turbulence = float(turb.r) * 0.74f + float(turb.g) * 0.26f;
            float bank = smoothstep(0.23f, 0.78f, turbulence);
            density = (mist + 0.0018f * light.weather.x + valley * groundMist * (0.36f + 1.42f * bank))
                    * mix(0.54f, 1.f, smoothstep(0.f, 32.f, distance)) * light.look.sky.y;
        } else if (light.climate.x > 0.5f) {
            float abyss = exp(-max(0.f, world.y - 40.f) * 0.065f);
            half2 turb = noise.sample(repeatLinear,
                    (world + float3(view.eyeTime.w * 0.45f, 0.f, -view.eyeTime.w * 0.25f)) / 72.f, level(0)).rg;
            float turbulence = float(turb.r) * 0.72f + float(turb.g) * 0.28f;
            density = (0.00018f + 0.0022f * abyss) * (0.55f + 0.90f * turbulence) * light.look.sky.y;
            scatter = mix(base * float3(1.1f, 0.85f, 1.35f), float3(0.011f, 0.006f, 0.024f), 0.5f + 0.35f * abyss);
            if (light.climate.y > 0.01f) {
                float flashPhase = 0.15f + 0.65f * powr(saturate(dot(direction, endFlashDir(light.climate))), 4.f);
                scatter += float3(0.28f, 0.15f, 0.48f) * (light.climate.y * flashPhase * light.look.effects.y);
            }
        } else {
            float heatLayer = exp(-max(0.f, world.y - 31.f) * 0.055f);
            half2 turb = noise.sample(repeatLinear,
                    (world - float3(0.f, view.eyeTime.w * 1.35f, 0.f)) / 48.f, level(0)).rg;
            float turbulence = float(turb.r) * 0.72f + float(turb.g) * 0.28f;
            density = (0.0014f + 0.0034f * heatLayer) * (0.55f + 0.90f * turbulence) * light.look.sky.y;
            float warmBias = saturate((light.haze.r - light.haze.b * 0.7f) * 2.5f + 0.35f);
            scatter = base * mix(float3(0.76f, 0.72f, 0.78f), float3(1.24f, 0.95f, 0.76f), heatLayer * warmBias);
        }
        if (!wet && light.haze.w && light.fieldOrigin.w > 0.f && distance < float(fieldSize.x)) {
            float2 column = world.xz - light.fieldOrigin.xz;
            float2 border = min(column, float(fieldSize.x) - column);
            float weight = smoothstep(0.f, 5.f, min(border.x, border.y));
            float height = roof.sample(repeatLinear, world.xz / float(fieldSize.x), level(0)).r;
            scatter *= 1.f - 0.92f * weight * smoothstep(0.f, 6.f, height - world.y);
        }
        if ((light.sunlight.w > 0.01f || moonActive) && light.settings.y && light.haze.w) {
            float3 projected = (light.light * float4(point, 1)).xyz;
            float2 coord = projected.xy * float2(0.5f, -0.5f) + 0.5f;
            float shadow = shadows.sample_compare(compareSun, coord, projected.z + 0.00026f);
            float edge = max(abs(projected.x), abs(projected.y));
            float local = 1.f - smoothstep(0.85f, 1.f, edge);
            shadow = mix(1.f, shadow, local);
            if (light.surface.w) shadow *= 1.f - mountainCover(point, light, mountains, local);
            if (wet) {
                float height = light.surface.z & Field::water ? light.waterLevel : view.eyeTime.y;
                float2 surface = world.xz + max(0.f, height - world.y) * beamDir.xz / beamDir.y;
                half2 shaftS = noise.sample(repeatLinear, float3(surface * 0.055f, view.eyeTime.w * 0.028f), level(0)).rg;
                float shaft = float(shaftS.r) * 0.68f + float(shaftS.g) * 0.32f;
                float3 shaftTint = float3(0.15f, 0.6f, 0.91f) * mix(float3(1.f), biomeWaterRatio(light.waterTint), 0.65f);
                scatter += shaftTint * incoming * shadow * smoothstep(0.35f, 0.83f, shaft);
            } else if (shadow > 0.f) {
                float3 beam = incoming * shadow * (moonActive ? 1.f : cloudLight(world, 1.f, light, cloudShade));
                if ((light.surface.y & Feature::coloredBlocks) && (light.surface.z & Field::glass) && distance < 24.f) {
                    float3 tint = throughMedia(world, beamDir, 24.f, light, cells, false);
                    beam *= mix(tint * tint, float3(1), smoothstep(18.f, 24.f, distance));
                }
                scatter += beam;
            }
        }
        if (distance < Lamps::reach && (light.surface.y & Feature::coloredBlocks)) {
            half4 lamp = blockLight(world, float3(0), light, field) * half(lampRange(point));
            float lampGain = (!light.haze.w && light.climate.x <= 0.5f) ? 1.45f : 3.8f;
            scatter += lampGain * float3(lamp.rgb * lamp.rgb);
        }
        if (sources.fogMask && distance < light.localRange) {
            float3 cell = world - light.fieldOrigin.xyz - float3(coreInset);
            float3 edge = min(cell, float(coreSide) - cell);
            float border = min(edge.x, min(edge.y, edge.z));
            if (border > 0.f) {
                uint3 coords = uint3(cell);
                uint2 address = uint2(coords.x + coords.z * coreSide, coords.y);
                uint mask = uint(round(lamps.read(address).a * 255.h)) & sources.fogMask;
                float fade = smoothstep(0.f, 3.f, border);
                while (mask) {
                    uint index = ctz(mask);
                    mask &= mask - 1u;
                    LocalSource source = sources.sources[index];
                    float3 delta = source.position.xyz - world;
                    float squared = dot(delta, delta);
                    float falloff = saturate(1.f - squared / (source.position.w * source.position.w));
                    scatter += 9.f * source.color.rgb * fade * falloff * falloff / (1.f + squared);
                }
            }
        }
        float passing = exp(-span * density);
        sum += transmittance * (1.f - passing) * scatter;
        transmittance *= passing;
        fog.write(half4(half3(sum), half(transmittance)), uint3(pixel, slice));
    }
}

fragment CloudMaps cloudAtlas(ScreenPosition input [[stage_in]], constant float4 &projection [[buffer(0)]],
                              texture2d<half> noise [[texture(0)]], texture3d<half> volume [[texture(1)]]) {
    float2 center = input.uv * cloudPeriod;
    float4 layers = 0;
    float cover = 0;
    for (uint index = 0; index < 8; ++index) {
        float height = (float(index) + 0.5f) * cloudHeight / 8.f;
        float3 point = float3(center.x, height, center.y);
        layers[index >> 1] += 0.5f * cloudMass(point, projection.z, noise, volume);
        point.xz += projection.xy * (height - cloudHeight * 0.5f);
        cover += cloudMass(point, projection.z, noise, volume);
    }
    return {half4(layers), half(cover * 0.125f)};
}

inline float2 cloudSpan(float vertical, float4 cloud) {
    float slope = copysign(max(abs(vertical), 1.e-6f), vertical);
    float2 limits = (cloud.x + float2(0.f, cloudHeight)) / slope;
    float entry = max(0.f, min(limits.x, limits.y));
    float exit = min(cloud.y, max(limits.x, limits.y));
    return float2(entry, min(exit - entry, 384.f));
}

inline half hgPhaseNorm(half cosTheta, half g) {
    half g2 = g * g;
    half denom = max(1.e-3h, 1.h + g2 - 2.h * g * cosTheta);
    return (1.h - g2) * rsqrt(denom) / denom;
}

// Sun color through the atmosphere, normalized to its strongest channel.
inline float3 cloudTransmittance(float sunY, float altitudeKm, texture2d<half> transmission) {
    constexpr float earthR = 6360.f;
    float radius = earthR + altitudeKm;
    float limit = -sqrt(max(0.f, (radius - earthR) * (radius + earthR))) / radius;
    float cosine = max(sunY, limit + 0.002f);
    float2 coords = sqrt(saturate(float2((cosine - limit) / (1.f - limit), altitudeKm / 100.f)));
    float3 tr = float3(transmission.sample(smoothEdge, fma(coords, float2(255.f / 256.f, 63.f / 64.f), float2(0.5f / 256.f, 0.5f / 64.f)), level(0)).rgb);
    return tr / max(tr.r, max(tr.g, max(tr.b, 0.06f)));
}

// Screen position of a cloud point in the previous frame, negative when it was out of view.
inline float2 priorCloud(float3 point, constant Resolve &uniforms) {
    float4 clip = uniforms.cloudReprojection * float4(point, 1.f);
    if (clip.w <= 0.f || any(abs(clip.xy) >= clip.w)) return -1.f;
    return clip.xy / clip.w * float2(0.5f, -0.5f) + 0.5f;
}

// Color and coverage of the thin clouds above the layer.
inline half4 cirrus(float3 direction, constant Resolve &uniforms, texture2d<half> noise, texture2d<half> transmission) {
    float delta = uniforms.cloud.x + 104.f;
    float reach = delta / copysign(max(0.001f, abs(direction.y)), direction.y);
    if (reach <= 0.f || reach >= uniforms.cloud.y) return 0.h;
    float2 world = uniforms.wind + direction.xz * reach - uniforms.eyeTime.w * float2(1.08f, 0.36f);
    float2 uv = world / float2(1380.f, 780.f);
    uv += (float2(noise.sample(repeatLinear, uv * 0.75f, level(0)).yz) - 0.5f) * 0.24f;
    float mass = noise.sample(repeatLinear, uv, level(0)).r;
    float wisps = noise.sample(repeatLinear, uv * float2(1.4f, 3.6f), level(0)).r;
    float base = mass * 0.54f + wisps * 0.30f;
    if (base <= 0.33f) return 0.h;
    float fine = noise.sample(repeatLinear, uv * float2(2.8f, 6.4f) + float2(0.17f, -0.11f), level(0)).r;
    float alpha = smoothstep(0.49f, 0.78f, base + fine * 0.16f) * 0.27f * uniforms.cloud.z;
    alpha *= 1.f - smoothstep(uniforms.cloud.y * 0.6f, uniforms.cloud.y, reach);
    if (alpha <= 0.001f) return 0.h;
    float facing = saturate(dot(direction, uniforms.solar.xyz));
    float3 color = mix(uniforms.white.rgb, float3(1.f, 0.51f, 0.29f), uniforms.white.w * 0.85f);
    if (atmospheric && uniforms.solar.y > -0.16f) {
        float3 tr = cloudTransmittance(uniforms.solar.y, 0.85f, transmission);
        color = mix(color, uniforms.white.rgb * tr, 0.72f * saturate(uniforms.white.w + 0.2f));
    }
    color *= 1.f + 0.36f * powr(facing, 6.f) * (1.f - 0.5f * uniforms.weather.z);
    return half4(half3(color), half(saturate(alpha)));
}

// The image has a camera of its own, and the uniforms hold its inverse and the way from it to the screen.
fragment half4 volumetricClouds(ScreenPosition input [[stage_in]], constant Resolve &uniforms [[buffer(0)]],
                                constant View &screen [[buffer(1)]],
                                depth2d<float> depth [[texture(1)]],
                                texture2d<half> noise [[texture(2)]], texture3d<half> volume [[texture(5)]],
                                texture2d<half> cloudPrev [[texture(6)]],
                                texture2d<half> transmission [[texture(8), function_constant(atmospheric)]],
                                texture2d<half, access::read> blueNoise [[texture(9)]],
                                uint lane [[thread_index_in_quadgroup]]) {
    if (uniforms.cloud.y == 0.f) return half4(0.h, 0.h, 0.h, 1.h);
    float4 farPoint = uniforms.inverse * float4(input.uv * float2(2, -2) + float2(-1, 1), 0, 1);
    float3 direction = normalize(farPoint.xyz * uniforms.inverse[2].w - uniforms.inverse[2].xyz * farPoint.w);
    float2 span = cloudSpan(direction.y, uniforms.cloud);
    if (span.y <= 0.f) {
        half4 upper = stormClouds ? cirrus(direction, uniforms, noise, transmission) : 0.h;
        return half4(upper.rgb * upper.a, 1.h - upper.a);
    }
    // March one of eight interleaved 8x8 tile groups. Areas outside
    // the reprojected image still get a full march on their first frame.
    bool reuse = uniforms.tone.w > 0.5f;
    uint steps = quality == 0 ? 8u : quality == 1 ? 10u : quality == 2 ? 14u : 18u;
    uint frame = uint(uniforms.tone.z);
    uint2 tile = uint2(input.position.xy) >> 3u;
    uint turn = (tile.x & 1u) | (((tile.x ^ tile.y) & 3u) << 1u);
    bool carried = reuse && turn != (frame & 7u);
    float parallaxSpread = 0.f;
    if (reuse) {
        float2 pNear = priorCloud(direction * max(span.x, 6.f), uniforms);
        float2 pFar = priorCloud(direction * (span.x + span.y), uniforms);
        parallaxSpread = (pNear.x < 0.f || pFar.x < 0.f) ? 8.f
            : length((pNear - pFar) / (uniforms.size.xy * 2.f));
        if (parallaxSpread > 1.25f) carried = false;
    }
    if (reuse && !carried && parallaxSpread <= 1.25f && (((frame >> 3u) + (tile.x >> 1u)) & 1u) != 0u) {
        // The resolve skips clouds behind terrain. Refresh those once in sixteen frames, ready for when they reappear.
        float3 seen = uniforms.cloudMap * float3(input.uv, 1.f);
        float2 pixel = uniforms.size.xy, place = seen.xy / seen.z;
        float4 corners = min(depth.gather(texel, place - pixel), depth.gather(texel, place + pixel));
        corners = min(corners, min(depth.gather(texel, place + pixel * float2(1.f, -1.f)),
                                   depth.gather(texel, place + pixel * float2(-1.f, 1.f))));
        float farthest = min(min(corners.x, corners.y), min(corners.z, corners.w));
        float4 terrain = screen.inverse * float4(place * float2(2, -2) + float2(-1, 1), farthest, 1);
        carried = all(place == saturate(place)) && length(terrain.xyz) < 0.95f * span.x * terrain.w;
    }
    if (carried) {
        float2 prior = priorCloud(direction * (span.x + 0.5f * span.y), uniforms);
        if (prior.x >= 0.f) return cloudPrev.sample(smoothEdge, prior, level(0));
        // A newly exposed edge has to do with one march for a while.
        steps *= 2u;
    }
    // Advance the noise once per round so that all groups converge alike.
    uint2 bnCoord = (uint2(input.position.xy) + (frame >> 3u) * uint2(37u, 73u)) & 127u;
    float4 bn = float4(blueNoise.read(bnCoord));
    float stride = span.y / float(steps);
    // On long, nearly horizontal rays the spacing can exceed a whole puff.
    // Stagger four neighboring rays through the same interval. Reprojected
    // neighbors may have returned above, so only share complete quads.
    bool share = quad_sum(1u) == 4u && quad_max(stride) > 5.f;
    if (share) bn.x = fract(quad_broadcast(bn.x, 0) + 0.25f * float(lane));
    float3 origin = float3(uniforms.wind.x, -uniforms.cloud.x, uniforms.wind.y);
    float cosSun = clamp(dot(direction, uniforms.solar.xyz), -1.f, 1.f);
    float facing = saturate(cosSun);
    bool nightCloud = uniforms.solar.y < -0.02f;
    float3 lightDir = nightCloud ? -uniforms.solar.xyz : uniforms.solar.xyz;
    float3 marchDir = normalize(float3(lightDir.x, max(lightDir.y, 0.08f), lightDir.z));
    float storm = stormClouds ? max(uniforms.weather.z, 0.42f * uniforms.weather.x) : 0.f;
    float flash = stormClouds ? uniforms.weather.w : 0.f;
    float3 sunTint = mix(uniforms.white.rgb, float3(1.f, 0.54f, 0.28f), uniforms.white.w * (0.48f + 0.48f * facing));
    float duskMix = saturate(uniforms.white.w * 0.85f + 0.24f * (1.f - saturate(uniforms.solar.y * 2.5f)));
    if (atmospheric && duskMix > 0.001f && uniforms.solar.y > -0.14f) {
        float3 normTr = cloudTransmittance(uniforms.solar.y, 0.35f, transmission);
        float3 physTint = uniforms.white.rgb * mix(float3(1.f), mix(normTr, float3(1.f, 0.60f, 0.36f), 0.20f), duskMix);
        sunTint = mix(sunTint, physTint, 0.74f);
    }
    float3 ambTop = mix(uniforms.white.rgb * float3(0.76f, 0.87f, 1.05f),
                        mix(uniforms.white.rgb * float3(0.56f, 0.52f, 0.74f), sunTint * 0.86f, 0.45f + 0.4f * facing),
                        uniforms.white.w * 0.78f);
    float3 ambBot = mix(uniforms.white.rgb * float3(0.36f, 0.53f, 0.90f),
                        mix(uniforms.white.rgb * float3(0.30f, 0.28f, 0.44f), sunTint * 0.52f, 0.32f + 0.35f * facing),
                        uniforms.white.w * 0.82f);
    sunTint = mix(sunTint, float3(0.26f, 0.31f, 0.41f), 0.70f * storm);
    ambTop = mix(ambTop, float3(0.18f, 0.22f, 0.32f), 0.75f * storm);
    ambBot = mix(ambBot, float3(0.09f, 0.12f, 0.19f), 0.80f * storm);
    half cSun = half(nightCloud ? -cosSun : cosSun);
    half p0 = min(mix(hgPhaseNorm(cSun, -0.28h), hgPhaseNorm(cSun, 0.74h), 0.70h), 3.2h);
    half p1 = min(mix(hgPhaseNorm(cSun, -0.14h), hgPhaseNorm(cSun, 0.37h), 0.70h), 2.4h);
    half p2 = min(mix(hgPhaseNorm(cSun, -0.07h), hgPhaseNorm(cSun, 0.18h), 0.70h), 1.8h);
    half silverLobe = min(hgPhaseNorm(cSun, 0.90h), 6.0h) * half(1.f - 0.58f * storm);
    float sigmaScale = (cloudOpticalDepth / cloudHeight) * uniforms.cloud.z * (1.f + 0.62f * storm);
    float3 accum = 0.f;
    float transmittance = 1.f;
    float weightedDist = 0.f, weightSum = 0.f;
    for (uint index = 0u; index < steps; ++index) {
        float distance = span.x + (float(index) + bn.x) * stride;
        float horizonFade = 1.f - smoothstep(0.62f, 1.f, distance / uniforms.cloud.y);
        if (horizonFade <= 0.001f) break;
        float3 point = origin + direction * distance;
        float mass = cloudMass(point, uniforms.cloud.w, noise, volume) * horizonFade;
        if (mass > 0.002f) {
            float sunDens = 0.f;
            if (stormClouds || quality >= 2) {
                constexpr float lightSteps[4] = {0.0625f, 0.17f, 0.36f, 0.64f};
                constexpr float lightWeights[4] = {0.09f, 0.15f, 0.225f, 0.33f};
                float lj = 0.85f + 0.30f * bn.y;
                for (uint ls = 0u; ls < 4u; ++ls) {
                    float3 lp = point + marchDir * (cloudHeight * lightSteps[ls] * lj);
                    if (lp.y < 0.f || lp.y > cloudHeight) break;
                    sunDens += cloudMass(lp, uniforms.cloud.w, noise, volume) * (cloudHeight * lightWeights[ls]);
                }
            } else {
                float3 lp = point + marchDir * (cloudHeight * 0.25f);
                if (lp.y >= 0.f && lp.y <= cloudHeight)
                    sunDens = cloudMass(lp, uniforms.cloud.w, noise, volume) * (cloudHeight * 0.44f);
            }
            float sunTau = sunDens * sigmaScale * (1.42f + 0.72f * storm);
            float hFrac = saturate(point.y / cloudHeight);
            float upMass = hFrac < 0.8f
                ? cloudMass(point + float3(0.f, cloudHeight * 0.2f, 0.f), uniforms.cloud.w, noise, volume) : 0.f;
            float skyVis = (0.17f + 0.83f * exp(-upMass * 1.48f)) * (0.54f + 0.46f * hFrac);
            half tau0 = half(sunTau);
            half b0 = exp(-tau0);
            half b1 = exp(-tau0 * 0.36h);
            half b2 = exp(-tau0 * 0.14h);
            half localTau = half(mass * stride * sigmaScale * 1.4f);
            half powder = mix(1.h - 0.55h * exp(-localTau * 2.2h), 1.h, half(facing * 0.78f));
            half directScatter = b0 * powder * (0.32h + 0.68h * p0)
                               + 0.34h * b1 * (0.40h + 0.60h * p1)
                               + 0.14h * b2 * (0.46h + 0.54h * p2)
                               + b0 * exp(-tau0 * 0.35h) * silverLobe * 0.14h;
            float sunEnergy = float(directScatter) * (nightCloud ? 0.16f : (0.68f + 0.18f * (1.f - storm)));
            float3 ambientColor = mix(ambBot, ambTop, hFrac) * skyVis * (0.36f + 0.10f * (1.f - storm));
            float3 sampleLight = sunTint * sunEnergy + ambientColor + float3(flash * 0.78f);
            float sigma = mass * sigmaScale;
            float stepTrans = exp(-sigma * stride);
            float w = transmittance * (1.f - stepTrans);
            accum += sampleLight * w;
            weightedDist += distance * w;
            weightSum += w;
            transmittance *= stepTrans;
            if (transmittance < 0.015f) {
                transmittance = 0.f;
                break;
            }
        }
    }
    // Distant cumulus sees more intervening air. Fade premultiplied light
    // and opacity together toward the very same sky used by the resolve.
    float repDist = weightSum > 0.005f ? (weightedDist / weightSum) : (span.x + 0.5f * span.y);
    float contrast = cloudContrast(repDist, cosSun);
    half4 result = half4(half3(min(accum, float3(3.2f)) * contrast), half(1.f - contrast * (1.f - transmittance)));
    if (share) {
        half blend = half(smoothstep(5.f, 15.f, stride));
        result = mix(result, 0.25h * quad_sum(result), blend);
    }
    if (stormClouds && transmittance > 0.f) {
        half4 upper = cirrus(direction, uniforms, noise, transmission);
        result = half4(result.rgb + result.a * upper.a * upper.rgb, result.a * (1.h - upper.a));
    }
    if (reuse) {
        float2 prevUV = priorCloud(direction * repDist, uniforms);
        if (prevUV.x >= 0.f) {
            float motion = length((prevUV - input.uv) / (uniforms.size.xy * 2.f));
            half4 prior = cloudPrev.sample(smoothEdge, prevUV, level(0));
            float alphaDiff = abs(float(result.a - prior.a));
            float blend = mix(0.32f, 0.65f, saturate(smoothstep(0.f, 6.f, motion) + smoothstep(0.25f, 0.65f, alphaDiff) * 0.45f));
            blend = max(blend, mix(0.32f, 0.92f, smoothstep(0.5f, 3.5f, parallaxSpread)));
            result = mix(prior, result, half(blend));
        }
    }
    return result;
}

// For a surface inside or behind the layer. The sky lies behind all of it.
inline half3 throughClouds(half3 scene, float2 uv, float3 direction, float distance,
                           constant Resolve &uniforms, texture2d<half> layers) {
    float2 span = cloudSpan(direction.y, uniforms.cloud);
    if (span.y <= 0.f || distance <= span.x) return scene;
    half4 cloud = layers.sample(smoothEdge, uv, level(0));
    if (cloud.a >= 0.999h) return scene;
    float frac = saturate((distance - span.x) / span.y);
    if (frac < 0.999f) {
        float totalTau = -log(max(float(cloud.a), 1.e-4f));
        float partT = exp(-totalTau * frac);
        float scale = (1.f - partT) / max(1.f - float(cloud.a), 1.e-4f);
        return scene * half(partT) + cloud.rgb * half(scale);
    }
    return scene * cloud.a + cloud.rgb;
}

inline half3 rainCurtain(half3 scene, float3 direction, float distance, constant Resolve &uniforms, texture2d<half> noise) {
    if (direction.y >= 0.36f || distance <= 56.f) return scene;
    float curtainReach = min(distance, 300.f);
    float2 stormPos = uniforms.wind + direction.xz * curtainReach
                    + float2(0.12f, 0.03f) * (direction.y * curtainReach);
    float core = noise.sample(repeatLinear, stormPos / cloudPeriod, level(0)).r;
    float azimuth = atan2(direction.x, direction.z) / (2.f * M_PI_F);
    float streak = noise.sample(repeatLinear, float2(azimuth * 22.f, direction.y * 1.8f + uniforms.eyeTime.w * 0.045f), level(0)).r;
    float rain = smoothstep(0.34f, 0.70f, core + 0.12f * uniforms.weather.z) * (0.56f + 0.44f * streak);
    rain *= smoothstep(56.f, 260.f, distance) * uniforms.weather.x * (1.f - smoothstep(0.12f, 0.36f, direction.y));
    float3 curtainCol = uniforms.white.rgb * mix(float3(0.34f, 0.38f, 0.47f), float3(0.22f, 0.26f, 0.34f), uniforms.weather.z);
    return mix(scene, half3(curtainCol), half(saturate(rain * 0.68f)));
}

// Nothing darker than this glows.
constant half glareStart = 0.56h;

// The part of a color that glows.
inline half3 glare(half3 color, bool isSky) {
    half peak = brightest(color);
    if (isSky) {
        constexpr half knee = 0.28h, threshold = glareStart + knee;
        half soft = clamp(peak - threshold + knee, 0.h, 2.h * knee);
        soft = (soft * soft) / (4.h * knee);
        return min(color * (max(soft, peak - threshold) / max(peak, 1.e-4h)), half3(3.8h));
    }
    return min(color * (smoothstep(glareStart, 0.96h, peak) * 1.45h), half3(3.8h));
}

inline half3 brightSky(half3 color) {
    half3 peak = max(color - half(skyKnee), 0.h);
    return min(color, half(skyKnee)) + peak / max(1.h - half(skyCurve) * peak, 0.06h);
}

// Blocks of 4x4 pixels. The glow of a pixel on itself is left to the resolve.
fragment half4 bloomPrefilter(ScreenPosition input [[stage_in]], constant Resolve &uniforms [[buffer(0)]],
                              texture2d<half> scene [[texture(0)]], depth2d<float> depth [[texture(1)]]) {
    half3 color = 0.h;
    half total = 0.h;
    for (uint index = 0; index < 4; ++index) {
        float2 uv = input.uv + (float2(index & 1u, index >> 1u) * 2.f - 1.f) * uniforms.size.xy;
        half3 light = scene.sample(smoothEdge, uv, level(0)).rgb;
        light *= light;
        bool isSky = depth.sample(texel, uv) <= 0.f;
        light = glare(isSky && uniforms.size.w == 0.f ? brightSky(light) : light, isSky);
        if (isSky && uniforms.sun.w > 0.f) {
            // Only a bright, unobstructed part of the solar disc feeds
            // the existing bloom pyramid. No flare through a canopy.
            float2 offset = (uv - uniforms.sun.xy) * float2(uniforms.size.y / uniforms.size.x, 1.f);
            half solar = half(uniforms.sun.w * saturate(1.f - dot(offset, offset) * 135.f));
            light *= 1.h + solar * smoothstep(0.42h, 1.6h, brightest(light)) * half3(0.48h, 0.38h, 0.22h);
        }
        half weight = 1.h / (1.h + svgfLuma(light));
        color += light * weight;
        total += weight;
    }
    color /= total;
    half exposure = 0;
    if (!volumetric && uniforms.sun.w > 0.f) {
        uint samples = quality == 0 ? 4 : quality == 1 ? 8 : quality == 2 ? 12 : 16;
        float2 stride = (uniforms.sun.xy - input.uv) / float(samples);
        for (uint index = 0; index < samples; ++index) {
            float2 uv = input.uv + (float(index) + 0.5f) * stride;
            exposure += depth.sample(texel, uv) <= 0.f ? 1.h / half(samples) : 0.h;
        }
    }
    return half4(color, exposure * 0.5h);
}

fragment half4 bloomDown(ScreenPosition input [[stage_in]], constant float4 &step [[buffer(0)]],
                         texture2d<half> source [[texture(0)]]) {
    float2 d = step.xy;
    half4 sum = source.sample(smoothEdge, input.uv, level(0)) * 4.h;
    sum += source.sample(smoothEdge, input.uv + float2(-d.x, -d.y), level(0));
    sum += source.sample(smoothEdge, input.uv + float2( d.x, -d.y), level(0));
    sum += source.sample(smoothEdge, input.uv + float2(-d.x,  d.y), level(0));
    sum += source.sample(smoothEdge, input.uv + float2( d.x,  d.y), level(0));
    return sum * 0.125h;
}

inline half4 bloomTent(texture2d<half> source, float2 uv, float2 d) {
    half4 sum = source.sample(smoothEdge, uv, level(0)) * 4.h;
    sum += (source.sample(smoothEdge, uv + float2(-d.x, 0.f), level(0))
          + source.sample(smoothEdge, uv + float2( d.x, 0.f), level(0))
          + source.sample(smoothEdge, uv + float2(0.f, -d.y), level(0))
          + source.sample(smoothEdge, uv + float2(0.f,  d.y), level(0))) * 2.h;
    sum += source.sample(smoothEdge, uv + float2(-d.x, -d.y), level(0))
         + source.sample(smoothEdge, uv + float2( d.x, -d.y), level(0))
         + source.sample(smoothEdge, uv + float2(-d.x,  d.y), level(0))
         + source.sample(smoothEdge, uv + float2( d.x,  d.y), level(0));
    return sum * 0.0625h;
}

constant half bloomShare = 0.66h;

fragment half4 bloomUp(ScreenPosition input [[stage_in]], constant float4 &step [[buffer(0)]],
                       texture2d<half> source [[texture(0)]]) {
    return half4(bloomShare * bloomTent(source, input.uv, step.xy).rgb, 0.h);
}

// The finest level with the wider ones around it. Alpha holds the light shafts.
fragment half4 bloomMerge(ScreenPosition input [[stage_in]], constant float4 &step [[buffer(0)]],
                          texture2d<half> source [[texture(0)]], texture2d<half> wide [[texture(1)]]) {
    half4 near = bloomTent(source, input.uv, step.xy);
    return half4(bloomShare * (near.rgb + bloomShare * bloomTent(wide, input.uv, step.zw).rgb),
                 near.a + source.sample(texel, input.uv, level(0)).a);
}

// Contact shading for blocks of 2x2 pixels, with the reciprocal depth of their first pixel. It lasts for a few
// frames, and the resolve finds the place of a surface on it.
fragment half4 occlusion(ScreenPosition input [[stage_in]], constant Resolve &uniforms [[buffer(0)]],
                         texture2d<half> scene [[texture(0)]], depth2d<float> depth [[texture(1)]]) {
    constexpr float2 offsets[10] = {float2(0.24f, 0.09f), float2(-0.29f, 0.34f),
                                    float2(-0.56f, -0.35f), float2(0.68f, -0.59f),
                                    float2(0.32f, 0.57f), float2(-0.04f, -0.27f),
                                    float2(-0.74f, 0.17f), float2(0.71f, 0.2f),
                                    float2(-0.07f, 0.85f), float2(-0.13f, -0.91f)};
    constexpr uint counts[4] = {4, 4, 6, 10};
    float2 pixel = uniforms.size.xy, corner = 2.f * floor(input.position.xy) * pixel, uv = corner + 0.5f * pixel;
    float4 block = depth.gather(texel, corner + pixel);
    if (block.w <= 0.f) return half4(1.h, 1.h, 1.h, 0.h);
    float4 right = 2.f * pixel.x * uniforms.inverse[0], down = -2.f * pixel.y * uniforms.inverse[1];
    float4 origin = (2.f * uv.x - 1.f) * uniforms.inverse[0] + (1.f - 2.f * uv.y) * uniforms.inverse[1] + uniforms.inverse[3];
    float4 first = origin + block.w * uniforms.inverse[2];
    float4 beside = origin + right + block.z * uniforms.inverse[2], below = origin + down + block.x * uniforms.inverse[2];
    float3 position = first.xyz / first.w;
    float3 stepX = beside.xyz / beside.w - position, stepY = below.xyz / below.w - position;
    float3 axis = cross(stepX, stepY);
    float footprint = max(dot(stepX, stepX), dot(stepY, stepY)), distance = length(position);
    half4 clear = half4(1.h, 1.h, 1.h, half(first.w));
    if (distance >= 96.f || footprint >= 0.0004f * distance * distance || dot(axis, axis) <= 1.e-16f) return clear;
    float3 normal = normalize(axis);
    if (dot(normal, position) > 0.f) normal = -normal;
    float radius = clamp(0.39f / max(1.f, distance), 0.003f, 0.042f);
    float obscured = 0, taken = 0;
    half3 bounce = 0;
    for (uint index = 0; index < counts[quality]; ++index) {
        // A clear neighborhood in all four directions rarely has a
        // meaningful contribution at the remaining six offsets.
        if (quality == 3 && index == 4 && simd_max(obscured) < 0.01f) break;
        float2 point = saturate(uv + offsets[index] * radius);
        float2 shift = (point - uv) * float2(2.f, -2.f);
        float4 sample = origin + shift.x * uniforms.inverse[0] + shift.y * uniforms.inverse[1]
                      + depth.sample(texel, point, level(0)) * uniforms.inverse[2];
        float3 delta = sample.xyz / max(1.e-6f, sample.w) - position;
        float squared = max(1.e-6f, dot(delta, delta));
        float weight = max(0.f, dot(normal, delta) * rsqrt(squared) - 0.08f) / (1.f + 3.5f * squared);
        obscured += weight;
        taken += 1.f;
        if (quality >= 2) {
            half3 incoming = scene.sample(texel, point, level(0)).rgb;
            bounce += incoming * incoming * half(weight);
        }
    }
    half attenuation = half((1.f - smoothstep(64.f, 96.f, distance)) / taken);
    // The closest occluders close off more sky. Their own color still
    // reaches the receiver as diffuse fill, strongest on a bright surface.
    half strength = half(uniforms.effects.w) * attenuation;
    half shade = max(0.24h, 1.h - 1.52h * half(obscured) * strength);
    return half4(shade + bounce * (0.83h * strength), clear.a);
}

// The nearness is the reciprocal depth. On a plane it is linear across the screen, so filtering keeps it exact.
inline half3 contactShade(texture2d<half> shade, float2 uv, float nearness) {
    half4 near = shade.sample(smoothEdge, uv, level(0));
    if (abs(float(near.a) - nearness) < 0.03f * nearness) return near.rgb;
    float2 size = float2(shade.get_width(), shade.get_height()), base = floor(uv * size - 0.5f);
    half4 gaps = abs(shade.gather(smoothEdge, (base + 1.f) / size, int2(0), component::w) / half(nearness) - 1.h);
    half closest = min(min(gaps.x, gaps.y), min(gaps.z, gaps.w));
    if (closest > 0.3h) return 1.h;
    float2 place = closest == gaps.w ? float2(0.f) : closest == gaps.z ? float2(1.f, 0.f)
                 : closest == gaps.y ? float2(1.f) : float2(0.f, 1.f);
    return shade.sample(texel, (base + place + 0.5f) / size, level(0)).rgb;
}

inline half3 agxToneMap(float3 hdr, float exposure, float tone, float contrast, float saturation) {
    const float3x3 agxInset = float3x3(
        float3(0.842364f, 0.042330f, 0.042378f),
        float3(0.078423f, 0.878501f, 0.078437f),
        float3(0.079213f, 0.079169f, 0.879185f));
    const float3x3 agxOutset = float3x3(
        float3( 1.197042f, -0.052904f, -0.052979f),
        float3(-0.098017f,  1.151861f, -0.098040f),
        float3(-0.099025f, -0.098956f,  1.151019f));
    float t = clamp(tone, 0.f, 1.6f);
    float insetMix = saturate(t / 1.4f);
    float3x3 rest = float3x3(1.f) * (1.f - insetMix);
    float3 x = (rest + agxInset * insetMix) * max(hdr * exposure, 0.f);
    x *= 1.f - 0.070f * min(t, 1.35f) * (x / (x + 0.055f));
    float shoulder = clamp(0.84f - 0.28f * min(t, 1.5f), 0.42f, 0.84f);
    float3 d = max(x - shoulder, 0.f);
    // Unit slope at the knee, then roll off smoothly toward display white.
    float3 y = x - d * (d / (d + (1.f - shoulder)));
    float3 outLin = saturate((rest + agxOutset * insetMix) * y);
    // The sRGB curve, blended into a plain power near black.
    float3 stops = log2(max(outLin, 1.e-7f));
    half3 color = 1.055h * exp2(half3(stops * (1.f / 2.4f))) - 0.055h;
    if (any(outLin < 0.026f)) {
        half3 lit = select(color, half3(outLin * 12.92f), outLin <= 0.0031308f);
        color = mix(exp2(half3(stops * (1.f / 2.08f))), lit, half3(smoothstep(0.002f, 0.026f, outLin)));
    }
    half luma = dot(color, half3(0.2126h, 0.7152h, 0.0722h));
    half darkGuard = smoothstep(0.02h, 0.16h, luma);
    half amount = half(0.34f * min(t, 1.5f)) * darkGuard + half(1.05f * (contrast - 1.f));
    half curve = (luma - 0.5h) * luma * (1.h - luma);
    half sat = half((1.f + 0.07f * min(t, 1.5f)) * saturation);
    // Ease only the brightest chroma toward white. Leave the luminance
    // curve intact so the fine edges of sun glints survive.
    sat *= 1.h - 0.18h * half(min(t, 1.f)) * smoothstep(0.78h, 1.h, luma);
    return saturate(mix(half3(luma), color, sat) + amount * curve);
}

// The curve is a lookup by the logarithm of each channel. The table ends at 16 times white.
constant uint toneSize = 64;
constant float toneStops = 16.f, toneScale = 4096.f;

kernel void tabulateTone(texture3d<half, access::write> table [[texture(0)]], constant float4 &look [[buffer(0)]],
                         uint3 index [[thread_position_in_grid]]) {
    float3 light = (exp2(float3(index) * (toneStops / float(toneSize - 1))) - 1.f) / toneScale;
    table.write(half4(agxToneMap(light, look.x, look.y, look.z, look.w), 1.h), index);
}

inline half3 toneMap(half3 light, texture3d<half> table, float gain) {
    float3 stops = log2(1.f + (toneScale * gain) * float3(light));
    return table.sample(smoothEdge, stops * (float(toneSize - 1) / (toneStops * float(toneSize))) + 0.5f / float(toneSize), level(0)).rgb;
}

// False when MetalFX takes over the temporal pass and reads the graded frame.
constant bool temporal [[function_constant(11)]];

struct Resolved {
    half4 output [[color(0)]];
    half4 history [[color(1), function_constant(temporal)]];
};

inline half3 grade(half3 color, texture2d<half> lut) {
    float3 cube = float3(color) * 63.f;
    uint lower = uint(cube.b);
    uint upper = min(63u, lower + 1u);
    float2 sample = (cube.rg + 0.5f) / 512.f;
    float2 first = sample + float2(lower & 7u, lower >> 3u) * 0.125f;
    float2 second = sample + float2(upper & 7u, upper >> 3u) * 0.125f;
    return mix(lut.sample(smoothEdge, first, level(0.f)).rgb, lut.sample(smoothEdge, second, level(0.f)).rgb,
               half(fract(cube.b)));
}

// All of these run straight across the screen.
struct ResolvePosition {
    float4 position [[position]];
    float2 uv [[center_no_perspective]];
    float4 origin [[center_no_perspective]];
    float4 previous [[center_no_perspective, function_constant(temporal)]];
    float3 place [[center_no_perspective]];
    // Where the direction lies on images from earlier cameras.
    float3 cloud [[center_no_perspective]], glow [[center_no_perspective]];
    float3 fog [[center_no_perspective, function_constant(volumetric)]];
};

vertex ResolvePosition resolveScreen(uint index [[vertex_id]], constant Resolve &uniforms [[buffer(0)]]) {
    float2 point = float2(index == 1 ? 3 : -1, index == 2 ? 3 : -1), uv = point * float2(0.5f, -0.5f) + 0.5f;
    float4 clip = float4(point, 0, 1);
    ResolvePosition result = {};
    result.position = clip;
    result.uv = uv;
    result.origin = uniforms.inverse * clip;
    if (temporal) result.previous = uniforms.reprojection * clip;
    result.place = (uniforms.shadeMap * clip).xyw;
    result.cloud = uniforms.cloudMap * float3(uv, 1.f);
    result.glow = uniforms.glowMap * float3(uv, 1.f);
    if (volumetric) result.fog = uniforms.fogMap * float3(uv, 1.f);
    return result;
}

fragment Resolved resolve(ResolvePosition input [[stage_in]], constant Resolve &uniforms [[buffer(0)]],
                          texture3d<half> fog [[texture(6), function_constant(volumetric)]],
                          texture2d<half> clouds [[texture(7), function_constant(stormClouds)]],
                          texture2d<half, access::read> blueNoise [[texture(9)]],
                          texture2d<half> scene [[texture(0)]], depth2d<float> depth [[texture(1)]],
                          texture2d<half> history [[texture(2), function_constant(temporal)]], texture2d<half> glow [[texture(3)]],
                          texture2d<half> lut [[texture(4), function_constant(customTexture)]],
                          texture2d<half> layers [[texture(5)]], texture2d<half> shade [[texture(10)]],
                          texture3d<half> tones [[texture(11)]]) {
    float2 pixel = uniforms.size.xy, uv = input.uv;
    float currentDepth = depth.sample(texel, uv);
    half4 source = scene.sample(texel, uv);
    half3 center = source.rgb;
    float2 outside = (float2(uint2(input.position.xy) & 1u) * 2.f - 1.f) * pixel;
    half3 horizontal = quad_shuffle_xor(center, 1);
    half3 vertical = quad_shuffle_xor(center, 2);
    half4 nextX = scene.sample(texel, uv + float2(outside.x, 0));
    half4 nextY = scene.sample(texel, uv + float2(0, outside.y));
    half3 outerX = nextX.rgb, outerY = nextY.rgb;
    bool water = source.a == rippledWater;
    bool waterInterior = quad_all(water) && nextX.a == rippledWater && nextY.a == rippledWater;
    half3 sum = horizontal + outerX + vertical + outerY;
    if (waterInterior) {
        // A ripple can swing one ray between a leaf and open sky. Suppress
        // that outlier before it sets the history bounds. Smooth gradients
        // agree with the four-neighbor mean and keep their original shape.
        half3 delta = sum * 0.25h - center;
        half amount = saturate(brightest(abs(delta)) * 9.h - 36.h / 255.h);
        // Fade around the ray cutoff using the flat surface Fresnel. The
        // bottom stays sharp and a passing wave cannot toggle the filter.
        float weight = waterFresnel(abs(normalize(input.origin.xyz).y));
        float band = 0.35f * waterTraceThreshold;
        amount *= half(smoothstep(waterTraceThreshold - band, waterTraceThreshold + band, weight));
        center += delta * (amount * (2.h / 3.h));
    }
    half3 low = min(center, min(min(horizontal, outerX), min(vertical, outerY)));
    half3 high = max(center, max(max(horizontal, outerX), max(vertical, outerY)));
    half3 resolved = center, sharpened = center;
    // Neither the history nor sharpening shows where a pixel looks like its neighbors.
    if (any(high - low > 2.5h / 255.h)) {
        if (temporal && uniforms.size.z > 0) {
            // Texture coordinates and depth in the last frame.
            float4 previous = input.previous + uniforms.reprojection[2] * currentDepth;
            float3 prior = previous.xyz / previous.w;
            half4 sample = history.sample(smoothEdge, prior.xy, level(0));
            float code = 8191.f * prior.z, last = float(exp2(sample.a * 13.h)) - 1.f;
            if (previous.w > 0.f && all(prior.xy == saturate(prior.xy)) && abs(last - code) <= max(0.041f, code * 0.035f)) {
                half3 clamped = clamp(sample.rgb, low, high);
                float2 shift = (prior.xy - uv) / (18.f * pixel);
                half motion = half(saturate(dot(shift, shift)));
                half blend = 0.84h - 0.57h * motion * (2.h - motion);
                half3 change = abs(center - clamped), excess = max(change - 0.5h * (high - low), 0.h);
                half residual = saturate(dot(excess, excess) * 16.4h - 0.2h);
                half trust = (1.h - residual * (1.5h - 0.5h * residual)) * exp(-1.4h * length(change));
                resolved = mix(center, clamped, blend * trust);
            }
        }
        half3 weight = -half(uniforms.effects.z) * sqrt(saturate(min(low, 1.h - high) / max(high, 0.001h)));
        sharpened = clamp((resolved + weight * sum) / (1.h + 4.h * weight), low, high);
        if (temporal) {
            half3 across = horizontal - outerX;
            half3 along = vertical - outerY;
            half energy = dot(across, across) + dot(along, along);
            half diagonal = 2.h * abs(dot(across, along)) / (energy + 0.015h);
            sharpened = mix(sharpened, sum * 0.25h, 0.375h * diagonal * diagonal);
        }
    }
    float4 origin = input.origin;
    float4 sample = origin + uniforms.inverse[2] * currentDepth;
    float3 point = sample.xyz / max(1.e-6f, sample.w);
    float distance = length(point);
    half3 radiance = sharpened * sharpened;
    if (currentDepth <= 0.f && uniforms.size.w == 0.f) radiance = brightSky(radiance);
    half3 glowing = 0.h;
    if (brightest(radiance) > glareStart) glowing = glare(radiance, currentDepth <= 0.f);
    if (currentDepth > 0.f && distance < 96.f) {
        float3 place = input.place + uniforms.shadeMap[2].xyw * currentDepth;
        radiance *= contactShade(shade, place.xy / place.z, sample.w / place.z);
    }
    if (uniforms.size.w && currentDepth > 0.f) {
        float3 ratio = biomeWaterRatio(uniforms.waterTint);
        float turbidity = 1.f + 0.32f * saturate(1.f - ratio.b) - 0.15f * saturate(ratio.g - 1.15f);
        float3 scatterLin = deepWater(ratio) * uniforms.sun.z;
        scatterLin.gb *= float2(1.f + 0.36f * (uniforms.water.y - 1.f), 1.f - 0.24f * (uniforms.water.y - 1.f));
        float3 ext = float3(0.052f, 0.025f, 0.017f) * mix(float3(1.f), 1.f / ratio, 0.55f) * turbidity;
        radiance = mix(half3(scatterLin), radiance, half3(exp(-distance * max(0.15f, 2.f - uniforms.water.x) * ext)));
    }
    half4 light = glow.sample(smoothEdge, input.glow.xy / input.glow.z, level(0));
    half3 shafts = 0;
    if (!volumetric && uniforms.sun.w > 0.f) {
        float facing = saturate(1.f - length(uv - uniforms.sun.xy));
        shafts = half3(1, 0.85h, 0.53h) * light.a * half(uniforms.sun.w * (1.f - exp(-distance * 0.018f))
               * (0.025f + 0.13f * pow(facing, 6.f)));
    }
    half3 headroom = currentDepth > 0.f ? saturate(1.h - radiance) : half3(1);
    radiance += headroom * (shafts * half(uniforms.effects.y)) + (light.rgb + glowing) * half(0.085f * uniforms.color.w);
    if (uniforms.cloud.y > 0.f) {
        // Seen from below, everything under the layer is in front of it. The same holds from above for what towers over it.
        float2 margin = float2(0.f, cloudHeight) + uniforms.cloud.x;
        bool clear = currentDepth > 0.f && ((point.y < margin.x && margin.x > 0.f) || (point.y > margin.y && margin.y < 0.f));
        if (stormClouds && uniforms.weather.x > 0.1f) {
            float3 direction = normalize(origin.xyz * uniforms.inverse[2].w - uniforms.inverse[2].xyz * origin.w);
            radiance = rainCurtain(radiance, direction, currentDepth > 0 ? distance : uniforms.cloud.y, uniforms, clouds);
        }
        if (!clear) {
            float2 place = input.cloud.xy / input.cloud.z;
            if (currentDepth > 0.f) {
                radiance = throughClouds(radiance, place, point / distance, distance, uniforms, layers);
            } else {
                half4 cloud = layers.sample(smoothEdge, place, level(0));
                radiance = radiance * cloud.a + cloud.rgb;
            }
        }
    }
    if (volumetric) {
        float layer = sqrt(saturate((currentDepth > 0.f ? distance : mistRange) / mistRange));
        float slice = (layer * (fog.get_depth() - 1) + 0.5f) / fog.get_depth();
        half4 scattering = fog.sample(smoothEdge, float3(input.fog.xy / input.fog.z, slice), level(0));
        radiance = radiance * scattering.a + scattering.rgb;
    }
    half3 color = toneMap(radiance, tones, uniforms.color.x);
    if (customTexture) color = grade(color, lut);
    half2 dither = blueNoise.read(uint2(input.position.xy) & 127u).rg;
    color = saturate(color + (dither.x + dither.y - 1.h) * (0.5h / 255.h));
    Resolved result;
    result.output = half4(color, temporal ? 1.h : (water ? veil : source.a));
    if (temporal) result.history = half4(resolved, half(log2(1.f + 8191.f * currentDepth) / 13.f));
    return result;
}
