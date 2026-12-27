#include <metal_stdlib>
#include <metal_raytracing>
using namespace metal;
using namespace metal::raytracing;

constant uint quality [[function_constant(5)]];
constant bool customTexture [[function_constant(6)]];
struct Appearance {
    float4 sky, lighting, water, color, material, effects;
};
struct View {
    float4x4 clip;
    float4x4 inverse;
    float4 eyeTime;
};
struct Environment {
    float4 sun, haze;
    float4x4 light;
    float4 settings;
    Appearance look;
    float4 sunlight, skyFactors;
    float4 clouds, cloudWhite;
    float2 cloudSlope;
    float cloudDistance, localRange;
    uint4 surface;
    float4 fieldOrigin;
    float4 weather;
    float4x4 mountain;
    float3 glassLow, glassHigh;
    float waterLevel;
    texture2d<half> skyView;
    texture3d<half> aerialView;
    float4 climate, waterTint, moonlight;
};
struct Vertex { packed_float3 position; uint tint, uv, light; };
struct Batch {
    packed_float3 origin;
    uint facing;
    packed_short3 low, high;
    float movement;
    uint2 span;
    device const uint *words;
};
struct Geometry { device const Vertex *layer[2]; };

kernel void coverage(texture2d<half, access::read> atlas [[texture(0)]], device uint *mask [[buffer(0)]],
                     uint index [[thread_position_in_grid]]) {
    uint width = atlas.get_width(), height = atlas.get_height();
    if (!index) {
        mask[0] = width;
        mask[1] = height;
    }
    uint bits = 0;
    for (uint lane = 0; lane < 32; ++lane) {
        uint address = index * 32 + lane;
        if (address < width * height)
            bits |= uint(atlas.read(uint2(address % width, address / width)).a >= 0.5h) << lane;
    }
    mask[index + 2] = bits;
}
struct Surface { float2 uv; half3 tint; half2 lightUV; };
struct Hit { float distance; half3 color; half opacity; half2 lightUV; };
constant uint translucentRay = 1u << 24;
struct LocalSource { float4 position, color; };
struct LocalLights {
    uint count, fogMask;
    LocalSource sources[8];
};
constant uint effects [[function_constant(7)]];
constant bool useModels [[function_constant(8)]];
inline bool grass(uint material) {
    return material == 4 || material == 6;
}
using Table = intersection_function_table<triangle_data, instancing>;
using ModelTable = intersection_function_table<triangle_data>;
inline Surface interpolate(device const Vertex *vertices, uint primitive, float2 barycentric);
inline Hit hardwareTrace(ray path, instance_acceleration_structure scene,
                         device const Geometry *bases, texture2d<half> atlas, Table table);
constant uint corners[6] = {0, 1, 2, 2, 3, 0};
constexpr sampler texel(coord::normalized, address::clamp_to_edge, filter::nearest);
constexpr sampler repeatLinear(coord::normalized, address::repeat, filter::linear);
constexpr sampler lightSampler(coord::normalized, address::clamp_to_edge, filter::linear);

inline Surface unpack(Vertex entry) {
    float2 coords = float2((uint2(entry.uv) >> uint2(0, 16)) & 32767) / 32768.f;
    half3 color = half3((uint3(entry.tint) >> uint3(0, 8, 16)) & 255) / 255.h;
    half2 lightUV = half2((uint2(entry.light) >> uint2(0, 8)) & 255) / 256.h;
    return {coords, color, lightUV};
}

constant bool solidCaster [[function_constant(9)]];

inline bool visible(Batch batch, constant View &view, Landscape::Part part) {
    float4x4 rows = transpose(view.clip);
    float3 low = float3(batch.origin) + float3(batch.low) * (1.f / 32.f);
    float3 high = float3(batch.origin) + float3(batch.high) * (1.f / 32.f);
    float3 gap = max(max(low - view.eyeTime.xyz, view.eyeTime.xyz - high), 0.f);
    float distance2 = dot(gap, gap);
    if (part != Landscape::all) {
        bool nearby = distance2 <= Landscape::windRange * Landscape::windRange;
        if (!(part & (!nearby ? Landscape::remote : batch.movement > 0.f ? Landscape::moving : Landscape::still))) return false;
    }
    uint face = batch.facing;
    if (solidCaster && face < 6 && !batch.movement) {
        float facing = rows[2][face % 3];
        if (face < 3 ? facing < 0.f : facing > 0.f) return false;
    } else if (face < 6 && any(rows[3].xyz != 0.f)) {
        uint axis = face % 3;
        float camera = view.eyeTime[axis];
        if ((face < 3 ? camera < low[axis] : camera > high[axis]) && distance2 >= batch.movement * batch.movement)
            return false;
    }
    float4 planes[] = {rows[3] + rows[0], rows[3] - rows[0], rows[3] + rows[1],
                       rows[3] - rows[1], rows[2], rows[3] - rows[2]};
    for (uint plane = 0; plane < 6; ++plane) {
        float3 point = select(low, high, planes[plane].xyz >= 0.f);
        if (dot(planes[plane], float4(point - view.eyeTime.xyz, 1)) < -0.001f) return false;
    }
    return true;
}

struct RasterReference {
    device const Batch *batch;
};

// Integers keep fast math from folding the anchor into the camera position.
inline float3 anchored(float3 origin, constant int3 &anchor) {
    return float3(int3(origin) - anchor);
}

constant bool mainTerrain [[function_constant(4)]];

[[object]] void dispatchTerrain(object_data Batch &draw [[payload]], mesh_grid_properties grid,
                                uint index [[threadgroup_position_in_grid]], constant View &view [[buffer(0)]],
                                constant Landscape::Part &selection [[buffer(2), function_constant(mainTerrain)]],
                                device const RasterReference *references [[buffer(1)]],
                                constant int3 &anchor [[buffer(4)]]) {
    Batch batch = *references[index].batch;
    batch.origin = anchored(batch.origin, anchor);
    auto part = mainTerrain ? selection : Landscape::all;
    uint count = visible(batch, view, part) ? (batch.span.y + 31) / 32 : 0;
    if (count) draw = batch;
    grid.set_threadgroups_per_grid(uint3(count, 1, 1));
}

inline float3 decodePosition(device const uint *packed, float3 origin) {
    constexpr uint3 shift = uint3(0, 10, 20);
    uint3 high = (uint3(packed[0]) >> shift) & 1023u;
    uint3 low = (uint3(packed[1]) >> shift) & 1023u;
    return origin + float3((high << 10) | low) / 32768.f;
}

constant bool bareMesh [[function_constant(3)]];
// Shadows and repeated water need no more than their place.
constant bool bare = is_function_constant_defined(bareMesh) && bareMesh;
constant uint worldEffects = is_function_constant_defined(effects) ? effects : 0u;
constant bool projectClouds = (worldEffects & Feature::cloudShadows) != 0;
constant bool dynamicLight = (effects & Feature::dynamicLights) != 0;
constant bool useSurface = (worldEffects & Feature::detailMaterials) != 0;
constant bool useMaps = (worldEffects & Feature::surfaceMaps) != 0;
constant bool softShadows = (effects & Feature::softLighting) != 0;
constant bool blockLights = (effects & Feature::coloredBlocks) != 0;
constant bool multiBounce = (effects & Feature::bounceVolume) != 0;
constant bool pathLight = (effects & Feature::pathMode) != 0;
constant bool cachedBounce = multiBounce && !pathLight;
constant bool readMedia = multiBounce || blockLights;
constant bool photo = (effects & Feature::accumulation) != 0;
constant bool cachedLamps = multiBounce && dynamicLight && !photo;
constant bool localShadows = (effects & Feature::localShadows) != 0;
constant bool blockShadowing = (effects & Feature::blockShadows) != 0;
constant bool writeGuides = (effects & (Feature::metalDenoise | Feature::glossySurfaces)) != 0 || multiBounce || blockShadowing;
constant bool denoiseRays = (effects & Feature::metalDenoise) != 0;
constant bool compositeGuides = multiBounce || blockShadowing;
struct MovingObject { float4 position, change; };
struct Motion {
    uint count;
    float jitterX, jitterY, inverseTicks;
    MovingObject objects[32];
    float4x4 worldToView, viewToClip;
    float4 weather;
    float4 climate;
    float4 waterTint;
};
constant bool wakes = (effects & Feature::interactiveWater) != 0;
constant bool wetSurface = (worldEffects & Feature::wetGround) != 0;
constant bool glossy = (effects & Feature::glossySurfaces) != 0;
constant bool refractive = (effects & Feature::waterOptics) != 0;
constant bool wakeCaustics = refractive && wakes;
constant bool sampleCells = refractive || blockLights;
constant bool sampleRoof = refractive || wetSurface;
constant bool mountainShadows = (worldEffects & Feature::terrainShadows) != 0;
constant bool atmospheric = (worldEffects & Feature::scatteringSky) != 0;
constant bool volumetric = (effects & Feature::fogLighting) != 0;
constant bool stormClouds = (effects & Feature::weatherClouds) != 0;
constant bool softWater = (worldEffects & Feature::softWater) != 0;
constant bool otherWorld = (worldEffects & Feature::otherWorld) != 0;
struct Air { half clear; half3 haze; };
inline float cloudLight(float3 point, float skylight, constant Environment &light, texture2d<half> shade);
inline float mountainCover(float3 relative, constant Environment &light, depth2d<float> mountains, float local);
inline Air airBetween(float3 relative, float distance, float rangeFog, float3 fallbackHaze, constant Environment &light);
inline half3 airTint(half clear, constant Environment &light);

inline bool moonlit(constant Environment &light) {
    return light.sun.y < -0.015f && light.moonlight.w > 0.001f;
}

inline bool leafy(uint material) {
    return (0x5cu >> material) & 1u;
}

inline half diffuseShare(half3 normal, half3 beam, uint material) {
    half angle = dot(normal, beam);
    return leafy(material) ? 0.5h + 0.5h * abs(angle) : max(0.h, angle);
}

// Retain sky fill in shadow. Directional visibility belongs to the beam,
// not to light arriving from the rest of the hemisphere.
inline half3 dayExposure(half up, half facing, half skylight, half visibility, bool shadedFace, constant Environment &light) {
    // Block vertex colors already darken vertical faces for the vanilla sky.
    // Relax that bias for directional light. Crossed plant quads are unshaded.
    half side = shadedFace ? 1.h - abs(up) : 0.h;
    // The upper hemisphere is cool. Downward faces see warmer ground
    // bounce. Keep the open-sky peak while separating sunlight from shade.
    half3 sky = mix(half3(0.64h, 0.56h, 0.44h), half3(0.57h, 0.71h, 0.94h), up * 0.5h + 0.5h);
    half3 indirect = sky * (half(light.look.lighting.y) * (1.h + 0.36h * side));
    half3 direct = half3(light.sunlight.xyz) * ((2.54h + 2.38h * side) * facing * visibility);
    return mix(half3(1), indirect + direct, skylight * half(light.sunlight.w))
         * mix(half(light.look.lighting.w), 1.h, skylight);
}

inline half3 expose(half3 color, half3 exposure) {
    return color * exposure / (1.h + color * max(exposure - 1.h, 0.h));
}

inline half3 moonExposure(half3 normal, uint material, half skylight, half visibility, constant Environment &light) {
    half3 beam = half3(light.moonlight.rgb) * 1.28h * diffuseShare(normal, half3(-light.sun.xyz), material);
    return mix(half3(1.h), half3(0.78h, 0.86h, 1.02h) + beam, skylight * half(light.moonlight.w) * visibility);
}

// How much of a place is up to the sun map, and not to the mountain map around it.
inline float sunMapShare(float3 receiver, float distance, constant Environment &light) {
    return (1.f - smoothstep(0.78f, 1.f, distance / light.settings.y))
         * (1.f - smoothstep(0.94f, 1.f, max(abs(receiver.x), abs(receiver.y))));
}

// The passes over solid and cutout blocks. What changes slowly across a block is worked out for its corners.
constant bool landPass [[function_constant(13)]];
constant bool land = is_function_constant_defined(landPass) && landPass;
constant bool projectMountains = land && mountainShadows;
// Neither rain, stained glass nor water around the camera.
constant bool plainLand [[function_constant(12)]];
constant bool plain = is_function_constant_defined(plainLand) && plainLand;
constant bool maskedLand [[function_constant(1)]];
constant bool masked = is_function_constant_defined(maskedLand) && maskedLand;
constant bool relief = useSurface && !useMaps && !masked;
// The daylight needs the normal of the pixel only where that differs from the one of the face.
constant bool faceLight = !(useMaps || relief || (wetSurface && !plain));
// What the corners hand over to the pixels.
constant bool coated = !bare;
constant bool shaded = projectClouds && land;
constant bool rounded = softWater && !land;
constant bool litFace = land && faceLight;
// Air that is more than a gray veil growing with the distance, or no room left for that.
constant bool tintedAir = atmospheric || otherWorld || mountainShadows;

struct Pixel {
    float4 clip [[position, invariant]];
    float3 world [[function_constant(coated)]];
    float2 uv;
    half3 tint [[function_constant(coated)]];
    uint2 uvBounds [[flat, function_constant(coated)]];
    uint material [[flat]];
    half skylight [[function_constant(coated)]];
    half blocklight [[function_constant(coated)]];
    half transmission [[function_constant(shaded)]];
    half3 smoothNormal [[function_constant(rounded)]];
    // Land only. The face with the directions of its texture, and its place on the sun map.
    half3 normal [[flat, function_constant(land)]];
    half3 along [[flat, function_constant(relief)]], down [[flat, function_constant(relief)]];
    float3 receiver [[function_constant(land)]];
    half mountain [[function_constant(projectMountains)]];
    // The face's share of sunlight, and what the air in between leaves of a color and adds to it.
    half facing [[flat, function_constant(litFace)]];
    half3 clear [[function_constant(land)]], haze [[function_constant(land)]];
};
using Terrain = metal::mesh<Pixel, void, 128, 64, topology::triangle>;

[[mesh]] void emitTerrain(Terrain output, object_data const Batch &batch [[payload]],
                          uint group [[threadgroup_position_in_grid]], uint lane [[thread_index_in_threadgroup]],
                          constant Environment &light [[buffer(5), function_constant(land)]],
                          texture2d<half> cloudShade [[texture(8), function_constant(shaded)]],
                          depth2d<float> mountains [[texture(16), function_constant(projectMountains)]],
                          constant View &view [[buffer(0)]]) {
    uint2 span = batch.span;
    auto words = batch.words;
    uint count = min(32u, span.y - group * 32);
    if (lane == 0) output.set_primitive_count(2 * count);
    if (lane >= count) return;
    uint first = 4 * (span.x + group * 32 + lane);
    uint2 uvBounds = uint2(0);
    if (!bare) {
        uint2 uvLo = uint2(32767u), uvHi = uint2(0u);
        for (uint k = 0u; k < 4u; ++k) {
            uint packedUV = words[5 * (first + k) + 3];
            uint2 c = (uint2(packedUV) >> uint2(0, 16)) & 32767u;
            uvLo = min(uvLo, c);
            uvHi = max(uvHi, c);
        }
        uvBounds = uint2(uvLo.x | (uvLo.y << 16u), uvHi.x | (uvHi.y << 16u));
    }
    float3 cornerPos[4];
    half3 cornerNormal[4] = {half3(0.h), half3(0.h), half3(0.h), half3(0.h)};
    for (uint index = 0; index < 4; ++index)
        cornerPos[index] = decodePosition(words + 5 * (first + index), batch.origin);
    if (softWater && !bare) {
        uint quadMat = (words[5 * first + 4] >> 19) & 31;
        if (quadMat == 1u || quadMat == 15u) {
            float3 nA = cross(cornerPos[1] - cornerPos[0], cornerPos[2] - cornerPos[0]);
            float3 nB = cross(cornerPos[3] - cornerPos[2], cornerPos[0] - cornerPos[2]);
            float3 nSum = nA + nB;
            float sumLen2 = dot(nSum, nSum);
            float3 quadN = sumLen2 > 1.e-10f ? (nSum * rsqrt(sumLen2)) : float3(0.f, 1.f, 0.f);
            float minY = min(min(cornerPos[0].y, cornerPos[1].y), min(cornerPos[2].y, cornerPos[3].y));
            float maxY = max(max(cornerPos[0].y, cornerPos[1].y), max(cornerPos[2].y, cornerPos[3].y));
            float spanY = maxY - minY;
            bool verticalWall = abs(quadN.y) < 0.25f && spanY > 0.05f;
            bool slopedTop = !verticalWall && abs(quadN.y) >= 0.25f && spanY > 0.01f;
            float upSign = quadN.y >= 0.f ? 1.f : -1.f;
            for (uint index = 0; index < 4; ++index) {
                float3 eNext = cornerPos[(index + 1u) & 3u] - cornerPos[index];
                float3 ePrev = cornerPos[(index + 3u) & 3u] - cornerPos[index];
                float3 cN = cross(eNext, ePrev);
                float cLen2 = dot(cN, cN);
                cN = (cLen2 > 1.e-10f && dot(cN, quadN) >= 0.f) ? (cN * rsqrt(cLen2)) : quadN;
                if (verticalWall) {
                    float heightT = saturate((cornerPos[index].y - minY) / spanY);
                    cN = normalize(cN + float3(0.f, mix(0.10f, 0.52f, heightT), 0.f));
                } else if (slopedTop) {
                    float heightT = saturate((cornerPos[index].y - minY) / spanY);
                    cN = normalize(mix(cN, float3(0.f, upSign, 0.f), 0.30f * heightT));
                }
                cornerNormal[index] = half3(cN);
            }
        }
    }
    uint material = (words[5 * first + 4] >> 19) & 31;
    float3 places[4];
    for (uint index = 0; index < 4; ++index) {
        float3 world = cornerPos[index];
        float3 relative = world - view.eyeTime.xyz;
        if ((material == 2 || (grass(material) && !bare)) &&
            dot(relative, relative) < Landscape::windRange * Landscape::windRange) {
            float fade = 1.f - smoothstep(48.f, float(Landscape::windRange), length(relative));
            float3 wind = sin(world * 0.64f + view.eyeTime.w * 1.35f);
            float strength = 0.55f;
            if (grass(material)) {
                auto opposite = words + 5 * (first + (index ^ 2));
                float height = saturate(world.y - decodePosition(opposite, batch.origin).y);
                strength = 0.5f * (height + float(material == 6));
            }
            world.xz += wind.xy * wind.z * (0.12f * strength * fade);
        }
        places[index] = world;
    }
    // One normal for each of the two triangles, towards the eye. A flat value comes from the first corner of a triangle.
    half3 normals[2] = {}, along = 0.h, down = 0.h;
    if (land) {
        for (uint side = 0; side < 2; ++side) {
            float3 corner = places[2 * side];
            float3 normal = cross(places[2 * side + 1] - corner, places[(2 * side + 2) & 3] - corner);
            normal *= rsqrt(max(dot(normal, normal), 1.e-14f));
            normals[side] = half3(dot(normal, corner - view.eyeTime.xyz) > 0.f ? -normal : normal);
        }
    }
    if (land && relief) {
        float2 origin = float2((uint2(words[5 * first + 3]) >> uint2(0, 16)) & 32767u);
        float2 one = float2((uint2(words[5 * first + 8]) >> uint2(0, 16)) & 32767u) - origin;
        float2 two = float2((uint2(words[5 * first + 13]) >> uint2(0, 16)) & 32767u) - origin;
        float3 stepOne = places[1] - places[0], stepTwo = places[2] - places[0];
        float turned = sign(one.x * two.y - one.y * two.x);
        float3 u = (stepOne * two.y - stepTwo * one.y) * turned, v = (stepTwo * one.x - stepOne * two.x) * turned;
        along = half3(u * rsqrt(max(dot(u, u), 1.e-14f)));
        down = half3(v * rsqrt(max(dot(v, v), 1.e-14f)));
    }
    for (uint index = 0; index < 4; ++index) {
        auto packed = words + 5 * (first + index);
        Vertex entry = {packed_float3(places[index]), packed[2], packed[3], packed[4]};
        float3 world = places[index], relative = world - view.eyeTime.xyz;
        Pixel pixel = {};
        pixel.clip = view.clip * float4(relative, 1);
        Surface surface = unpack(entry);
        pixel.uv = surface.uv;
        pixel.uvBounds = uvBounds;
        pixel.material = grass(material) ? 4u : material;
        if (!bare) {
            pixel.world = world;
            pixel.tint = surface.tint;
            pixel.skylight = half((entry.light >> 8) & 255) / 248.h;
            pixel.blocklight = saturate((half(entry.light & 255) - 8.h) / 240.h);
            if (shaded) pixel.transmission = half(cloudLight(world, float(pixel.skylight), light, cloudShade));
            if (softWater) pixel.smoothNormal = cornerNormal[index];
        }
        if (land) {
            half3 normal = normals[index >> 1];
            float distance = length(relative), local = 0.f;
            pixel.normal = normal;
            pixel.along = along;
            pixel.down = down;
            if (light.settings.y > 0.f) {
                pixel.receiver = (light.light * float4(relative + float3(normal) * 0.095f, 1)).xyz;
                local = sunMapShare(pixel.receiver, distance, light);
            }
            if (projectMountains) pixel.mountain = half(mountainCover(relative, light, mountains, local));
            if (faceLight) pixel.facing = diffuseShare(normal, half3(light.sun.xyz), material);
            Air air = {1.h, 0.h};
            if (!light.settings.x) air = airBetween(relative, distance, 0.f, light.haze.rgb * light.haze.rgb, light);
            pixel.clear = airTint(air.clear, light);
            pixel.haze = air.haze;
        }
        output.set_vertex(lane * 4 + index, pixel);
    }
    for (uint index = 0; index < 6; ++index) output.set_index(lane * 6 + index, lane * 4 + corners[index]);
}

// Far land has nearly as many corners as pixels, and every number a triangle hands over takes longer than a dozen
// instructions. Its mesh stage passes on where a face is stored and what slowly changes from one face to the next. The
// pixels read and blend the corners themselves.
struct FarCorner { float4 clip [[position, invariant]]; };
struct FarFace {
    // The address of the first corner. Its four lowest and sixteen highest bits are free.
    uint2 words [[flat]];
    uint air [[flat, function_constant(tintedAir)]];
};
using FarLand = metal::mesh<FarCorner, FarFace, 128, 64, topology::triangle>;

// Steps to one of the 26 neighbors of a cube, and the normal that points there.
inline uint packNormal(float3 normal) {
    uint3 step = uint3(clamp(round(normal * 1.4f), -1.f, 1.f) + 1.f);
    return step.x + 3u * step.y + 9u * step.z;
}

// The light of the open sky by the packed normal, for leaves from entry 32 on. See FaceLight in terrain.mm.
struct FaceLight { half2 day[64]; half4 moon[64]; };

// A gray transmittance, and the square root of the light that the air adds.
inline uint packAir(Air air) {
    return pack_half_to_unorm4x8(half4(sqrt(saturate(air.haze)), air.clear));
}

