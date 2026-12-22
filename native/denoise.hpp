#pragma once

struct Motion {
    uint count;
    float jitterX, jitterY, inverseTicks;
    struct Object { simd_float4 position, change; } objects[32];
    simd_float4x4 worldToView, viewToClip;
    simd_float4 weather;
    simd_float4 climate;
    simd_float4 waterTint;
};
static_assert(sizeof(Motion) == 1216);

struct Guides {
    Texture geometry, albedo, receiver;

    void bind(Encoder encoder) const {
        bindTexture(encoder, geometry, 9);
        bindTexture(encoder, albedo, 10);
    }

    void prepare(Texture color, uint flags, bool needReceiver) {
        if (!(flags & guideMask)) {
            geometry = albedo = nil;
        } else if (geometry.width != color.width || geometry.height != color.height) {
            geometry = target(MTLPixelFormatRGBA16Float, color.width, color.height);
            albedo = target(MTLPixelFormatRGBA8Unorm, color.width, color.height);
        }
        if (!(flags & dynamicLights)) {
            receiver = nil;
        } else if (needReceiver && (receiver.width != color.width || receiver.height != color.height ||
                                    receiver.pixelFormat != receiverFormat(flags))) {
            receiver = target(receiverFormat(flags), color.width, color.height);
        }
    }
};

struct RayDenoiser {
    id<MTL4FXTemporalDenoisedScaler> scaler;
    ComputePipeline prepare;
    Texture color, depth, velocity, normal, diffuse, specular, roughness, output;
    simd_float2 jitter = {};
    uint frames = 0;
    uint flags = 0;

    explicit RayDenoiser(uint effects = 0) : flags(effects) {}

    void resize(Texture samples) {
        auto descriptor = [MTLFXTemporalDenoisedScalerDescriptor new];
        descriptor.inputWidth = samples.width;
        descriptor.inputHeight = samples.height;
        descriptor.outputWidth = samples.width;
        descriptor.outputHeight = samples.height;
        descriptor.colorTextureFormat = MTLPixelFormatRGBA16Float;
        descriptor.depthTextureFormat = MTLPixelFormatR32Float;
        descriptor.motionTextureFormat = MTLPixelFormatRG16Float;
        descriptor.normalTextureFormat = MTLPixelFormatRGBA16Float;
        descriptor.diffuseAlbedoTextureFormat = MTLPixelFormatRGBA8Unorm;
        descriptor.specularAlbedoTextureFormat = MTLPixelFormatRGBA8Unorm;
        descriptor.roughnessTextureFormat = MTLPixelFormatR8Unorm;
        descriptor.outputTextureFormat = MTLPixelFormatRGBA16Float;
        descriptor.autoExposureEnabled = YES;
        scaler = [descriptor newTemporalDenoisedScalerWithDevice:device compiler:nacre_compiler()];
        if (!scaler) throw std::runtime_error("Cannot create Metal 4 FX ray denoiser");
        if (!prepare) prepare = computePipeline(@"lightingGuides", surfaceOptions(false, flags));
        color = computeImage(scaler.colorTextureFormat, samples.width, samples.height, scaler.colorTextureUsage);
        depth = computeImage(scaler.depthTextureFormat, samples.width, samples.height, scaler.depthTextureUsage);
        velocity = computeImage(scaler.motionTextureFormat, samples.width, samples.height, scaler.motionTextureUsage);
        normal = computeImage(scaler.normalTextureFormat, samples.width, samples.height, scaler.normalTextureUsage);
        diffuse = computeImage(scaler.diffuseAlbedoTextureFormat, samples.width, samples.height, scaler.diffuseAlbedoTextureUsage);
        specular = computeImage(scaler.specularAlbedoTextureFormat, samples.width, samples.height, scaler.specularAlbedoTextureUsage);
        roughness = computeImage(scaler.roughnessTextureFormat, samples.width, samples.height, scaler.roughnessTextureUsage);
        output = computeImage(scaler.outputTextureFormat, samples.width, samples.height, scaler.outputTextureUsage);
        fprintf(stderr, "NACRE_DENOISE %lux%lu -> %lux%lu Metal4FX\n", samples.width, samples.height, output.width, output.height);
        frames = 0;
    }

    void run(Command command, const View &view, const View &last, bool reuse, const Guides &guides,
             const Motion &movement, Texture samples, Texture sceneDepth) {
        if (color.width != samples.width || color.height != samples.height) resize(samples);
        auto encoder = computePass(command, @"Nacre MetalFX lighting guides");
        hold(scaler);
        resident(output);
        bindCompute({samples, sceneDepth, guides.geometry, guides.albedo, color, depth, velocity, normal, diffuse, specular, roughness});
        constants<computeStage>(view);
        constants<computeStage>(reuse ? last : view, 1);
        constants<computeStage>(movement, 2);
        constants<computeStage>(jitter, 3);
        pipeline(encoder, prepare);
        [encoder dispatchThreads:MTLSizeMake(samples.width, samples.height, 1) threadsPerThreadgroup:MTLSizeMake(16, 8, 1)];
        finishCompute(encoder, MTLStageAll);
        scaler.colorTexture = color;
        scaler.depthTexture = depth;
        scaler.motionTexture = velocity;
        scaler.normalTexture = normal;
        scaler.diffuseAlbedoTexture = diffuse;
        scaler.specularAlbedoTexture = specular;
        scaler.roughnessTexture = roughness;
        scaler.outputTexture = output;
        scaler.motionVectorScaleX = 1.f;
        scaler.motionVectorScaleY = 1.f;
        scaler.preExposure = 1.f;
        scaler.depthReversed = YES;
        scaler.shouldResetHistory = !reuse || !frames;
        scaler.worldToViewMatrix = movement.worldToView;
        auto projection = movement.viewToClip;
        for (auto &column : projection.columns) column.y = -column.y;
        scaler.viewToClipMatrix = projection;
        jitter = {movement.jitterX, movement.jitterY};
        scaler.jitterOffsetX = jitter.x * 0.5f * samples.width;
        scaler.jitterOffsetY = jitter.y * 0.5f * samples.height;
        nacre_fence(command);
        [scaler encodeToCommandBuffer:command];
        nacre_fence(command);
        ++frames;
    }
};
