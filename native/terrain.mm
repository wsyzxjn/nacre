#import <Foundation/Foundation.h>
#import <Metal/Metal.h>
#import <MetalKit/MetalKit.h>
#import <MetalFX/MetalFX.h>
#import <simd/simd.h>
#include <algorithm>
#include <array>
#include <bitset>
#include <cassert>
#include <cmath>
#include <cstdio>
#include <functional>
#include <map>
#include <memory>
#include <optional>
#include <span>
#include <stdexcept>
#include <tuple>
#include <vector>
#include <time.h>
#include <jni.h>
#include "features.h"

using Buffer = id<MTLBuffer>;
using Texture = id<MTLTexture>;
using Pipeline = id<MTLRenderPipelineState>;
using Encoder = id<MTL4RenderCommandEncoder>;
using Command = id<MTL4CommandBuffer>;
using Structure = id<MTLAccelerationStructure>;
using std::vector;
using namespace Feature;

static id<MTLDevice> device;
static id<MTLLibrary> library;
static MTLPixelFormat colorFormat = MTLPixelFormatRGBA8Unorm;

struct View {
    simd_float4x4 clip, inverse;
    simd_float4 eyeTime;

    bool sameCamera(const View &other) const {
        return simd_all(eyeTime.xyz == other.eyeTime.xyz) && !memcmp(&clip, &other.clip, sizeof(clip));
    }

    // The same view from the place where its rays meet, see viewCenter.
    View centered() const {
        auto center = inverse.columns[2].xyz / inverse.columns[2].w;
        View result = {clip, inverse, eyeTime + simd_make_float4(center, 0.f)};
        result.clip.columns[3] = simd_mul(clip, simd_make_float4(center, 1.f));
        for (auto &column : result.inverse.columns) column.xyz -= center * column.w;
        return result;
    }
};
struct Appearance {
    static constexpr simd_float4 neutral = {1, 1, 1, 1};
    simd_float4 sky = neutral, lighting = neutral, water = neutral, color = neutral, material = neutral, effects = neutral;
};
struct Environment {
    simd_float4 sun, haze;
    simd_float4x4 light;
    simd_float4 settings;
    Appearance look;
};
struct Lighting : Environment {
    simd_float4 sunlight, skyFactors;
    simd_float4 clouds = {}, cloudWhite = {};
    simd_float2 cloudSlope = {};
    float cloudDistance = 0, localRange = 0;
    simd_uint4 surface = {};
    simd_float4 fieldOrigin = {};
    simd_float4 weather = {};
    simd_float4x4 mountain = {};
    simd_float3 glassLow = {}, glassHigh = {};
    float waterLevel = 0;
    MTLResourceID skyView = {};
    MTLResourceID aerialView = {};
    simd_float4 climate = {};
    simd_float4 waterTint = {};
    simd_float4 moonlight = {};

    // Whether the sun or the moon shines.
    bool casts() const {
        return settings.y > 0.f && ((sunlight.w > 0.01f && sun.y > 0.015f) || (moonlight.w > 0.01f && sun.y < -0.015f));
    }

    void update(const Environment &frame) {
        static_cast<Environment &>(*this) = frame;
        float elevation = sun.y;
        float warmth = look.lighting.x - 1.f;
        float noon = simd_smoothstep(0.f, 0.5f, elevation);
        sunlight = {1.f + 0.48f * warmth, (0.59f + 0.37f * noon) * (1.f - 0.07f * warmth),
                    (0.31f + 0.57f * noon) * (1.f - 0.54f * warmth), simd_smoothstep(-0.1f, 0.22f, elevation) * sun.w};
        skyFactors = {simd_smoothstep(-0.16f, 0.22f, elevation),
                      simd_smoothstep(-0.21f, -0.025f, elevation) * (1.f - simd_smoothstep(0.01f, 0.37f, elevation)),
                      simd_smoothstep(-0.18f, 0.3f, elevation) * sun.w,
                      std::max(0.001f, look.sky.z * look.sky.z)};
        auto white = simd_mix(simd_float3{0.018f, 0.032f, 0.074f}, simd_float3{1, 0.973f, 0.928f},
                              simd_float3(0.25f * skyFactors.x + 0.75f * skyFactors.z));
        cloudWhite = simd_make_float4(white, skyFactors.y * sun.w);
    }
};
static_assert(sizeof(Lighting) == 512);
// Far land only has the normals of packNormal. This is what dayExposure and moonExposure in the shader make of them
// under an open sky.
struct FaceLight {
    simd_half4 day[64] = {}, moon[64] = {};

    explicit FaceLight(const Lighting &light) {
        for (uint face = 0; face < 64; ++face) {
            uint code = face & 31u;
            simd_float3 step = {float(code % 3) - 1.f, float(code / 3 % 3) - 1.f, float(code / 9 % 3) - 1.f};
            auto normal = step / std::sqrt(std::max(simd_length_squared(step), 1.f));
            float angle = simd_dot(normal, light.sun.xyz);
            auto share = [&](float cosine) { return face & 32u ? 0.5f + 0.5f * std::abs(cosine) : std::max(0.f, cosine); };
            auto sky = simd_mix(simd_float3{0.63f, 0.59f, 0.55f}, simd_float3{0.61f, 0.714f, 0.88f}, simd_float3(normal.y * 0.5f + 0.5f));
            auto lit = sky * light.look.lighting.y + light.sunlight.xyz * (0.79f * share(angle));
            auto moonlit = simd_float3{0.78f, 0.86f, 1.02f} + light.moonlight.xyz * (1.28f * share(-angle));
            day[face] = simd_make_half4(simd_half(lit), 0);
            moon[face] = simd_make_half4(simd_half(moonlit), 0);
        }
    }
};
struct GameFrame { View view; Environment environment; };
static_assert(sizeof(GameFrame) == 352 && offsetof(GameFrame, environment.look) == 256);
struct Vertex { float position[3]; uint tint, uv, light; };
static_assert(sizeof(View) == 144 && sizeof(Vertex) == 24);