[[mesh]] void emitFar(FarLand output, object_data const Batch &batch [[payload]],
                      uint group [[threadgroup_position_in_grid]], uint lane [[thread_index_in_threadgroup]],
                      constant Environment &light [[buffer(5)]],
                      texture2d<half> cloudShade [[texture(8), function_constant(projectClouds)]],
                      depth2d<float> mountains [[texture(16), function_constant(mountainShadows)]],
                      constant View &view [[buffer(0)]]) {
    uint2 span = batch.span;
    uint count = min(32u, span.y - group * 32);
    if (lane == 0) output.set_primitive_count(2 * count);
    if (lane >= count) return;
    auto words = batch.words + 20 * (span.x + group * 32 + lane);
    float3 places[4];
    uint shade = 0;
    for (uint index = 0; index < 4; ++index) {
        float3 relative = decodePosition(words + 5 * index, batch.origin) - view.eyeTime.xyz;
        places[index] = relative;
        output.set_vertex(lane * 4 + index, FarCorner{view.clip * float4(relative, 1)});
        if (mountainShadows) shade |= uint(mountainCover(relative, light, mountains, 0.f) * 3.f + 0.5f) << (2 * index);
    }
    float3 normal = cross(places[1] - places[0], places[2] - places[0]), center = 0.5f * (places[0] + places[2]);
    normal *= rsqrt(max(dot(normal, normal), 1.e-14f));
    uint facing = packNormal(dot(normal, center) > 0.f ? -normal : normal), clouds = 63u;
    if (projectClouds) {
        float skylight = float((words[4] >> 8) & 255) / 248.f;
        clouds = uint(63.f * saturate(1.f - 3.f * (1.f - cloudLight(center + view.eyeTime.xyz, skylight, light, cloudShade))) + 0.5f);
    }
    Air air = {1.h, 0.h};
    if (!light.settings.x) air = airBetween(center, length(center), 0.f, light.haze.rgb * light.haze.rgb, light);
    if (!tintedAir) shade = uint(255.f * (1.f - float(air.clear)) + 0.5f);
    FarFace face = {};
    face.words = as_type<uint2>(reinterpret_cast<ulong>(words)) | uint2((facing & 7u) << 1, ((facing >> 3) << 30) | (clouds << 24) | (shade << 16));
    if (tintedAir) face.air = packAir(air);
    for (uint side = 0; side < 2; ++side) {
        output.set_primitive(lane * 2 + side, face);
        face.words.x |= 1u;
    }
    for (uint index = 0; index < 6; ++index) output.set_index(lane * 6 + index, lane * 4 + corners[index]);
}

constant float waterTraceThreshold = 0.08f;

inline float waterFresnel(float cosine) {
    float grazing = 1.f - saturate(cosine);
    float square = grazing * grazing;
    return 0.028f + 0.972f * square * square * grazing;
}

constant float nearSwell = 0.67f;
constant float farSwell = 0.24f;

inline float2 swell(float2 position, float time, texture2d<half> water) {
    float2 uv = (position + time * float2(0.85f, 0.45f)) / float2(84, 56);
    return (float2(water.sample(repeatLinear, uv, level(0)).yz) * 2.f - 1.f) * 0.095f;
}

struct Horizon { float4 position [[position]]; float3 direction; };
vertex Horizon background(uint index [[vertex_id]], constant View &view [[buffer(0)]]) {
    float2 screen = float2(index == 1 ? 3 : -1, index == 2 ? 3 : -1);
    float4 farPoint = view.inverse * float4(screen, 0, 1);
    float4 nearPoint = farPoint + view.inverse[2];
    return {float4(screen, 0, 1), farPoint.xyz * nearPoint.w - nearPoint.xyz * farPoint.w};
}
constexpr sampler surfaceSampler(coord::normalized, address::clamp_to_edge, filter::linear, mip_filter::linear);
constexpr sampler compareSun(coord::normalized, address::clamp_to_edge, filter::linear, compare_func::greater_equal);

inline float mountainCover(float3 relative, constant Environment &light, depth2d<float> mountains, float local) {
    if (!light.surface.w || light.sunlight.w < 0.01f) return 0.f;
    float3 point = (light.mountain * float4(relative, 1)).xyz;
    float edge = max(abs(point.x), abs(point.y));
    if (edge >= 1.f) return 0.f;
    float2 uv = point.xy * float2(0.5f, -0.5f) + 0.5f;
    float shade = 0.f;
    if (local < 1.f) {
        shade = (1.f - local) * (1.f - mountains.sample_compare(compareSun, uv, point.z + 8.f / 4096.f));
    }
    if (local > 0.f) {
        float extent = min(160.f, light.settings.w) - dot(relative, light.sun.xyz);
        float remote = point.z + max(8.f, extent) / 4096.f;
        shade += local * (1.f - mountains.sample_compare(compareSun, uv, remote));
    }
    return shade * light.sunlight.w * (1.f - smoothstep(0.84f, 1.f, edge));
}

inline float3 horizonColor(float alignment, float daylight, float twilight) {
    float3 horizon = mix(float3(0.025f, 0.042f, 0.087f), float3(0.365f, 0.512f, 0.68f), daylight);
    float glow = alignment * alignment;
    float3 dusk = mix(float3(0.36f, 0.174f, 0.204f), float3(1.f, 0.44f, 0.134f), glow);
    return mix(horizon, dusk, twilight * (0.42f + 0.58f * glow));
}

inline float3 skyTint(constant Environment &light) {
    return 1.f + (light.look.sky.x - 1.f) * float3(-0.38f, 0.03f, 0.34f);
}

// Lookup tables store their end points at texel centres.
inline float3 tableColor(texture2d<half> table, float2 coords) {
    float2 size = float2(table.get_width(), table.get_height());
    return float3(table.sample(lightSampler, (coords * (size - 1.f) + 0.5f) / size, level(0)).rgb);
}

inline float3 scatterSky(float elevation, float cosine, constant Environment &light) {
    float altitude = saturate(elevation);
    float3 sky = tableColor(light.skyView, sqrt(saturate(float2(0.5f - cosine * 0.5f, altitude))));
    float3 night = mix(float3(0.025f,0.037f,0.074f), float3(0.0025f,0.005f,0.019f), smoothstep(0.f,0.55f,altitude));
    float twilight = light.skyFactors.y * exp(-altitude * 4.f);
    float3 sunset = float3(0.41f, 0.10f, 0.038f) * twilight * (0.2f + 0.8f * saturate(cosine));
    return night * (1.f - light.skyFactors.x) + sky + sunset;
}

inline float3 skyLight(float elevation, float facing, constant Environment &light) {
    float daylight = light.skyFactors.x;
    float3 zenith = mix(float3(0.003f, 0.008f, 0.028f), float3(0.045f, 0.162f, 0.475f), daylight);
    float3 horizon = horizonColor(saturate(facing), daylight, light.skyFactors.y);
    float altitude = max(elevation, 0.f);
    float3 color = mix(zenith, horizon, 0.039f / (altitude * altitude + 0.039f));
    if (light.surface.y & Feature::scatteringSky)
        color = mix(color, scatterSky(altitude, facing, light), 0.79f);
    return color * skyTint(light);
}

inline float hash31(float3 p) {
    p = fract(p * float3(0.1031f, 0.1030f, 0.0973f));
    p += dot(p, p.yzx + 33.33f);
    return fract((p.x + p.y) * p.z);
}

inline float edgeNoise(float3 corner, float x) {
    return mix(hash31(corner), hash31(corner + float3(1.f, 0.f, 0.f)), x);
}

inline float noise3(float3 p) {
    float3 cell = floor(p);
    float3 f = p - cell;
    f = f * f * (3.f - 2.f * f);
    return mix(mix(edgeNoise(cell, f.x), edgeNoise(cell + float3(0.f, 1.f, 0.f), f.x), f.y),
               mix(edgeNoise(cell + float3(0.f, 0.f, 1.f), f.x), edgeNoise(cell + float3(0.f, 1.f, 1.f), f.x), f.y), f.z);
}

// The radial falloff of the star in a cell. Few cells have one, so look at their random value first.
inline float starFalloff(float3 position, float inner, float outer) {
    float3 offset = fract(position) - 0.5f;
    return 1.f - smoothstep(inner, outer, dot(offset, offset));
}

inline float3 endFlashDir(float4 climate) {
    float cx = cos(climate.z);
    return float3(-cx * sin(climate.w), -sin(climate.z), cx * cos(climate.w));
}

template<class T> inline vec<T, 2> octSignNotZero(vec<T, 2> value) {
    return select(vec<T, 2>(-1), vec<T, 2>(1), value >= T(0));
}

template<class T> inline vec<T, 2> octEncode(vec<T, 3> direction) {
    T norm = abs(direction.x) + abs(direction.y) + abs(direction.z);
    vec<T, 2> projected = direction.xy / max(norm, sizeof(T) == 2 ? T(1.e-4h) : T(1.e-6f));
    if (direction.z <= T(0)) projected = (T(1) - abs(projected.yx)) * octSignNotZero(projected);
    return projected;
}

template<class T> inline vec<T, 3> octDecode(vec<T, 2> encoded) {
    vec<T, 3> vector = vec<T, 3>(encoded.x, encoded.y, T(1) - abs(encoded.x) - abs(encoded.y));
    if (vector.z < T(0)) vector.xy = (T(1) - abs(vector.yx)) * octSignNotZero(vec<T, 2>(vector.xy));
    return normalize(vector);
}

// Veils of light over the End. They depend on nothing but the direction, so one map of them serves for good.
inline float3 endVeils(float3 direction) {
    float up = smoothstep(-0.22f, 0.22f, direction.y), horizon = exp(-direction.y * direction.y * 14.f);
    float3 riftAxis = normalize(float3(0.32f, 0.86f, -0.39f));
    float riftDot = dot(direction, riftAxis);
    float rift = exp(-riftDot * riftDot * 12.f);
    float3 warped = direction * 3.0f + float3(1.7f, -0.9f, 2.3f);
    float n0 = noise3(warped);
    float3 q = warped * 2.05f + float3(n0 * 1.7f, -n0 * 1.4f, n0 * 1.2f);
    float n1 = noise3(q);
    float n2 = noise3(q * 2.2f + float3(3.1f, -2.4f, 1.7f));
    float fbm = n0 * 0.42f + n1 * 0.36f + n2 * 0.22f;
    float ridge = 1.f - abs(n1 * 2.f - 1.f);
    float filament = smoothstep(0.34f, 0.82f, fbm * 0.62f + ridge * ridge * 0.38f) * rift;
    float wisp = smoothstep(0.40f, 0.84f, fbm) * (0.25f + 0.55f * horizon);
    float3 nebulaA = float3(0.024f, 0.010f, 0.046f);
    float3 nebulaB = float3(0.009f, 0.022f, 0.040f);
    return mix(nebulaA, nebulaB, smoothstep(0.32f, 0.74f, n2)) * filament
         + float3(0.009f, 0.005f, 0.018f) * wisp * mix(0.45f, 1.f, up);
}

kernel void mapEndVeils(texture2d<half, access::write> map [[texture(0)]], uint2 place [[thread_position_in_grid]],
                        uint2 size [[threads_per_grid]]) {
    map.write(half4(half3(endVeils(octDecode((float2(place) + 0.5f) / float2(size) * 2.f - 1.f))), 1.h), place);
}

inline float3 nonOverworldSky(float3 direction, constant Environment &light, bool detail) {
    float3 base = light.haze.rgb * light.haze.rgb;
    if (light.climate.x > 0.5f) {
        float y = direction.y;
        float up = smoothstep(-0.22f, 0.22f, y);
        float horizon = exp(-y * y * 14.f);
        float3 zenith = mix(base * float3(0.26f, 0.20f, 0.40f), float3(0.0018f, 0.0010f, 0.0042f), 0.55f);
        float3 abyss = float3(0.0007f, 0.0005f, 0.0018f);
        float3 band = base * float3(1.12f, 0.88f, 1.32f) + float3(0.0030f, 0.0014f, 0.0060f);
        float3 sky = mix(mix(abyss, zenith, up), band, horizon * mix(0.72f, 0.92f, up));
        if (detail && (light.surface.y & Feature::scatteringSky))
            sky += float3(light.skyView.sample(lightSampler, octEncode(direction) * 0.5f + 0.5f, level(0)).rgb) * light.look.sky.y;
        float flash = light.climate.y;
        if (flash > 0.001f) {
            float align = saturate(dot(direction, endFlashDir(light.climate)));
            float glow = powr(align, 4.5f) * 0.22f + powr(align, 22.f) * 0.58f;
            sky += float3(0.56f, 0.32f, 0.88f) * (flash * glow);
        }
        if (detail) {
            float3 cell = direction * 155.f;
            float random = hash31(floor(cell));
            if (random > 0.972f) {
                float vis = smoothstep(0.972f, 1.f, random) * mix(0.35f, 1.f, smoothstep(-0.35f, 0.15f, y));
                float hue = hash31(floor(cell) + 17.3f);
                float3 starCol = mix(float3(0.76f, 0.68f, 1.f), float3(0.68f, 0.88f, 1.f), hue);
                sky += starCol * (starFalloff(cell, 0.006f, 0.075f) * vis * 0.42f);
            }
            if (light.surface.y & Feature::scatteringSky) {
                float3 wide = direction * 85.f + 41.2f;
                float rare = hash31(floor(wide));
                if (rare > 0.991f) {
                    float vis2 = smoothstep(0.991f, 1.f, rare) * smoothstep(-0.2f, 0.25f, y);
                    sky += float3(0.90f, 0.78f, 1.f) * (starFalloff(wide, 0.004f, 0.055f) * vis2 * 0.75f);
                }
            }
        }
        return sky;
    }
    if (light.surface.y & Feature::scatteringSky) {
        float warmBias = saturate((light.haze.r - light.haze.b * 0.7f) * 2.5f + 0.35f);
        float3 lower = base * mix(float3(1.f), float3(1.24f, 0.96f, 0.74f), warmBias)
                     + float3(0.012f, 0.0032f, 0.0006f) * warmBias;
        float3 upper = base * float3(0.66f, 0.62f, 0.70f);
        return direction.y < 0.f ? mix(base, lower, saturate(-direction.y) * 0.55f)
                                 : mix(base, upper, saturate(direction.y) * 0.48f);
    }
    return base;
}

inline Air nonOverworldAir(float3 relative, float distance, float rangeFog, float3 fallbackHaze, constant Environment &light) {
    float3 dir = relative / max(distance, 1.e-4f);
    bool atmo = (light.surface.y & Feature::scatteringSky) != 0u;
    float haze;
    if (light.climate.x > 0.5f) {
        float rate = (atmo ? 0.0024f : 0.0018f) * light.look.sky.y * (1.f + 0.45f * saturate(-dir.y));
        haze = (1.f - exp(-max(0.f, distance - 32.f) * rate)) * 0.78f;
    } else {
        bool vol = (light.surface.y & Feature::fogLighting) != 0u;
        float fogEnd = max(48.f, light.climate.y);
        float start = clamp(light.climate.z, 0.f, fogEnd * 0.5f);
        float rate = ((vol ? 1.28f : 1.55f) / fogEnd) * light.look.sky.y;
        haze = 1.f - exp(-max(0.f, distance - start * 0.5f) * rate);
    }
    float amount = max(haze, rangeFog);
    if (amount <= 0.f) return {1.h, 0.h};
    float3 target = atmo ? nonOverworldSky(dir, light, false) : fallbackHaze;
    return {half(1.f - amount), half3(target * amount)};
}

inline float3 daylightSky(float3 direction, constant Environment &light, texture2d<half> panorama, bool discVisible = true) {
    if (light.haze.w == 0.f) return otherWorld ? nonOverworldSky(direction, light, false) : light.haze.rgb * light.haze.rgb;
    float daylight = light.skyFactors.x;
    float twilight = light.skyFactors.y;
    float facing = clamp(dot(direction, light.sun.xyz), -1.f, 1.f);
    float alignment = saturate(facing);
    float3 color = skyLight(direction.y, facing, light);
    float3 sunTint = mix(float3(1.f, 0.80f, 0.54f), float3(1.f, 0.35f, 0.095f), twilight);
    float radius = light.skyFactors.w;
    float disc = discVisible ? 1.f - smoothstep(0.0004f * radius, 0.00054f * radius, 1.f - abs(facing)) : 0.f;
    float halo = 0.003f / (1.003f - abs(facing));
    if (customTexture) {
        constexpr sampler skySampler(coord::normalized, s_address::repeat, t_address::clamp_to_edge, filter::linear);
        float2 uv = float2(atan2(direction.x, direction.z) / (2.f * M_PI_F), -asin(clamp(direction.y, -1.f, 1.f)) / M_PI_F) + 0.5f;
        half4 layer = panorama.sample(skySampler, uv, level(0.f));
        color = mix(color, float3(layer.rgb * layer.rgb) * (0.1f + 0.9f * daylight), float(layer.a));
    }
    color += sunTint * (0.18f * pow(alignment, 12.f) + halo * alignment * 0.9f) * daylight * light.look.sky.y;
    color += (facing > 0.f ? sunTint * (disc * 3.f) : float3(0.59f, 0.76f, 1.f) * (disc + halo * 0.18f))
           * smoothstep(-0.035f, 0.025f, direction.y);
    float3 sky = mix(light.haze.rgb * light.haze.rgb, color, light.sun.w);
    if (light.surface.y & Feature::weatherClouds) sky += light.weather.w * float3(0.42f, 0.48f, 0.64f);
    return sky;
}

inline float airHaze(float distance, float range, constant Environment &light) {
    if (light.surface.y & Feature::scatteringSky)
        return (1.f - exp(-max(0.f, distance - 26.f) * (0.00146f + 0.0013f * light.weather.x) * light.look.sky.y)) * 0.9f;
    return 0.34f * light.look.sky.y * smoothstep(50.f, max(51.f, range), distance);
}

inline half4 sampleAerial(float3 relative, float distance, constant Environment &light) {
    float3 dir = relative / max(distance, 1.e-4f);
    float alignment = clamp(dot(dir, light.sun.xyz), -1.f, 1.f);
    float u = sqrt(saturate(0.5f - 0.5f * alignment));
    float v = 0.5f + 0.5f * copysign(sqrt(saturate(abs(dir.y))), dir.y);
    float w = sqrt(saturate(max(0.f, distance - 24.f) / 2048.f));
    float3 uvw = fma(float3(u, v, w), 0.9375f, 0.03125f);
    return light.aerialView.sample(lightSampler, uvw, level(0));
}

// Clean air takes more of the blue than of the red.
inline half3 airTint(half clear, constant Environment &light) {
    if (!(atmospheric && light.haze.w && !light.settings.x)) return clear;
    half3 power = mix(half3(0.62h, 0.96h, 1.48h), half3(1.h), half(light.weather.x * 0.75f));
    return clamp(exp2(log2(clear) * power), 0.08h, 1.h);
}

// What the air up to a point leaves of its color, still without a tint, and what it adds.
inline Air airBetween(float3 relative, float distance, float rangeFog, float3 fallbackHaze, constant Environment &light) {
    if (otherWorld && light.haze.w == 0.f) return nonOverworldAir(relative, distance, rangeFog, fallbackHaze, light);
    if (atmospheric && light.haze.w && !light.settings.x) {
        if (distance <= 24.f) return {1.h, 0.h};
        half4 ap = sampleAerial(relative, distance, light);
        half clear = clamp(ap.a, 0.12h, 1.h), sunW = half(light.sun.w), dayWeight = half(light.skyFactors.x) * sunW;
        half3 lost = 1.h - airTint(clear, light);
        return {clear, min(ap.rgb * half3(skyTint(light)), lost * 0.92h) * sunW + half3(fallbackHaze) * lost * (1.h - dayWeight)};
    }
    float fog = max(light.haze.w ? airHaze(distance, light.settings.w, light) : 1.f - exp(-distance * 0.018f), rangeFog);
    return {half(1.f - fog), half3(fallbackHaze * fog)};
}

inline float3 applyAerial(float3 color, float3 relative, float distance, float rangeFog, float3 fallbackHaze,
                          constant Environment &light) {
    Air air = airBetween(relative, distance, rangeFog, fallbackHaze, light);
    return color * float3(airTint(air.clear, light)) + float3(air.haze);
}

inline float waterRange(constant Environment &light) {
    return min(128.f, light.settings.w * 0.75f);
}

inline float3 biomeWaterRatio(float4 waterTint) {
    if (waterTint.a < 0.5f) return float3(1.f);
    return clamp(waterTint.rgb / float3(0.247f, 0.463f, 0.894f), 0.45f, 1.9f);
}

inline float3 waterBase(half3 tint, constant Environment &light) {
    float3 pigment = float3(0.f, 0.35f, 0.25f) + (light.look.water.y - 1.f) * float3(0.f, 0.15f, -0.18f);
    float3 base = mix(pigment, float3(tint), 0.5f);
    return base * (0.26837f / max(dot(base, float3(0.2126f, 0.7152f, 0.0722f)), 0.00001f));
}

constant float cloudHeight = 56.f;
constant float cloudOpticalDepth = 4.8f;
constant float cloudPeriod = 1536.f;

inline float cloudMass(float3 point, float clear, texture2d<half> noise, texture3d<half> volume) {
    float height = saturate(point.y / cloudHeight);
    // One weather sample drives both the size of a cell and the height of its
    // condensation level. The densest cores build up into the full layer.
    float2 column = point.xz - point.y * float2(0.27f, 0.07f);
    // Diagonal coordinates shorten the cells without breaking the atlas period.
    float2 uv = float2(column.x + column.y, column.y - column.x) / cloudPeriod;
    float3 weather = float3(noise.sample(repeatLinear, uv, level(0)).rgb);
    float coverage = weather.x + 0.13f * (1.f - clear);
    float core = saturate((coverage - 0.46f) * 3.3f);
    float baseLevel = saturate(0.07f + 0.54f * (weather.y - 0.5f) - 0.04f * core);
    float cap = saturate(0.46f + 0.54f * core + 0.6f * (weather.z - 0.5f));
    float profile = smoothstep(baseLevel, baseLevel + 0.21f, height)
                  * smoothstep(0.f, 0.38f, cap - height);
    float limit = coverage - 0.426f - (1.f - profile) * 0.27f;
    // The fine band can only add 0.36 times its amplitude. Skip empty air before each 3D sample.
    constexpr float fineGain = 0.066f, fringe = -0.36f * fineGain;
    if (profile <= 0.f || limit <= fringe) return 0.f;
    float2 billow = float2(volume.sample(repeatLinear, point / 128.f, level(0)).rg);
    float base = limit - dot(billow, float2(0.255f, 0.044f));
    if (base <= fringe) return 0.f;
    float detailFine = float(volume.sample(repeatLinear, point / 48.f + float3(0.17f, 0.08f, -0.13f), level(0)).g);
    float edgeMask = 1.f - smoothstep(0.05f, 0.28f, base);
    float mass = base - (detailFine - 0.36f) * (fineGain * edgeMask);
    return smoothstep(0.f, 0.16f, mass) * profile;
}

inline float cloudLight(float3 point, float skylight, constant Environment &light, texture2d<half> shade) {
    if (!light.clouds.z || skylight <= 0.f || point.y >= light.settings.z + cloudHeight) return 1.f;
    float height = light.settings.z + 0.5f * cloudHeight - point.y;
    float2 uv = (point.xz - light.clouds.xy + height * light.cloudSlope) / cloudPeriod;
    float cover = shade.sample(repeatLinear, uv, level(0)).r;
    float optical = cover * cloudOpticalDepth * light.look.sky.w / max(light.sun.y, 0.2f);
    float fade = saturate((height + 0.5f * cloudHeight) / cloudHeight);
    fade *= 1.f - smoothstep(0.64f, 1.f, height / max(1.f, light.cloudDistance * light.sun.y));
    return 1.f - light.clouds.z * skylight * fade * (1.f - exp(-optical));
}

// Soften the silhouette of distant clouds against the sky. Keep the solar
// and lunar discs behind the cloud, even when they are near the horizon.
inline float cloudContrast(float distance, float cosine) {
    float contrast = exp(-0.00087f * max(0.f, distance - 72.f));
    return mix(contrast, 1.f, smoothstep(0.90f, 0.997f, abs(cosine)));
}

