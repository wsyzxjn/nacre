#import <Foundation/Foundation.h>
#import <Metal/Metal.h>
#import <MetalKit/MetalKit.h>
#import <MetalFX/MetalFX.h>
#import <simd/simd.h>
#include <algorithm>
#include <array>
#include <cassert>
#include <cmath>
#include <cstdio>
#include <map>
#include <memory>
#include <span>
#include <stdexcept>
#include <vector>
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
static constexpr uint waterLighting = cloudShadows | cloudReflections | interactiveWater | waterOptics | scatteringSky | softWater | otherWorld | submergedView;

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

static id<MTLComputePipelineState> computePipeline(NSString *name, MTLFunctionConstantValues *options = nil,
                                                   NSArray<MTL4FunctionDescriptor *> *functions = nil) {
    auto descriptor = [MTL4ComputePipelineDescriptor new];
    descriptor.computeFunctionDescriptor = shader(name, options);
    if (functions) {
        auto linking = [MTL4StaticLinkingDescriptor new];
        linking.functionDescriptors = functions;
        descriptor.staticLinkingDescriptor = linking;
    }
    NSError *error = nil;
    auto state = [nacre_compiler() newComputePipelineStateWithDescriptor:descriptor compilerTaskOptions:nil error:&error];
    check(state, error);
    return state;
}

#include "scene.hpp"
#include "stream.hpp"

static id<MTLIntersectionFunctionTable> lightIntersections(id<MTLComputePipelineState> pipeline, const Scene &scene) {
    return intersectionTable([pipeline newIntersectionFunctionTableWithDescriptor:singleFunction()],
                             [pipeline functionHandleWithName:@"lightFoliage"], scene.bases, scene.mask);
}

static Pipeline terrainPipeline(NSString *name, uint flags = 0, bool rays = false, uint rate = 0,
                                bool sky = false, bool models = false, bool waterOnly = false, bool masked = false) {
    auto objectOptions = [MTLFunctionConstantValues new];
    bool solidCaster = [name isEqualToString:@"shadowSolid"];
    [objectOptions setConstantValue:&solidCaster type:MTLDataTypeBool atIndex:9];
    bool mainTerrain = [name isEqualToString:@"opaque"];
    [objectOptions setConstantValue:&mainTerrain type:MTLDataTypeBool atIndex:4];
    bool lake = [name isEqualToString:@"lake"];
    bool shadow = [name hasPrefix:@"shadow"];
    auto meshOptions = [MTLFunctionConstantValues new];
    [meshOptions setConstantValue:&shadow type:MTLDataTypeBool atIndex:3];
    uint meshMask = flags & (cloudShadows | surfaceMaps | (lake ? softWater : 0u));
    [meshOptions setConstantValue:&meshMask type:MTLDataTypeUInt atIndex:7];
    auto desc = meshDescriptor(shader(@"dispatchTerrain", objectOptions), shader(@"emitTerrain", meshOptions));
    if (lake) {
        auto constants = surfaceOptions(sky, flags & waterLighting);
        [constants setConstantValue:&rays type:MTLDataTypeBool atIndex:0];
        [constants setConstantValue:&rate type:MTLDataTypeUInt atIndex:2];
        [constants setConstantValue:&models type:MTLDataTypeBool atIndex:8];
        [constants setConstantValue:&waterOnly type:MTLDataTypeBool atIndex:10];
        if (rays) desc.fragmentStaticLinkingDescriptor.functionDescriptors = models
                ? @[shader(@"foliage"), shader(@"modelCutout")] : @[shader(@"foliage")];
        desc.fragmentFunctionDescriptor = shader(name, constants);
    } else if (!shadow) {
        auto constants = surfaceOptions(false, flags & terrainLighting);
        [constants setConstantValue:&masked type:MTLDataTypeBool atIndex:1];
        desc.fragmentFunctionDescriptor = shader(name, constants);
        guideFormats(desc.colorAttachments, flags);
    } else if (!solidCaster) {
        desc.fragmentFunctionDescriptor = shader(name);
    }
    if (!shadow) desc.colorAttachments[0].pixelFormat = colorFormat;
    return renderPipeline(desc);
}