static void check(id result, NSError *error) {
    if (!result) throw std::runtime_error(error.localizedDescription.UTF8String ?: "Metal operation failed");
}
static Buffer allocate(NSUInteger length, bool shared = false) {
    auto buffer = [device newBufferWithLength:length options:shared ? MTLResourceStorageModeShared : MTLResourceStorageModePrivate];
    assert(buffer);
    return buffer;
}
static Buffer upload(const void *bytes, NSUInteger length) {
    auto buffer = [device newBufferWithBytes:bytes length:length options:MTLResourceStorageModeShared];
    assert(buffer);
    return buffer;
}
template<class Item> static Buffer upload(const vector<Item> &values) {
    return upload(values.data(), values.size() * sizeof(Item));
}
#include "encoding.hpp"

static void compileLibrary(NSString *source, MTLCompileOptions *options) {
    auto descriptor = [MTL4LibraryDescriptor new];
    options.languageVersion = MTLLanguageVersion4_0;
    descriptor.source = source;
    descriptor.options = options;
    NSError *error = nil;
    library = [nacre_compiler() newLibraryWithDescriptor:descriptor error:&error];
    check(library, error);
}

static MTL4FunctionDescriptor *shader(NSString *name, MTLFunctionConstantValues *constants = nil) {
    auto function = [MTL4LibraryFunctionDescriptor new];
    function.library = library;
    function.name = name;
    if (!constants) return function;
    auto specialized = [MTL4SpecializedFunctionDescriptor new];
    specialized.functionDescriptor = function;
    specialized.constantValues = constants;
    return specialized;
}

static MTLFunctionConstantValues *textureOptions(bool enabled) {
    auto options = [MTLFunctionConstantValues new];
    [options setConstantValue:&enabled type:MTLDataTypeBool atIndex:6];
    return options;
}

static constexpr uint guideMask = metalDenoise | bounceVolume | glossySurfaces | blockShadows;
static constexpr uint terrainLighting = dynamicLights | cloudShadows | detailMaterials | surfaceMaps | softLighting | coloredBlocks | guideMask | interactiveWater | wetGround | terrainShadows | waterOptics | scatteringSky | otherWorld;
static constexpr uint remoteLighting = coloredBlocks | cloudShadows | terrainShadows | scatteringSky | otherWorld;
static constexpr uint waterLighting = cloudShadows | cloudReflections | interactiveWater | waterOptics | scatteringSky | softWater | otherWorld | submergedView
                                     | bounceVolume | blockShadows;

// With material guides we only need sky light. Otherwise pack the
// unlit surface color alongside it for the local lighting pass.
static MTLPixelFormat receiverFormat(uint flags) {
    return flags & guideMask ? MTLPixelFormatR8Unorm : MTLPixelFormatRGBA8Unorm;
}

static void guideFormats(MTL4RenderPipelineColorAttachmentDescriptorArray *attachments, uint flags, bool write = true) {
    if (flags & guideMask) {
        attachments[1].pixelFormat = MTLPixelFormatRGBA16Float;
        attachments[2].pixelFormat = MTLPixelFormatRGBA8Unorm;
    }
    if (flags & dynamicLights) {
        attachments[3].pixelFormat = receiverFormat(flags);
    }
    if (!write) {
        for (uint slot = 1; slot <= 3; ++slot) attachments[slot].writeMask = MTLColorWriteMaskNone;
    }
}

static MTLFunctionConstantValues *surfaceOptions(bool sky, uint flags) {
    auto options = textureOptions(sky);
    [options setConstantValue:&flags type:MTLDataTypeUInt atIndex:7];
    return options;
}

static MTLFunctionConstantValues *qualityOptions(uint quality, bool textured, uint flags) {
    auto options = surfaceOptions(textured, flags);
    [options setConstantValue:&quality type:MTLDataTypeUInt atIndex:5];
    return options;
}

// The water pass also records the water by itself, with a note on how to put the bottom back into it.
static constexpr MTLPixelFormat recordFormat = MTLPixelFormatRGBA8Unorm, noteFormat = MTLPixelFormatRGBA16Snorm;

static void besideWater(MTL4RenderPipelineColorAttachmentDescriptorArray *attachments, bool write = false) {
    attachments[1].pixelFormat = recordFormat;
    attachments[2].pixelFormat = noteFormat;
    if (!write) attachments[1].writeMask = attachments[2].writeMask = MTLColorWriteMaskNone;
}

static MTL4RenderPipelineDescriptor *screenDescriptor(MTL4FunctionDescriptor *fragment, MTLPixelFormat format = colorFormat) {
    auto desc = [MTL4RenderPipelineDescriptor new];
    desc.vertexFunctionDescriptor = shader(@"screen");
    desc.fragmentFunctionDescriptor = fragment;
    desc.colorAttachments[0].pixelFormat = format;
    return desc;
}

static MTL4MeshRenderPipelineDescriptor *meshDescriptor(MTL4FunctionDescriptor *dispatch, MTL4FunctionDescriptor *emit) {
    auto desc = [MTL4MeshRenderPipelineDescriptor new];
    desc.objectFunctionDescriptor = dispatch;
    desc.meshFunctionDescriptor = emit;
    desc.maxTotalThreadsPerObjectThreadgroup = 1;
    desc.maxTotalThreadsPerMeshThreadgroup = 32;
    desc.maxTotalThreadgroupsPerMeshGrid = 512;
    return desc;
}

static Pipeline renderPipeline(MTL4PipelineDescriptor *descriptor) {
    NSError *error = nil;
    auto state = [nacre_compiler() newRenderPipelineStateWithDescriptor:descriptor compilerTaskOptions:nil error:&error];
    check(state, error);
    return state;
}