inline float3 reflectedSky(float3 point, float3 direction, constant Environment &light,
                           texture2d<half> panorama, texture2d<half> layers, bool glass = false) {
    // Glass mirrors the disc directly. Water integrates it with the wave lobe.
    float3 background = daylightSky(direction, light, panorama, glass);
    if (!(effects & Feature::cloudReflections) || !light.clouds.w || direction.y <= 0.01f || point.y >= light.settings.z + cloudHeight) return background;
    float bottom = light.settings.z - point.y;
    float reach = max(0.f, bottom) / direction.y;
    if (reach >= light.clouds.w) return background;
    float2 origin = (point.xz - light.clouds.xy) / cloudPeriod;
    float2 slope = direction.xz / (direction.y * cloudPeriod);
    float transmittance = 1.f, radiance = 0.f;
    float cosine = dot(direction, light.sun.xyz);
    float facing = saturate(cosine);
    for (uint index = 0; index < 4; ++index) {
        float altitude = (float(index) + 0.5f) * 0.25f;
        float height = bottom + altitude * cloudHeight;
        float density = layers.sample(repeatLinear, origin + height * slope, level(0))[index];
        float fade = saturate(height / (cloudHeight * 0.25f) + 0.5f) * (1.f - smoothstep(0.64f, 1.f, height / (direction.y * light.clouds.w)));
        float passing = exp(-0.25f * cloudOpticalDepth * density * light.look.sky.w * fade / direction.y);
        radiance += (0.38f + 0.68f * altitude) * transmittance * (1.f - passing);
        transmittance *= passing;
    }
    float storm = max(light.weather.z, 0.42f * light.weather.x);
    float3 white = mix(light.cloudWhite.rgb, float3(1.f, 0.53f, 0.3f), light.cloudWhite.w * (0.42f + 0.5f * facing));
    white = mix(white, float3(0.24f, 0.28f, 0.37f), 0.65f * storm);
    float silver = (1.f - transmittance) * powr(facing, 8.f) * (0.34f + 0.84f * transmittance) * (1.f - 0.55f * storm);
    radiance = radiance * (1.f - 0.32f * storm) + silver + (1.f - transmittance) * light.weather.w * 0.75f;
    return mix(background, background * transmittance + white * radiance, cloudContrast(reach, cosine));
}

// Spread the finite solar disc by the unresolved capillary band. The
// filtered normal accounts for the rest of the wave motion.
inline float waterVariance(float resolved, constant Environment &light) {
    return 0.00055f + 0.00072f * light.skyFactors.w + 0.0008f * light.look.material.x
         + 0.0039f * (1.f - resolved) * light.look.water.z;
}

// Specular lobe of the sun or moon on water, times the incident cosine.
inline float waterLobe(float3 normal, float3 incident, float3 sun, float variance) {
    float3 sum = sun - incident;
    float halfway = saturate(dot(normal, sum) * rsqrt(max(dot(sum, sum), 1.e-6f)));
    float divisor = halfway * halfway * (variance - 1.f) + 1.f;
    return variance * saturate(dot(normal, sun)) / (M_PI_F * divisor * divisor);
}

inline float3 openWater(float3 point, float3 incident, float3 base, float skylight, float2 waves, float visibility, constant Environment &light,
                        texture2d<half> panorama, texture2d<half> layers) {
    waves *= light.look.water.z;
    float3 normal = normalize(float3(waves.x, 1.f, waves.y));
    float3 reflection = reflectedSky(point, reflect(incident, normal), light, panorama, layers);
    float day = light.skyFactors.x;
    float3 deep = base * base * (0.52f * mix(0.10f, 1.f, day));
    float fresnel = waterFresnel(dot(-incident, normal));
    float3 waterCol = mix(deep * visibility, reflection, saturate(fresnel * 0.92f * light.look.water.w));
    if (light.haze.w) {
        float3 sun = light.sun.xyz * sign(light.sun.y);
        float rough = waterVariance(0.f, light);
        float glint = min(waterLobe(normal, incident, sun, rough) * fresnel * 0.11f, 2.0f);
        float3 glintTint = light.sun.y < 0.f ? light.moonlight.rgb * (0.75f * light.moonlight.w)
                                             : float3(1.35f, 1.05f, 0.62f) * light.sun.w;
        waterCol += glintTint * (glint * visibility * light.look.material.z) * smoothstep(0.15f, 0.85f, skylight);
    }
    return waterCol * (skylight * skylight);
}

constant float skyKnee = 0.72f;
constant float skyCurve = 3.2f;

inline float3 deepWater(float3 ratio) {
    return float3(0.004f, 0.014f, 0.058f) * mix(float3(1.f), ratio * ratio, 0.65f);
}

inline bool murkySky(constant Environment &light) {
    return light.settings.x && !(light.surface.y & Feature::waterOptics);
}

inline float3 compressSky(float3 color) {
    float3 peak = max(color - skyKnee, 0.f);
    return min(color, skyKnee) + peak / (1.f + skyCurve * peak);
}

[[early_fragment_tests]] fragment half4 atmosphere(Horizon input [[stage_in]],
                           constant Environment &light [[buffer(5)]],
                           texture2d<half> panorama [[texture(6), function_constant(customTexture)]]) {
    float3 direction = normalize(input.direction);
    float3 underwaterSky = deepWater(biomeWaterRatio(light.waterTint)) * light.skyFactors.x;
    float3 skyColor = compressSky(murkySky(light) ? underwaterSky : daylightSky(direction, light, panorama));
    if (light.haze.w && !light.settings.x && light.sun.y < -0.06f && direction.y > 0.04f) {
        float3 cell = direction * 180.f;
        float random = hash31(floor(cell));
        if (random > 0.976f) {
            float opacity = starFalloff(cell, 0.005f, 0.085f) * smoothstep(0.976f, 1.f, random);
            opacity *= smoothstep(0.06f, 0.32f, -light.sun.y) * light.sun.w * smoothstep(0.04f, 0.33f, direction.y);
            skyColor += float3(0.67f, 0.78f, 1.f) * opacity * (1.f - smoothstep(0.011f, 0.033f, skyColor.g));
        }
    }
    return half4(half3(sqrt(skyColor)), 1);
}

[[early_fragment_tests]] fragment half4 dimensionSky(Horizon input [[stage_in]], constant Environment &light [[buffer(5)]]) {
    float3 direction = normalize(input.direction);
    float3 underwaterSky = deepWater(biomeWaterRatio(light.waterTint)) * light.skyFactors.x;
    return half4(half3(sqrt(compressSky(murkySky(light) ? underwaterSky : nonOverworldSky(direction, light, true)))), 1);
}

fragment void shadowCutout(Pixel input [[stage_in]], texture2d<half> atlas [[texture(0)]]) {
    if (input.material == 4 || atlas.sample(texel, input.uv, level(0)).a < 0.5h) discard_fragment();
}

inline float sunlight(depth2d<float> shadows, float3 point, float distance, float softness, float rotation = 0.f) {
    float2 uv = point.xy * float2(0.5f, -0.5f) + 0.5f;
    float depth = point.z + 0.00042f;
    if (distance >= 32.f || !softness) return shadows.sample_compare(compareSun, uv, depth);
    float size = shadows.get_width();
    if (softShadows) {
        constexpr float2 samples[] = {float2(-0.70f, -0.37f), float2(0.46f, -0.82f),
            float2(0.73f, 0.44f), float2(-0.32f, 0.76f), float2(-0.91f, 0.26f),
            float2(0.05f, -0.46f), float2(0.36f, 0.10f), float2(-0.21f, 0.15f)};
        float c = cos(rotation), s = sin(rotation);
        float total = 0, count = 0;
        for (uint index = 0; index < 4; ++index) {
            float2 offset = float2(samples[index].x * c - samples[index].y * s,
                                   samples[index].x * s + samples[index].y * c);
            float gap = shadows.sample(texel, uv + offset * (3.f / size), level(0)) - depth;
            if (gap > 0.f) {
                total += gap;
                count += 1.f;
            }
        }
        float separation = 320.f * total / max(1.f, count);
        float radius = min(0.19f, separation * 0.014f) * softness * (1.f - smoothstep(24.f, 32.f, distance));
        float diameter = radius * size / 128.f;
        if (diameter > 0.5f) {
            float result = 0;
            for (uint index = 0; index < 8; ++index) {
                float2 offset = float2(samples[index].x * c - samples[index].y * s,
                                       samples[index].x * s + samples[index].y * c);
                result += shadows.sample_compare(compareSun, uv + offset * (radius / 128.f), depth);
            }
            return mix(shadows.sample_compare(compareSun, uv, depth), result * 0.125f, smoothstep(0.5f, 1.25f, diameter));
        }
    }
    float2 phase = fract(uv * size - 0.5f);
    float2 weights = 1.f + 2.f * phase;
    float scale = softness * (1.f - smoothstep(24.f, 32.f, distance)) / size;
    float2 low = uv - (phase + (1.f - phase) / (4.f - weights)) * scale;
    float2 high = uv + (1.f - phase + phase / weights) * scale;
    float2 amount = weights * 0.25f;
    float top = mix(shadows.sample_compare(compareSun, low, depth),
                    shadows.sample_compare(compareSun, float2(high.x, low.y), depth), amount.x);
    float bottom = mix(shadows.sample_compare(compareSun, float2(low.x, high.y), depth),
                       shadows.sample_compare(compareSun, high, depth), amount.x);
    return mix(top, bottom, amount.y);
}

constant float2 blockerSearch[4] = {{-0.70f, -0.37f}, {0.46f, -0.82f}, {0.73f, 0.44f}, {-0.32f, 0.76f}};
// Four disks of sixteen points, turned by the golden angle. Inside of the function the compiler would unroll the table.
constant float2 shadowDisk[16] = {
    {0.177f, 0.f}, {-0.225f, 0.207f}, {0.035f, -0.393f}, {0.285f, 0.371f}, {-0.522f, -0.092f}, {0.495f, -0.314f},
    {-0.164f, 0.615f}, {-0.316f, -0.607f}, {0.685f, 0.250f}, {-0.712f, 0.293f}, {0.343f, -0.732f}, {0.253f, 0.808f},
    {-0.768f, -0.439f}, {0.893f, -0.196f}, {-0.541f, 0.784f}, {-0.127f, -0.977f}
};

// The same for a surface, where all pixels of a quad take part. They lie on one plane and share the samples,
// each around its own position.
inline float softSunlight(depth2d<float> shadows, float3 point, float distance, float softness, float2 turn, uint lane) {
    float2 uv = point.xy * float2(0.5f, -0.5f) + 0.5f;
    float depth = point.z + 0.00042f;
    if (!softness || quad_all(distance >= 32.f)) return shadows.sample_compare(compareSun, uv, depth);
    float size = shadows.get_width();
    float2x2 rotation = float2x2(turn, float2(-turn.y, turn.x));
    float gap = shadows.sample(texel, uv + rotation * blockerSearch[lane] * (3.f / size), level(0)) - depth;
    float2 found = quad_sum(gap > 0.f ? float2(gap, 1.f) : float2(0.f));
    // Without any occluder around it one filtered comparison is enough.
    if (found.y == 0.f) return shadows.sample_compare(compareSun, uv, depth);
    float fade = 1.f - smoothstep(24.f, 32.f, quad_min(distance));
    float radius = min(0.24f, 320.f * 0.018f * found.x / found.y) * softness * fade;
    float diameter = radius * size / 128.f;
    if (diameter > 0.5f) {
        float result = 0;
        for (uint index = lane; index < 16; index += 4)
            result += shadows.sample_compare(compareSun, uv + rotation * shadowDisk[index] * (radius / 128.f), depth);
        result = quad_sum(result) * 0.0625f;
        if (diameter >= 1.25f) return result;
        return mix(shadows.sample_compare(compareSun, uv, depth), result, smoothstep(0.5f, 1.25f, diameter));
    }
    float2 phase = fract(uv * size - 0.5f);
    float2 weights = 1.f + 2.f * phase;
    // Shrink the contact kernel as the blocker approaches the receiver.
    float scale = min(softness * fade, 0.22f + diameter) / size;
    float2 low = uv - (phase + (1.f - phase) / (4.f - weights)) * scale;
    float2 high = uv + (1.f - phase + phase / weights) * scale;
    float2 amount = weights * 0.25f;
    float top = mix(shadows.sample_compare(compareSun, low, depth),
                    shadows.sample_compare(compareSun, float2(high.x, low.y), depth), amount.x);
    float bottom = mix(shadows.sample_compare(compareSun, float2(low.x, high.y), depth),
                       shadows.sample_compare(compareSun, high, depth), amount.x);
    return mix(top, bottom, amount.y);
}

inline bool obstructed(ray path, instance_acceleration_structure scene, Table table) {
    intersector<triangle_data, instancing> tracer;
    tracer.assume_geometry_type(geometry_type::triangle);
    tracer.accept_any_intersection(true);
    return tracer.intersect(path, scene, 255, table).type != intersection_type::none;
}

// The volume of blocks around the camera, and the part in its middle that has probes and moving lamps.
constant int coreSide = 48;
constant int3 fieldSize = int3(160, 96, 160), coreInset = (fieldSize - coreSide) / 2;

// The volume wraps around, so that only what comes into reach is new when it moves on. This is where it keeps a cell.
inline uint3 fieldPlace(int3 cell) {
    return uint3((cell % fieldSize + fieldSize) % fieldSize);
}

// Whether there is a volume, and a place counted from its first cell lies in it.
inline bool insideField(float3 place, float4 origin) {
    return origin.w > 0.f && all(place >= 0.f) && all(place < float3(fieldSize));
}

inline uint cellType(half4 cell) {
    return uint(round(cell.w * 255.h));
}

inline float3 throughMedia(float3 point, float3 direction, float range, constant Environment &light,
                           texture3d<half, access::read> cells, bool water) {
    bool submerged = water && (light.surface.z & Field::water) && min(point.y, point.y + range * direction.y) < light.waterLevel;
    if (!submerged && !(light.surface.z & Field::glass)) return 1.f;
    float3 start = point - light.fieldOrigin.xyz;
    float3 low = submerged ? float3(0.f) : light.glassLow;
    float3 high = submerged ? float3(fieldSize) : light.glassHigh;
    float3 stride = 1.f / max(abs(direction), 1.e-6f);
    bool3 forward = direction >= 0.f;
    float3 inverse = select(-stride, stride, forward);
    float3 enter = (select(high, low, forward) - start) * inverse;
    float3 leave = (select(low, high, forward) - start) * inverse;
    float distance = max(0.f, max(enter.x, max(enter.y, enter.z)));
    range = min(range, min(leave.x, min(leave.y, leave.z)));
    if (distance >= range) return 1.f;
    int3 cell = int3(clamp(floor(start + direction * distance), low, high - 1.f));
    int3 step = select(int3(-1), int3(1), forward);
    float3 next = (float3(cell) + select(float3(0), float3(1), forward) - start) * inverse;
    float3 opticalDepth = 0.f;
    int3 origin = int3(light.fieldOrigin.xyz);
    for (int left = fieldSize.x + fieldSize.y + fieldSize.z; left && all(cell >= 0) && all(cell < fieldSize); --left) {
        half4 sample = cells.read(fieldPlace(origin + cell));
        uint kind = uint(round(sample.w * 255.h));
        float exit = min(next.x, min(next.y, next.z));
        float thickness = min(range, exit) - distance;
        if (kind == 2 && thickness > 0.001f) {
            float3 color = float3(sample.rgb);
            float3 filter = 0.12f + 0.85f * color / max(0.1f, max(color.r, max(color.g, color.b)));
            opticalDepth -= log(filter) * thickness;
        }
        if (submerged && kind == 3) {
            float3 waterAbs = float3(0.26f, 0.10f, 0.055f) * mix(float3(1.f), 1.f / biomeWaterRatio(light.waterTint), 0.55f);
            opticalDepth += thickness * waterAbs;
        }
        if (exit >= range) break;
        bool3 cross = next <= exit;
        cell += select(int3(0), step, cross);
        next += select(float3(0), stride, cross);
        distance = exit;
    }
    return exp(-opticalDepth);
}

inline float2 unpackSourceExtent(float packed) {
    uint bits = uint(max(0.f, packed) + 0.5f);
    return float2(float((bits >> 12u) & 4095u) * 0.001f, float(bits & 4095u) * 0.00025f);
}

inline float3 localVisibility(float3 origin, float3 direction, float distance, float radius, float2 pixel,
                              instance_acceleration_structure scene,
                              Table table, constant Environment &light, texture3d<half, access::read> cells,
                              bool soften, bool filter) {
    if (distance <= 0.08f) return 1.f;
    auto clear = [&](float3 toward) { return float(!obstructed(ray(origin, toward, 0.005f, distance - 0.035f), scene, table)); };
    float center = clear(direction), visibility = center;
    if (soften && radius > 0.01f && distance > 0.55f) {
        float3 side = normalize(cross(direction, abs(direction.y) > 0.9f ? float3(1,0,0) : float3(0,1,0)));
        float3 up = cross(side, direction);
        float size = min(0.42f, radius / distance);
        constexpr float2 outer[4] = {
            float2(0.913f, 0.223f), float2(-0.223f, 0.913f),
            float2(-0.913f, -0.223f), float2(0.223f, -0.913f)
        };
        constexpr float2 inner[4] = {
            float2(0.367f, 0.524f), float2(-0.524f, 0.367f),
            float2(-0.367f, -0.524f), float2(0.524f, -0.367f)
        };
        auto part = [&](float2 place) { return clear(normalize(direction + (side * place.x + up * place.y) * size)); };
        // The pixels of a quad on one surface look at one point each of the rim and of the inside, and share them.
        uint lane = (uint(pixel.x) & 1u) + 2u * (uint(pixel.y) & 1u);
        bool whole = quad_sum(1u) == 4u && quad_max(distance) - quad_min(distance) < 0.25f;
        float rim = part(outer[lane]), agreed = quad_sum(center + rim);
        if (whole && agreed > 0.f && agreed < 8.f) {
            visibility = (center + quad_sum(rim + part(inner[lane]))) * (1.f / 9.f);
        } else if (!whole) {
            for (uint sample = 0u; sample < 4u; ++sample) if (sample != lane) rim += part(outer[sample]);
            visibility = center + rim;
            if (visibility > 0.f && visibility < 5.f) {
                for (uint sample = 0u; sample < 4u; ++sample) visibility += part(inner[sample]);
                visibility *= 1.f / 9.f;
            } else {
                visibility = center;
            }
        }
    }
    if (filter && visibility > 0.f) return visibility * throughMedia(origin, direction, distance, light, cells, true);
    return visibility;
}

constant uint localModel = 4u;

// Block light falls by one level per face crossing. Sample on the air side
// of the receiver, with a continuous position for moving emitters.
inline float localLevel(float3 delta, float range) {
    return saturate((range - dot(abs(delta), float3(1.f))) / 15.f);
}

// A smooth-lit face interpolates corner samples half a cell to
// either side, even directly below the centre of a light.
// A normal with the relief of a texture does not tell which side of the face the light is on. Then the ray decides, because
// it meets the face itself if the light is behind that.
inline float faceLevel(LocalSource source, float3 point, float3 normal, bool uneven) {
    float3 delta = source.position.xyz - point;
    float3 gap = max(abs(delta - normal * 0.47f), 0.5f * (1.f - abs(normal)));
    return uneven || dot(normal, delta) > 0.f ? localLevel(gap, source.position.w) : 0.f;
}

inline float ggxDistribution(float alignment, float alpha) {
    float divisor = alignment * alignment * (alpha * alpha - 1.f) + 1.f;
    return alpha * alpha / max(1.e-6f, M_PI_F * divisor * divisor);
}

inline float3 directLights(float3 point, float3 normal, bool uneven, float2 pixel, constant LocalLights &lights,
                           instance_acceleration_structure scene, Table table, constant Environment &light,
                           texture3d<half, access::read> cells, bool soften, bool filter, float3 eye,
                           primitive_acceleration_structure actors, ModelTable actorTable, bool shadowActors,
                           float roughness = 1.f, float metal = 0.f) {
    float3 illumination = 0;
    // Only the brightest light counts. The whole quad starts with the one that can give it the most and then skips
    // those that cannot add anything.
    uint brightest = 0;
    float most = 0.f;
    for (uint index = 0; lights.count > 1 && index < lights.count; ++index) {
        LocalSource source = lights.sources[index];
        float share = quad_sum(faceLevel(source, point, normal, uneven)) * dot(source.color.rgb, float3(1.f));
        if (share <= most) continue;
        most = share;
        brightest = index;
    }
    for (uint turn = 0; turn < lights.count; ++turn) {
        LocalSource source = lights.sources[turn == 0 ? brightest : turn <= brightest ? turn - 1 : turn];
        float level = faceLevel(source, point, normal, uneven);
        if (level <= 0.f) continue;
        float3 delta = source.position.xyz - point;
        float distance = length(delta);
        float3 direction = delta / max(distance, 0.001f);
        float2 extent = unpackSourceExtent(source.color.w);
        // Pack the highlight into the same light level as the diffuse
        // response. Both must share the emitter's shadow and glass tint.
        if (roughness < 1.f && (light.surface.y & Feature::detailMaterials)) {
            float3 h = direction + normalize(eye - point);
            float alignment = saturate(dot(normal, h) * rsqrt(max(dot(h, h), 1.e-6f)));
            float alpha = max(0.14f, roughness * roughness + extent.y / max(distance, 0.25f));
            float lobe = ggxDistribution(alignment, alpha) * saturate(dot(normal, direction));
            float highlight = saturate(lobe * mix(0.13f, 0.46f, metal)) * light.look.material.z;
            level += (1.f - level) * saturate(1.8f * level) * min(0.55f, 0.48f * highlight);
        }
        if (quad_all(all(source.color.rgb * level <= illumination))) continue;
        float3 visibility = localVisibility(point, direction, distance, extent.y, pixel, scene, table, light, cells, soften, filter);
        if (shadowActors && distance > extent.x + 0.03f && any(visibility > 0.f)) {
            intersector<triangle_data> tracer;
            tracer.assume_geometry_type(geometry_type::triangle);
            tracer.accept_any_intersection(true);
            uint channel = localModel;
            ray path(point - eye, direction, 0.018f, distance - extent.x);
            if (tracer.intersect(path, actors, actorTable, channel).type != intersection_type::none) continue;
        }
        illumination = max(illumination, source.color.rgb * visibility * level);
    }
    return illumination;
}

inline float3 diffuseRay(float3 normal, float2 seed) {
    float3 tangent = normalize(cross(abs(normal.y) > 0.9f ? float3(1,0,0) : float3(0,1,0), normal));
    float angle = seed.x * 2.f * M_PI_F;
    return sqrt(1.f - seed.y) * normal +
        sqrt(seed.y) * (tangent * cos(angle) + cross(normal, tangent) * sin(angle));
}

inline float3 bounceLight(float3 point, float3 normal, float2 pixel, float phase,
                          instance_acceleration_structure scene, device const Geometry *bases, texture2d<half> atlas,
                          texture2d<half> lightmap, Table table) {
    float noise = fract(52.982f * fract(dot(pixel, float2(0.06711056f, 0.00583715f))));
    float3 direction = diffuseRay(normal, float2(fract(noise + phase * 0.61803399f), fract(noise * 37.7f + phase * 0.3125f)));
    Hit hit = hardwareTrace(ray(point, direction, 0.01f, 6.f), scene, bases, atlas, table);
    if (hit.distance <= 0.f) return 0;
    half3 sample = hit.color;
    sample *= lightmap.sample(lightSampler, float2(hit.lightUV), level(0)).rgb;
    return float3(sample * sample) * (0.68f * (1.f - smoothstep(0.4f, 6.f, hit.distance)));
}

inline half brightest(half3 color) {
    return max(color.r, max(color.g, color.b));
}

constant int3 neighborCells[6] = {int3(1, 0, 0), int3(-1, 0, 0), int3(0, 1, 0), int3(0, -1, 0), int3(0, 0, 1), int3(0, 0, -1)};

// Whether a slab, a staircase or the like seals that face of a cell.
inline bool sealed(half4 cell, uint face) {
    return (cellType(cell) & 31u) == 0u && ((uint(round(cell.r * 255.h)) >> face) & 1u);
}

// A lamp as the cells around it know it: where it is from there in 5 bits for each axis, which count from -16. The four bits
// above hold one more than the level that arrives through the air, because smooth light fades out in the cells next to the last
// lit ones. So the larger of two is the brighter one. Each cell keeps three of them in two numbers.
// In a lamp's own cell, its open faces and its size follow, and the second number tells how many more lamps there are in a row
// in each direction, up to 15.
constant uint sourceHere = 16u | 16u << 5 | 16u << 10, sourceLevel = 1u << 15, sourceBits = 19u, sourceSize = sourceBits + 6u;
constant int sourceStep[6] = {1, -1, 1 << 5, -(1 << 5), 1 << 10, -(1 << 10)};

inline uint lampsBeside(uint rows, uint way) {
    return (rows >> (way * 4u)) & 15u;
}

