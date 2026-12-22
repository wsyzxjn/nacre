#pragma once
namespace metal {
struct Size {
    NSUInteger w = 0, h = 0;
    bool operator==(const Size&) const = default;
    static Size of(Texture t) { return {t.width, t.height}; }
};

struct ScaleKey {
    Size input, output;
    MTLPixelFormat color = MTLPixelFormatInvalid;
    bool mask = false;
    bool dynamic = false;
    bool operator==(const ScaleKey&) const = default;
};

inline bool fits(Texture t, Size size, MTLPixelFormat format, MTLTextureUsage usage) {
    return t && size == Size::of(t) && format == t.pixelFormat && (t.usage & usage) == usage;
}

inline void ensure(Texture __strong& t, Size size, MTLPixelFormat format, MTLTextureUsage usage) {
    if (!fits(t, size, format, usage)) t = target(gpu->device, format, size.w, size.h, usage);
}

static void drawTo(Render pass, State pipeline, Texture source = nil, Texture second = nil,
                   const void* uniform = nullptr, size_t length = 0) {
    auto args = gpu->auxiliary;
    auto bind = [&](Texture t, int slot) {
        if (!t) return;
        gpu->image(pass, t, MTLStageFragment, true, false);
        [args setTexture:t.gpuResourceID atIndex:slot];
    };
    bind(source, 0);
    bind(second, 1);
    if (uniform) [args setAddress:gpu->bytes(uniform, length) atIndex:0];
    gpu->active->keep(pipeline);
    [pass setRenderPipelineState:pipeline];
    [pass setArgumentTable:args atStages:stages];
    [pass setTriangleFillMode:MTLTriangleFillModeFill];
    [pass setCullMode:MTLCullModeNone];
    [pass drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
}

static void overlay(Texture image, State pipeline, Texture world = nil, Texture ui = nil) {
    Targets t;
    t.colors[0] = Surface(image, MTLLoadActionLoad);
    auto pass = gpu->passes->start(t, MTLScissorRect{0,0,image.width,image.height}, @"Scene coverage", false);
    drawTo(pass, pipeline, world, ui);
    gpu->passes->recording = false;
}

struct Motion {
    Size extent;
    Texture depth, vectors, reactive;
    ComputeState world, hand;
    std::array<float,36> transform{};

    void allocate(Size size, id<MTL4FXTemporalScaler> scaler) {
        auto write = MTLTextureUsageShaderWrite;
        ensure(depth, size, MTLPixelFormatR32Float, write | scaler.depthTextureUsage);
        ensure(vectors, size, MTLPixelFormatRG16Float, write | scaler.motionTextureUsage);
        MTLTextureUsage mask = write;
        if (scaler && scaler.reactiveMaskTextureFormat == MTLPixelFormatR8Unorm) {
#if defined(__MAC_27_0)
            if (@available(macOS 27, *)) mask |= scaler.reactiveMaskTextureUsage;
            else
#endif
            {
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wdeprecated-declarations"
                mask |= scaler.reactiveTextureUsage;
#pragma clang diagnostic pop
            }
        }
        ensure(reactive, size, MTLPixelFormatR8Unorm, mask);
    }

    void dispatch(Texture z, Texture scene = nil) {
        if (!z || Size::of(z) != extent) return;
        gpu->outside();
        auto& kernel = scene ? world : hand;
        if (!kernel) kernel = gpu->shaders.compute(scene ? @"cameraMotion" : @"foregroundMotion");
        gpu->deps.begin();
        auto encoder = [gpu->commands() computeCommandEncoder];
        auto table = gpu->auxiliary;
        encoder.label = scene ? @"Camera motion" : @"First person motion";
        auto bind = [&](int index, Texture texture, bool writing) {
            gpu->image(encoder, texture, MTLStageDispatch, !writing, writing);
            [table setTexture:texture.gpuResourceID atIndex:index];
        };
        bind(0, z, false);
        if (scene) {
            bind(1, scene, false);
            [table setAddress:gpu->bytes(transform.data(), sizeof(transform)) atIndex:0];
        }
        bind(2, vectors, true);
        bind(3, depth, true);
        bind(4, reactive, true);
        gpu->active->keep(kernel);
        [encoder setComputePipelineState:kernel];
        [encoder setArgumentTable:table];
        [encoder dispatchThreads:MTLSizeMake(extent.w, extent.h, 1) threadsPerThreadgroup:MTLSizeMake(16, 8, 1)];
        [encoder endEncoding];
    }
};

static void encodeEffect(id effect, std::initializer_list<Texture> textures, auto encode) {
    gpu->outside();
    auto cb = gpu->commands();
    auto& frame = gpu->frame();
    frame.keep(effect);
    for (Texture texture : textures) frame.image(texture);
    gpu->fence();
    encode(cb);
    gpu->fence();
}

struct Reconstruction {
    ScaleKey key;
    id<MTL4FXTemporalScaler> scaler;
    Texture color, output, exposure;
    bool fresh = true;
    bool fixedOnly = false;

    id<MTL4FXTemporalScaler> create(const ScaleKey& request) {
        auto desc = [MTLFXTemporalScalerDescriptor new];
        desc.inputWidth = request.input.w;
        desc.inputHeight = request.input.h;
        desc.outputWidth = request.output.w;
        desc.outputHeight = request.output.h;
        desc.colorTextureFormat = desc.outputTextureFormat = request.color;
        desc.motionTextureFormat = MTLPixelFormatRG16Float;
        desc.depthTextureFormat = MTLPixelFormatR32Float;
        desc.autoExposureEnabled = NO;
        if (request.dynamic) {
            desc.inputContentPropertiesEnabled = YES;
            desc.inputContentMinScale = std::max(1.f, [MTLFXTemporalScalerDescriptor supportedInputContentMinScaleForDevice:gpu->device]);
            desc.inputContentMaxScale = std::min(2.f, [MTLFXTemporalScalerDescriptor supportedInputContentMaxScaleForDevice:gpu->device]);
        }
        desc.reactiveMaskTextureEnabled = request.mask;
        if (request.mask) desc.reactiveMaskTextureFormat = MTLPixelFormatR8Unorm;
        return [desc newTemporalScalerWithDevice:gpu->device compiler:gpu->shaders.compiler];
    }

    bool prepare(ScaleKey request, Motion& motion) {
        Size actual = request.input;
        if (fixedOnly) request.dynamic = false;
        if (request.dynamic) request.input = request.output;
        if (!(key == request)) {
            key = request;
            fresh = true;
            color = output = nil;
            scaler = create(request);
            if (!scaler && request.mask) {
                request.mask = false;
                scaler = create(request);
            }
            if (!scaler && request.dynamic) {
                fixedOnly = true;
                request.input = actual;
                request.dynamic = false;
                request.mask = key.mask;
                key = request;
                scaler = create(request);
                if (!scaler && request.mask) {
                    request.mask = false;
                    scaler = create(request);
                }
            }
            if (!scaler) {
                NSLog(@"Nacre: Temporal scaler unavailable at %lux%lu", actual.w, actual.h);
                return false;
            }
            if (!exposure) {
                auto desc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatR16Float
                                                                              width:1 height:1 mipmapped:NO];
                desc.storageMode = MTLStorageModeShared;
                desc.usage = MTLTextureUsageShaderRead;
                exposure = checked([gpu->device newTextureWithDescriptor:desc], nil, "MetalFX exposure");
                __fp16 unity = 1;
                [exposure replaceRegion:MTLRegionMake2D(0,0,1,1) mipmapLevel:0 withBytes:&unity bytesPerRow:sizeof(unity)];
            }
            NSLog(@"NACRE_TEMPORAL %lux%lu -> %lux%lu dynamic=%d reactive=%d", request.input.w, request.input.h,
                  request.output.w, request.output.h, request.dynamic, request.mask);
        }
        if (!scaler) return false;
        motion.allocate(key.input, scaler);
        return true;
    }

    Texture resolve(Motion& motion, Texture input, Texture destination, bool reset) {
        if (!fits(input, key.input, key.color, scaler.colorTextureUsage)) {
            ensure(color, key.input, key.color, scaler.colorTextureUsage);
            gpu->transfers->texture(input, color, 0, {}, {}, MTLSizeMake(input.width, input.height, 1));
            input = color;
        }
        if (!fits(destination, key.output, key.color, scaler.outputTextureUsage)) {
            ensure(output, key.output, key.color, scaler.outputTextureUsage);
            destination = output;
        }
        scaler.colorTexture = input;
        scaler.outputTexture = destination;
        scaler.depthTexture = motion.depth;
        scaler.motionTexture = motion.vectors;
        scaler.exposureTexture = exposure;
        scaler.preExposure = 1;
        scaler.inputContentWidth = motion.extent.w;
        scaler.inputContentHeight = motion.extent.h;
        scaler.jitterOffsetX = motion.transform[32];
        scaler.jitterOffsetY = motion.transform[33];
        scaler.motionVectorScaleX = scaler.motionVectorScaleY = 1;
        scaler.depthReversed = YES;
        scaler.reset = reset || fresh;
        if (scaler.reactiveMaskTextureFormat == MTLPixelFormatR8Unorm) scaler.reactiveMaskTexture = motion.reactive;
        encodeEffect(scaler, {input, destination, motion.depth, motion.vectors, exposure, motion.reactive},
                     [&](Command command) { [scaler encodeToCommandBuffer:command]; });
        fresh = false;
        scaler.colorTexture = scaler.outputTexture = scaler.depthTexture = scaler.motionTexture = nil;
        scaler.exposureTexture = nil;
        if (scaler.reactiveMaskTexture) scaler.reactiveMaskTexture = nil;
        return destination;
    }
};

struct Enlargement {
    ScaleKey key;
    id<MTL4FXSpatialScaler> scaler;
    Texture output;