static MTL4ComputePipelineDescriptor *computeDescriptor(NSString *name, MTLFunctionConstantValues *options = nil,
                                                        NSArray<MTL4FunctionDescriptor *> *functions = nil) {
    auto descriptor = [MTL4ComputePipelineDescriptor new];
    descriptor.computeFunctionDescriptor = shader(name, options);
    if (functions) {
        auto linking = [MTL4StaticLinkingDescriptor new];
        linking.functionDescriptors = functions;
        descriptor.staticLinkingDescriptor = linking;
    }
    return descriptor;
}

static ComputePipeline computePipeline(NSString *name, MTLFunctionConstantValues *options = nil) {
    NSError *error = nil;
    auto state = [nacre_compiler() newComputePipelineStateWithDescriptor:computeDescriptor(name, options)
                                                       compilerTaskOptions:nil error:&error];
    check(state, error);
    return state;
}

// Compiles pipelines side by side and hands them out together. A change of options needs dozens, and the driver takes up to
// 0.6 seconds for one that it sees for the first time.
class Compilation {
    dispatch_group_t group = dispatch_group_create();
    vector<std::function<void()>> deliveries;

    template<class State> auto expect(State __strong &target) {
        auto result = std::make_shared<std::pair<State, NSError *>>();
        deliveries.push_back([&target, result] {
            check(result->first, result->second);
            target = result->first;
        });
        auto pending = group;
        dispatch_group_enter(pending);
        return ^(State state, NSError *error) {
            *result = {state, error};
            dispatch_group_leave(pending);
        };
    }

public:
    // The caller may go on to change the descriptor for the next pipeline.
    void add(Pipeline __strong &target, MTL4PipelineDescriptor *descriptor) {
        [nacre_compiler() newRenderPipelineStateWithDescriptor:[descriptor copy] compilerTaskOptions:nil completionHandler:expect(target)];
    }
    void add(ComputePipeline __strong &target, MTL4ComputePipelineDescriptor *descriptor) {
        [nacre_compiler() newComputePipelineStateWithDescriptor:[descriptor copy] compilerTaskOptions:nil completionHandler:expect(target)];
    }

    void finish() {
        dispatch_group_wait(group, DISPATCH_TIME_FOREVER);
        for (auto &deliver : deliveries) deliver();
        deliveries.clear();
    }
};

#include "scene.hpp"
#include "stream.hpp"

static id<MTLIntersectionFunctionTable> lightIntersections(id<MTLComputePipelineState> pipeline, const Scene &scene) {
    return intersectionTable([pipeline newIntersectionFunctionTableWithDescriptor:singleFunction()],
                             [pipeline functionHandleWithName:@"lightFoliage"], scene.bases, scene.mask);
}

static MTL4PipelineDescriptor *terrainDescriptor(NSString *name, uint flags = 0, bool rays = false, uint rate = 0,
                                                 bool sky = false, bool models = false, bool waterOnly = false, bool masked = false,
                                                 bool remote = false, bool plain = false, bool parted = false) {
    auto objectOptions = [MTLFunctionConstantValues new];
    bool solidCaster = [name isEqualToString:@"shadowSolid"];
    [objectOptions setConstantValue:&solidCaster type:MTLDataTypeBool atIndex:9];
    bool mainTerrain = [name isEqualToString:@"opaque"];
    [objectOptions setConstantValue:&mainTerrain type:MTLDataTypeBool atIndex:4];
    bool lake = [name isEqualToString:@"lake"], repeated = [name isEqualToString:@"repeatLake"];
    bool tinted = [name isEqualToString:@"tintedLake"];
    bool shadow = [name hasPrefix:@"shadow"], bare = shadow || (repeated && !parted);
    uint lighting = remote ? remoteLighting : plain ? terrainLighting & ~(wetGround | waterOptics | interactiveWater) : terrainLighting;
    // Both stages agree on what the corners hand over.
    auto options = [&](uint mask) {
        auto constants = surfaceOptions(sky, mask);
        [constants setConstantValue:&masked type:MTLDataTypeBool atIndex:1];
        [constants setConstantValue:&bare type:MTLDataTypeBool atIndex:3];
        [constants setConstantValue:&plain type:MTLDataTypeBool atIndex:12];
        [constants setConstantValue:&mainTerrain type:MTLDataTypeBool atIndex:13];
        return constants;
    };
    auto desc = meshDescriptor(shader(@"dispatchTerrain", objectOptions),
                               shader(remote ? @"emitFar" : @"emitTerrain", options(bare ? 0u : flags & (mainTerrain ? lighting : softWater))));
    if (lake) {
        auto constants = options(flags & waterLighting);
        [constants setConstantValue:&rays type:MTLDataTypeBool atIndex:0];
        [constants setConstantValue:&rate type:MTLDataTypeUInt atIndex:2];
        [constants setConstantValue:&models type:MTLDataTypeBool atIndex:8];
        [constants setConstantValue:&waterOnly type:MTLDataTypeBool atIndex:10];
        if (rays) desc.fragmentStaticLinkingDescriptor.functionDescriptors = models
                ? @[shader(@"foliage"), shader(@"modelCutout")] : @[shader(@"foliage")];
        desc.fragmentFunctionDescriptor = shader(name, constants);
        besideWater(desc.colorAttachments, true);
    } else if (repeated || tinted) {
        auto constants = options(flags & (tinted || parted ? waterLighting : waterOptics | submergedView));
        [constants setConstantValue:&models type:MTLDataTypeBool atIndex:8];
        [constants setConstantValue:&parted type:MTLDataTypeBool atIndex:14];
        desc.fragmentFunctionDescriptor = shader(name, constants);
        besideWater(desc.colorAttachments, true);
    } else if (!shadow) {
        desc.fragmentFunctionDescriptor = shader(remote ? @"farLand" : name, options(flags & lighting));
        guideFormats(desc.colorAttachments, flags, !remote);
    } else if (!solidCaster) {
        desc.fragmentFunctionDescriptor = shader(name, options(0));
    }
    if (!shadow) desc.colorAttachments[0].pixelFormat = colorFormat;
    return desc;
}