inline int3 sourceOffset(uint source) {
    return int3((uint3(source) >> uint3(0, 5, 10)) & 31u) - 16;
}

inline bool lampItself(uint source) {
    return (source & (sourceLevel - 1u)) == sourceHere;
}

inline uint3 unpackSources(uint2 cell) {
    constexpr uint mask = (1u << sourceBits) - 1u, rest = 32u - sourceBits;
    return lampItself(cell.x) ? uint3(cell.x & mask, 0u, 0u)
                              : uint3(cell.x & mask, cell.y & mask, cell.x >> sourceBits | (cell.y >> sourceBits) << rest);
}

inline uint2 packSources(uint3 sources) {
    constexpr uint rest = 32u - sourceBits;
    return uint2(sources.x | sources.z << sourceBits, sources.y | (sources.z >> rest) << sourceBits);
}

// They stay in order.
inline void keepBrightest(thread uint3 &best, uint source) {
    bool3 same = ((best ^ source) & (sourceLevel - 1u)) == 0u;
    if (any(same)) best = select(best, max(best, source), same);
    else best.z = max(best.z, source);
    if (best.z > best.y) best.yz = best.zy;
    if (best.y > best.x) best.xy = best.yx;
}

// One step of the light from lamps through the air, in some sections of the volume. Four bits for each axis tell where the volume
// keeps one, four more where that is from its first section on. Those with another bit start over with the light of the lamps
// themselves. For their shadows, each cell also gets the three lamps that bring the most light to it. One in a cave does not get to
// the ground above, however close it is.
kernel void spreadLight(texture3d<half, access::read> cells [[texture(0)]],
                        texture3d<half, access::read> before [[texture(1)]],
                        texture3d<half, access::write> after [[texture(2)]],
                        texture3d<uint, access::read> sources [[texture(3), function_constant(blockShadowing)]],
                        texture3d<uint, access::write> nextSources [[texture(4), function_constant(blockShadowing)]],
                        constant uint *sections [[buffer(0)]], uint3 grid [[thread_position_in_grid]]) {
    uint section = sections[grid.z >> 4];
    bool lit = !(section >> 24);
    int3 place = int3(((uint3(section) >> uint3(0, 4, 8)) & 15u) * 16u + (grid & 15u));
    int3 index = int3(((uint3(section) >> uint3(12, 16, 20)) & 15u) * 16u + (grid & 15u));
    half4 cell = cells.read(uint3(place));
    uint type = cellType(cell), kind = type & 31u;
    bool lamp = kind > 16u;
    half3 colors = 0;
    half total = 0, peak = 0;
    uint3 best = 0u;
    uint faces = 0u, rows = 0u;
    for (uint axis = 0; axis < 6 && kind != 1u && (lamp ? blockShadowing : lit); ++axis) {
        int3 location = index + neighborCells[axis];
        bool inside = all(location >= 0) && all(location < fieldSize);
        if (!lamp && (!inside || sealed(cell, axis))) continue;
        int3 beside = place + neighborCells[axis];
        uint3 next = uint3(select(select(beside, fieldSize - 1, beside < 0), int3(0), beside >= fieldSize));
        uint2 known = blockShadowing && inside && lit ? sources.read(next).rg : 0u;
        half4 light = lamp || (blockShadowing && !known.x) ? 0.h : before.read(next);
        // Most cells are dark.
        if (!lamp && !known.x && light.w == 0.h) continue;
        half4 neighbor = inside ? cells.read(next) : 0.h;
        uint other = cellType(neighbor) & 31u;
        if (other == 1u || sealed(neighbor, axis ^ 1u)) continue;
        if (lamp) {
            if (other <= 16u) faces |= 1u << axis;
            else rows |= min(lampsBeside(known.y, axis) + 1u, 15u) << (axis * 4u);
            continue;
        }
        half weight = light.w * light.w * light.w;
        peak = max(peak, light.w);
        colors += light.rgb * weight;
        total += light.w * weight;
        uint3 brought = unpackSources(known);
        uint loss = other > 16u ? 0u : sourceLevel;
        for (uint item = 0; item < 3; ++item)
            if (brought[item] >= loss + sourceLevel) keepBrightest(best, brought[item] - loss + uint(sourceStep[axis]));
    }
    half4 value = 0;
    uint2 packed = packSources(best);
    if (lamp) {
        half strength = half(kind - 16u) / 15.h;
        value = half4(cell.rgb * strength, strength);
        packed = uint2(faces ? sourceHere | (kind - 16u) * sourceLevel | faces << sourceBits | (type >> 5) << sourceSize : 0u, rows);
    } else if (total > 0.h) {
        half strength = max(0.h, peak - 1.h / 15.h);
        half3 tint = colors / max(total, 0.0001h);
        if (kind == 2) tint *= mix(half3(0.1h), half3(1.h), cell.rgb / max(0.01h, brightest(cell.rgb)));
        if (kind == 3) tint *= half3(0.82h, 0.94h, 0.98h);
        if (kind == 4) strength *= 0.73h;
        value = half4(tint * strength, strength);
    }
    after.write(value, uint3(place));
    if (blockShadowing) nextSources.write(uint4(packed, 0u, 0u), uint3(place));
}

inline half4 blockLight(float3 point, float3 normal, constant Environment &light, texture3d<half> field) {
    if (!(light.surface.z & Field::emission)) return 0.h;
    float3 relative = point - light.fieldOrigin.xyz, border = min(relative, float3(fieldSize) - relative);
    return field.sample(repeatLinear, (point + normal * 0.47f) / float3(fieldSize), level(0))
         * half(smoothstep(0.5f, 5.f, min(border.x, min(border.y, border.z))));
}

// How much of the light of placed lamps shows, by where that is from the eye.
inline float lampRange(float3 relative) {
    return (1.f - smoothstep(float(Lamps::near), float(Lamps::reach), length(relative)))
         * (1.f - smoothstep(float(Lamps::nearHeight), float(Lamps::height), abs(relative.y)));
}

// Where no lamp is known, only how bright its light arrives. Far away it looks like that of a torch, as it mostly does up close.
// The End has no usual lamp.
inline half4 commonLamp(half level, constant Environment &light) {
    return half4(otherWorld && light.climate.x > 0.5f ? half3(1.h) : half3(1.h, 0.7h, 0.36h), 1.h) * level;
}

inline half3 coloredLamp(half4 lamp) {
    half3 hue = lamp.rgb / max(0.015h, lamp.w);
    return mix(half3(1.h), hue * hue, 0.85h);
}

inline half blockLightEnergy(half level) {
    half l = saturate(level);
    half b = l / max(0.01h, 4.h - 3.h * l);
    half b2 = b * b;
    return b2 * b2;
}

inline half3 shadowBaseDrop(constant Environment &light, bool moonlit) {
    if (moonlit) return half3(0.56h, 0.50h, 0.40h) * half(light.moonlight.w);
    return half3(0.66h, 0.58h, 0.45h) * (0.13h + 0.87h * half(light.sunlight.w)) * half(smoothstep(0.015f, 0.06f, light.sun.y));
}

inline half3 blockShadowWash(half4 lamp, bool moonlit, half daylight, half moonStrength) {
    if (lamp.w <= 0.01h) return 0.h;
    half e = blockLightEnergy(lamp.w);
    half3 hue = lamp.rgb / max(0.015h, lamp.w);
    half3 tint = mix(half3(1.h), hue * hue, 0.55h);
    half scale = moonlit ? (64.h / max(0.5h, moonStrength))
                         : (48.h / max(0.45h, 0.13h + 0.87h * daylight));
    return tint * (e * scale);
}

// The packed light coordinates address the centres of the 16 lightmap texels.
inline half3 sampleLighting(texture2d<half> lightmap, float block, float sky) {
    return lightmap.sample(lightSampler, float2(block * 240.f + 8.f, sky * 248.f) / 256.f, level(0)).rgb;
}

inline half3 lampContribution(half3 mapped, half3 pigment, half4 lamp, half existing, half day) {
    half3 color = mapped;
    half3 hue = lamp.rgb / max(0.015h, lamp.w);
    if (blockLights) {
        half influence = saturate(lamp.w * 2.2h) * (1.h - day * 0.92h);
        color *= mix(half3(1.h), coloredLamp(lamp) * 1.12h, influence);
        half gain = max(lamp.w * lamp.w - existing * existing, 0.h);
        color += pigment * (hue * hue) * (gain * influence * 0.16h);
    }
    if (day > 0.01h) {
        half energy = max(blockLightEnergy(lamp.w) - blockLightEnergy(existing), 0.h);
        color += pigment * (hue * hue) * (energy * day * 0.25h);
    }
    return color;
}

// Only the sky component responds to directional shadows. Weight all
// channels together so the edge of a shadow cannot recolor the lamp.
inline half skyShare(half3 ambient, half3 lamp) {
    half local = brightest(lamp);
    return 1.h - local / max(0.0001h, local + brightest(ambient));
}

inline half3 illuminateSurface(half3 shaded, half3 ambient, half3 lamp) {
    return mix(ambient, shaded, skyShare(ambient, lamp)) + lamp;
}

// Daylight saturates the lightmap and leaves a lamp no share to weigh.
// Fill the shadow by its energy, less what an existing block level filled.
inline half3 shadowFill(half4 lamp, half level, half existing, half day) {
    half4 source = half4(lamp.rgb * (level / max(0.001h, lamp.w)), level);
    half3 wash = blockShadowWash(source, false, day, 0.h) * day;
    half prior = min(1.h, blockLightEnergy(existing) / max(0.0001h, blockLightEnergy(level)));
    return 1.h - (1.h + wash * prior) / (1.h + wash);
}

inline half3 fillShadow(half3 shaded, half3 ambient, half3 fill) {
    return mix(shaded, max(shaded, ambient), fill);
}

constant half emissiveLevels = 2048.h;

inline half packLightLevels(half block, half sky, bool emissive) {
    return emissive ? emissiveLevels
                    : rint(saturate(block) * 127.h) * 16.h + rint(saturate(sky) * 15.h);
}

inline float2 unpackLightLevels(half packed) {
    uint value = uint(packed);
    return float2(float(value >> 4u) / 127.f, float(value & 15u) / 15.f);
}

inline bool probeVoxelBlocked(texture3d<half, access::read> cells, float3 fromPos, float3 toPos, float4 cellsOrigin) {
    float3 mid = (fromPos + toPos) * 0.5f, relative = mid - cellsOrigin.xyz;
    return insideField(relative, cellsOrigin) && cellType(cells.read(fieldPlace(int3(floor(mid))))) == 1u;
}

// Chebyshev visibility of a probe from the biased point, negative when the probe holds no data.
inline float probeVisibility(texture2d<half> moments, float3 toProbe, float2 tile, float2 invSize) {
    float distance = length(toProbe);
    float2 local = (octEncode(-toProbe / max(distance, 1.e-4f)) * 0.5f + 0.5f) * 4.f + 1.f;
    half2 moment = moments.sample(lightSampler, (tile + local) * invSize, level(0)).rg;
    if (moment.x <= 0.001h) return -1.f;
    float mean = float(moment.x);
    if (distance <= mean) return 1.f;
    float variance = max(0.f, float(moment.y) - mean * mean);
    float delta = distance - mean;
    return variance / (variance + delta * delta + 1.e-5f);
}

inline float4 gatherProbesAt(texture2d<half> probes, texture2d<half> moments, texture3d<half, access::read> cells,
                             float3 point, float3 normal, float3 incomingDir, float4 fieldOrigin, float4 cellsOrigin) {
    constexpr uint side = coreSide / 2;
    float3 first = fieldOrigin.xyz + float3(coreInset) + 0.5f;
    float3 biased = point + normal * 0.22f - incomingDir * 0.08f;
    float3 grid = (biased - first) * 0.5f;
    int3 base = int3(floor(grid));
    if (any(base < 0) || any(base >= int(side) - 1)) return float4(0.f, 0.f, 0.f, -1.f);
    float3 alpha = saturate(grid - float3(base));
    float2 invSize = 1.f / float2(float(side * side) * 6.f, float(side) * 6.f);
    float2 normalLocal = (octEncode(normal) * 0.5f + 0.5f) * 4.f + 1.f;
    float4 sumIrr = 0.f;
    float sumWeight = 0.f;
    for (uint corner = 0; corner < 8; ++corner) {
        int3 offset = int3(int(corner & 1u), int((corner >> 1u) & 1u), int((corner >> 2u) & 1u));
        float3 tri = mix(1.f - alpha, alpha, float3(offset));
        float weight = tri.x * tri.y * tri.z;
        if (weight < 1.e-3f) continue;
        int3 probeIdx = base + offset;
        float3 probePos = first + float3(probeIdx) * 2.f;
        float3 toProbe = probePos - point;
        float toLen = length(toProbe);
        float wrap = toLen > 1.e-4f ? (dot(toProbe / toLen, normal) + 1.f) * 0.5f : 1.f;
        weight *= wrap * wrap + 0.02f;
        if (weight < 1.e-4f || probeVoxelBlocked(cells, biased, probePos, cellsOrigin)) continue;
        float2 tileOrigin = float2(float(probeIdx.x + probeIdx.z * int(side)) * 6.f, float(probeIdx.y) * 6.f);
        float seen = probeVisibility(moments, probePos - biased, tileOrigin, invSize);
        if (seen < 0.f) continue;
        weight *= max(0.0001f, seen * seen * seen);
        if (weight < 0.05f) weight *= (weight * weight) / 0.0025f;
        if (weight < 1.e-4f) continue;
        half4 irr = probes.sample(lightSampler, (tileOrigin + normalLocal) * invSize, level(0));
        sumIrr += float4(irr) * weight;
        sumWeight += weight;
    }
    return sumWeight > 1.e-4f ? sumIrr / sumWeight : float4(0.f, 0.f, 0.f, 0.f);
}

inline float4 gatherProbesFast(texture2d<half> probes, texture2d<half> moments, texture3d<half, access::read> cells,
                               float3 point, float3 normal, float3 incomingDir, float3 seed, constant Environment &light) {
    constexpr uint side = coreSide / 2;
    float3 first = light.fieldOrigin.xyz + float3(coreInset) + 0.5f;
    float3 biased = point + normal * 0.22f - incomingDir * 0.08f;
    float3 grid = (biased - first) * 0.5f;
    int3 base = int3(floor(grid));
    if (any(base < 0) || any(base >= int(side) - 1)) return float4(0.f, 0.f, 0.f, -1.f);
    float3 alpha = saturate(grid - float3(base));
    int3 pick = int3(seed < alpha);
    int3 near = int3(alpha >= 0.5f);
    int3 candidates[3] = {pick, all(pick == near) ? (1 - near) : near, 1 - pick};
    float2 invSize = 1.f / float2(float(side * side) * 6.f, float(side) * 6.f);
    float2 normalLocal = (octEncode(normal) * 0.5f + 0.5f) * 4.f + 1.f;
    for (uint attempt = 0u; attempt < 3u; ++attempt) {
        int3 probeIdx = base + candidates[attempt];
        float3 probePos = first + float3(probeIdx) * 2.f;
        float3 toProbe = probePos - point;
        float toLen2 = dot(toProbe, toProbe);
        float ndot = dot(toProbe, normal);
        if (toLen2 > 1.e-8f && (ndot <= 0.f || ndot * ndot <= 0.0004f * toLen2)) continue;
        if (probeVoxelBlocked(cells, biased, probePos, light.fieldOrigin)) continue;
        float2 tileOrigin = float2(float(probeIdx.x + probeIdx.z * int(side)) * 6.f, float(probeIdx.y) * 6.f);
        if (probeVisibility(moments, probePos - biased, tileOrigin, invSize) < 0.25f) continue;
        return float4(probes.sample(lightSampler, (tileOrigin + normalLocal) * invSize, level(0)));
    }
    return float4(0.f, 0.f, 0.f, 0.f);
}

inline float3 bounceLamps(texture2d<half> lamps, float3 point, float3 normal, constant Environment &light) {
    int3 cell = int3(floor(point + normal * 0.43f - light.fieldOrigin.xyz)) - coreInset;
    if (any(cell < 0) || any(cell >= coreSide)) return 0;
    uint2 pixel = uint2(cell.x + coreSide * cell.z, cell.y);
    half3 energy = lamps.read(pixel).rgb;
    return float3(energy * energy);
}

inline float3 facingNormal(device const Vertex *base, uint primitive, float3 direction) {
    uint first = 3 * (primitive & 1);
    float3 start = base[corners[first]].position;
    float3 normal = normalize(cross(float3(base[corners[first+1]].position) - start, float3(base[corners[first+2]].position) - start));
    return dot(normal, direction) > 0.f ? -normal : normal;
}

struct SkyBeam { float3 direction, color; float strength; };

inline SkyBeam skyBeam(constant Environment &light) {
    if (light.sun.y < -0.015f && light.moonlight.w > 0.01f)
        return {-light.sun.xyz, light.moonlight.rgb, light.moonlight.w * 0.14f};
    return {light.sun.xyz, light.sunlight.xyz, light.sunlight.w};
}

// The receiver is camera relative and lifted off the surface; points outside the shadow map trace a ray.
inline float3 beamIrradiance(SkyBeam beam, float3 point, float3 normal, float3 receiver, bool mapped, float start, float reach,
                             instance_acceleration_structure scene, Table table, constant Environment &light,
                             texture3d<half, access::read> cells, depth2d<float> shadows) {
    float cosine = saturate(dot(normal, beam.direction));
    if (!light.haze.w || beam.strength <= 0.005f || cosine <= 0.f) return 0;
    float3 projected = (light.light * float4(receiver, 1.f)).xyz;
    float visibility;
    if (mapped && all(abs(projected.xy) < 0.99f) && projected.z > 0.f && projected.z < 1.f)
        visibility = shadows.sample_compare(compareSun, projected.xy * float2(0.5f,-0.5f) + 0.5f, projected.z + 0.00042f);
    else visibility = !obstructed(ray(point, beam.direction, start, reach), scene, table);
    if (visibility <= 0.f) return 0;
    return throughMedia(point, beam.direction, 24.f, light, cells, false) * beam.color * (visibility * beam.strength * cosine);
}

inline float3 tracePaths(float3 origin, float3 normal, float2 pixel, float phase, uint bounces,
                           instance_acceleration_structure scene, device const Geometry *bases,
                           texture2d<half> atlas, texture2d<half> lightmap, Table table,
                           constant Environment &light, texture3d<half> field, constant LocalLights &lights,
                           float3 incident, float roughness, float metal, texture2d<half> probes,
                           texture2d<half> probeMoments,
                           texture3d<half, access::read> cells, texture2d<half> lamps,
                           depth2d<float> shadows, float3 camera, primitive_acceleration_structure actors, ModelTable actorTable) {
    float noise = fract(52.982f * fract(dot(pixel, float2(0.06711056f, 0.00583715f))));
    float2 seed = fract(float2(noise, noise * 37.7f) + phase * float2(0.754877666f, 0.569840291f));
    float3 pathWeight = 1.f, result = 0;
    intersector<triangle_data, instancing> tracer;
    tracer.assume_geometry_type(geometry_type::triangle);
    tracer.set_triangle_cull_mode(triangle_cull_mode::back);
    for (uint bounce = 0; bounce < bounces; ++bounce) {
        float3 direction = diffuseRay(normal, seed);
        if (pathLight) {
            float grazing = 1.f - saturate(-dot(incident, normal));
            float specular = mix(0.04f, 0.94f, metal) + (1.f - metal) * 0.96f * powr(grazing, 5.f);
            if (fract(noise * 13.1f + phase * 0.438289f + float(bounce) * 0.78191f) < specular) {
                float3 mirror = reflect(incident, normal);
                direction = normalize(mix(mirror, direction, roughness * roughness));
            }
        }
        seed = fract(seed.yx * float2(1.618034f, 2.414214f) + float2(0.29517f, 0.36921f));
        float reach = pathLight ? 40.f : 32.f;
        auto hit = tracer.intersect(ray(origin, direction, 0.012f, reach), scene, 255, table);
        if (light.surface.z & Field::glass)
            pathWeight *= throughMedia(origin, direction, hit.type == intersection_type::none ? reach : hit.distance,
                                       light, cells, false);
        if (hit.type == intersection_type::none) {
            if (direction.y > 0.f && light.haze.w)
                result += pathWeight * skyLight(direction.y, clamp(dot(direction, light.sun.xyz), -1.f, 1.f), light)
                        * (0.08f + 0.66f * light.sun.w);
            break;
        }
        auto vertices = bases[hit.instance_id].layer[hit.geometry_id];
        auto base = vertices + 4 * (hit.primitive_id / 2);
        normal = facingNormal(base, hit.primitive_id, direction);
        origin += direction * hit.distance + normal * 0.012f;
        Surface surface = interpolate(vertices, hit.primitive_id, hit.triangle_barycentric_coord);
        float3 pigment = float3(atlas.sample(texel, surface.uv, level(0)).rgb * surface.tint);
        float3 lighting = float3(lightmap.sample(lightSampler, float2(surface.lightUV), level(0)).rgb);
        half4 lamp = blockLight(origin, normal, light, field);
        float3 irradiance = lighting * lighting * mix(float3(1.f), float3(coloredLamp(lamp)), saturate(float(lamp.w) * 2.f));
        if (dynamicLight && lights.count) {
            if (cachedLamps) irradiance += bounceLamps(lamps, origin, normal, light);
            else {
                float3 local = directLights(origin, normal, false, pixel, lights, scene, table, light, cells, false, blockLights,
                                            camera, actors, actorTable, useModels && localShadows);
                irradiance += local * local * 0.57f;
            }
        }
        if (cachedBounce) {
            float3 probeSeed = float3(seed, fract(noise * 7.31f + phase * 0.317f));
            float4 probe = gatherProbesFast(probes, probeMoments, cells, origin, normal, direction, probeSeed, light);
            irradiance += 0.72f * probe.rgb;
        }
        uint material = (base[0].light >> 19) & 31;
        if (material == 5) irradiance = max(irradiance, float3(light.look.material.w));
        if (multiBounce) {
            SkyBeam beam = skyBeam(light);
            if (photo) beam.direction = normalize(beam.direction + diffuseRay(float3(0,1,0), seed) * 0.009f);
            irradiance += beamIrradiance(beam, origin, normal, origin - camera + normal * 0.083f, !photo && light.settings.y > 0.f,
                                         0.012f, 80.f, scene, table, light, cells, shadows);
        }
        if (pathLight) {
            incident = direction;
            metal = float(material == 8);
            roughness = metal ? 0.28f : material == 10 || material == 14 ? 0.22f : 0.78f;
        }
        pathWeight *= pigment * pigment * (1.f - 0.6f * smoothstep(1.f, 12.f, hit.distance));
        result += pathWeight * irradiance;
        pathWeight *= pathLight ? 0.82f : 0.68f;
        if (max(max(pathWeight.r, pathWeight.g), pathWeight.b) < 0.012f) break;
    }
    return result;
}

// Terrain in reach of traced light stores its block level as alpha. The two top codes
// distinguish emissive surfaces and draws without terrain material data.
constant half blockAlphaScale = 253.h / 255.h;
constant half emissiveAlpha = 254.h / 255.h;

inline half lightResponse(half pigment, half illumination) {
    return saturate(pigment) * sqrt(0.65h * (1.h - 0.85h * illumination * illumination));
}

struct Finish {
    float roughness, metal, reflectance, porosity, scatter, emission, occlusion, customF0;
    float3 f0;
};

