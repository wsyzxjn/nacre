#pragma once

struct CloudAtlas {
    Pipeline projection;
    Texture layers, shade, noise;
    simd_float2 slope = {};
    float clear = -1.f;

    void prepare(Command command, const View &view, Lighting &light, Texture pattern, Texture volume,
                 float range, uint flags) {
        light.clouds = simd_make_float4(simd_float2{1.024f, 0.256f} * view.eyeTime.w, 0.f, 0.f);
        light.cloudSlope = {};
        light.cloudDistance = 0;
        if (!(flags & (cloudShadows | cloudReflections)) || !range || !light.look.sky.w || !light.haze.w || light.settings.x) {
            if (!(flags & (cloudShadows | cloudReflections)) && projection) *this = {};
            return;
        }
        bool cast = (flags & cloudShadows) && light.sun.y > 0.05f && light.sunlight.w > 0.01f;
        bool reflect = (flags & cloudReflections) && light.look.water.w > 0.f;
        if (!cast && !reflect) return;
        auto direction = cast ? light.sun.xz / light.sun.y : simd_float2{};
        if (!projection) {
            auto desc = screenDescriptor(shader(@"cloudAtlas"), MTLPixelFormatRGBA8Unorm);
            desc.colorAttachments[1].pixelFormat = MTLPixelFormatR8Unorm;
            projection = renderPipeline(desc);
            layers = target(MTLPixelFormatRGBA8Unorm, 512, 512);
            shade = target(MTLPixelFormatR8Unorm, 512, 512);
        }
        bool refresh = noise != pattern || std::abs(light.sun.w - clear) > 0.012f ||
                       (cast && simd_length_squared(direction - slope) > 0.0004f);
        if (refresh) {
            noise = pattern;
            clear = light.sun.w;
            slope = direction;
            auto encoder = screenPass(command, @"Nacre cloud density", projection, {layers, shade});
            constants<MTLRenderStageFragment>(simd_make_float4(slope, clear, 0.f));
            bindTexture(encoder, pattern, 0);
            bindTexture(encoder, volume, 1);
            finishScreen(encoder);
        }
        light.clouds.z = cast ? 0.28f * light.sunlight.w * simd_smoothstep(0.05f, 0.24f, light.sun.y) : 0.f;
        light.clouds.w = reflect ? range : 0.f;
        light.cloudSlope = direction;
        light.cloudDistance = range;
    }

    void bind(Encoder encoder, Texture noiseTexture) const {
        bindTexture(encoder, layers ?: noiseTexture, 7);
        bindTexture(encoder, shade ?: noiseTexture, 8);
    }
};