// Solid and cutout. The surroundings get all of the light, with or without the code for rain, stained glass and
// water around the camera. The distance gets little.
struct Land {
    std::array<Pipeline, 2> nearby = {}, plain = {}, remote = {};

    explicit operator bool() const { return nearby[0]; }

    void configure(Compilation &pipelines, uint flags) {
        for (bool masked : {false, true}) {
            pipelines.add(nearby[masked], terrainDescriptor(@"opaque", flags, false, 0, false, false, false, masked));
            pipelines.add(plain[masked], terrainDescriptor(@"opaque", flags, false, 0, false, false, false, masked, false, true));
            pipelines.add(remote[masked], terrainDescriptor(@"opaque", flags, false, 0, false, false, false, masked, true));
        }
    }
};

static Texture target(MTLPixelFormat format, uint width, uint height, MTLStorageMode storage = MTLStorageModePrivate) {
    auto desc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:format width:width height:height mipmapped:NO];
    desc.storageMode = storage;
    desc.usage = MTLTextureUsageRenderTarget | (storage == MTLStorageModeMemoryless ? 0 : MTLTextureUsageShaderRead);
    Texture texture = [device newTextureWithDescriptor:desc];
    assert(texture);
    return texture;
}

static Texture computeImage(MTLPixelFormat format, NSUInteger width, NSUInteger height,
                            MTLTextureUsage usage = MTLTextureUsageUnknown) {
    auto desc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:format width:width height:height mipmapped:NO];
    desc.storageMode = MTLStorageModePrivate;
    desc.usage = usage | MTLTextureUsageShaderWrite | MTLTextureUsageShaderRead;
    auto texture = [device newTextureWithDescriptor:desc];
    if (!texture) throw std::runtime_error("Cannot allocate Metal compute texture");
    return texture;
}

static Texture imageData(MTLPixelFormat format, NSUInteger width, NSUInteger height, const void *bytes, NSUInteger pixelBytes) {
    auto desc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:format width:width height:height mipmapped:NO];
    desc.storageMode = MTLStorageModeShared;
    desc.usage = MTLTextureUsageShaderRead;
    Texture texture = [device newTextureWithDescriptor:desc];
    if (!texture) throw std::runtime_error("Cannot allocate Metal image");
    [texture replaceRegion:MTLRegionMake2D(0, 0, width, height) mipmapLevel:0 withBytes:bytes bytesPerRow:width * pixelBytes];
    return texture;
}

// Without data the volume is private and written by compute passes.
static Texture volumeImage(MTLPixelFormat format, NSUInteger width, NSUInteger height, NSUInteger depth,
                           const void *bytes = nullptr, NSUInteger pixelBytes = 0) {
    auto desc = [MTLTextureDescriptor new];
    desc.textureType = MTLTextureType3D;
    desc.width = width;
    desc.height = height;
    desc.depth = depth;
    desc.pixelFormat = format;
    desc.storageMode = bytes ? MTLStorageModeShared : MTLStorageModePrivate;
    desc.usage = MTLTextureUsageShaderRead | (bytes ? MTLTextureUsageUnknown : MTLTextureUsageShaderWrite);
    Texture texture = [device newTextureWithDescriptor:desc];
    if (!texture) throw std::runtime_error("Cannot allocate Metal volume");
    if (bytes) [texture replaceRegion:MTLRegionMake3D(0, 0, 0, width, height, depth) mipmapLevel:0 slice:0
                            withBytes:bytes bytesPerRow:width * pixelBytes bytesPerImage:width * height * pixelBytes];
    return texture;
}

#include "cadence.hpp"
#include "models.hpp"
#include "field.hpp"
#include "probes.hpp"
#include "atmosphere.hpp"
#include "post.hpp"
#include "denoise.hpp"
#include "radiance.hpp"
#include "clouds.hpp"

// The water of the last two frames. See repeatLake for the shader side.
struct WaterHistory {
    static constexpr float cellSize = 32.f; // in pixels
    struct Turns {
        std::array<simd_float4x4, 8> origins;
        simd_float4x4 remote;
        simd_float3x3 directions, before;
        simd_float3 shift; // how far the eye has moved since then
        float scale;
        uint count, first, row, parted;
    } turns = {};
    struct Image { Texture color, note; };
    std::array<Image, 2> images;
    Image unused; // stands in for them in the tiles of a pass without any water
    std::array<View, 8> views = {}; // from the last one back
    uint64_t sequence = 0;
    uint index = 0;
    bool valid = false, wet = false;
    // Whether the last image leaves out the bottom, and whether the next one does. It has to as long as the eye moves. After a walk
    // the sway fades out without ever ending, but less than a hundredth of a millimeter moves nothing by a visible amount.
    bool parted = false, leaving = false;

    void resize(uint width, uint height) {
        if (unused.color.width == width && unused.color.height == height) return;
        auto create = [&](MTLStorageMode storage) {
            return Image{target(recordFormat, width, height, storage), target(noteFormat, width, height, storage)};
        };
        unused = create(MTLStorageModeMemoryless);
        images = {};
        for (auto &image : images) image = create(MTLStorageModePrivate);
        valid = false;
    }