// By material: roughness, metal, reflectance and porosity, then the share of light that shines through and the depth of the
// relief. Every pixel looks this up, and choosing between the materials one after the other takes ten times as long.
constant float4 finishes[] = {
    {0.76f, 0.f, 0.04f, 0.34f}, {0.79f, 0.f, 0.04f, 0.28f}, {0.59f, 0.f, 0.05f, 0.16f}, {0.60f, 0.f, 0.04f, 0.28f},
    {0.58f, 0.f, 0.04f, 0.28f}, {0.79f, 0.f, 0.04f, 0.28f}, {0.58f, 0.f, 0.04f, 0.28f}, {0.66f, 0.f, 0.04f, 0.36f},
    {0.28f, 1.f, 0.04f, 0.f}, {0.13f, 0.f, 0.025f, 0.f}, {0.13f, 0.f, 0.025f, 0.f}, {0.24f, 0.f, 0.085f, 0.28f},
    {0.79f, 0.f, 0.04f, 0.85f}, {0.93f, 0.f, 0.032f, 0.92f}, {0.32f, 0.f, 0.067f, 0.04f}, {0.79f, 0.f, 0.04f, 0.28f},
    {0.30f, 1.f, 0.04f, 0.f}, {0.85f, 0.f, 0.045f, 0.62f}
};
constant float2 depths[] = {
    {0.f, 0.44f}, {0.f, 0.44f}, {0.64f, 0.f}, {0.64f, 0.f}, {0.64f, 0.f}, {0.f, 0.f}, {0.64f, 0.f}, {0.f, 0.34f},
    {0.f, 0.34f}, {0.f, 0.44f}, {0.f, 0.44f}, {0.23f, 0.34f}, {0.35f, 0.f}, {0.f, 0.22f}, {0.f, 0.44f}, {0.f, 0.44f},
    {0.f, 0.18f}, {0.f, 0.59f}
};
constant uint materialCount = sizeof(finishes) / sizeof(finishes[0]);
static_assert(materialCount == sizeof(depths) / sizeof(depths[0]), "Missing relief parameters");

inline Finish surfaceFinish(uint material) {
    uint index = min(material, materialCount - 1u);
    float4 value = finishes[index];
    return {value.x, value.y, value.z, value.w, depths[index].x, 0, 1, 0, float3(0.04f)};
}

inline float3 conductorF0(uint code) {
    switch (code) {
        case 230u: return float3(0.560f, 0.545f, 0.517f);
        case 231u: return float3(0.944f, 0.776f, 0.373f);
        case 232u: return float3(0.913f, 0.921f, 0.925f);
        case 233u: return float3(0.550f, 0.556f, 0.554f);
        case 234u: return float3(0.955f, 0.638f, 0.538f);
        case 235u: return float3(0.632f, 0.626f, 0.641f);
        case 236u: return float3(0.672f, 0.637f, 0.585f);
        case 237u: return float3(0.972f, 0.960f, 0.915f);
        default: return float3(0.04f);
    }
}

inline float2 parallaxUV(float2 uv, uint2 uvBounds, float2 deltaX, float2 deltaY,
                         float3 across, float3 down, float3 relative, float3 geometric,
                         float distance, texture2d<half> normals, float2 atlasSize, float strength) {
    float4 baseDetail = float4(normals.sample(texel, uv, level(0)));
    uint baseCh = uint(round(baseDetail.w * 255.f));
    if (!(baseCh & 1u)) return uv;
    float baseH = float(baseCh >> 2u) / 63.f;
    if (baseH >= 0.985f) return uv;
    float2 uvMin = float2(uvBounds.x & 32767u, (uvBounds.x >> 16u) & 32767u) / 32768.f;
    float2 uvMax = float2(uvBounds.y & 32767u, (uvBounds.y >> 16u) & 32767u) / 32768.f;
    float2 span = uvMax - uvMin;
    float2 halfTexel = 0.5f / atlasSize;
    if (any(span <= halfTexel * 4.f)) return uv;
    float det = deltaX.x * deltaY.y - deltaX.y * deltaY.x;
    if (abs(det) < 1.e-14f) return uv;
    float3 viewDir = relative / max(distance, 1.e-4f);
    float ndotv = -dot(viewDir, geometric);
    if (ndotv < 0.14f) return uv;
    float invDet = 1.f / det;
    float3 dPdu = (across * deltaY.y - down * deltaX.y) * invDet;
    float3 dPdv = (down * deltaX.x - across * deltaY.x) * invDet;
    float lenU2 = dot(dPdu, dPdu), lenV2 = dot(dPdv, dPdv);
    if (lenU2 < 1.e-6f || lenV2 < 1.e-6f) return uv;
    float fade = (1.f - smoothstep(12.f, 20.f, distance)) * smoothstep(0.14f, 0.38f, ndotv);
    float pomDepth = 0.045f * clamp(strength, 0.f, 1.5f) * fade;
    float3 planeShift = viewDir * (pomDepth / ndotv) + geometric * pomDepth;
    float2 maxShift = float2(dot(planeShift, dPdu) / lenU2, dot(planeShift, dPdv) / lenV2);
    maxShift = clamp(maxShift, -span * 0.22f, span * 0.22f);
    float2 lo = uvMin + halfTexel, hi = uvMax - halfTexel;
    constexpr uint steps = 6u;
    float layerStep = 1.f / float(steps);
    float2 uvStep = maxShift * layerStep;
    float curZ = 1.f;
    float2 curUV = uv;
    float prevH = baseH, prevZ = 1.f;
    float2 prevUV = uv;
    for (uint step = 0u; step < steps; ++step) {
        prevUV = curUV;
        prevZ = curZ;
        curZ -= layerStep;
        curUV = clamp(uv + uvStep * float(step + 1u), lo, hi);
        uint ch = uint(round(float(normals.sample(texel, curUV, level(0)).w) * 255.f));
        float h = (ch & 1u) ? float(ch >> 2u) / 63.f : 1.f;
        if (h >= curZ) {
            float after = h - curZ;
            float before = prevZ - prevH;
            float t = saturate(before / max(before + after, 1.e-4f));
            return clamp(mix(prevUV, curUV, t), lo, hi);
        }
        prevH = h;
    }
    return curUV;
}

inline void applyMaps(thread Finish &finish, thread float3 &normal, float2 uv, float2 deltaX, float2 deltaY,
                      float3 across, float3 down, texture2d<half> normals, texture2d<half> specular,
                      float presence, float strength) {
    float4 detail = float4(normals.sample(texel, uv, level(0)));
    uint channels = uint(round(detail.w * 255.f));
    if (channels & 1u) {
        float3 tangent = across * deltaY.y - down * deltaX.y;
        float3 vertical = down * deltaX.x - across * deltaY.x;
        float orientation = sign(deltaX.x * deltaY.y - deltaX.y * deltaY.x);
        float2 slope = clamp((detail.xy * 255.f - 128.f) / 127.f, -1.f, 1.f);
        float3 delta = tangent * rsqrt(max(1.e-18f, dot(tangent, tangent))) * slope.x
                     + vertical * rsqrt(max(1.e-18f, dot(vertical, vertical))) * slope.y;
        float cosine = sqrt(max(0.01f, 1.f - dot(slope, slope)));
        normal = normalize(normal * mix(1.f, cosine, presence) + delta * (presence * orientation * strength));
        finish.occlusion = mix(1.f, detail.z, presence);
    }
    if (channels & 2u) {
        float4 info = float4(specular.sample(texel, uv, level(0)));
        float smooth = 1.f - info.x;
        finish.roughness = mix(finish.roughness, max(0.06f, smooth * smooth), presence);
        uint f0Code = uint(round(info.y * 255.f));
        bool isMetal = f0Code >= 230u;
        finish.metal = mix(finish.metal, float(isMetal), presence);
        if (f0Code >= 230u && f0Code <= 237u) {
            finish.f0 = conductorF0(f0Code);
            finish.customF0 = presence;
            finish.reflectance = mix(finish.reflectance, 0.04f, presence);
        } else {
            finish.reflectance = mix(finish.reflectance, isMetal ? 0.04f : info.y, presence);
        }
        finish.porosity = mix(finish.porosity, info.z <= 64.5f / 255.f ? info.z * (255.f / 64.f) : 0.f, presence);
        finish.scatter = mix(finish.scatter, saturate((info.z * 255.f - 65.f) / 190.f), presence);
        finish.emission = info.w < 0.999f ? info.w * presence : 0.f;
    }
}

// Relief from the brightness of the texture. Each pixel of a quad looks to one side.
inline float applyAutoSurface(thread Finish &finish, thread float3 &normal, float2 pixels, float2 uvLo, float2 uvHi,
                              float2 size, half3 along, half3 down, texture2d<half> atlas, half3 centerRgb, uint material,
                              float distance, float stretch, float strength, uint lane) {
    half depth = half(depths[min(material, materialCount - 1u)].y);
    if (depth == 0.h) return 0.5f;
    if (any(uvHi - uvLo < 4.f)) return 0.5f;
    half presence = half((1.f - smoothstep(14.f, 30.f, distance)) * (1.f - smoothstep(0.45f, 1.35f, stretch)));
    if (quad_all(presence <= 0.005h)) return 0.5f;
    constexpr half3 lumaW = half3(0.299h, 0.587h, 0.114h);
    constexpr float2 sides[] = {float2(-0.48f, 0.f), float2(0.48f, 0.f), float2(0.f, -0.48f), float2(0.f, 0.48f)};
    float2 place = clamp(clamp(pixels, uvLo + 0.5f, uvHi - 0.5f) + sides[lane], uvLo + 0.5f, uvHi - 0.5f) / size;
    half side = dot(atlas.sample(lightSampler, place, level(0)).rgb, lumaW);
    half2 grad = clamp(half2(quad_broadcast(side, 1) - quad_broadcast(side, 0), quad_broadcast(side, 3) - quad_broadcast(side, 2)), -0.45h, 0.45h);
    half microHeight = saturate(0.5h + (dot(centerRgb, lumaW) - 0.25h * quad_sum(side)) * 2.2h);
    half bump = presence * depth * half(clamp(strength, 0.f, 1.5f));
    normal = normalize(normal - float3((along * grad.x + down * grad.y) * bump));
    half groove = saturate(0.5h - microHeight);
    finish.occlusion = float(1.h - groove * 0.18h * presence);
    finish.roughness = clamp(finish.roughness + float((groove * 0.12h - saturate(microHeight - 0.55h) * 0.08h) * presence), 0.08f, 1.f);
    return float(mix(0.5h, microHeight, presence));
}

inline half fifth(half value) {
    half square = value * value;
    return square * square * value;
}

// Thin foliage transmits the biome-tinted light most strongly toward the
// viewer looking into the sun. Open sky softens self-shadow on the leaf,
// while suppression by the rest of the canopy grows with depth.
inline half3 leafLight(half3 tint, half cosine, half forward, half sky, half visible) {
    half thin = saturate(0.36h - 0.83h * cosine);
    half phase = 0.19h + 0.81h * forward * forward * forward;
    half reach = mix(0.32h * sky * sky * sky, 1.h, visible);
    half3 filter = tint * (0.48h + 0.52h * tint) * half3(1.14h, 0.91h, 0.58h);
    return filter * (thin * phase * reach);
}

// Specular reflection and transmission through scattering materials.
inline half3 surfaceLight(half3 pigment, float3 normal, float3 eye, float3 incoming, half3 lightColor, Finish finish,
                          constant Environment &light, half daylight, half visibility) {
    half incident = half(dot(normal, incoming));
    if (incident <= 0.h) {
        half back = saturate(half(dot(eye, -incoming)));
        half scatter = half(finish.scatter) * saturate(-incident) * (0.38h + 0.62h * back * back * back);
        return daylight * lightColor * (pigment * scatter * (0.15h + visibility * 0.58h));
    }
    if (visibility <= 0.h) return 0.h;
    half facing = saturate(half(dot(normal, eye))), lit = saturate(incident);
    float3 sum = eye + incoming, halfway = sum * rsqrt(max(dot(sum, sum), 1.e-6f));
    float alignment = saturate(dot(normal, halfway));
    float alpha = max(0.004f, finish.roughness * finish.roughness);
    float distribution = ggxDistribution(alignment, alpha);
    half3 metalBase = mix(pigment, half3(finish.f0), half(finish.customF0));
    half3 base = mix(half3(finish.reflectance), metalBase, half(finish.metal));
    half3 fresnel = mix(base, half3(1.h), fifth(1.h - saturate(half(dot(eye, halfway)))));
    half rough = half(alpha) * 0.5h;
    half geometry = max(0.08h, 4.h * mix(facing, 1.h, rough) * mix(lit, 1.h, rough));
    half3 highlight = min(half3(1.2h), half3(float3(fresnel * (lit / geometry)) * distribution));
    half specGain = mix(0.36h, 0.52h, half(finish.metal * finish.customF0));
    return daylight * lightColor * highlight * (specGain * visibility * half(light.look.material.z));
}

struct Land {
    half4 color [[color(0)]];
    half4 geometry [[color(1), function_constant(writeGuides)]];
    half4 albedo [[color(2), function_constant(writeGuides)]];
    half4 receiver [[color(3), function_constant(dynamicLight)]];
};

inline float2 rainSlopes(float2 world, float time, float rain) {
    float2 grid = world * 1.65f;
    float2 slope = 0;
    for (int row = -1; row <= 1; ++row) {
        for (int column = -1; column <= 1; ++column) {
            float2 cell = floor(grid) + float2(column, row);
            float3 hash = fract(cell.xyx * float3(0.1031f, 0.1030f, 0.0973f));
            hash += dot(hash, hash.yzx + 33.33f);
            float3 random = fract((hash.xxy + hash.yzz) * hash.zyx);
            float age = fract(time * 1.37f + random.z);
            float2 delta = grid - cell - random.xy;
            float distance = length(delta);
            float front = distance - age * 0.88f;
            float envelope = saturate(1.f - abs(front) * 6.f) * (1.f - age);
            slope += delta * (envelope * sin(front * 34.f) / max(distance, 0.005f));
        }
    }
    return slope * rain * 0.065f;
}

inline float rainExposure(float3 world, half sky, constant Environment &light, texture2d<float> roof) {
    float2 grid = world.xz - light.fieldOrigin.xz;
    float side = float(fieldSize.x);
    float2 edge = min(grid, side - grid);
    float height = roof.sample(texel, fract(world.xz / side), level(0)).r;
    return mix(smoothstep(0.87f, 1.f, float(sky)), step(height, ceil(world.y)),
               smoothstep(0.f, 2.f, min(edge.x, edge.y)));
}

// Distance to water touching an exposed face. The light grid follows
// the camera; the last few blocks of the effect fade inside its core.
inline float bankMoisture(float3 world, float3 face, texture3d<half, access::read> cells) {
    int3 block = int3(floor(world - face * 0.01f));
    if (face.y < 0.7f) {
        if (abs(face.y) > 0.05f) return 0.f;
        int3 beside = block + int3(round(face));
        float rise = fract(world.y);
        if (cellType(cells.read(fieldPlace(beside))) == 3u) return 1.f;
        if (rise < 0.25f && cellType(cells.read(fieldPlace(beside - int3(0, 1, 0)))) == 3u)
            return 1.f - smoothstep(0.f, 0.25f, rise);
        return 0.f;
    }
    float2 along = fract(world.xz) - 0.5f;
    float2 band = smoothstep(0.22f, 0.5f, abs(along));
    if (band.x > 0.f && cellType(cells.read(fieldPlace(block + int3(int(sign(along.x)), 0, 0)))) != 3u) band.x = 0.f;
    if (band.y > 0.f && cellType(cells.read(fieldPlace(block + int3(0, 0, int(sign(along.y)))))) != 3u) band.y = 0.f;
    return max(band.x, band.y);
}

inline float2 surfaceWake(float3 world, float time, float distance, constant Motion &actors, half sky,
                          constant Environment &light, texture2d<float> roof) {
    if (distance >= 32.f) return 0.f;
    float2 slope = 0;
    for (uint index = 0; index < actors.count; ++index) {
        MovingObject body = actors.objects[index];
        if (body.position.w >= 0.f) continue;
        float3 offset = world - body.position.xyz;
        if (offset.y < -0.45f || offset.y > body.change.w + 0.35f || dot(offset.xz, offset.xz) > 25.f) continue;
        float speed = length(body.change.xz);
        float2 axis = body.change.xz / max(speed, 0.000001f);
        float along = dot(offset.xz, axis);
        float2 perpendicular = offset.xz - axis * along;
        float radial = length(offset.xz);
        float ring = (radial + body.position.w * 0.5f) * 12.f - time * 6.2f;
        float2 bow = offset.xz / max(0.01f, radial) * sin(ring) * exp(-1.34f * radial);
        float trail = length(perpendicular) - max(0.f, along) * 0.32f + body.position.w * 0.34f;
        float2 wake = perpendicular / max(0.02f, length(perpendicular)) * sin(trail * 11.f)
                    * exp(-4.f * abs(trail) - radial * 0.38f) * smoothstep(0.f, 0.7f, along);
        float intensity = (speed * 5.7f + abs(body.change.y) * 3.3f) * actors.inverseTicks;
        slope += (bow + wake) * (0.027f + 0.15f * saturate(intensity));
    }
    if (actors.weather.x > 0.f && distance < 16.f) {
        float rain = actors.weather.x * rainExposure(world, sky, light, roof);
        if (rain > 0.f) slope += rainSlopes(world.xz, time, rain) * (1.f - smoothstep(9.f, 16.f, distance));
    }
    return slope * (1.f - smoothstep(24.f, 32.f, distance));
}

inline float3 dispersedFocus(float2 bottom, float surfaceY, float depth, float time, float distance, half sky, float4 fringe,
                             constant Environment &light, texture2d<half> water,
                             constant Motion &actors, texture2d<float> roof, uint lane);

