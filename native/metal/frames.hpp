#pragma once
namespace metal {
struct FrameGeneration {
    id<MTL4FXFrameInterpolator> filter;
    ScaleKey key;
    Texture current, previous, ui, captured;
    std::array<float, 5> camera{};
    unsigned history = 0;
    bool queued = false, hdr = false;
    State alpha;
    uint64_t generated = 0, resets = 0;

    void invalidate() {
        history = 0;
        queued = false;
        captured = nil;
    }

    void take(Texture image, Size input, bool cut, bool high) {
        ScaleKey next{input, Size::of(image), image.pixelFormat};
        if (!(next == key)) {
            invalidate();
            key = next;
            auto desc = [MTLFXFrameInterpolatorDescriptor new];
            desc.inputWidth = input.w;
            desc.inputHeight = input.h;
            desc.outputWidth = image.width;
            desc.outputHeight = image.height;
            desc.colorTextureFormat = desc.outputTextureFormat = desc.uiTextureFormat = key.color;
            desc.depthTextureFormat = MTLPixelFormatR32Float;
            desc.motionTextureFormat = MTLPixelFormatRG16Float;
            filter = [desc newFrameInterpolatorWithDevice:gpu->device compiler:gpu->shaders.compiler];
            if (!filter) {
                NSLog(@"Nacre: frame generation unavailable at %lux%lu", image.width,image.height);
                return;
            }
            NSLog(@"NACRE_FRAME_INTERP in=%lux%lu out=%lux%lu", input.w,input.h,image.width,image.height);
            alpha = nil;
        }
        if (!filter) return;
        if (cut || queued) invalidate();
        std::swap(previous,current);
        ensure(current, key.output, key.color, filter.colorTextureUsage);
        gpu->transfers->full(image,current);
        queued = true;
        hdr = high;
    }

    // The output is leased by the display queue. It belongs to a presentation slot,
    // not to either input history surface.
    bool interpolate(Motion& motion, Texture composite, Texture __strong& output) {
        captured = nil;
        if (!queued || !filter || Size::of(composite) != key.output || composite.pixelFormat != key.color) {
            invalidate();
            return false;
        }
        queued = false;
        if (!fits(composite, key.output, key.color, filter.uiTextureUsage)) {
            ensure(ui, key.output, key.color, filter.uiTextureUsage);
            gpu->transfers->full(composite,ui);
            composite = ui;
        }
        auto usage = filter.outputTextureUsage | MTLTextureUsageRenderTarget;
        ensure(output, key.output, key.color, usage);
        filter.depthTexture = motion.depth;
        filter.motionTexture = motion.vectors;
        filter.colorTexture = current;
        filter.prevColorTexture = history ? previous : current;
        filter.uiTexture = composite;
        filter.uiTextureComposited = YES;
        filter.outputTexture = output;
        filter.motionVectorScaleX = filter.motionVectorScaleY = 1.f;
        filter.jitterOffsetX = filter.jitterOffsetY = 0;
        filter.deltaTime = camera[0];
        filter.nearPlane = camera[1];
        filter.farPlane = camera[2];
        filter.fieldOfView = camera[3];
        filter.aspectRatio = camera[4];
        filter.depthReversed = YES;
        filter.shouldResetHistory = !history;
        if (!history) ++resets;
        encodeEffect(filter, {current,previous,composite,output,motion.vectors,motion.depth},
                     [&](Command cb) { [filter encodeToCommandBuffer:cb]; });
        filter.depthTexture = filter.motionTexture = filter.colorTexture = nil;
        filter.prevColorTexture = filter.uiTexture = filter.outputTexture = nil;
        if (history < 2) {
            ++history;
            return false;
        }
        if (hdr) {
            if (!alpha) alpha = fullscreen(@"interpolatedCoverage", key.color, MTLColorWriteMaskAlpha);
            overlay(output, alpha, current, composite);
            gpu->closeRender();
        }
        ++generated;
        captured = output;
        return true;
    }

    bool save(jlong prev, jlong middle, jlong real, jlong scene, Size size, Texture composite) {
        if (!captured || size != key.output || key.color != MTLPixelFormatRGBA8Unorm) return false;
        auto write = [&](Texture from, jlong dst) {
            gpu->transfers->transfer(from,0,0,{},MTLSizeMake(size.w,size.h,1),get<Buffer>(dst),0,size.w*4,false);
        };
        write(previous,prev);
        write(captured,middle);
        write(composite,real);
        write(current,scene);
        return true;
    }
};

struct ScreenEffects {
    enum { Temporal = 1, Interpolate = 2, React = 4, Variable = 8 };
    Motion motion;
    FrameGeneration generation;
    Reconstruction temporal;
    Enlargement spatial;
    std::unordered_map<int,State> stretch;
    std::unordered_map<int,State> markers;
    bool ready = false, patched = false;
    int status = 0;
    Texture composite;

    void prepare(Texture z, Texture scene, Size output, const float* transform, int flags) {
        status = 0;
        ready = patched = false;
        Size input = Size::of(z);
        if (!z || input != Size::of(scene)) return;
        motion.extent = input;
        std::copy_n(transform, motion.transform.size(), motion.transform.begin());
        if (flags & Temporal) {
            ScaleKey request{input, output, scene.pixelFormat, bool(flags & React), bool(flags & Variable)};
            if (temporal.prepare(request, motion)) status |= Temporal;
        }
        if (!(status & Temporal)) {
            if (!(flags & Interpolate)) return;
            motion.allocate(input, nil);
        }
        motion.dispatch(z, scene);
        ready = true;
    }