    Image advance(const View &camera, uint64_t frame, const Cadence &cadence, bool submerged, bool jittered) {
        uint width = uint(unused.color.width), height = uint(unused.color.height);
        auto view = camera.centered();
        const auto &last = views.front();
        auto shift = view.eyeTime.xyz - last.eyeTime.xyz;
        bool usable = valid && !jittered && sequence + 1 == frame && wet == submerged && simd_length_squared(shift) < 1.f;
        uint count = usable && cadence.interval < Cadence::period ? cadence.turns : 1u;
        auto direction = last.clip;
        direction.columns[3] = {};
        for (uint age = 0; age < views.size(); ++age) {
            auto moved = views[age].clip;
            moved.columns[3] = simd_mul(moved, simd_make_float4(view.eyeTime.xyz - views[age].eyeTime.xyz, 1.f));
            turns.origins[age] = simd_mul(moved, view.inverse);
        }
        auto directions = [&](const simd_float4x4 &inverse) {
            auto toward = [&](uint column) { return inverse.columns[column].xyz * inverse.columns[2].w - inverse.columns[2].xyz * inverse.columns[column].w; };
            auto right = toward(0), up = toward(1);
            return simd_float3x3{right * (2.f / width), up * (-2.f / height), toward(3) - right + up};
        };
        float focal = 0.5f * height * simd_length(simd_float3{view.clip.columns[0].y, view.clip.columns[1].y, view.clip.columns[2].y});
        // The phase has to suit every number of turns a cell may fall back to.
        uint first = uint(frame % 120);
        turns = {turns.origins, simd_mul(direction, view.inverse), directions(view.inverse), directions(last.inverse),
                 shift, focal / cellSize, count, first, count < 4 ? 1u : 2u, 0u};
        std::shift_right(views.begin(), views.end(), 1);
        views.front() = view;
        sequence = frame;
        wet = submerged;
        valid = true;
        index ^= 1u;
        parted = std::exchange(leaving, !wet && !jittered && simd_length_squared(shift) > 1.e-10f);
        turns.parted = leaving;
        return {images[index].color, leaving ? images[index].note : unused.note};
    }

    const Image &previous() const { return images[index ^ 1u]; }

    Image skip() {
        valid = false;
        return unused;
    }
};

struct SunMap {
    Texture depth;
    simd_float4x4 light = {};
    simd_float4 eye = {};

    simd_float4x4 relativeTo(simd_float3 position) const {
        auto result = light;
        result.columns[3] = simd_mul(light, simd_make_float4(position - eye.xyz, 1.f));
        return result;
    }
};

struct Renderer {
    const Scene &scene;
    uint width = 0, height = 0;
    Texture color, depth;
    Texture volume, lightmap, panorama, cloudNoise, grading, normals, specular;
    float cloudRange = 0;
    std::array<Pipeline, 2> casters = {};
    Lighting environment = {};
    std::unique_ptr<Post> post;
    SunMap shadows;
    SunMap mountains;
    simd_float3 mountainSun = {};
    uint64_t mountainFrame = 0, mountainRevision = 0;
    simd_float3 lastSun = {};
    bool shadowReady = false, shadowDrawn = false, backgroundDrawn = false;
    uint shadowUpdates = 0;
    Land terrain, localTerrain;
    Texture blankDepth;
    struct Water {
        Pipeline raster, tinted;
        std::array<Pipeline, 3> repeated = {}; // as it is, with the bottom put back in, and that among entities
        std::array<Pipeline, 2> mixed = {}, clear = {};
    };
    std::array<Water, 2> waterPass = {};
    static constexpr uint lampSlot = Radiance::traceCount + 8; // above/below, mixed/pure water, with/without models
    static constexpr uint mirrorSlot = lampSlot + 1;       // reflections also hit the glass and grass that lamp rays skip
    mutable std::array<id<MTLIntersectionFunctionTable>, mirrorSlot + 2> tables = {};
    mutable Buffer bound;
    Models models;
    LocalLights lights;
    LightField field;
    WaterHistory waterHistory;
    Cadence cadence;
    bool busy = false; // whether this frame already carries periodic work
    Guides guides;
    Motion motion = {};
    uint features = 0;
    bool mapsBound = false;
    Radiance radiance;
    CloudAtlas atlas;
    Atmosphere atmosphere;
    Pipeline background, dimensionBackground, localBackground, localDimensionBackground;
    Pipeline copyScene;
    std::array<Pipeline, 4> restoreTerrain = {};
    id<MTLDepthStencilState> test, skyTest, writeAll;

    void configure(Compilation &pipelines, uint quality, uint flags) {
        waterPass = {};
        tables = {};
        bound = nil;
        auto desc = [MTL4RenderPipelineDescriptor new];
        desc.vertexFunctionDescriptor = shader(@"background");
        desc.fragmentFunctionDescriptor = shader(@"atmosphere", textureOptions(panorama != nil));
        desc.colorAttachments[0].pixelFormat = colorFormat;
        guideFormats(desc.colorAttachments, flags & ~dynamicLights, false);
        pipelines.add(background, desc);
        desc.fragmentFunctionDescriptor = shader(@"dimensionSky");
        pipelines.add(dimensionBackground, desc);
        desc.colorAttachments[3].pixelFormat = receiverFormat(flags);
        pipelines.add(localDimensionBackground, desc);
        desc.fragmentFunctionDescriptor = shader(@"atmosphere", textureOptions(panorama != nil));
        pipelines.add(localBackground, desc);
        restoreTerrain = {};
        constexpr uint sizes[] = {1536, 2048, 3072, 4096};
        uint size = sizes[quality];
        if (shadows.depth.width != size) {
            shadows.depth = target(MTLPixelFormatDepth16Unorm, size, size);
            shadowReady = false;
        }
    }