fragment Land opaque(Pixel input [[stage_in]], texture2d<half> atlas [[texture(0)]],
                      texture2d<half> lightmap [[texture(4)]],
                      texture3d<half, access::read> cells [[texture(12), function_constant(sampleCells)]],
                      texture2d<half> water [[texture(1), function_constant(refractive)]],
                      texture2d<float> roof [[texture(13), function_constant(sampleRoof)]],
                      texture2d<half> noise [[texture(15), function_constant(wetSurface)]],
                      texture3d<half> field [[texture(11), function_constant(blockLights)]],
                      constant View &view [[buffer(0)]], constant Environment &light [[buffer(5)]],
                      constant Motion &motion [[buffer(11), function_constant(wakeCaustics)]],
                      texture2d<half> normals [[texture(9), function_constant(useMaps)]],
                      texture2d<half> specular [[texture(10), function_constant(useMaps)]],
                      texture2d<half, access::read> blueNoise [[texture(17)]],
                      depth2d<float> shadows [[texture(3)]], uint lane [[thread_index_in_quadgroup]]) {
    float2 size = float2(atlas.get_width(), atlas.get_height());
    // How far one pixel reaches, in texels.
    float2 deltaX = dfdx(input.uv) * size, deltaY = dfdy(input.uv) * size;
    float2 squareX = deltaX * deltaX, squareY = deltaY * deltaY, square = max(squareX + squareY, 1.e-12f);
    float3 relative = input.world - view.eyeTime.xyz;
    float3 geometric = float3(input.normal), normal = geometric;
    float distance = length(relative);
    float2 sampleUV = input.uv;
    float3 across = 0.f, down = 0.f;
    if (useMaps) {
        across = dfdx(relative);
        down = dfdy(relative);
        if (!masked && distance < 20.f)
            sampleUV = parallaxUV(input.uv, input.uvBounds, deltaX / size, deltaY / size, across, down, relative, geometric,
                                  distance, normals, size, light.look.material.y);
    }
    float2 pixels = sampleUV * size;
    float2 boundary = round(pixels);
    float2 snapped = boundary + clamp((pixels - boundary) * rsqrt(square), -0.5f, 0.5f);
    float2 uvLo = unpack_unorm2x16_to_float(input.uvBounds.x) * (65535.f / 32768.f) * size;
    float2 uvHi = unpack_unorm2x16_to_float(input.uvBounds.y) * (65535.f / 32768.f) * size;
    if (all(uvHi - uvLo >= 1.f)) snapped = clamp(snapped, uvLo + 0.5f, uvHi - 0.5f);
    float detailLevel = 0.5f * log2(max(squareX.x + squareX.y, squareY.x + squareY.y));
    half4 surface = atlas.sample(surfaceSampler, snapped / size, level(detailLevel));
    if (masked && surface.a < 0.5h) discard_fragment();
    Finish finish = surfaceFinish(input.material);
    if (input.material == 16u) {
        // In the base atlas a single cutout contains both rail and ties.
        // Treat dark brown grains as wood. Authored maps below take priority.
        float wood = smoothstep(0.05f, 0.20f, float(surface.r - surface.b))
                   * (1.f - smoothstep(0.50f, 0.76f, float(surface.r)));
        finish.metal = 1.f - wood;
        finish.roughness = mix(finish.roughness, finishes[7].x, wood);
        finish.porosity = finishes[7].w * wood;
    }
    float microHeight = 0.5f;
    if (useMaps && distance < 56.f) {
        float presence = (1.f - smoothstep(32.f, 56.f, distance)) * (1.f - smoothstep(0.8f, 2.f, sqrt(max(square.x, square.y))));
        if (presence > 0.f) applyMaps(finish, normal, sampleUV, deltaX / size, deltaY / size, across, down, normals, specular,
                                     presence, light.look.material.y);
    } else if (relief && quad_any(distance < 30.f)) {
        microHeight = applyAutoSurface(finish, normal, pixels, uvLo, uvHi, size, input.along, input.down, atlas, surface.rgb,
                                       input.material, distance, sqrt(max(square.x, square.y)), light.look.material.y, lane);
    }
    if (useSurface) finish.roughness = clamp(finish.roughness * light.look.material.x, 0.06f, 1.f);
    // Shadows from the sun and moon only modulate the sky part of the lightmap.
    half3 pigment = surface.rgb * input.tint;
    half3 color = pigment * sampleLighting(lightmap, input.blocklight, input.skylight);
    color *= color;
    half3 block = 0.h;
    if (input.blocklight > 0.h) {
        half3 sky = pigment * sampleLighting(lightmap, 0.f, input.skylight);
        block = max(color - sky * sky, 0.h);
        color -= block;
    }
    if (useMaps || useSurface) {
        pigment *= half(sqrt(finish.occlusion));
        color *= half(finish.occlusion);
        block *= half(finish.occlusion);
    }
    half daylight = half(light.sunlight.w);
    float moisture = 0.f, puddle = 0.f;
    if (blockLights && (light.surface.y & Feature::wetGround) && (light.surface.z & Field::water)
        && !masked && !light.settings.x && distance < 20.f && input.world.y < light.waterLevel + 0.25f
        && input.material != 5u && input.material != 12u) {
        moisture = bankMoisture(input.world, geometric, cells) * (1.f - smoothstep(14.f, 20.f, distance));
        moisture *= saturate(0.82f + (0.5f - microHeight) * 0.55f);
    }
    if (wetSurface && light.haze.w && !light.settings.x && light.weather.y > 0.f && distance < 50.f &&
        geometric.y > -0.1f && input.material != 5 && input.material != 12) {
        float3 point = input.world + float3(geometric.x, 0.f, geometric.z) * 0.02f;
        float wet = rainExposure(point, input.skylight, light, roof) * light.weather.y *
                    (1.f - smoothstep(34.f, 50.f, distance));
        if (geometric.y > 0.7f) {
            float basin = noise.sample(repeatLinear, input.world.xz * 0.024f, level(0)).r;
            float detail = noise.sample(repeatLinear, input.world.xz * 0.095f, level(0)).r;
            float macro = saturate((basin - 0.34f) * 2.6f);
            float micro = saturate((detail - 0.32f) * 2.2f);
            float crevice = (0.5f - microHeight) * 0.22f;
            float depth = macro * 0.62f + micro * 0.26f + crevice - finish.porosity * 0.36f;
            puddle = smoothstep(0.55f, 0.72f, depth + wet * 0.30f) * wet;
        } else {
            // Vertical faces catch wind-driven rain but cannot hold a pool.
            float windward = saturate(dot(geometric.xz, float2(-0.97f, -0.24f)));
            float2 streak = input.world.xz * 0.08f + input.world.y * 0.008f;
            float runoff = noise.sample(repeatLinear, streak, level(0)).r;
            wet *= (0.14f + 0.54f * windward) * smoothstep(0.18f, 0.72f, runoff);
        }
        moisture = max(moisture, wet);
    }
    if (moisture > 0.f) {
        half damp = half(1.f - moisture * (0.19f + 0.36f * finish.porosity));
        color *= damp;
        block *= damp;
        finish.roughness = mix(finish.roughness, min(finish.roughness, 0.34f), moisture * 0.76f);
        finish.roughness = mix(finish.roughness, 0.067f, puddle);
        if (puddle > 0.05f && distance < 16.f && light.weather.x > 0.f) {
            float2 drops = rainSlopes(input.world.xz, view.eyeTime.w, light.weather.x * puddle);
            normal = normalize(normal + float3(drops.x, 0, drops.y));
        }
    }
    half3 ambient = color;
    half4 lamp = 0.h;
    if (input.material != 5 && input.blocklight > 0.h) {
        lamp = commonLamp(input.blocklight, light);
        if (blockLights && distance < Lamps::reach) {
            half4 known = blockLight(input.world, geometric, light, field);
            lamp = mix(lamp, known, saturate(known.w * 64.h) * half(lampRange(relative)));
        }
    }
    if (light.haze.w) {
        bool night = moonlit(light);
        half strength = input.skylight * daylight;
        float visibility = 1.f;
        if (quad_any(distance < light.settings.y)) {
            // No sun gets to where there is not even light from the sky. The lowest level is stored as 8 out of 248.
            float shadow = 1.f;
            if (!quad_any(input.skylight > 0.034h)) {
            } else if (softShadows) {
                float turn = float(blueNoise.read((uint2(input.clip.xy) >> 1u) & 127u).r) * 6.2831853f;
                shadow = 1.f - softSunlight(shadows, input.receiver, distance, light.look.lighting.z, float2(cos(turn), sin(turn)), lane);
            } else {
                shadow = 1.f - sunlight(shadows, input.receiver, distance, light.look.lighting.z);
            }
            shadow *= sunMapShare(input.receiver, distance, light);
            visibility -= shadow;
            if (night) color *= 1.h - shadowBaseDrop(light, true) * half(shadow) * input.skylight;
        }
        if (mountainShadows && strength > 0.h) visibility *= 1.f - float(input.mountain);
        half beam = half(visibility);
        if (projectClouds) beam *= input.transmission;
        half facing = faceLight ? input.facing : diffuseShare(half3(normal), half3(light.sun.xyz), input.material);
        bool shadedFace = input.material != 3u && !grass(input.material);
        color = expose(color, dayExposure(half(geometric.y), facing, input.skylight, beam, shadedFace, light));
        if (night && input.skylight > 0.h) {
            half3 moon = moonExposure(half3(normal), input.material, input.skylight, half(visibility), light);
            color *= moon / (1.h + color * max(moon - 1.h, 0.h));
        }
        if (lamp.w > 0.h && strength > 0.h)
            color = fillShadow(color, ambient, shadowFill(lamp, input.blocklight, 0.h, strength));
        if (blockLights && !plain && (light.surface.z & Field::glass) && visibility > 0.f && distance < 24.f && strength > 0.h && dot(normal, light.sun.xyz) > 0.f) {
            float3 tint = throughMedia(input.world + geometric * 0.01f, light.sun.xyz, 24.f, light, cells, false);
            float amount = (1.f - smoothstep(18.f, 24.f, distance)) * visibility * daylight * saturate(dot(normal, light.sun.xyz) * 2.f);
            color *= half3(mix(float3(1), tint * tint, 0.8f * amount));
        }
        half angle = half(dot(normal, light.sun.xyz));
        if (refractive && light.settings.x && visibility > 0.f && strength > 0.h && distance < 24.f && angle > 0.h) {
            float3 spot = input.world + geometric * 0.04f, grid = spot - light.fieldOrigin.xyz;
            if (insideField(grid, light.fieldOrigin) && cellType(cells.read(fieldPlace(int3(floor(spot))))) == 3u) {
                float top = roof.sample(texel, fract(spot.xz / float(fieldSize.x)), level(0)).r;
                float depth = top - input.world.y - 0.12f;
                if (depth > 0.05f && depth < 9.f) {
                    float3 focus = dispersedFocus(input.world.xz, top, depth, view.eyeTime.w, distance, input.skylight,
                                                  float4(9.f, 16.f, 0.52f, 0.015f), light, water, motion, roof, lane);
                    float fade = (1.f - smoothstep(16.f, 24.f, distance)) * (1.f - smoothstep(6.f, 9.f, depth));
                    color *= 1.h + half3(0.5f * visibility * focus * (fade * exp(-0.18f * depth))) * strength * angle;
                }
            }
        }
        if (leafy(input.material) && strength > 0.h && distance < 64.f) {
            half forward = saturate(half(dot(relative, light.sun.xyz) / max(distance, 0.001f)));
            half3 transmitted = leafLight(pigment, angle, forward, input.skylight, half(visibility));
            half gain = half(finish.scatter) * strength * half(1.f - smoothstep(40.f, 64.f, distance));
            if (projectClouds) gain *= input.transmission;
            color += transmitted * half3(light.sunlight.xyz) * gain;
            finish.scatter = 0.f;
        }
        bool shines = (useSurface || puddle > 0.f) && distance < 64.f
                   && (finish.scatter > 0.f || (visibility > 0.f && (night ? -angle : angle) > 0.h));
        if (shines && strength > 0.h) {
            half energy = strength * half(1.f - smoothstep(40.f, 64.f, distance));
            if (projectClouds) energy *= input.transmission;
            color += surfaceLight(surface.rgb * surface.rgb, normal, -relative / max(0.001f, distance),
                                  light.sun.xyz, half3(light.sunlight.xyz), finish, light, energy, half(visibility));
        } else if (shines && night && input.skylight > 0.h) {
            half energy = input.skylight * half(light.moonlight.w * 0.28f * (1.f - smoothstep(40.f, 64.f, distance)));
            color += surfaceLight(surface.rgb * surface.rgb, normal, -relative / max(0.001f, distance),
                                  -light.sun.xyz, half3(light.moonlight.rgb), finish, light, energy, half(visibility));
        }
    }
    if (lamp.w > 0.h) {
        color = illuminateSurface(color, ambient, lampContribution(block, pigment * pigment, lamp, 0.h, input.skylight * daylight));
    }
    bool emissive = input.material == 5 || (useMaps && finish.emission > 0.f);
    half alpha = 1.h;
    if ((dynamicLight && distance < light.localRange) || (multiBounce && distance < 24.f) || (blockShadowing && distance < Lamps::reach))
        alpha = emissive ? emissiveAlpha : input.blocklight * blockAlphaScale;
    if (useMaps && finish.emission > 0.f)
        color = max(color, surface.rgb * surface.rgb * half(finish.emission * light.look.material.w));
    if (input.material == 5) {
        color = max(color, surface.rgb * surface.rgb * half(light.look.material.w));
    }
    color = color * input.clear + input.haze;
    Land result = {};
    result.color = half4(sqrt(max(color, 0.h)), alpha);
    if (dynamicLight)
        result.receiver = half4(input.skylight, writeGuides ? half3(0.h) : pigment);
    if (writeGuides) {
        uint tag = uint(round(finish.roughness * 63.f)) | (finish.metal > 0.5f ? 64u : 0u)
                 | (input.material == 2 || input.material == 4 || input.material == 6 ? 128u : 0u);
        if (blockShadowing) {
            result.geometry = half4(octEncode(half3(normal)), packLightLevels(input.blocklight, input.skylight, emissive),
                                    half(puddle > 0.15f ? -distance : distance));
        } else {
            result.geometry = half4(half3(normal), half(puddle > 0.15f ? -distance : distance));
        }
        result.albedo = half4(pigment * pigment, half(tag) / 255.h);
    }
    return result;
}

struct FarPixel {
    FarCorner corner;
    FarFace face;
};

fragment half4 farLand(FarPixel input [[stage_in]], float3 weights [[barycentric_coord]], constant Environment &light [[buffer(5)]],
                       constant FaceLight &faces [[buffer(6)]],
                       texture2d<half> atlas [[texture(0)]], texture2d<half> lightmap [[texture(4)]]) {
    uint2 code = input.face.words;
    auto words = reinterpret_cast<device const uint *>(as_type<ulong>(uint2(code.x & ~15u, code.y & 65535u)));
    uint second = code.x & 1u;
    // The three corners of this triangle hold color, texture place and light.
    uint3 a = uint3(reinterpret_cast<device const packed_uint3 &>(words[2 + 10 * second]));
    uint3 b = uint3(reinterpret_cast<device const packed_uint3 &>(words[7 + 10 * second]));
    uint3 c = uint3(reinterpret_cast<device const packed_uint3 &>(words[12 - 10 * second]));
    half3 share = half3(weights);
    float3 across = float3(uint3(a.y, b.y, c.y) & 32767u), down = float3((uint3(a.y, b.y, c.y) >> 16) & 32767u);
    float2 size = float2(atlas.get_width(), atlas.get_height()), scale = size / 32768.f;
    float2 pixels = float2(dot(across, weights), dot(down, weights)) * scale;
    // The first and the last corner lie across from each other.
    float2 one = float2(across.x, down.x) * scale, other = float2(across.z, down.z) * scale;
    float2 deltaX = dfdx(pixels), deltaY = dfdy(pixels);
    float2 squareX = deltaX * deltaX, squareY = deltaY * deltaY;
    float2 boundary = round(pixels);
    float2 snapped = boundary + clamp((pixels - boundary) * rsqrt(max(squareX + squareY, 1.e-12f)), -0.5f, 0.5f);
    snapped = min(max(snapped, min(one, other) + 0.5f), max(one, other) - 0.5f);
    half4 surface = atlas.sample(surfaceSampler, snapped / size, level(0.5f * log2(max(squareX.x + squareX.y, squareY.x + squareY.y))));
    if (masked && surface.a < 0.5h) discard_fragment();
    uint3 levels = uint3(a.z, b.z, c.z);
    half skylight = dot(half3((levels >> 8) & 255u), share) / 248.h;
    half blocklight = saturate((dot(half3(levels & 255u), share) - 8.h) / 240.h);
    uint material = (a.z >> 19) & 31;
    half3 tint = unpack_unorm4x8_to_half(a.x).rgb * share.x + unpack_unorm4x8_to_half(b.x).rgb * share.y + unpack_unorm4x8_to_half(c.x).rgb * share.z;
    half3 pigment = surface.rgb * tint;
    half3 color = pigment * sampleLighting(lightmap, 0.f, skylight);
    color *= color;
    half3 ambient = color;
    half strength = skylight * half(light.sunlight.w);
    if (light.haze.w) {
        uint face = ((code.x >> 1) & 7u) | ((code.y >> 30) << 3) | (leafy(material) ? 32u : 0u);
        half beam = projectClouds ? 1.h - half((~code.y >> 24) & 63u) / 189.h : 1.h;
        if (mountainShadows && (code.y & 0xff0000u)) {
            half4 cover = half4((uint4(code.y) >> uint4(16, 18, 20, 22)) & 3u) / 3.h;
            beam *= 1.h - dot(second ? cover.zwx : cover.xyz, share);
        }
        half2 diffuse = faces.day[face];
        bool shadedFace = material != 3u && !grass(material);
        color = expose(color, dayExposure(diffuse.x, diffuse.y, skylight, beam, shadedFace, light));
        if (moonlit(light)) {
            half3 moon = mix(half3(1.h), faces.moon[face].rgb, skylight * half(light.moonlight.w));
            color *= moon / (1.h + color * max(moon - 1.h, 0.h));
        }
    }
    if (blocklight > 0.h && material != 5) {
        half3 full = pigment * sampleLighting(lightmap, blocklight, skylight), block = max(full * full - ambient, 0.h);
        half4 lamp = commonLamp(blocklight, light);
        if (light.haze.w) color = fillShadow(color, ambient, shadowFill(lamp, blocklight, 0.h, strength));
        color = illuminateSurface(color, ambient, lampContribution(block, pigment * pigment, lamp, 0.h, strength));
    }
    if (material == 5) color = max(color, surface.rgb * surface.rgb * half(light.look.material.w));
    if (tintedAir) {
        half4 air = unpack_unorm4x8_to_half(input.face.air);
        color = color * airTint(air.a, light) + air.rgb * air.rgb;
    } else {
        color = mix(color, half3(light.haze.rgb * light.haze.rgb), half((code.y >> 16) & 255u) / 255.h);
    }
    return half4(sqrt(max(color, 0.h)), 1.h);
}

inline Surface interpolate(device const Vertex *vertices, uint primitive, float2 barycentric) {
    uint start = 4 * (primitive / 2);
    uint offset = 3 * (primitive & 1);
    float3 weights = float3(1.f - barycentric.x - barycentric.y, barycentric);
    Surface result = {};
    for (uint index = 0; index < 3; ++index) {
        Surface surface = unpack(vertices[start + corners[offset + index]]);
        result.uv += surface.uv * weights[index];
        result.tint += surface.tint * half(weights[index]);
        result.lightUV += surface.lightUV * half(weights[index]);
    }
    return result;
}

// Footprint in blocks per pixel. At grazing angles the short waves become
// unresolved long before the swell; keep the cross-chop on a visible river.
inline float2 slope(float2 coords, float footprint, float time, float2 waves, texture2d<half> water) {
    float2 second = (coords * 1.65f + time * float2(-0.65f, 0.95f)) / 64.f;
    float2 value = waves * nearSwell;
    value += (float2(water.sample(repeatLinear, second, level(0)).yz) * 2.f - 1.f) * 0.052f;
    float fine = 1.f - smoothstep(0.055f, 0.24f, footprint);
    if (fine > 0.01f) {
        float2 rot = float2(coords.x * 0.8f - coords.y * 0.6f, coords.x * 0.6f + coords.y * 0.8f);
        float2 ripple = (rot + time * float2(0.55f, -0.92f)) / 16.f;
        float2 s = float2(water.sample(repeatLinear, ripple, level(0)).yz) * 2.f - 1.f;
        float2 rSlope = float2(s.x * 0.8f + s.y * 0.6f, -s.x * 0.6f + s.y * 0.8f);
        value += rSlope * (0.126f * fine);
    }
    return mix(value, waves * farSwell, smoothstep(0.18f, 0.94f, footprint));
}

inline bool covered(device const Vertex *vertices, uint primitive, float2 barycentric, device const uint *mask) {
    Surface surface = interpolate(vertices, primitive, barycentric);
    uint2 size = uint2(mask[0], mask[1]);
    uint2 pixel = min(uint2(saturate(surface.uv) * float2(size)), size - 1);
    uint address = pixel.y * size.x + pixel.x;
    return (mask[2 + (address >> 5)] & (1u << (address & 31))) != 0;
}

[[intersection(triangle, triangle_data, instancing)]]
bool foliage(uint instance [[instance_id]], uint geometry [[geometry_id]], uint primitive [[primitive_id]],
             float2 barycentric [[barycentric_coord]], device const Geometry *bases [[buffer(0)]],
             device const uint *mask [[buffer(1)]]) {
    auto vertices = bases[instance].layer[geometry];
    return (vertices[4 * (primitive / 2)].light & translucentRay) || covered(vertices, primitive, barycentric, mask);
}

[[intersection(triangle, triangle_data, instancing)]]
bool lightFoliage(uint instance [[instance_id]], uint geometry [[geometry_id]], uint primitive [[primitive_id]],
                  float2 barycentric [[barycentric_coord]], device const Geometry *bases [[buffer(0)]],
                  device const uint *mask [[buffer(1)]]) {
    auto vertices = bases[instance].layer[geometry];
    uint lightBits = vertices[4 * (primitive / 2)].light;
    uint material = (lightBits >> 19) & 31;
    return !(lightBits & translucentRay) && !grass(material) && covered(vertices, primitive, barycentric, mask);
}

inline Hit hardwareTrace(ray path, instance_acceleration_structure scene,
                         device const Geometry *bases, texture2d<half> atlas, Table table) {
    intersector<triangle_data, instancing> tracer;
    tracer.assume_geometry_type(geometry_type::triangle);
    tracer.set_triangle_cull_mode(triangle_cull_mode::back);
    auto result = tracer.intersect(path, scene, 255, table);
    if (result.type == intersection_type::none) return {};
    auto vertices = bases[result.instance_id].layer[result.geometry_id];
    Surface surface = interpolate(vertices, result.primitive_id, result.triangle_barycentric_coord);
    half4 pixel = atlas.sample(texel, surface.uv, level(0));
    bool translucent = (vertices[4 * (result.primitive_id / 2)].light & translucentRay) != 0;
    return {result.distance, pixel.rgb * surface.tint, translucent ? pixel.a : 1.h, surface.lightUV};
}

struct ModelVertex {
    packed_float3 position;
    uint color;
    packed_float2 uv;
    uint overlay;
    short2 light;
    uint normal;
};

struct ModelMaterial {
    device const ModelVertex *vertices;
    device const ushort *indices;
    texture2d<half> image;
    ushort indexBytes, channels;
    uint count;
};

constant uint reflectedModel = 1u;
constant uint shadowModel = 2u;
struct ModelBox { float3 low, high; };
// What entities may cast a shadow on, as seen from the sun: a bit for every half block of the sun map.
constant uint shadowCells = 256;
struct ModelBounds { ModelBox reflection; uint shadows[shadowCells * shadowCells / 32]; };

inline uint2 shadowCell(float2 position) {
    return uint2(clamp((position * 0.5f + 0.5f) * float(shadowCells), 0.f, float(shadowCells - 1)));
}

inline bool shadowed(float2 position, constant ModelBounds &bounds) {
    uint2 cell = shadowCell(position);
    return bounds.shadows[cell.y * (shadowCells / 32) + cell.x / 32] & (1u << (cell.x % 32));
}

struct ModelMarks { ModelBox reflection; atomic_uint shadows[shadowCells * shadowCells / 32]; };

kernel void modelBounds(device const ModelMaterial *materials [[buffer(0)]],
                        device ModelMarks &bounds [[buffer(1)]], constant uint &count [[buffer(2)]],
                        constant float4x4 &sunView [[buffer(3)]],
                        uint lane [[thread_index_in_simdgroup]]) {
    for (uint index = lane; index < shadowCells * shadowCells / 32; index += 32)
        atomic_store_explicit(&bounds.shadows[index], 0u, memory_order_relaxed);
    threadgroup_barrier(mem_flags::mem_device);
    float3 mirrorLow = INFINITY, mirrorHigh = -INFINITY;
    for (uint index = 0; index < count; ++index) {
        device const ModelMaterial &material = materials[index];
        for (uint face = lane; face < material.count / 4; face += 32) {
            float2 low = INFINITY, high = -INFINITY;
            for (uint corner = 0; corner < 4; ++corner) {
                float3 point = material.vertices[4 * face + corner].position;
                if (material.channels & reflectedModel) {
                    mirrorLow = min(mirrorLow, point);
                    mirrorHigh = max(mirrorHigh, point);
                }
                float2 projected = (sunView * float4(point, 1.f)).xy;
                low = min(low, projected);
                high = max(high, projected);
            }
            if (!(material.channels & shadowModel)) continue;
            constexpr float guard = 0.15f / 64.f;
            uint2 first = shadowCell(low - guard), last = shadowCell(high + guard);
            for (uint row = first.y; row <= last.y; ++row) {
                for (uint word = first.x / 32; word <= last.x / 32; ++word) {
                    uint bits = (word == first.x / 32 ? ~0u << (first.x % 32) : ~0u) & (word == last.x / 32 ? ~0u >> (31u - last.x % 32) : ~0u);
                    atomic_fetch_or_explicit(&bounds.shadows[row * (shadowCells / 32) + word], bits, memory_order_relaxed);
                }
            }
        }
    }
    mirrorLow = simd_min(mirrorLow);
    mirrorHigh = simd_max(mirrorHigh);
    if (!lane) bounds.reflection = {mirrorLow - 0.001f, mirrorHigh + 0.001f};
}

// The entities around the eye as the sun sees them.
constant float outlineZoom = 8.f;
struct CasterPoint {
    float4 position [[position]];
    float2 uv;
    half alpha;
    uint index [[flat]];
};

vertex CasterPoint castModel(uint corner [[vertex_id]], uint index [[instance_id]], device const ModelMaterial *materials [[buffer(0)]],
                             constant float4x4 &sunView [[buffer(1)]]) {
    ModelVertex point = materials[index].vertices[corner];
    float3 place = (sunView * float4(point.position, 1.f)).xyz;
    return {float4((place.xy - sunView[3].xy) * outlineZoom, place.z, 1.f), float2(point.uv), as_type<uchar4>(point.color).a / 255.h, index};
}

fragment void cutModel(CasterPoint input [[stage_in]], device const ModelMaterial *materials [[buffer(0)]]) {
    if (materials[input.index].image.sample(texel, input.uv, level(0)).a * input.alpha < 0.5h) discard_fragment();
}

// Whether entities keep the sun from a place on its map: 0 if they do not, 1 if they do, and -1 where only a ray can tell, next
// to their outline and far from the eye.
inline int modelCover(float3 place, constant ModelBounds &bounds, depth2d<float> outline, constant Environment &light) {
    if (!shadowed(place.xy, bounds)) return 0;
    float2 around = (place.xy - light.light[3].xy) * outlineZoom;
    if (any(abs(around) > 0.99f)) return -1;
    float4 gap = 320.f * (outline.gather(lightSampler, around * float2(0.5f, -0.5f) + 0.5f) - place.z); // in blocks
    return all(gap < -0.04f) ? 0 : all(gap > 0.04f && gap < 40.f) ? 1 : -1;
}

inline bool crosses(ray path, constant ModelBox &bounds) {
    if (bounds.low.x > bounds.high.x) return false;
    float3 inverse = 1.f / copysign(max(abs(path.direction), 1.e-8f), path.direction);
    float3 first = (bounds.low.xyz - path.origin) * inverse;
    float3 last = (bounds.high.xyz - path.origin) * inverse;
    float3 entry = min(first, last), exit = max(first, last);
    return max(max(entry.x, entry.y), max(entry.z, path.min_distance))
        <= min(min(exit.x, exit.y), min(exit.z, path.max_distance));
}

inline Hit modelSample(device const ModelMaterial &material, uint primitive, float2 barycentric) {
    float3 weights = float3(1.f - barycentric.x - barycentric.y, barycentric);
    float2 uv = 0, illumination = 0;
    half4 color = 0;
    for (uint corner = 0; corner < 3; ++corner) {
        uint element = primitive * 3 + corner;
        uint vertexIndex = material.indexBytes == 2 ? uint(material.indices[element])
                : reinterpret_cast<device const uint *>(material.indices)[element];
        ModelVertex entry = material.vertices[vertexIndex];
        uv += float2(entry.uv) * weights[corner];
        illumination += float2(entry.light) * weights[corner];
        color += half4(as_type<uchar4>(entry.color)) * (half(weights[corner]) / 255.h);
    }
    color *= material.image.sample(texel, uv, level(0));
    return {0, color.rgb, color.a, half2(illumination / 255.f + 0.03125f)};
}

[[intersection(triangle, triangle_data)]]
bool modelCutout(uint geometry [[geometry_id]], uint primitive [[primitive_id]], float2 barycentric [[barycentric_coord]],
                 ray_data uint &channel [[payload]], device const ModelMaterial *materials [[buffer(0)]]) {
    return (materials[geometry].channels & channel) && modelSample(materials[geometry], primitive, barycentric).opacity >= 0.5h;
}

inline float modelShadow(float3 origin, float3 sun, float distance, constant Environment &light, depth2d<float> outline,
                         primitive_acceleration_structure models, ModelTable functions, constant ModelBounds &bounds) {
    int cover = distance < 48.f ? modelCover((light.light * float4(origin, 1.f)).xyz, bounds, outline, light) : 0;
    if (cover < 0) {
        ray path(origin, sun, 0.012f, 40.f);
        intersector<triangle_data> tracer;
        tracer.assume_geometry_type(geometry_type::triangle);
        tracer.accept_any_intersection(true);
        uint channel = shadowModel;
        cover = tracer.intersect(path, models, functions, channel).type != intersection_type::none;
    }
    return cover ? 1.f - smoothstep(36.f, 48.f, distance) : 0.f;
}