    Texture resolve(Texture input, Texture dest) {
        ScaleKey request{Size::of(input), Size::of(dest), input.pixelFormat};
        if (!(key == request)) {
            key = request;
            auto desc = [MTLFXSpatialScalerDescriptor new];
            desc.inputWidth = input.width;
            desc.inputHeight = input.height;
            desc.outputWidth = dest.width;
            desc.outputHeight = dest.height;
            desc.colorTextureFormat = input.pixelFormat;
            desc.outputTextureFormat = dest.pixelFormat;
            desc.colorProcessingMode = MTLFXSpatialScalerColorProcessingModePerceptual;
            scaler = [desc newSpatialScalerWithDevice:gpu->device compiler:gpu->shaders.compiler];
            if (scaler) ensure(output, request.output, dest.pixelFormat, scaler.outputTextureUsage);
        }
        if (!scaler || (input.usage & scaler.colorTextureUsage) != scaler.colorTextureUsage) return nil;
        scaler.colorTexture = input;
        scaler.outputTexture = output;
        scaler.inputContentWidth = input.width;
        scaler.inputContentHeight = input.height;
        encodeEffect(scaler, {input, output}, [&](Command command) { [scaler encodeToCommandBuffer:command]; });
        scaler.colorTexture = scaler.outputTexture = nil;
        return output;
    }
};
}

#include "frames.hpp"