    void configureFeatures(Compilation &pipelines, uint flags, uint rate) {
        if (!(flags & detailMaterials)) normals = specular = nil;
        bool wantMaps = (flags & detailMaterials) && (normals != nil);
        uint terrainFlags = (flags & ~surfaceMaps) | (wantMaps ? surfaceMaps : 0u);
        bool surfaceChanged = ((features ^ flags) & (terrainLighting & ~(dynamicLights | surfaceMaps))) || (mapsBound != wantMaps);
        if (!terrain || surfaceChanged) {
            terrain.configure(pipelines, terrainFlags & ~dynamicLights);
        }
        if (!(flags & dynamicLights)) {
            localTerrain = {};
        } else if (!localTerrain || surfaceChanged) {
            localTerrain.configure(pipelines, terrainFlags);
        }
        mapsBound = wantMaps;
        if (flags != features) tables = {};
        auto lighting = [](uint mask) {
            uint selection = mask & (dynamicLights | rayShadows | indirectLight | bounceVolume | glossySurfaces | pathMode | accumulation | blockShadows);
            if (mask & Models::sunShadows) selection |= entityShadows;
            if (mask & dynamicLights) selection |= mask & (coloredBlocks | softLighting | fogLighting);
            if (selection & (rayShadows | entityShadows)) selection |= mask & coloredBlocks;
            if ((mask & glossySurfaces) && (mask & entityReflections)) selection |= entityShadows;
            if ((mask & localShadows) && (mask & dynamicLights)) selection |= localShadows | entityShadows;
            if (selection & (indirectLight | bounceVolume)) selection |= mask & metalDenoise;
            if (selection) selection |= mask & otherWorld;
            return selection & bounceVolume ? selection | indirectLight : selection;
        };
        uint selected = lighting(flags);
        if (lighting(features) != selected) radiance.configure(pipelines, selected);
        radiance.valid = waterHistory.valid = false;
        if (!(flags & Models::features)) models = {};
        // Specialize both sides of the surface up front. Entering water
        // should select a pipeline without waiting for a compile.
        for (uint wet = 0; wet < waterPass.size(); ++wet) {
            auto &pass = waterPass[wet];
            uint options = flags | (wet ? submergedView : 0u);
            if (!pass.raster) pipelines.add(pass.raster, terrainDescriptor(@"lake", options, false, 0, panorama != nil));
            for (uint kind = 0; kind < pass.repeated.size(); ++kind) {
                if (kind == 2 && !(flags & Models::sunShadows)) pass.repeated[kind] = nil;
                else if (!pass.repeated[kind] && !(wet && kind))
                    pipelines.add(pass.repeated[kind], terrainDescriptor(@"repeatLake", options, false, 0, false, kind == 2, false, false, false, false, kind));
            }
            if (wet && !pass.tinted && !(flags & (waterOptics | interactiveWater))) pipelines.add(pass.tinted, terrainDescriptor(@"tintedLake", options));
            for (uint actors : {0u, 1u}) {
                if (actors && !(flags & Models::features)) {
                    pass.mixed[actors] = pass.clear[actors] = nil;
                } else if (!pass.mixed[actors]) {
                    pipelines.add(pass.mixed[actors], terrainDescriptor(@"lake", options, true, rate, panorama != nil, actors));
                    pipelines.add(pass.clear[actors], terrainDescriptor(@"lake", options, true, rate, panorama != nil, actors, true));
                }
            }
        }
        features = flags;
    }

    explicit Renderer(const Scene &scene) : scene(scene) {
        blankDepth = target(MTLPixelFormatDepth16Unorm, 1, 1);
        casters = {renderPipeline(terrainDescriptor(@"shadowSolid")), renderPipeline(terrainDescriptor(@"shadowCutout"))};
        auto desc = screenDescriptor(shader(@"copyScene"));
        besideWater(desc.colorAttachments);
        copyScene = renderPipeline(desc);
        auto state = [MTLDepthStencilDescriptor new];
        state.depthWriteEnabled = YES;
        state.depthCompareFunction = MTLCompareFunctionGreater;
        test = [device newDepthStencilStateWithDescriptor:state];
        state.depthCompareFunction = MTLCompareFunctionAlways;
        writeAll = [device newDepthStencilStateWithDescriptor:state];
        state.depthWriteEnabled = NO;
        state.depthCompareFunction = MTLCompareFunctionEqual;
        skyTest = [device newDepthStencilStateWithDescriptor:state];
    }

    void illuminate(Command command, const View &view, const Environment &light, bool changed) {
        shadowDrawn = false;
        environment.update(light);
        environment.surface = {uint(normals != nil), features, 0, 0};
        environment.weather = motion.weather;
        environment.climate = motion.climate;
        environment.waterTint = motion.waterTint;
        float moonFade = light.haze.w ? simd_smoothstep(0.015f, 0.24f, -light.sun.y) * light.sun.w : 0.f;
        float moonPhase = 0.08f + 0.92f * std::clamp(environment.climate.w, 0.f, 1.f);
        environment.moonlight = {0.58f, 0.74f, 1.0f, moonFade * moonPhase};
        if (!(features & terrainShadows)) mountains = {};
        if (mountains.depth && light.sun.y > 0.015f && light.haze.w &&
            simd_dot(light.sun.xyz, mountainSun) > 0.9998f && simd_distance(view.eyeTime.xyz, mountains.eye.xyz) < 128.f) {
            environment.mountain = mountains.relativeTo(view.eyeTime.xyz);
            environment.surface.w = 1;
        }
        if (field.roof) {
            field.prepare(command, features & (coloredBlocks | bounceVolume), features & blockShadows);
            environment.surface.z = field.properties;
            environment.fieldOrigin = field.origin;
            environment.glassLow = field.glassLow;
            environment.glassHigh = field.glassHigh;
            environment.waterLevel = field.waterTop;
        }
        environment.localRange = 0;
        if (scene.world && (features & dynamicLights)) {
            for (uint index = 0; index < lights.count; ++index) {
                auto source = lights.sources[index].position;
                float reach = simd_distance(source.xyz, view.eyeTime.xyz) + source.w;
                environment.localRange = std::max(environment.localRange, std::ceil(reach + 0.008f));
            }
        }
        atmosphere.prepare(command, view, environment);
        atlas.prepare(command, view, environment, cloudNoise ?: scene.clouds, volume, cloudRange, features);
        if (light.settings.y <= 0.f) {
            shadowReady = false;
            return;
        }
        // Within a tenth of a second leaves sway by a third of a texel.
        if (!changed && shadowReady && simd_length_squared(view.eyeTime.xyz - shadows.eye.xyz) < 16.f &&
            simd_length_squared(lastSun - light.sun.xyz) < 1.e-6f && std::abs(shadows.eye.w - view.eyeTime.w) < 0.1f) {
            environment.light = shadows.relativeTo(view.eyeTime.xyz);
            return;
        }
        if (shadowReady) {
            auto center = shadows.relativeTo(view.eyeTime.xyz).columns[3];
            float step = 2.f / shadows.depth.width;
            environment.light.columns[3].x = std::remainder(center.x, step);
            environment.light.columns[3].y = std::remainder(center.y, step);
        }
        shadows.light = environment.light;
        shadows.eye = view.eyeTime;
        lastSun = light.sun.xyz;
        shadowReady = true;
        shadowDrawn = busy = true;
        ++shadowUpdates;
        auto pass = renderPass();
        depthTarget(pass, shadows.depth, MTLLoadActionClear);
        auto encoder = renderEncoder(command, pass, true);
        encoder.label = @"Nacre sun map";
        View sunView = {shadows.light, {}, view.eyeTime};
        [encoder setDepthStencilState:test];
        for (uint layer = 0; layer < 2; ++layer) {
            Buffer batches = scene.shadowBatches[layer];
            if (!batches) continue;
            pipeline(encoder, casters[layer]);
            constants<MTLRenderStageObject>(sunView);
            bindBuffer<MTLRenderStageObject>(batches, 1);
            constants<MTLRenderStageMesh>(sunView);
            if (layer) bindTexture(encoder, scene.atlas, 0);
            drawMeshes(encoder, batches.length / sizeof(uint64_t));
        }
        [encoder endEncoding];
    }