// How much light entities keep from a point on the water that they cover.
inline half modelShade(float cast, float3 origin, float distance, half skylight, float2 pixel, constant Environment &light,
                       depth2d<float> shadows, texture2d<half, access::read> blueNoise) {
    float turn = float(blueNoise.read(uint2(pixel) & 127u).r) * 6.2831853f;
    float visible = sunlight(shadows, (light.light * float4(origin, 1.f)).xyz, distance, light.look.lighting.z, turn);
    return half(cast * visible * (light.sun.y < 0.f ? light.moonlight.w * 0.72f : light.sunlight.w)) * skylight;
}

inline bool castsLight(constant Environment &light) {
    return light.sun.y > 0.015f ? light.sunlight.w > 0.01f : light.sun.y < -0.015f && light.moonlight.w > 0.01f;
}

// What that leaves of the light from below.
inline half3 shadeWater(half shade, half blocklight, constant Environment &light) {
    bool moon = light.sun.y < 0.f;
    half3 shadow = shade * (moon ? half3(0.56h, 0.50h, 0.40h) : half3(0.66h, 0.58h, 0.45h));
    if (blocklight > 0.01h) {
        half4 lamp = half4(half3(1.h, 0.70h, 0.36h) * blocklight, blocklight);
        shadow /= 1.h + blockShadowWash(lamp, moon, half(light.sunlight.w), half(light.moonlight.w));
    }
    return 1.h - shadow;
}

// What a ray sees through glass and the like, and how far away the layer is that makes up most of it.
struct Seen { half4 layers; float distance; };

// Front-to-back, premultiplied like the raster glass pass. Only a translucent hit
// continues the ray. Keep the same origin so the model and terrain distances agree.
inline Seen traceOptics(ray path, float3 eye, instance_acceleration_structure scene,
                        device const Geometry *bases, texture2d<half> atlas, texture2d<half> lightmap,
                        Table table, primitive_acceleration_structure models,
                        device const ModelMaterial *materials, ModelTable functions, constant ModelBounds &bounds,
                        bool modelOnly) {
    Hit model = {};
    if (useModels) {
        ray relative = path;
        relative.origin -= eye;
        if (crosses(relative, bounds.reflection)) {
            intersector<triangle_data> tracer;
            tracer.assume_geometry_type(geometry_type::triangle);
            uint channel = reflectedModel;
            auto result = tracer.intersect(relative, models, functions, channel);
            if (result.type != intersection_type::none) {
                model = modelSample(materials[result.geometry_id], result.primitive_id, result.triangle_barycentric_coord);
                model.distance = result.distance;
                model.opacity = 1.h;
                path.max_distance = model.distance;
            }
        }
        if (modelOnly && model.distance == 0.f) return {};
    }
    half4 layers = 0;
    half most = 0.h;
    float distance = 0.f;
    for (uint i = 0; i < 5; ++i) {
        Hit hit = hardwareTrace(path, scene, bases, atlas, table);
        if (hit.distance == 0.f) {
            if (model.distance == 0.f) break;
            hit = model;
        } else if (modelOnly && hit.opacity == 1.h) {
            return {};
        }
        if (hit.opacity > 0.h) {
            half3 lit = hit.color * lightmap.sample(lightSampler, float2(hit.lightUV), level(0)).rgb;
            half share = hit.opacity * (1.h - layers.a);
            layers += half4(lit, 1.h) * share;
            if (share > most) {
                most = share;
                distance = hit.distance;
            }
        }
        if (layers.a >= 0.999h) break;
        path.min_distance = hit.distance + 0.0005f;
        if (path.min_distance >= path.max_distance) break;
    }
    return {layers, distance};
}

constant bool useRays [[function_constant(0)]];
constant bool submergedView = (effects & Feature::submergedView) != 0;
constant bool tintedOptics = refractive && compositeGuides;
constant bool noted = !submergedView;
constant bool needsUnlit = refractive || noted;
constant uint rate [[function_constant(2)]];
constant bool waterOnly [[function_constant(10)]];

// Alpha at or below veil marks a composited layer. The resolve can distinguish
// water with moving reflections from glass without another attachment.
constant half veil = 254.h / 255.h;
constant half rippledWater = 253.h / 255.h;

// Where a bent ray ends up in the opaque image. Nothing is known outside the screen, in front of the surface or far behind the
// end of the ray, and less and less toward the border of the screen.
struct Behind { half3 color, tint; half share; };

inline Behind sceneBehind(float3 point, float3 direction, float range, float surfaceDepth, constant View &view, texture2d<half> scene,
                          texture2d<half> albedo, depth2d<float, access::read> depth, bool checkDepth) {
    Behind result = {0.h, 1.h, 0.h};
    float4 clip = view.clip * float4(point + direction * range, 1);
    float2 projected = clip.xy / clip.w;
    float edge = max(abs(projected.x), abs(projected.y));
    if (clip.w < 0.01f || edge >= 1.f) return result;
    float2 uv = projected * float2(0.5f, -0.5f) + 0.5f;
    if (checkDepth) {
        uint2 pixel = min(uint2(uv * float2(depth.get_width(), depth.get_height())),
                          uint2(depth.get_width(), depth.get_height()) - 1);
        float behind = depth.read(pixel);
        if (behind >= surfaceDepth || behind > clip.z / clip.w * 1.45f) return result;
    }
    result.color = scene.sample(texel, uv, level(0)).rgb;
    if (compositeGuides) result.tint = albedo.sample(texel, uv, level(0)).rgb + 0.01h;
    result.share = half(1.f - smoothstep(0.84f, 1.f, edge));
    return result;
}

// The scene comes from before the local lighting. What that light changes at this pixel stands in for what it
// changes at the place seen through the surface, weighed by how much the two of them reflect.
inline half3 transmittedScene(Behind behind, half4 covered, half3 plain, half3 tint) {
    half3 initial = covered.rgb, sample = behind.color;
    if (behind.share == 0.h || covered.a <= veil) return initial;
    if (any(initial != plain))
        sample = sqrt(max(sample * sample + (initial * initial - plain * plain) * behind.tint / tint, 0.h));
    return mix(initial, sample, behind.share);
}

constant float4 waveX = float4(4.2f, 1.3f, -5.1f, 8.1f);
constant float4 waveZ = float4(1.6f, -5.7f, 6.8f, 3.2f);
constant float4 slopeX = float4(0.039f, 0.009f, -0.014f, 0.016f);
constant float4 slopeZ = float4(0.015f, -0.040f, 0.019f, 0.006f);

inline float4 ripplePhase(float2 point, float time) {
    return point.x * waveX + point.y * waveZ + time * float4(2.1f, 2.45f, -2.96f, 3.18f);
}

// Four waves, each with a harmonic of twice its frequency.
inline float2 capillarySlope(float2 point, float time) {
    float4 phase = ripplePhase(point, time), wave = sin(phase);
    wave += 0.44f * wave * cos(phase);
    return float2(dot(wave, slopeX), dot(wave, slopeZ));
}

// How far refracted sunlight moves sideways on its way down, per unit of depth. It is nearly linear in the slope of
// the surface. All of this only depends on the sun, so it is worked out once for a draw.
struct SunShift { float2 flat, byX, byZ; };

inline float2 sunShift(float2 slope, constant Environment &light) {
    float3 direction = refract(-light.sun.xyz, normalize(float3(slope.x, 1, slope.y)), 0.75f);
    return direction.xz / max(0.1f, -direction.y);
}

inline SunShift sunShift(constant Environment &light) {
    constexpr float step = 0.08f;
    float scale = light.look.water.z / (2.f * step);
    return {sunShift(0.f, light), (sunShift(float2(step, 0), light) - sunShift(float2(-step, 0), light)) * scale,
            (sunShift(float2(0, step), light) - sunShift(float2(0, -step), light)) * scale};
}

// Sunlight on the bottom, less its mean: the inverse of how much a patch of the surface grows on its way down.
inline float sunFocus(float2 bottom, float depth, float time, float2 wake, float2 wakeX, float2 wakeZ,
                      constant Environment &light, texture2d<half> water) {
    SunShift shift = sunShift(light);
    float2 slope = swell(bottom, time, water) * nearSwell + capillarySlope(bottom, time) + wake;
    float2 surface = bottom - depth * (shift.flat + slope.x * shift.byX + slope.y * shift.byZ);
    float4 wave = cos(ripplePhase(surface, time));
    wave += (0.88f * wave) * wave - 0.44f;
    float2 alongX = float2(dot(wave, slopeX * waveX), dot(wave, slopeZ * waveX)) + wakeX;
    float2 alongZ = float2(dot(wave, slopeX * waveZ), dot(wave, slopeZ * waveZ)) + wakeZ;
    float2 across = depth * (alongX.x * shift.byX + alongX.y * shift.byZ), down = depth * (alongZ.x * shift.byX + alongZ.y * shift.byZ);
    float area = abs((1.f + across.x) * (1.f + down.y) - across.y * down.x);
    return max(0.25f, 1.f / max(area, 1.f / 3.f)) - 1.f;
}

// The fringe holds the fade start, fade end, strength and spread of the color split. The pixels of a whole quad
// look at the same point, and each works out another color of it and another place on the wakes.
inline float3 dispersedFocus(float2 bottom, float surfaceY, float depth, float time, float distance, half sky, float4 fringe,
                             constant Environment &light, texture2d<half> water,
                             constant Motion &actors, texture2d<float> roof, uint lane) {
    float farthest = quad_max(distance);
    bool whole = quad_sum(1u) == 4u && farthest - quad_min(distance) < 0.25f && farthest < fringe.y;
    if (whole) {
        bottom = 0.25f * quad_sum(bottom);
        depth = 0.25f * quad_sum(depth);
    }
    float2 wake = 0.f, wakeX = 0.f, wakeZ = 0.f;
    if (wakeCaustics && distance < 32.f && (actors.count > 0u || actors.weather.x > 0.f)) {
        constexpr float spacing = 0.052f;
        float2 surface = bottom - depth * sunShift(0.f, light);
        auto slope = [&](float x, float z) {
            return surfaceWake(float3(surface.x + x, surfaceY, surface.y + z), time, distance, actors, sky, light, roof) * 2.2f;
        };
        if (whole) {
            float2 part = slope(lane == 1u ? spacing : 0.f, lane == 2u ? spacing : 0.f);
            wake = quad_broadcast(part, 0);
            wakeX = quad_broadcast(part, 1);
            wakeZ = quad_broadcast(part, 2);
        } else {
            wake = slope(0.f, 0.f);
            wakeX = slope(spacing, 0.f);
            wakeZ = slope(0.f, spacing);
        }
        wakeX = (wakeX - wake) / spacing;
        wakeZ = (wakeZ - wake) / spacing;
    }
    float side = !whole ? 0.f : lane == 0u ? 1.f : lane == 2u ? -1.f : 0.f;
    float focus = sunFocus(bottom + light.sun.xz * (side * fringe.w * min(depth, 3.5f)), depth, time, wake, wakeX, wakeZ, light, water);
    if (!whole) return focus;
    float3 split = float3(quad_broadcast(focus, 0), quad_broadcast(focus, 1), quad_broadcast(focus, 2));
    return split.y <= 0.1f ? split.y : mix(float3(split.y), split, fringe.z * (1.f - smoothstep(fringe.x, fringe.y, distance)));
}

// Where the rays of all pixels meet, relative to the eye. Walking sways the view by up to a tenth of a block. Close to water
// that is more than a texel of the bottom.
inline float3 viewCenter(constant View &view) {
    return view.inverse[2].xyz / view.inverse[2].w;
}

// The eye of each view is its center here.
struct WaterTurns {
    // From this screen to that of the last frame, the one before it, and so on.
    float4x4 origins[8];
    // To the last one for whatever lies far behind the surface.
    float4x4 remote;
    // From a pixel to its direction in the world, now and in the last frame.
    float3x3 directions, before;
    float3 shift;
    float scale;
    uint count, first, row;
    // Whether the images that are being drawn leave out the bottom, which moves against the surface as the eye does.
    uint parted;
};

constant half3 brightness = half3(0.2126h, 0.7152h, 0.0722h);

struct WaterColor {
    half4 color [[color(0)]];
    // The water alone, before anything is drawn in front of it, with its depth on a logarithmic scale.
    half4 record [[color(1)]];
    // How the bottom gets back into it: twice the slope of the wave, or -1 if it is in there, then the light from rays on the
    // bottom behind the pixel, see recordRays, and half the share of the bottom that the surface shows.
    half4 note [[color(2), function_constant(noted)]];
};

inline float depthCode(float depth) {
    return log2(1.f + 8191.f * depth) / 13.f;
}

inline WaterColor waterColor(half3 color, float depth, constant Environment &light, half4 note = -1.h) {
    WaterColor result;
    bool mirror = !submergedView && light.look.water.z > 0.f && light.look.water.w > 0.f;
    result.color = half4(color, mirror ? rippledWater : veil);
    result.record = half4(color, half(depthCode(depth)));
    if (noted) result.note = note;
    return result;
}

// Leaves the record as it is.
inline WaterColor besideWater(half4 color, half4 record, half4 note) {
    WaterColor result;
    result.color = color;
    result.record = record;
    if (noted) result.note = note;
    return result;
}

inline uint turnOf(float2 place, constant WaterTurns &turns) {
    uint2 cell = uint2(int2(floor(place)) + (24 << 20));
    return cell.x + cell.y * turns.row + turns.first;
}

// Which turn a quad of pixels has. The surface is divided by direction, so its cells stay in place as the view turns. Fixed
// to the screen, a cell would pass its turn on to places that just had one and leave out others.
inline uint waterCell(float3 toward, constant WaterTurns &turns) {
    float3 size = abs(toward);
    float most = max(size.x, max(size.y, size.z));
    float2 side = size.x == most ? toward.yz : size.y == most ? toward.xz : toward.xy;
    return turnOf(side / most * turns.scale, turns);
}

// Near water passes from one direction to the next as the eye moves, and would leave out its turn in the same way. If it is
// level, its cells are squares on the surface instead, which all cover about the same number of pixels. Their sides are powers
// of two, so that they stay in place when the field of view changes.
inline uint levelCell(float3 toward, float3 face, float height, float2 center, constant WaterTurns &turns) {
    float3 spot = toward * (height / dot(face, toward));
    float square = dot(spot, spot), area = square * sqrt(square) / (abs(height) * turns.scale * turns.scale);
    return turnOf((spot.xz + center) * exp2(-round(0.5f * log2(area))), turns);
}

// How much further away than the surface at a pixel that is which lies behind it, as a share of the distance.
inline float farBehind(float4 clip, float behind, constant View &view) {
    return max(0.f, clip.w / max(clip.w + view.inverse[2].w * (behind - clip.z), 1.e-6f) - 1.f);
}

// How far light travels under water to reach the surface.
inline float waterPath(float4 clip, float distance, float behind, constant View &view) {
    return distance * farBehind(clip, behind, view);
}

// What the water leaves of that light, and what it adds.
inline half3 throughWater(half3 below, half3 pigment, half path, constant Environment &light) {
    // Clarity changes optical thickness, not the bottom position or the shoreline.
    half3 extinction = 0.072h + half3(float3(0.266f, 0.084f, 0.049f) * mix(float3(1.f), 1.f / biomeWaterRatio(light.waterTint), 0.55f));
    half optical = path * half(max(0.15f, 2.f - light.look.water.x)) * smoothstep(0.h, softWater ? 0.52h : 0.35h, path);
    half3 passing = exp(-optical * extinction);
    return mix(pigment * 0.52h, below, passing);
}

// The slope of a wave as the image of the water records it, and what that makes of its normal.
inline half2 recordSlope(float3 normal) {
    return half2(clamp(normal.xz / max(normal.y, 0.1f) * 2.f, -0.98f, 0.98f));
}

inline float3 recordedNormal(half2 slope) {
    return normalize(float3(float(slope.x) * 0.5f, 1.f, float(slope.y) * 0.5f));
}

// Where a ray that enters the water ends up, relative to the point where it does.
inline float3 bentReach(float3 incident, float3 normal, float path) {
    float3 refracted = refract(incident, normal, 0.75f);
    float depth = min(8.f, path * max(0.f, -incident.y));
    return refracted * min(3.5f, depth / max(0.2f, -refracted.y));
}

// How much of the light from below comes from there. Far away and at the shore it comes straight from behind the surface.
inline float bentShare(float distance, float3 incident, float path) {
    float shore = !softWater ? 1.f : smoothstep(0.f, 0.36f, path) * smoothstep(0.f, 0.14f, path * max(0.25f, -incident.y));
    return (1.f - smoothstep(28.f, 48.f, distance)) * smoothstep(0.055f, 0.3f, -incident.y) * shore;
}

// The light from rays is not in the opaque image. A single number holds what it adds to a white surface or takes away from it.
inline half recordRays(half3 lit, half3 plain, half3 tint) {
    return clamp(0.5h * dot((lit * lit - plain * plain) / tint, brightness), -1.h, 1.h);
}

// What the surface shows of the bottom. The full shader is more exact. It takes this away from its result, so that repeatLake
// can put it back in from another place.
inline half3 seenBelow(half3 plain, half3 tint, Behind bent, half share, half rays, half3 pigment, half path, constant Environment &light) {
    half3 below = max(plain * plain + 2.h * rays * tint, 0.h);
    if (refractive) below = mix(below, max(bent.color * bent.color + 2.h * rays * bent.tint, 0.h), bent.share * share);
    return throughWater(below, pigment, path, light);
}

// Cells take turns to be shaded. The others repeat the last image of the same place on the surface. Filtering would blur the
// fine reflections of foliage. The full shader is slow even where it returns at once, so this comes first in a pipeline of
// its own and the depth test keeps the rest away from these pixels. For the same reason it must not read the color
// attachment.
//
// As the eye moves, reflections and the bottom shift against the surface. Then the records of level water leave out the bottom,
// and every frame adds its own. The reflections may lag, because no cell waits for much longer than Cadence::period. All other
// water shares less often, so that it lags by no more than about 2.5 pixels.
constant bool parted [[function_constant(14)]];
constant bool addBottom = is_function_constant_defined(parted) && parted && !submergedView;
constant bool tintedBottom = addBottom && tintedOptics;
constant bool amongEntities = addBottom && useModels;

fragment WaterColor repeatLake(Pixel input [[stage_in]], constant WaterTurns &turns [[buffer(2)]],
                               constant View &view [[buffer(0), function_constant(addBottom)]],
                               constant Environment &light [[buffer(5)]],
                               constant ModelBounds &bounds [[buffer(10), function_constant(amongEntities)]],
                               texture2d<half, access::read> record [[texture(2)]],
                               depth2d<float, access::read> opaqueDepth [[texture(3), function_constant(addBottom)]],
                               texture2d<half> lightmap [[texture(4), function_constant(addBottom)]],
                               depth2d<float> shadows [[texture(5), function_constant(amongEntities)]],
                               texture2d<half, access::read> notes [[texture(9), function_constant(addBottom)]],
                               texture2d<half> albedo [[texture(10), function_constant(tintedBottom)]],
                               texture2d<half> unlit [[texture(14), function_constant(addBottom)]],
                               depth2d<float> outline [[texture(15), function_constant(amongEntities)]],
                               texture2d<half, access::read> blueNoise [[texture(17), function_constant(amongEntities)]]) {
    float2 size = float2(record.get_width(), record.get_height());
    auto onScreen = [&](float2 pixel, float depth) { return float4(pixel / size * float2(2.f, -2.f) + float2(-1.f, 1.f), depth, 1.f); };
    auto toPixel = [&](float4 clip) { return (clip.xy / clip.w * float2(0.5f, -0.5f) + 0.5f) * size; };
    float4 screen = onScreen(input.clip.xy, input.clip.z);
    float4 projected = turns.origins[0] * screen, remote = turns.remote * screen;
    float2 last = toPixel(projected);
    float code = depthCode(projected.z / projected.w);
    float lag = length(last - toPixel(remote));
    uint count = turns.count;
    bool level = addBottom && quad_any(float(count - 1u) * lag > 1.f);
    float3 face = 0.f, center = 0.f, point = 0.f;
    if (addBottom) {
        center = view.eyeTime.xyz + viewCenter(view);
        point = input.world - center;
    }
    if (level) {
        face = normalize(cross(dfdx(input.world), dfdy(input.world)));
        level = abs(face.y) > 0.9f;
    }
    auto cell = [&](float2 pixel, constant float3x3 &directions, float3 shift) {
        float3 toward = directions * float3(2.f * floor(0.5f * pixel) + 1.f, 1.f);
        return level ? levelCell(toward, face, dot(face, point + shift), center.xz - shift.xz, turns) : waterCell(toward, turns);
    };
    uint number = cell(input.clip.xy, turns.directions, 0.f);
    // On level water only the reflection lags. Close above it that shifts fast, further down it hardly shows.
    float limit = level ? 3.f / waterFresnel(abs(dot(face, point)) / length(point)) : 2.45f;
    while (count > 1u && float(count - 1u) * lag > limit) count = max(count >> 1u, min(count - 1u, 2u));
    uint age = number % count;
    // The nearest pixel of the frame that shaded this place, by way of all those in between. Rounding anew in each of them
    // would add up and fray the edges.
    float2 start = toPixel(turns.origins[max(age, 1u) - 1u] * screen);
    // Beyond the border of its cell, another one may have left something older. Then the closest pixel inside has to do.
    float2 place = last + (0.5f - fract(start));
    if (cell(place, turns.before, turns.shift) != number) {
        float2 low = 2.f * floor(0.5f * place) - 0.5f, high = low + 3.f;
        float2 beside[4] = {float2(high.x, place.y), float2(low.x, place.y), float2(place.x, high.y), float2(place.x, low.y)};
        for (uint index = 0; index < 4; ++index) {
            if (cell(beside[index], turns.before, turns.shift) != number) continue;
            place = beside[index];
            break;
        }
    }
    uint2 taken = uint2(clamp(place, 0.f, size - 1.f)), here = uint2(input.clip.xy);
    half4 kept = record.read(taken), note = addBottom ? notes.read(taken) : half4(-1.h);
    bool same = min(projected.w, remote.w) > 0.f && all(last > 0.f && last < size) && abs(float(kept.a) - code) <= 1.1f / 255.f + fwidth(code);
    bool apart = addBottom && note.x > -0.99h;
    float behind = addBottom ? opaqueDepth.read(here) : 0.f;
    // What is behind this pixel was behind another one in the last frame. The light on it comes from there.
    if (apart) {
        float2 beside = toPixel(turns.origins[0] * onScreen(input.clip.xy, behind));
        half4 other = all(beside > 0.f && beside < size) ? notes.read(uint2(beside)) : half4(-1.h);
        same = same && other.x > -0.99h && other.w > 0.h;
        note.z = other.z;
    }
    float3 spot = input.world - view.eyeTime.xyz;
    int cover = 0;
    if (amongEntities) {
        // The shadows of entities move, the player's together with the eye. A ray has to look for their outline on the surface. On the
        // bottom the light from rays holds them, which stays the same where nothing has changed since the last frame.
        float3 above = (light.light * float4(spot, 1.f)).xyz, moved = (light.light * float4(turns.shift, 0.f)).xyz;
        float3 below = (light.light * float4(spot + point * farBehind(input.clip, behind, view), 1.f)).xyz;
        cover = modelCover(above, bounds, outline, light);
        int now = modelCover(below, bounds, outline, light), before = modelCover(below + moved, bounds, outline, light);
        bool unknown = cover < 0 || now < 0 || now != before;
        if (!apart) unknown = shadowed(above.xy, bounds) || shadowed(above.xy + moved.xy * float(age), bounds);
        same = same && !quad_any(unknown);
    }
    if (!age || !same || !(input.material == 1 || (submergedView && input.material == 15))) discard_fragment();
    if (!apart) return waterColor(kept.rgb, input.clip.z, light, note);

    float distance = length(point), path = min(waterPath(input.clip, distance, behind, view), 256.f);
    float3 incident = point / distance;
    Behind bent = {0.h, 1.h, 0.h};
    if (refractive) bent = sceneBehind(spot, bentReach(incident, recordedNormal(note.xy), path), 1.f, input.clip.z,
                                       view, unlit, albedo, opaqueDepth, true);
    half3 lighting = sampleLighting(lightmap, input.blocklight, input.skylight);
    half3 pigment = half3(waterBase(input.tint * lighting, light) * float(brightest(lighting)));
    half3 bottom = seenBelow(unlit.read(here).rgb, tintedBottom ? albedo.read(here).rgb + 0.01h : 1.h, bent, half(bentShare(distance, incident, path)),
                             note.z, pigment * pigment, half(path), light);
    if (cover && castsLight(light)) {
        half shade = modelShade(1.f - smoothstep(36.f, 48.f, distance), spot, distance, input.skylight, input.clip.xy, light, shadows, blueNoise);
        bottom *= shadeWater(shade, input.blocklight, light);
    }
    WaterColor result = waterColor(sqrt(kept.rgb * kept.rgb + bottom * (2.h * note.w)), input.clip.z, light, note);
    if (turns.parted) result.record.rgb = kept.rgb;
    return result;
}