    void patch(Texture hand) {
        if (ready && !patched && hand) motion.dispatch(hand);
        patched = true;
    }

    void mark(Texture image, bool high) {
        if (!image) return;
        auto& pipeline = markers[2 * int(image.pixelFormat) + int(high)];
        if (!pipeline) pipeline = fullscreen(high ? @"highlightCoverage" : @"zeroCoverage",
                                              image.pixelFormat, MTLColorWriteMaskAlpha);
        overlay(image, pipeline);
    }

    void upscale(Texture source, Texture hand, Texture output, int mode, float sharpness, bool reset) {
        if (ready) patch(hand);
        Texture result = nil;
        if (mode == 2 && ready && (status & Temporal)) {
            result = temporal.resolve(motion, source, output, reset);
        } else {
            temporal.fresh = true;
            if (mode == 1) {
                result = spatial.resolve(source, output);
                if (result) status |= 16;
            }
        }
        if (result == output) return;
        gpu->outside();
        auto& state = stretch[int(output.pixelFormat)];
        if (!state) state = fullscreen(@"resizeWorld", output.pixelFormat);
        Texture input = result ?: source;
        float power = result ? 0 : sharpness;
        State pipeline = state;
        gpu->passes->backdrop = PassState::Backdrop{output, nil, {input}, [input, pipeline, power](Render pass) {
            drawTo(pass, pipeline, input, nil, &power, sizeof(power));
        }};
    }

    void finish(Texture image, Texture hand, const float* camera, bool cut, bool hdr) {
        if (ready) patch(hand);
        if (hdr) mark(image,true);
        if (camera && ready) {
            std::copy_n(camera, generation.camera.size(), generation.camera.begin());
            generation.take(image, motion.extent, cut, hdr);
            if (generation.queued) status |= Interpolate;
        } else {
            generation.invalidate();
        }
        ready = false;
    }

    void reset() {
        generation.invalidate();
        temporal.fresh = true;
        ready = false;
        status = 0;
    }
};
}

jint ENTRY(capabilities)(JNIEnv*, jclass) {
    if (!gpu) return 0;
    auto dev = gpu->device;
    int mask = 0;
    if ([MTLFXSpatialScalerDescriptor supportsMetal4FX:dev]) mask |= 1;
    if ([MTLFXTemporalScalerDescriptor supportsMetal4FX:dev]) {
        mask |= 2;
        if ([MTLFXTemporalScalerDescriptor supportedInputContentMinScaleForDevice:dev] <= 1.f) mask |= 4;
    }
    if ([MTLFXFrameInterpolatorDescriptor supportsMetal4FX:dev]) mask |= 8;
    return mask;
}

void ENTRY(resetEffects)(JNIEnv* env, jclass) {
    call(env, [] {
        gpu->outside();
        gpu->effects = std::make_unique<ScreenEffects>();
    });
}
void ENTRY(resetHistory)(JNIEnv*, jclass) { metal::gpu->effects->reset(); }
jint ENTRY(effectStatus)(JNIEnv*, jclass) { return metal::gpu->effects->status; }

void ENTRY(opaqueBoundary)(JNIEnv* env, jclass, jlong texture) {
    call(env, [&] { gpu->effects->mark(get<Texture>(texture),false); });
}

// Prepare the first reduced-size Temporal step while Auto is still drawing at
// full resolution. The scaler and motion textures are shared with the next frame.
void ENTRY(prewarm)(JNIEnv* env, jclass, jlong color, jint width, jint height, jboolean mask) {
    call(env, [&] {
        metal::Size output{NSUInteger(width),NSUInteger(height)};
        metal::Size input{NSUInteger(std::lround(width * .85)),NSUInteger(std::lround(height * .85))};
        auto& fx = *gpu->effects;
        fx.temporal.prepare({input, output, get<Texture>(color).pixelFormat, bool(mask), true}, fx.motion);
    });
}

void ENTRY(motion)(JNIEnv* env, jclass, jlong depth, jlong scene, jint w, jint h, jfloatArray inputs, jint flags) {
    call(env, [&] {
        float params[36];
        require(env->GetArrayLength(inputs) == 36, "Invalid motion transform");
        env->GetFloatArrayRegion(inputs, 0, 36, params);
        gpu->effects->prepare(get<Texture>(depth), get<Texture>(scene), {NSUInteger(w),NSUInteger(h)}, params, flags);
    });
}

void ENTRY(scale)(JNIEnv* env, jclass, jlong color, jlong hand, jlong target, jint mode, jfloat sharpness, jboolean reset) {
    call(env, [&] {
        gpu->effects->upscale(get<Texture>(color),get<Texture>(hand),get<Texture>(target),mode,sharpness,reset);
    });
}

void ENTRY(finishScene)(JNIEnv* env, jclass, jlong color, jlong hand, jfloatArray camera, jboolean cut, jboolean hdr) {
    call(env, [&] {
        float params[5];
        if (camera) {
            require(env->GetArrayLength(camera) == 5, "Invalid camera parameters");
            env->GetFloatArrayRegion(camera, 0, 5, params);
        }
        gpu->effects->finish(get<Texture>(color), get<Texture>(hand), camera ? params : nullptr, cut, hdr);
    });
}

jboolean ENTRY(captureFrames)(JNIEnv* env, jclass, jlong prev, jlong middle, jlong real, jlong scene, jint w, jint h) {
    return call(env, [&] {
        auto& fx = *gpu->effects;
        return fx.generation.save(prev, middle, real, scene, {NSUInteger(w),NSUInteger(h)}, fx.composite);
    });
}