    void bindTerrain(Encoder encoder) const {
        constants<MTLRenderStageMesh>(environment, 5);
        if (features & cloudShadows) bindTexture<MTLRenderStageMesh>(encoder, atlas.shade ?: scene.clouds, 8);
        if (features & terrainShadows) bindTexture<MTLRenderStageMesh>(encoder, mountains.depth ?: blankDepth, 16);
    }

    id<MTLIntersectionFunctionTable> intersections(Pipeline state, uint index) const {
        if (bound != scene.bases) {
            tables = {};
            bound = scene.bases;
        }
        auto &table = tables[index];
        if (!table) table = fragmentIntersections(state, index < Radiance::traceCount || index == lampSlot ? @"lightFoliage" : @"foliage",
                                                  scene.bases, scene.mask);
        return table;
    }

    void water(Encoder encoder, const View &view) const {
        if (!scene.batches[2]) return;
        bool wet = environment.settings.x != 0.f;
        const auto &pass = waterPass[wet];
        auto eachRun = [&](auto draw) {
            size_t first = 0;
            for (auto run : scene.transparent) {
                draw(run, first);
                first += run.count;
            }
            assert(first * sizeof(uint64_t) == scene.batches[2].length);
        };
        constants<MTLRenderStageFragment>(view);
        constants<MTLRenderStageFragment>(environment, 5);
        bindTexture(encoder, color, 14);
        atlas.bind(encoder, scene.clouds);
        if (lightmap) bindTexture(encoder, lightmap, 4);
        constants<MTLRenderStageFragment>(waterHistory.turns, 2);
        if ((features & waterOptics) && guides.albedo) bindTexture(encoder, guides.albedo, 10);
        bindTexture(encoder, shadows.depth, 5);
        bindTexture(encoder, scene.blueNoise, 17);
        if (waterHistory.turns.count > 1) {
            const auto &last = waterHistory.previous();
            bindTexture(encoder, last.color, 2);
            if (waterHistory.parted) bindTexture(encoder, last.note, 9);
            bool shaded = waterHistory.parted && pass.repeated[2] && models.active && (models.channels & Models::cast);
            auto repeated = pass.repeated[waterHistory.parted + shaded];
            if (shaded) {
                bindBuffer<MTLRenderStageFragment>(models.active->bounds, 10);
                bindTexture(encoder, models.outline, 15);
            }
            if (!pass.tinted) layer(encoder, view, 2, repeated);
            else eachRun([&](auto run, size_t first) {
                if (!run.water) layer(encoder, view, 2, repeated, first, run.count);
            });
        }
        bindTexture(encoder, scene.waves, 1);
        if (features & interactiveWater) {
            constants<MTLRenderStageFragment>(motion, 11);
            bindTexture(encoder, field.roof, 13);
        }
        if (panorama) bindTexture(encoder, panorama, 6);
        if (!scene.world) return layer(encoder, view, 2, pass.raster);

        bindBuffer<MTLRenderStageFragment>(scene.bases, 3);
        bool actors = pass.mixed[1] && models.active && (!wet || (features & waterOptics));
        eachRun([&](auto run, size_t first) {
            if (run.water && pass.tinted) layer(encoder, view, 2, pass.tinted, first, run.count);
            auto state = run.water ? pass.clear[actors] : pass.mixed[actors];
            uint slot = Radiance::traceCount + 4u * wet + 2u * run.water + actors;
            bindTracing(MTLRenderStageFragment, scene.world, scene.mask, intersections(state, slot));
            if (actors) models.bind(encoder, state, run.water ? 2 : 1);
            layer(encoder, view, 2, state, first, run.count);
        });
    }

    void layer(Encoder encoder, const View &view, uint index, Pipeline state, size_t first = 0, size_t count = SIZE_MAX) const {
        Buffer batches = scene.batches[index];
        if (!batches) return;
        size_t total = batches.length / sizeof(uint64_t);
        if (first >= total || !count) return;
        count = std::min(count, total - first);
        [encoder setFrontFacingWinding:MTLWindingClockwise];
        [encoder setCullMode:MTLCullModeBack];
        [encoder setDepthStencilState:test];
        pipeline(encoder, state);
        constants<MTLRenderStageObject>(view);
        hold(batches);
        bindBuffer<MTLRenderStageObject>(batches, 1, first * sizeof(uint64_t));
        constants<MTLRenderStageMesh>(view);
        bindTexture(encoder, scene.atlas, 0);
        drawMeshes(encoder, count);
    }