static std::array<Pipeline, 2> landPipelines(uint flags) {
    return {terrainPipeline(@"opaque", flags), terrainPipeline(@"opaque", flags, false, 0, false, false, false, true)};
}

static Texture target(MTLPixelFormat format, uint width, uint height) {
    auto desc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:format width:width height:height mipmapped:NO];
    desc.storageMode = MTLStorageModePrivate;
    desc.usage = MTLTextureUsageRenderTarget | MTLTextureUsageShaderRead;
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

#include "models.hpp"
#include "field.hpp"
#include "probes.hpp"
#include "atmosphere.hpp"
#include "post.hpp"
#include "denoise.hpp"
#include "radiance.hpp"
#include "clouds.hpp"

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
    Texture color, depth, refraction;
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
    std::array<Pipeline, 2> terrain = {}, localTerrain = {};
    struct Water {
        Pipeline raster;
        std::array<Pipeline, 2> mixed = {}, clear = {};
    };
    std::array<Water, 2> waterPass = {};
    static constexpr uint lampSlot = Radiance::traceCount + 8; // above/below, mixed/pure water, with/without models
    static constexpr uint mirrorSlot = lampSlot + 1;       // reflections also hit the glass and grass that lamp rays skip
    mutable std::array<id<MTLIntersectionFunctionTable>, mirrorSlot + Radiance::traceCount> tables = {};
    mutable Buffer bound;
    Models models;
    LocalLights lights;
    LightField field;
    Guides guides;
    Motion motion = {};
    uint features = 0;
    bool mapsBound = false;
    Radiance radiance;
    CloudAtlas atlas;
    Atmosphere atmosphere;
    Pipeline background, dimensionBackground, localBackground, localDimensionBackground, seed, snapshot;
    std::array<Pipeline, 4> restoreTerrain = {};
    id<MTLDepthStencilState> test, skyTest, writeAll;

    void configure(uint quality, uint flags) {
        waterPass = {};
        tables = {};
        bound = nil;
        auto desc = [MTL4RenderPipelineDescriptor new];
        desc.vertexFunctionDescriptor = shader(@"background");
        desc.fragmentFunctionDescriptor = shader(@"atmosphere", textureOptions(panorama != nil));
        desc.colorAttachments[0].pixelFormat = colorFormat;
        guideFormats(desc.colorAttachments, flags & ~dynamicLights, false);
        background = renderPipeline(desc);
        desc.fragmentFunctionDescriptor = shader(@"dimensionSky");
        dimensionBackground = renderPipeline(desc);
        desc.colorAttachments[3].pixelFormat = receiverFormat(flags);
        localDimensionBackground = renderPipeline(desc);
        desc.fragmentFunctionDescriptor = shader(@"atmosphere", textureOptions(panorama != nil));
        localBackground = renderPipeline(desc);
        restoreTerrain = {};
        constexpr uint sizes[] = {1536, 2048, 3072, 4096};
        uint size = sizes[quality];
        if (shadows.depth.width != size) {
            shadows.depth = target(MTLPixelFormatDepth16Unorm, size, size);
            shadowReady = false;
        }
    }

    void configureFeatures(uint flags, uint rate) {
        if (!(flags & detailMaterials)) normals = specular = nil;
        bool wantMaps = (flags & detailMaterials) && (normals != nil);
        uint terrainFlags = (flags & ~surfaceMaps) | (wantMaps ? surfaceMaps : 0u);
        bool surfaceChanged = ((features ^ flags) & (terrainLighting & ~(dynamicLights | surfaceMaps))) || (mapsBound != wantMaps);
        if (!terrain[0] || surfaceChanged) {
            terrain = landPipelines(terrainFlags & ~dynamicLights);
        }
        if (!(flags & dynamicLights)) {
            localTerrain = {};
        } else if (!localTerrain[0] || surfaceChanged) {
            localTerrain = landPipelines(terrainFlags);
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
            if (selection) selection |= mask & (waterOptics | otherWorld);
            return selection & bounceVolume ? selection | indirectLight : selection;
        };
        uint selected = lighting(flags);
        if (lighting(features) != selected) radiance.configure(selected);
        if ((flags & waterOptics) && !snapshot) {
            auto desc = screenDescriptor(shader(@"snapshotDepth"));
            desc.colorAttachments[1].pixelFormat = colorFormat;
            snapshot = renderPipeline(desc);
        }
        if (!(flags & waterOptics)) {
            refraction = nil;
            snapshot = nil;
        }
        radiance.valid = false;
        if (!(flags & Models::features)) models = {};
        // Specialize both sides of the surface up front. Entering water
        // should select a pipeline without waiting for a compile.
        for (uint wet = 0; wet < waterPass.size(); ++wet) {
            auto &pass = waterPass[wet];
            uint options = flags | (wet ? submergedView : 0u);
            if (!pass.raster) pass.raster = terrainPipeline(@"lake", options, false, 0, panorama != nil);
            for (uint actors : {0u, 1u}) {
                if (actors && !(flags & Models::features)) {
                    pass.mixed[actors] = pass.clear[actors] = nil;
                } else if (!pass.mixed[actors]) {
                    pass.mixed[actors] = terrainPipeline(@"lake", options, true, rate, panorama != nil, actors);
                    pass.clear[actors] = terrainPipeline(@"lake", options, true, rate, panorama != nil, actors, true);
                }
            }
        }
        features = flags;
    }

    explicit Renderer(const Scene &scene) : scene(scene) {
        casters = {terrainPipeline(@"shadowSolid"), terrainPipeline(@"shadowCutout")};
        auto desc = screenDescriptor(shader(@"seedDepth"));
        desc.colorAttachments[0].writeMask = MTLColorWriteMaskNone;
        seed = renderPipeline(desc);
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
            if (features & (coloredBlocks | bounceVolume)) field.prepare(command, features & blockShadows);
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
        if (!changed && shadowReady && simd_length_squared(view.eyeTime.xyz - shadows.eye.xyz) < 16.f &&
            simd_length_squared(lastSun - light.sun.xyz) < 1.e-6f && std::abs(shadows.eye.w - view.eyeTime.w) < 0.05f) {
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
        shadowDrawn = true;
        ++shadowUpdates;
        auto pass = renderPass();
        depthTarget(pass, shadows.depth, MTLLoadActionClear);
        auto encoder = renderEncoder(command, pass, true);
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
        if (features & cloudShadows) {
            constants<MTLRenderStageMesh>(environment, 5);
            bindTexture<MTLRenderStageMesh>(encoder, atlas.shade ?: scene.clouds, 8);
        }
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
        constants<MTLRenderStageFragment>(view);
        bindTexture(encoder, scene.waves, 1);
        constants<MTLRenderStageFragment>(environment, 5);
        bindTexture(encoder, atlas.layers ?: scene.clouds, 7);
        if (features & interactiveWater) {
            constants<MTLRenderStageFragment>(motion, 11);
            bindTexture(encoder, field.roof, 13);
        }
        if (features & waterOptics) bindTexture(encoder, refraction, 14);
        if (panorama) bindTexture(encoder, panorama, 6);
        if (lightmap) bindTexture(encoder, lightmap, 4);
        bindTexture(encoder, shadows.depth, 5);
        bindTexture(encoder, scene.blueNoise, 17);
        bool wet = environment.settings.x != 0.f;
        const auto &pass = waterPass[wet];
        if (!scene.world) return layer(encoder, view, 2, pass.raster);

        bindBuffer<MTLRenderStageFragment>(scene.bases, 3);
        bool actors = pass.mixed[1] && models.active && (!wet || (features & waterOptics));
        size_t first = 0;
        for (auto run : scene.transparent) {
            auto state = run.water ? pass.clear[actors] : pass.mixed[actors];
            uint slot = Radiance::traceCount + 4u * wet + 2u * run.water + actors;
            bindTracing(MTLRenderStageFragment, scene.world, scene.mask, intersections(state, slot));
            if (actors) models.bind(state, run.water ? 2 : 1);
            layer(encoder, view, 2, state, first, run.count);
            first += run.count;
        }
        assert(first * sizeof(uint64_t) == scene.batches[2].length);
    }

    void layer(Encoder encoder, const View &view, uint index, Pipeline state, size_t first = 0, size_t count = 0) const {
        Buffer batches = scene.batches[index];
        if (!batches) return;
        [encoder setFrontFacingWinding:MTLWindingClockwise];
        [encoder setCullMode:MTLCullModeBack];
        [encoder setDepthStencilState:test];
        pipeline(encoder, state);
        constants<MTLRenderStageObject>(view);
        hold(batches);
        bindBuffer<MTLRenderStageObject>(batches, 1, first * sizeof(uint64_t));
        constants<MTLRenderStageMesh>(view);
        bindTexture(encoder, scene.atlas, 0);
        drawMeshes(encoder, count ?: batches.length / sizeof(uint64_t));
    }

    void traceLights(Command command, const View &view, uint quality, bool refresh) {
        bool daylight = environment.sunlight.w > 0.01f && environment.sun.y > 0.015f && environment.settings.y > 0;
        bool moonlit = environment.moonlight.w > 0.01f && environment.sun.y < -0.015f && environment.settings.y > 0;
        bool cast = (models.channels & Models::cast) && (daylight || moonlit);
        bool actors = cast || ((models.channels & 1u) && (features & glossySurfaces))
                           || ((models.channels & Models::local) && environment.localRange > 0.f);
        float sunRange = cast ? 48.f : ((daylight || moonlit) && (features & (rayShadows | indirectLight)) ? 24.f : 0.f);
        float range = std::max(environment.localRange, sunRange);
        if ((features & bounceVolume) || (radiance.shadowing && field.listed())) range = std::max(range, 24.f);
        if (features & glossySurfaces) range = std::max(range, 40.f);
        radiance.active = scene.world && range > 0.f;
        if (!radiance.active) {
            radiance.valid = false;
            return;
        }
        auto slot = Radiance::traceIndex(actors, environment.localRange > 0.f);
        auto state = radiance.tracing[slot];
        auto &cache = radiance.cache;
        if (cache.lighting || cache.lampPipeline)
            cache.prepare(command, scene, view, field, environment, shadows.depth, shadowReady, lightmap,
                          cache.lampPipeline && lights.count ? intersections(cache.lampPipeline, lampSlot) : nil, lights);
        radiance.trace(command, scene, view, environment, lights, quality, color, depth, shadows.depth, lightmap,
                       state, intersections(state, slot),
                       features & glossySurfaces ? intersections(state, mirrorSlot + slot) : nil, range, actors ? &models : nullptr, refresh, shadowDrawn, field, guides, motion);
    }

    void prepareRefraction(Command command, const View &view, Texture destination) {
        if (refraction.width != width || refraction.height != height)
            refraction = target(colorFormat, width, height);
        auto pass = colorPass({color, refraction});
        pass.colorAttachments[0].loadAction = MTLLoadActionLoad;
        depthTarget(pass, destination, MTLLoadActionDontCare);
        auto encoder = renderEncoder(command, pass, false);
        encoder.label = @"Nacre lit refraction";
        bindTexture(encoder, depth, 3);
        if (radiance.active) radiance.apply(encoder, view, environment, guides, field, volume, true);
        else pipeline(encoder, snapshot);
        hold(writeAll);
        [encoder setDepthStencilState:writeAll];
        finishScreen(encoder);
    }

    void translucent(Encoder encoder, const View &view, Texture source) const {
        bindTexture(encoder, source, 3);
        if (radiance.active || !environment.settings.x) {
            if (radiance.active) radiance.apply(encoder, view, environment, guides, field, volume, false);
            else pipeline(encoder, seed);
            [encoder setDepthStencilState:test];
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
        constants<MTLRenderStageObject>(part, 2);
        bindTexture(encoder, shadows.depth, 3);
        bindTexture(encoder, lightmap, 4);
        bindTexture(encoder, scene.blueNoise, 17);
        if (features & terrainShadows) bindTexture(encoder, mountains.depth ?: shadows.depth, 16);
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
        for (uint index = 0; index < 2; ++index)
            layer(encoder, view, index, environment.localRange > 0.f ? localTerrain[index] : terrain[index]);
        if (part == Landscape::foreground || part == Landscape::animated) return;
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
                     field, lights, radiance.cache.lamps, atmosphere.transmission, scene.blueNoise);
    }
};

#include "game/runtime.hpp"