// The normal of the smoothed surface and that of the face, both toward the eye.
inline float3 waterNormal(Pixel input, float3 incident, thread float3 &face) {
    face = normalize(cross(dfdx(input.world), dfdy(input.world)));
    if (dot(incident, face) > 0.f) face = -face;
    if (softWater) {
        float3 smooth = float3(input.smoothNormal);
        float square = dot(smooth, smooth);
        if (square > 1.e-4f) {
            smooth *= rsqrt(square);
            return dot(incident, smooth) > 0.f ? -smooth : smooth;
        }
    }
    return face;
}

// Seen from below without refraction or wakes, the surface keeps its orientation through the waves and does no more
// than tint what lies behind it.
constant bool onlyTinted = submergedView && !refractive && !wakes;
inline WaterColor tintedWater(Pixel input, half3 previous, half3 lighting, constant Environment &light) {
    float3 base = waterBase(input.tint * lighting, light) * float(brightest(lighting));
    half3 through = mix(previous * previous, half3(base * base), softWater ? 0.14h : 0.18h);
    return waterColor(sqrt(max(through, 0.h)), input.clip.z, light);
}

// That costs less than repeating the last image, but only without the rest of the full shader.
fragment WaterColor tintedLake(Pixel input [[stage_in]], half4 previous [[color(0)]], texture2d<half> lightmap [[texture(4)]],
                               constant View &view [[buffer(0)]], constant Environment &light [[buffer(5)]]) {
    float3 face;
    if (!quad_all(waterNormal(input, input.world - view.eyeTime.xyz, face).y < -0.1f)) discard_fragment();
    return tintedWater(input, previous.rgb, sampleLighting(lightmap, input.blocklight, input.skylight), light);
}

fragment WaterColor lake(Pixel input [[stage_in]], half4 previous [[color(0)]], half4 kept [[color(1)]],
                    half4 keptNote [[color(2), function_constant(noted)]], constant WaterTurns &turns [[buffer(2)]],
                    texture2d<half> lightmap [[texture(4)]],
                    depth2d<float, access::read> opaqueDepth [[texture(3)]], constant Environment &light [[buffer(5)]],
                    depth2d<float> shadows [[texture(5)]],
                    texture2d<half> panorama [[texture(6), function_constant(customTexture)]],
                    texture2d<half> cloudLayers [[texture(7)]],
                    texture2d<half> cloudShade [[texture(8), function_constant(projectClouds)]],
                    texture2d<float> roof [[texture(13), function_constant(wakes)]],
                    texture3d<half, access::read> cells [[texture(12), function_constant(wakes)]],
                    texture2d<half> unlit [[texture(14), function_constant(needsUnlit)]],
                    texture2d<half> albedo [[texture(10), function_constant(tintedOptics)]],
                    texture2d<half, access::read> blueNoise [[texture(17)]],
                    constant Motion &motion [[buffer(11), function_constant(wakes)]],
                    uint lane [[thread_index_in_quadgroup]],
                    constant View &view [[buffer(0)]], instance_acceleration_structure scene [[buffer(1)]],
                    device const Geometry *bases [[buffer(3)]],
                    Table table [[buffer(4), function_constant(useRays)]],
                    primitive_acceleration_structure models [[buffer(7), function_constant(useModels)]],
                    device const ModelMaterial *materials [[buffer(8), function_constant(useModels)]],
                    ModelTable modelTable [[buffer(9), function_constant(useModels)]],
                    constant ModelBounds &bounds [[buffer(10), function_constant(useModels)]],
                    depth2d<float> outline [[texture(15), function_constant(useModels)]],
                    texture2d<half> atlas [[texture(0)]], texture2d<half> water [[texture(1)]]) {
    half3 lighting = sampleLighting(lightmap, input.blocklight, input.skylight);
    if (input.material == 15) {
        if (!submergedView) discard_fragment();
    } else if (!waterOnly && input.material != 1) {
        half4 layer = atlas.sample(texel, input.uv, level(0));
        if (layer.a == 0.h) discard_fragment();
        half3 background = previous.rgb;
        if (refractive && (input.material == 9 || input.material == 10)) {
            float3 point = input.world - view.eyeTime.xyz;
            float3 incident = normalize(point);
            float3 normal = normalize(cross(dfdx(point), dfdy(point)));
            if (dot(incident, normal) > 0.f) normal = -normal;
            float3 direction = refract(incident, normal, 0.667f);
            uint2 here = uint2(input.clip.xy);
            background = transmittedScene(sceneBehind(point, direction, 0.18f, input.clip.z, view, unlit, albedo, opaqueDepth, !submergedView),
                                          previous, unlit.read(here).rgb, tintedOptics ? albedo.read(here).rgb + 0.01h : 1.h);
            float fresnel = waterFresnel(dot(-incident, normal));
            half3 sky = half3(sqrt(reflectedSky(input.world, reflect(incident, normal), light, panorama, cloudLayers, true)));
            background = mix(background, sky * input.skylight, half(fresnel * 0.68f));
        }
        return besideWater(half4(mix(background, layer.rgb * input.tint * lighting, layer.a), veil), kept, noted ? keptNote : 0.h);
    }
    float behind = submergedView ? 0.f : opaqueDepth.read(uint2(input.clip.xy));
    if (quad_all(input.clip.z <= behind)) return besideWater(previous, kept, noted ? keptNote : 0.h);
    float3 incident = input.world - view.eyeTime.xyz - viewCenter(view);
    float distance = length(incident);
    incident /= distance;
    float3 geomNormal, baseNormal = waterNormal(input, incident, geomNormal), normal = baseNormal;
    float upness = baseNormal.y;
    if (onlyTinted && quad_all(normal.y < -0.1f)) return tintedWater(input, previous.rgb, lighting, light);
    float3 base = waterBase(input.tint * lighting, light);
    float2 waves = swell(input.world.xz, view.eyeTime.w, water);
    float range = waterRange(light);
    bool horizontalSurface = geomNormal.y > 0.5f && light.haze.w && !submergedView;
    float surfaceWeight = (light.haze.w && !submergedView)
        ? (softWater ? smoothstep(-0.08f, 0.68f, upness) : float(geomNormal.y > 0.5f)) : 0.f;
    bool surface = softWater ? (surfaceWeight > 0.01f) : horizontalSurface;
    float fade = horizontalSurface ? smoothstep(range * 0.5f, range, distance) : 0.f;
    float haze = (!atmospheric && surface) ? airHaze(distance, light.settings.w, light) * surfaceWeight : 0.f;
    float3 distant = 0.f;
    float cloudSun = projectClouds ? cloudLight(input.world, float(input.skylight), light, cloudShade) : 1.f;
    if (fade > 0.f) distant = openWater(input.world, incident, base, float(input.skylight), waves * farSwell,
                                       cloudSun, light, panorama, cloudLayers);
    if (quad_all(fade >= 1.f)) {
        float3 waterOut = horizontalSurface ? applyAerial(distant, input.world - view.eyeTime.xyz, distance, 0.f,
                                                          light.haze.rgb * light.haze.rgb, light)
                                            : mix(distant, light.haze.rgb * light.haze.rgb, haze);
        return waterColor(half3(sqrt(max(waterOut, 0.f))), input.clip.z, light);
    }
    base *= float(brightest(lighting));
    float detail = smoothstep(0.f, 0.3f, dot(-incident, normal));
    float2 span = fwidth(input.world.xz);
    float footprint = max(span.x, span.y);
    float2 micro = slope(input.world.xz, footprint, view.eyeTime.w, waves, water);
    float2 change = mix(waves * farSwell, micro, (0.28f + 0.72f * detail) * light.look.material.y) * light.look.water.z;
    float ripples = 1.f - smoothstep(0.08f, 0.32f, footprint);
    if (refractive && abs(upness) > 0.6f && ripples > 0.f) {
        float weight = smoothstep(0.035f, 0.56f, dot(-incident, normal)) * ripples;
        change += capillarySlope(input.world.xz, view.eyeTime.w) * (weight * light.look.water.z);
    }
    if (wakes && distance < 32.f && abs(upness) > 0.6f)
        change += surfaceWake(input.world, view.eyeTime.w, distance, motion, input.skylight, light, roof)
                * detail * light.look.water.z;
    if (wakes && horizontalSurface && distance < 14.f && (light.surface.z & Field::water)) {
        // A swell bends around a post or a stem in a flooded cell.
        float3 p = input.world - float3(0, 0.02f, 0);
        float2 offset = fract(p.xz) - 0.5f;
        float radial = length(offset);
        if (radial < 0.5f) {
            half4 cell = cells.read(fieldPlace(int3(floor(p))));
            if (cellType(cell) == 3u && cell.r > 0.h) {
                float pulse = sin(28.f * radial - view.eyeTime.w * 5.f);
                float envelope = (1.f - smoothstep(0.12f, 0.5f, radial)) * (1.f - smoothstep(8.f, 14.f, distance));
                change += offset * (pulse * envelope * 0.12f * detail * light.look.water.z);
            }
        }
    }
    float slopeMask = (softWater && !submergedView && geomNormal.y >= -0.05f)
        ? smoothstep(0.985f, 0.35f, min(geomNormal.y, upness)) : 0.f;
    float cascadeCrest = 0.f;
    if (slopeMask > 0.001f) {
        float3 downProj = float3(0.f, -1.f, 0.f) - baseNormal * (-upness);
        float downLen = length(downProj);
        float3 flowDown = downLen > 1.e-4f ? (downProj / downLen) : float3(0.f, -1.f, 0.f);
        float3 flowSide = normalize(cross(baseNormal, flowDown));
        float uSide = dot(input.world, flowSide);
        float uDown = dot(input.world, flowDown);
        float flowTime = view.eyeTime.w;
        float cascadeFade = 1.f - smoothstep(28.f, 64.f, distance);
        float3 sampleA = float3(water.sample(repeatLinear, float2(uSide / 1.9f, (uDown - flowTime * 3.4f) / 4.6f), level(0)).xyz);
        float3 sampleB = float3(water.sample(repeatLinear, float2(uSide / 0.85f + 0.37f, (uDown - flowTime * 5.2f) / 2.3f), level(0)).xyz);
        float crestA = (sampleA.x - 0.5f) * 6.25f;
        float crestB = (sampleB.x - 0.5f) * 6.25f;
        cascadeCrest = crestA * 0.45f + crestB * 0.75f;
        float2 slopeA = sampleA.yz * 2.f - 1.f;
        float2 slopeB = sampleB.yz * 2.f - 1.f;
        float2 flowSlope = (slopeA * 0.24f + slopeB * 0.16f) * (light.look.water.z * cascadeFade);
        float3 horizPerturb = float3(change.x, 0.f, change.y) * (1.f - slopeMask * 0.70f);
        float3 flowPerturb = (flowSide * flowSlope.x + flowDown * flowSlope.y) * slopeMask;
        normal = normalize(baseNormal + horizPerturb + flowPerturb);
        if (dot(incident, normal) > -0.02f) normal = normalize(mix(normal, baseNormal, 0.65f));
    } else {
        normal = normalize(normal + float3(change.x, 0, change.y));
    }
    float weight = waterFresnel(dot(-incident, normal));
    if (slopeMask > 0.001f) weight *= mix(1.f, 0.72f, slopeMask);
    float3 direction = reflect(incident, normal);
    half4 reflection = 0;
    bool trace = useRays && normal.y > 0.f && weight >= waterTraceThreshold;
    bool interior = refractive && submergedView && normal.y < -0.1f;
    if (interior) {
        float cosine = saturate(dot(-incident, normal));
        weight = softWater ? (1.f - smoothstep(0.595f, 0.725f, cosine))
                           : (1.f - smoothstep(0.642f, 0.681f, cosine));
        trace = useRays && weight > 0.02f;
    }
    ushort donor = ushort(rate == 1 ? lane & 2u : 0u);
    bool borrow = false;
    if (rate) {
        uint usable = uint(trace && !simd_is_helper_thread());
        float3 other = quad_shuffle(direction, donor);
        float agreement = dot(direction, other);
        float limit = rate == 3 ? mix(0.9992f, 0.99998f, saturate(weight * 1.6f)) : 0.995f;
        bool ready = quad_shuffle(usable, donor) != 0;
        borrow = trace && donor != lane && ready && agreement > limit;
    }
    bool weakReflection = useModels && useRays && !trace && normal.y > 0.f;
    if ((trace && !borrow) || weakReflection) {
        reflection = traceOptics(ray(input.world, direction, 0.015625f, 96.f), view.eyeTime.xyz,
                                 scene, bases, atlas, lightmap, table,
                                 models, materials, modelTable, bounds, weakReflection).layers;
    }
    if (rate) {
        half4 sample = quad_shuffle(reflection, donor);
        if (borrow) reflection = sample;
    }
    half3 reflected = reflection.rgb;
    if (reflection.a < 1.h) {
        half3 background = interior ? half3(base) * sqrt(0.24h)
                : half3(sqrt(reflectedSky(input.world, direction, light, panorama, cloudLayers))) * input.skylight;
        reflected += background * (1.h - reflection.a);
    }
    half3 transmitted = previous.rgb * previous.rgb;
    half3 pigment = half3(base * base);
    half4 note = -1.h;
    uint2 here = uint2(input.clip.xy);
    half3 plain = noted ? unlit.read(here).rgb : 0.h, tint = tintedOptics && noted ? albedo.read(here).rgb + 0.01h : 1.h;
    Behind bent = {0.h, 1.h, 0.h};
    float path = 0.f, edgeSoft = 1.f;
    if (!submergedView) {
        float thickness = waterPath(input.clip, distance, behind, view);
        path = min(thickness, 256.f);
        half pathLength = half(path);
        float verticalDepth = thickness * max(0.25f, -incident.y);
        if (softWater && behind > 0.f) {
            float contactEdge = smoothstep(0.0f, 0.36f, thickness);
            float shallowEdge = smoothstep(0.0f, 0.14f, verticalDepth);
            edgeSoft = contactEdge * mix(1.f, shallowEdge, smoothstep(0.20f, 0.80f, upness));
        }
        float refractSurface = softWater ? smoothstep(0.15f, 0.65f, upness) : float(horizontalSurface);
        if (refractive && refractSurface > 0.01f && distance < 48.f && behind > 0.f) {
            // As the note holds it, so that repeatLake finds the same place again. Steep water does not fit into it.
            half2 recorded = recordSlope(normal);
            bool fits = all(abs(recorded) < 0.97h);
            if (fits) note.xy = recorded;
            float3 refracted = refract(incident, fits ? recordedNormal(recorded) : normal, 0.75f);
            float3 point = input.world - view.eyeTime.xyz;
            float depth = min(8.f, thickness * max(0.f, -incident.y));
            float reach = min(3.5f, depth / max(0.2f, -refracted.y));
            float fade = (1.f - smoothstep(28.f, 48.f, distance)) * smoothstep(0.055f, 0.3f, -incident.y) * edgeSoft * refractSurface;
            bent = sceneBehind(point, refracted, reach, input.clip.z, view, unlit, albedo, opaqueDepth, true);
            half3 sample = transmittedScene(bent, previous, plain, tint);
            transmitted = mix(transmitted, sample * sample, half(fade));
            if (light.sunlight.w > 0.f && depth > 0.04f) {
                float causticVis = cloudSun;
                if (light.settings.y > 0.f && distance < light.settings.y) {
                    float3 hitRel = point + refracted * reach;
                    float3 hitProj = (light.light * float4(hitRel + float3(0.f, 0.06f, 0.f), 1.f)).xyz;
                    float edge = max(abs(hitProj.x), abs(hitProj.y));
                    if (edge < 0.99f) {
                        float cLocal = (1.f - smoothstep(0.78f, 1.f, distance / light.settings.y))
                                     * (1.f - smoothstep(0.92f, 0.99f, edge));
                        float sh = shadows.sample_compare(compareSun, hitProj.xy * float2(0.5f, -0.5f) + 0.5f, hitProj.z + 0.0005f);
                        causticVis *= mix(1.f, sh, cLocal);
                    }
                }
                if (causticVis > 0.02f) {
                    float2 hitXZ = input.world.xz + refracted.xz * reach;
                    float3 focus = dispersedFocus(hitXZ, input.world.y, depth, view.eyeTime.w, distance, input.skylight,
                                                  float4(10.f, 18.f, 0.55f, 0.016f), light, water, motion, roof, lane);
                    float caustic = fade * causticVis * light.sunlight.w * exp(-depth * 0.34f)
                                   * smoothstep(0.04f, 0.38f, depth) * smoothstep(0.02f, 0.45f, light.sun.y);
                    transmitted *= 1.h + half3(0.78f * focus * caustic) * input.skylight;
                }
            }
        } else if (!refractive) {
            if (horizontalSurface && distance < 48.f && behind > 0.f) note.xy = 0.h;
            half caustic = saturate(dot(half2(change), half2(0.7h, -0.7h)) * 2.2h + 0.5h);
            transmitted *= 1.h + caustic * caustic * 0.35h * exp(-pathLength * 0.18h) * input.skylight * half(light.sun.w * edgeSoft);
        }
        transmitted = throughWater(transmitted, pigment, pathLength, light);
        float3 foamLight = mix(float3(0.18f, 0.24f, 0.32f), float3(0.95f, 0.96f, 0.98f), light.skyFactors.x)
                         * mix(0.45f, 1.f, float(input.skylight));
        if (horizontalSurface && upness > 0.90f && behind > 0.f && verticalDepth < 0.24f && distance < 36.f) {
            float shoreBand = smoothstep(0.008f, 0.055f, verticalDepth) * (1.f - smoothstep(0.06f, 0.22f, verticalDepth));
            float shoreA = (float(water.sample(repeatLinear, (input.world.xz + view.eyeTime.w * float2(0.45f, 0.25f)) / 14.f, level(0)).r) - 0.5f) * 6.25f;
            float shoreB = (float(water.sample(repeatLinear, (input.world.xz - view.eyeTime.w * float2(0.30f, 0.42f)) / 6.f, level(0)).r) - 0.5f) * 6.25f;
            float lace = smoothstep(0.35f, 1.45f, shoreA * 0.45f + shoreB * 0.65f + shoreBand * 0.55f);
            float foamAlpha = lace * shoreBand * (1.f - smoothstep(18.f, 36.f, distance)) * (softWater ? 0.11f : 0.14f);
            transmitted = mix(transmitted, half3(foamLight * foamLight), half(foamAlpha));
        }
        if (slopeMask > 0.02f && distance < 56.f) {
            float plunge = behind > 0.f ? smoothstep(0.02f, 0.14f, thickness) * (1.f - smoothstep(0.18f, 0.55f, thickness)) : 0.f;
            float steepMask = smoothstep(0.82f, 0.18f, geomNormal.y);
            float fiber = smoothstep(0.45f, 1.75f, cascadeCrest);
            float cascadeAlpha = fiber * (0.07f * steepMask + 0.09f * plunge) * slopeMask
                               * edgeSoft * (1.f - smoothstep(24.f, 48.f, distance));
            half3 mistColor = mix(pigment * 1.55h, half3(foamLight * foamLight), 0.72h);
            transmitted = mix(transmitted, mistColor, half(cascadeAlpha));
        }
    } else {
        if (interior && weight < 1.f) {
            float3 refracted = refract(incident, normal, 1.3333f);
            half3 sample = half3(sqrt(max(daylightSky(refracted, light, panorama), 0.f))) * input.skylight;
            if (useRays && dot(refracted, refracted) > 0.5f) {
                half4 window = traceOptics(ray(input.world, refracted, 0.018f, 48.f), view.eyeTime.xyz,
                                           scene, bases, atlas, lightmap, table,
                                           models, materials, modelTable, bounds, false).layers;
                sample = window.rgb + sample * (1.h - window.a);
            }
            transmitted = sample * sample;
        }
        transmitted = mix(transmitted, pigment, interior ? (softWater ? 0.044h : 0.052h) : (softWater ? 0.14h : 0.18h));
    }
    if (normal.y < -0.01f && !interior) weight = 0.f;
    half shade = 0.h;
    half3 below = transmitted, clear = 1.h;
    if (useModels && horizontalSurface && input.skylight > 0.h && castsLight(light)) {
        float3 spot = input.world - view.eyeTime.xyz;
        float cast = modelShadow(spot, light.sun.y < 0.f ? -light.sun.xyz : light.sun.xyz, distance, light, outline, models, modelTable, bounds);
        if (cast > 0.f) {
            shade = modelShade(cast, spot, distance, input.skylight, input.clip.xy, light, shadows, blueNoise);
            clear = shadeWater(shade, input.blocklight, light);
            transmitted *= clear;
        }
    }
    float reflectMix = saturate(weight * 0.92f * light.look.water.w) * mix(1.f, edgeSoft, 0.94f);
    // A cloud between the water and the sun does not shade a reflection
    // coming from a different part of the sky.
    half3 color = mix(transmitted * half(cloudSun), reflected * reflected, half(reflectMix));
    if (light.haze.w && normal.y > -0.01f) {
        float3 sun = light.sun.xyz * sign(light.sun.y);
        float baseRough = waterVariance(ripples, light);
        float roughness = slopeMask > 0.001f ? mix(baseRough, 0.055f, slopeMask) : baseRough;
        float glint = min(waterLobe(normal, incident, sun, roughness) * weight * 0.11f * edgeSoft, 2.0f);
        if (glint > 0.001f && distance < light.settings.y && castsLight(light)) {
            float3 receiver = (light.light * float4(input.world - view.eyeTime.xyz, 1.f)).xyz;
            float visible = shadows.sample_compare(compareSun, receiver.xy * float2(0.5f, -0.5f) + 0.5f, receiver.z + 0.0005f);
            glint *= mix(1.f, visible, sunMapShare(receiver, distance, light));
        }
        half3 glintTint = light.sun.y < 0.f ? half3(light.moonlight.rgb) * half(0.85f * light.moonlight.w)
                                            : half3(1.4h, 1.1h, 0.65h) * half(light.sun.w);
        color += glintTint * half(glint * cloudSun * light.look.material.z)
               * smoothstep(0.15h, 0.85h, input.skylight) * (1.h - shade);
    }
    float3 blendedWater = mix(float3(color), distant, fade);
    if (surface) {
        float3 aerialWater = applyAerial(blendedWater, input.world - view.eyeTime.xyz, distance, 0.f,
                                         light.haze.rgb * light.haze.rgb, light);
        blendedWater = mix(blendedWater, aerialWater, surfaceWeight);
    } else {
        blendedWater = mix(blendedWater, light.haze.rgb * light.haze.rgb, haze);
    }
    color = half3(blendedWater);
    color = max(color, 0.h);
    if (!noted || !turns.parted || note.x < -0.99h) return waterColor(sqrt(color), input.clip.z, light);
    note.z = recordRays(previous.rgb, plain, tint);
    half3 bottom = seenBelow(plain, tint, bent, half(bentShare(distance, incident, path)), note.z, pigment, half(path), light);
    half share = dot(below, brightness) * half((1.f - reflectMix) * cloudSun * (1.f - fade)) / (dot(bottom, brightness) + 0.001h);
    bottom *= clear;
    half3 most = color / (bottom + 0.001h);
    note.w = min(0.5h * min(share, min(most.r, min(most.g, most.b))), 1.h);
    WaterColor result = waterColor(sqrt(color), input.clip.z, light, note);
    result.record.rgb = sqrt(max(color - bottom * (2.h * note.w), 0.h));
    return result;
}