    void traceLights(Command command, const View &view, uint quality) {
        bool beam = environment.casts();
        // The rays only reach that far.
        bool cast = (models.channels & Models::cast) && beam && scene.clearance(view.eyeTime.xyz) < 48.f;
        bool moving = simd_any(view.eyeTime.xyz != radiance.eye);
        radiance.eye = view.eyeTime.xyz;
        bool actors = (cast && !moving) || ((models.channels & Models::local) && environment.localRange > 0.f);
        float sunRange = cast ? 48.f : (beam && (features & (rayShadows | indirectLight)) ? 24.f : 0.f);
        float range = std::max(environment.localRange, sunRange);
        if (features & bounceVolume) range = std::max(range, 24.f);
        if (features & glossySurfaces) range = std::max(range, 40.f);
        radiance.active = scene.world && (range > 0.f || (radiance.shadowing && field.sourced()));
        if (!radiance.active) {
            radiance.valid = false;
            return;
        }
        auto slot = Radiance::traceIndex(actors, environment.localRange > 0.f);
        auto state = radiance.tracing[slot];
        auto &cache = radiance.cache;
        if (cache.lighting || cache.lampPipeline)
            cache.prepare(command, scene, view, field, environment, shadows.depth, shadowReady, lightmap,
                          cache.lampPipeline && lights.count ? intersections(cache.lampPipeline, lampSlot) : nil, lights, cadence.now);
        radiance.trace(command, scene, view, environment, lights, quality, depth, shadows.depth, lightmap,
                       state, intersections(state, slot), range, actors ? &models : nullptr, moving, cadence, busy, field, guides, motion);
        busy |= radiance.traced == cadence.now;
        if (cast && radiance.walking) radiance.cast(command, view, environment, depth, shadows.depth, models, guides);
        if (radiance.mirrorDue(cadence)) {
            bool reflected = models.channels & 1u;
            radiance.reflect(command, scene, view, environment, color, depth, lightmap,
                             intersections(radiance.mirrors[reflected], mirrorSlot + reflected), reflected ? &models : nullptr, guides);
        }
    }

    // The local lighting and the water. Both read the opaque scene, so they go to another image, starting with a lit copy.
    void translucent(Encoder encoder, const View &view, Texture source, bool copy) const {
        bindTexture(encoder, source, 3);
        if (copy) {
            if (radiance.active) radiance.apply(encoder, view, environment, guides, field, volume);
            else pipeline(encoder, copyScene);
            bindTexture(encoder, color, 0);
            hold(writeAll);
            [encoder setDepthStencilState:writeAll];
            drawScreen(encoder);
        }
        water(encoder, view);
    }

    Pipeline terrainCopy(bool local, bool materials) {
        materials = materials && (local || (features & guideMask));
        auto &state = restoreTerrain[uint(local) | (uint(materials) << 1)];
        if (!state) {
            uint opts = (features & guideMask) | (local ? dynamicLights : 0u);
            auto desc = screenDescriptor(shader(@"restoreTerrain", surfaceOptions(false, materials ? opts : 0u)));
            guideFormats(desc.colorAttachments, opts, materials);
            state = renderPipeline(desc);
        }
        return state;
    }

    void landscape(Encoder encoder, const View &view, Landscape::Part part) const {
        bindTerrain(encoder);
        constants<MTLRenderStageFragment>(view);
        constants<MTLRenderStageFragment>(environment, 5);
        bindTexture(encoder, shadows.depth, 3);
        bindTexture(encoder, lightmap, 4);
        bindTexture(encoder, scene.blueNoise, 17);
        if (features & coloredBlocks) field.bind(encoder);
        if (mapsBound) {
            bindTexture(encoder, normals, 9);
            bindTexture(encoder, specular ?: scene.atlas, 10);
        }
        if (features & (wetGround | waterOptics)) bindTexture(encoder, field.roof ?: lightmap, 13);
        if (features & wetGround) bindTexture(encoder, scene.clouds, 15);
        if (features & waterOptics) {
            bindTexture(encoder, field.cells ?: volume, 12);
            bindTexture(encoder, scene.waves, 1);
            if (features & interactiveWater) constants<MTLRenderStageFragment>(motion, 11);
        }
        const auto &land = environment.localRange > 0.f ? localTerrain : terrain;
        bool plain = environment.weather.y <= 0.f && environment.settings.x == 0.f && !(environment.surface.z & Field::glass);
        // A lamp may shine beyond wind range.
        bool split = environment.localRange <= float(Landscape::windRange);
        for (uint index = 0; index < 2; ++index) {
            auto [reached, outside] = scene.divide(index, view.eyeTime.xyz, Landscape::windRange);
            auto selected = split ? Landscape::Part(part & Landscape::nearby) : part;
            if (selected) {
                constants<MTLRenderStageObject>(selected, 2);
                layer(encoder, view, index, (plain ? land.plain : land.nearby)[index], 0, split ? reached : SIZE_MAX);
            }
            if (!split || !(part & Landscape::remote)) continue;
            if (!index) constants<MTLRenderStageFragment>(FaceLight(environment), 6);
            constants<MTLRenderStageObject>(Landscape::remote, 2);
            layer(encoder, view, index, land.remote[index], outside);
        }
        if (!(part & Landscape::remote)) return;
        bool localSky = environment.localRange > 0.f;
        pipeline(encoder, environment.haze.w ? (localSky ? localBackground : background)
                                             : (localSky ? localDimensionBackground : dimensionBackground));
        constants<MTLRenderStageVertex>(view);
        if (panorama) bindTexture(encoder, panorama, 6);
        hold(skyTest);
        [encoder setDepthStencilState:skyTest];
        [encoder setCullMode:MTLCullModeNone];
        drawScreen(encoder);
    }

    void resolveWorld(Command command, Texture source, Texture output, Texture depthMap, const View &view, bool temporal) {
        post->finish(command, source, output, depthMap, view, environment, temporal, grading,
                     cloudRange, cloudNoise ?: scene.clouds, volume, shadows.depth, mountains.depth, atlas.shade,
                     field, lights, radiance.cache.lamps, atmosphere.transmission, scene.blueNoise, cadence, busy, scene.clearance(view.eyeTime.xyz));
    }
};

#include "game/runtime.hpp"
