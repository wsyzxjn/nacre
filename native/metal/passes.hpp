#pragma once
namespace metal {
constexpr auto stages = MTLRenderStageVertex | MTLRenderStageFragment;
constexpr auto shading = MTLStageVertex | MTLStageFragment;
constexpr int colorsMax = 4;
constexpr unsigned vertexSlots = 16; // see Bindings.VERTICES

struct Attachment {
    jlong image;
    jint load; // 0 keep, 1 discard, 2 clear.
    jint stencil;
    float color[4];
    double z;
};
struct Binding {
    jint kind, index;
    jlong object, extra;
};
static_assert(sizeof(Attachment) == 40 && sizeof(Binding) == 24);

struct Surface {
    Texture texture;
    MTLLoadAction load = MTLLoadActionLoad;
    MTLClearColor rgba{};
    double z = 0;
    unsigned stencil = 0;
    unsigned aspects = 0;
    Surface() = default;
    Surface(Texture t, MTLLoadAction action) : texture(t), load(action) {}
    explicit Surface(const Attachment& a) : texture(get<Texture>(a.image)),
        load(a.load == 2 ? MTLLoadActionClear : a.load ? MTLLoadActionDontCare : MTLLoadActionLoad),
        rgba(MTLClearColorMake(a.color[0], a.color[1], a.color[2], a.color[3])),
        z(std::isfinite(a.z) ? std::clamp(a.z, 0., 1.) : 0.), stencil(a.stencil) {}
};

static bool stencilFormat(MTLPixelFormat format) {
    return format == MTLPixelFormatDepth32Float_Stencil8 || format == MTLPixelFormatStencil8;
}

struct Targets {
    std::array<Surface, colorsMax> colors;
    Surface depth;
    Texture beside; // the second output of a backdrop, which no other draw of the pass writes
    NSUInteger width = 0, height = 0;

    // Vanilla draws only know the first attachment. They may go on in a pass with more of them, which they leave alone.
    bool covers(const Targets& next) const {
        if (depth.texture != next.depth.texture || width != next.width || height != next.height) return false;
        for (int i = 0; i < colorsMax; i++)
            if (colors[i].texture != next.colors[i].texture && (!i || next.colors[i].texture)) return false;
        return true;
    }

    void dimensions() {
        Texture image = depth.texture;
        for (auto& color : colors) if (color.texture) { image = color.texture; break; }
        require(image, "Render pass has no attachments");
        width = image.width;
        height = image.height;
    }

    MTL4RenderPassDescriptor* descriptor() const {
        auto pass = [MTL4RenderPassDescriptor new];
        for (int i = 0; i < colorsMax; i++) {
            auto& c = colors[i];
            if (!c.texture) continue;
            auto out = pass.colorAttachments[i];
            out.texture = c.texture;
            out.loadAction = c.load;
            out.clearColor = c.rgba;
            out.storeAction = MTLStoreActionUnknown;
            if (i) pass.supportColorAttachmentMapping = YES;
        }
        if (beside) {
            pass.supportColorAttachmentMapping = YES;
            auto out = pass.colorAttachments[1];
            out.texture = beside;
            out.loadAction = MTLLoadActionDontCare;
            out.storeAction = MTLStoreActionStore;
        }
        auto format = depth.texture.pixelFormat;
        if (depth.texture && format != MTLPixelFormatStencil8) {
            auto out = pass.depthAttachment;
            out.texture = depth.texture;
            out.loadAction = (depth.aspects & 2) ? depth.load : MTLLoadActionLoad;
            out.clearDepth = depth.z;
            out.storeAction = MTLStoreActionUnknown;
        }
        if (stencilFormat(format)) {
            auto out = pass.stencilAttachment;
            out.texture = depth.texture;
            out.loadAction = (depth.aspects & 4) ? depth.load : MTLLoadActionLoad;
            out.clearStencil = depth.stencil;
            out.storeAction = MTLStoreActionStore;
        }
        return pass;
    }
};

struct PassState {
    Targets current;
    Render encoder;
    bool recording = false;
    Buffer indices;
    int indexBytes = 2;
    std::vector<Surface> clears;
    // A draw that fills a whole image. It waits for the next pass over the same one, which saves loading and storing it.
    struct Backdrop {
        Texture image, beside;
        std::array<Texture, 2> sources;
        std::function<void(Render)> draw;

        bool reads(Texture texture) const {
            return texture && std::any_of(sources.begin(), sources.end(), [&](Texture source) { return source && backing(source) == backing(texture); });
        }
        bool touches(id<MTLResource> object) const {
            return object == backing(image) || (beside && object == backing(beside)) ||
                   std::any_of(sources.begin(), sources.end(), [&](Texture source) { return source && object == backing(source); });
        }
    };
    std::optional<Backdrop> backdrop;
    std::unordered_map<int, State> clearsByFormat;
    Depth clearDepth;
    std::array<Depth, 4> clearAspects{};
    State depthShader;
    State stencilShader;
    std::array<__unsafe_unretained id, 31> textures{};
    std::array<__unsafe_unretained id, 16> samplers{};
    std::array<MTLGPUAddress, 31> addresses{};
    uint32_t vertexTextures = 0;

    void finish(const Targets* next = nullptr) {
        if (!encoder) return;
        for (int i = 0; i < colorsMax; ++i) {
            auto& c = current.colors[i];
            if (!c.texture) continue;
            bool discard = c.texture.storageMode == MTLStorageModeMemoryless ||
                           (next && next->colors[i].texture == c.texture && next->colors[i].load == MTLLoadActionClear);
            [encoder setColorStoreAction:discard ? MTLStoreActionDontCare : MTLStoreActionStore atIndex:i];
        }
        auto& z = current.depth;
        if (z.texture && z.texture.pixelFormat != MTLPixelFormatStencil8) {
            bool discard = next && next->depth.texture == z.texture && next->depth.load == MTLLoadActionClear
                    && (next->depth.aspects & 2);
            [encoder setDepthStoreAction:discard ? MTLStoreActionDontCare : MTLStoreActionStore];
        }
        [encoder endEncoding];
        encoder = nil;
        current = {};
        indices = nil;
    }

    void standalone(const Surface& item) {
        Targets single;
        if (item.aspects & 1) single.colors[0] = item;
        else single.depth = item;
        finish();
        current = single;
        encoder = gpu->newPass(current.descriptor());
        finish();
    }

    void settle() {
        for (auto& item : clears) standalone(item);
        clears.clear();
    }

    void flush() {
        settle();
        if (auto waiting = std::exchange(backdrop, std::nullopt)) {
            finish();
            current.colors[0] = Surface(waiting->image, MTLLoadActionDontCare);
            current.beside = waiting->beside;
            current.dimensions();
            encoder = gpu->newPass(current.descriptor());
            waiting->draw(encoder);
            finish();
        }
    }

    void pending(Surface value) {
        if (backdrop && backdrop->touches(backing(value.texture))) flush();
        for (auto& item : clears) {
            if (item.texture != value.texture) continue;
            if (value.aspects & 2) item.z = value.z;
            if (value.aspects & 4) item.stencil = value.stencil;
            if (value.aspects & 1) item.rgba = value.rgba;
            item.aspects |= value.aspects;
            return;
        }
        clears.push_back(value);
    }

    void clearRect(Render pass, const Surface& item, MTLScissorRect rect) {
        auto active = gpu->active;
        [pass setScissorRect:rect];
        [pass setCullMode:MTLCullModeNone];
        [pass setTriangleFillMode:MTLTriangleFillModeFill];
        [pass setDepthBias:0 slopeScale:0 clamp:0];
        auto& state = clearAspects[(item.aspects >> 1) & 3];
        if (!state) {
            auto desc = [MTLDepthStencilDescriptor new];
            desc.depthWriteEnabled = (item.aspects & 2) != 0;
            desc.depthCompareFunction = MTLCompareFunctionAlways;
            if (item.aspects & 4) {
                auto face = [MTLStencilDescriptor new];
                face.depthStencilPassOperation = MTLStencilOperationReplace;
                face.stencilCompareFunction = MTLCompareFunctionAlways;
                desc.frontFaceStencil = desc.backFaceStencil = face;
            }
            state = [gpu->device newDepthStencilStateWithDescriptor:desc];
        }
        State shader;
        simd_float4 value{};
        if (item.aspects & 1) {
            auto& pipeline = clearsByFormat[int(item.texture.pixelFormat)];
            if (!pipeline) pipeline = fullscreen(@"solidColor", item.texture.pixelFormat);
            shader = pipeline;
            value = simd_make_float4(item.rgba.red, item.rgba.green, item.rgba.blue, item.rgba.alpha);
        } else {
            if (item.aspects & 4) [pass setStencilReferenceValue:item.stencil];
            if (item.aspects & 2) {
                if (!depthShader) depthShader = fullscreen(@"solidDepth", MTLPixelFormatInvalid);
                shader = depthShader;
                value.x = item.z;
            } else {
                if (!stencilShader) stencilShader = fullscreen(@"onlyStencil", MTLPixelFormatInvalid);
                shader = stencilShader;
            }
        }
        [pass setRenderPipelineState:shader];
        [pass setDepthStencilState:state];
        [gpu->auxiliary setAddress:gpu->bytes(&value, sizeof(value)) atIndex:0];
        [pass setArgumentTable:gpu->auxiliary atStages:stages];
        active->keep(shader);
        active->keep(state);
        [pass drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
    }

    void partial(Surface& target, MTLScissorRect rect) {
        if (!target.texture || target.load != MTLLoadActionClear) return;
        finish();
        auto copy = target;
        target.load = MTLLoadActionLoad;
        if (target.aspects & 1) current.colors[0] = target;
        else current.depth = target;
        encoder = gpu->newPass(current.descriptor());
        clearRect(encoder, copy, rect);
        finish();
    }

    Render start(Targets next, MTLScissorRect rect, NSString* label, bool world) {
        gpu->closeTransfers();
        next.dimensions();
        auto w = next.width, h = next.height;
        bool full = !rect.x && !rect.y && rect.width == w && rect.height == h;
        std::function<void(Render)> fill;
        if (backdrop && next.colors[0].texture == backdrop->image && next.colors[0].load == MTLLoadActionLoad &&
            !next.colors[1].texture && !next.colors[2].texture && !next.colors[3].texture && !backdrop->reads(next.depth.texture)) {
            next.colors[0].load = MTLLoadActionDontCare;
            next.beside = backdrop->beside;
            fill = std::move(backdrop->draw);
            backdrop.reset();
        }
        if (full) {
            for (auto& item : clears) {
                Surface* dst = nullptr;
                if (item.texture == next.depth.texture) dst = &next.depth;
                for (auto& color : next.colors) if (color.texture == item.texture) dst = &color;
                if (!dst) standalone(item);
                else if (dst->load != MTLLoadActionClear) *dst = item;
            }
            clears.clear();
        }
        flush();
        if (!full) {
            for (auto& color : next.colors) partial(color, rect);
            partial(next.depth, rect);
        }

        bool colorClear = std::any_of(next.colors.begin(), next.colors.end(), [](auto& c) {
            return c.texture && c.load == MTLLoadActionClear;
        });
        bool reuse = encoder && current.covers(next) && !colorClear && !fill;
        bool resetZ = next.depth.texture && next.depth.load == MTLLoadActionClear;
        if (reuse && resetZ && stencilFormat(next.depth.texture.pixelFormat)) reuse = false;
        if (!reuse) {
            finish(&next);
            current = next;
            encoder = gpu->newPass(next.descriptor());
            if (label) encoder.label = label;
        }
        [encoder setViewport:MTLViewport{0, 0, double(w), double(h), 0, 1}];
        [encoder setScissorRect:MTLScissorRect{0, 0, w, h}];
        if (reuse && resetZ) clearRect(encoder, next.depth, rect);
        if (fill) fill(encoder);
        [encoder setScissorRect:rect];
        [encoder setFrontFacingWinding:MTLWindingClockwise];
        [encoder setDepthBias:0 slopeScale:0 clamp:0];
        [encoder setCullMode:MTLCullModeNone];
        [encoder setTriangleFillMode:MTLTriangleFillModeFill];
        if (world) {
            [encoder setArgumentTable:gpu->worldTable(MTLRenderStageFragment) atStages:MTLRenderStageFragment];
        } else {
            [encoder setArgumentTable:gpu->draws atStages:stages];
        }
        addresses.fill(0);
        textures.fill(nil);
        samplers.fill(nil);
        vertexTextures = 0;
        recording = true;
        return encoder;
    }

    void address(int index, MTLGPUAddress value) {
        if (addresses[index] != value) {
            addresses[index] = value;
            [gpu->draws setAddress:value atIndex:index];
        }
    }

    void bind(const Binding& binding) {
        unsigned i = binding.index;
        auto object = binding.object;
        auto extra = binding.extra;
        switch (binding.kind) {
            case 0: {
                require(i < addresses.size(), "Metal buffer slot out of range");
                Buffer source = get<Buffer>(object);
                auto ptr = source.gpuAddress + extra;
                if (ptr != addresses[i]) {
                    // Only geometry reads vertices. A copy into them need not wait for the fragments of the last frame.
                    gpu->use(encoder, source, i >= vertexSlots ? MTLStageVertex : shading, true, false);
                    address(i, ptr);
                }
                break;
            }
            case 1:
                require(i < 15 && extra >= 0 && extra <= 4096, "Invalid inline constant");
                address(i, gpu->bytes(reinterpret_cast<const void*>(object), size_t(extra)));
                break;
            case 2: {
                require(i < textures.size(), "Metal texture slot out of range");
                Texture t = get<Texture>(object);
                // Only a texture the vertex shader reads may hold back geometry.
                uint32_t early = extra ? 1u << i : 0u;
                if (textures[i] == t && (vertexTextures & early) == early) break;
                textures[i] = t;
                vertexTextures = (vertexTextures & ~(1u << i)) | early;
                gpu->image(encoder, t, early ? shading : MTLStageFragment, true, false);
                [gpu->draws setTexture:t.gpuResourceID atIndex:i];
                break;
            }
            case 3: {
                require(i < samplers.size(), "Metal sampler slot out of range");
                auto sampler = get<id<MTLSamplerState>>(object);
                if (samplers[i] == sampler) break;
                samplers[i] = sampler;
                gpu->active->keep(sampler);
                [gpu->draws setSamplerState:sampler.gpuResourceID atIndex:i];
                break;
            }
            case 4:
                indices = get<Buffer>(object);
                indexBytes = int(extra);
                gpu->use(encoder, indices, MTLStageVertex, true, false);
                break;
            default: throw std::runtime_error("Unknown Metal binding");
        }
    }

    void indexed(MTLPrimitiveType mode, NSUInteger start, int count, int instances, int base, int first) {
        auto length = indices.length;
        require(indices && start <= length && NSUInteger(count) * indexBytes <= length - start, "Invalid Metal index range");
        [encoder drawIndexedPrimitives:mode indexCount:count indexType:indexBytes == 2 ? MTLIndexTypeUInt16 : MTLIndexTypeUInt32
             indexBuffer:indices.gpuAddress + start indexBufferLength:length - start
             instanceCount:instances baseVertex:base baseInstance:first];
    }
};

void Engine::closeRender() { passes->finish(); }
void Engine::flushClears() { passes->flush(); }
void Engine::outside() {
    closeTransfers();
    flushClears();
    closeRender();
}
}

void ENTRY(sample)(JNIEnv* env, jclass, jlong handle, jint index) {
    call(env, [&] {
        auto pool = get<NacreClocks*>(handle);
        if (!gpu->passes->recording) gpu->outside();
        if (!gpu->queries) gpu->queries = std::make_shared<QueryBatch>(gpu->device, gpu->frequency);
        pool->values.at(index) = gpu->queries->put(gpu->commands(), gpu->passes->encoder);
    });
}

void ENTRY(clear)(JNIEnv* env, jclass, jlong image, jint aspects, jfloat r, jfloat g, jfloat b, jfloat a, jdouble z, jint stencil) {
    call(env, [&] {
        gpu->closeTransfers();
        Surface target(get<Texture>(image), MTLLoadActionClear);
        target.aspects = aspects;
        target.rgba = MTLClearColorMake(r,g,b,a);
        target.z = std::isfinite(z) ? std::clamp(z, 0., 1.) : 0.;
        target.stencil = stencil;
        gpu->passes->pending(target);
    });
}

void ENTRY(begin)(JNIEnv* env, jclass, jlong ptr, jint count, jint x, jint y, jint w, jint h, jstring label) {
    call(env, [&] {
        require(count >= 0 && count <= colorsMax, "Invalid attachment count");
        auto data = reinterpret_cast<const Attachment*>(ptr);
        Targets next;
        for (int i = 0; i < count; ++i) {
            next.colors[i] = Surface(data[i]);
            next.colors[i].aspects = 1;
        }
        next.depth = Surface(data[count]);
        next.depth.aspects = 6;
        gpu->passes->start(next, MTLScissorRect{NSUInteger(x),NSUInteger(y),NSUInteger(w),NSUInteger(h)}, string(env,label), false);
    });
}
void ENTRY(end)(JNIEnv*, jclass) { metal::gpu->passes->recording = false; }

void ENTRY(group)(JNIEnv* env, jclass, jstring label) {
    call(env, [&] {
        auto pass = gpu->passes->encoder;
        if (label) [pass pushDebugGroup:string(env, label)];
        else [pass popDebugGroup];
    });
}
void ENTRY(viewport)(JNIEnv*, jclass, jint x, jint y, jint w, jint h) {
    [metal::gpu->passes->encoder setViewport:MTLViewport{double(x), double(y), double(w), double(h), 0, 1}];
}
void ENTRY(scissor)(JNIEnv*, jclass, jint x, jint y, jint w, jint h) {
    [metal::gpu->passes->encoder setScissorRect:MTLScissorRect{NSUInteger(x), NSUInteger(y), NSUInteger(w), NSUInteger(h)}];
}

void ENTRY(program)(JNIEnv*, jclass, jlong pipeline, jlong testing, jint ref, jboolean cull,
                    jboolean wire, jfloat bias, jfloat slope) {
    auto pass = gpu->passes->encoder;
    auto state = get<State>(pipeline);
    auto depth = get<Depth>(testing);
    gpu->active->keep(state);
    gpu->active->keep(depth);
    [pass setRenderPipelineState:state];
    [pass setDepthStencilState:depth];
    if (ref >= 0) [pass setStencilReferenceValue:ref];
    [pass setCullMode:cull ? MTLCullModeBack : MTLCullModeNone];
    [pass setTriangleFillMode:wire ? MTLTriangleFillModeLines : MTLTriangleFillModeFill];
    [pass setDepthBias:bias slopeScale:slope clamp:0];
}

void ENTRY(bind)(JNIEnv* env, jclass, jlong pointer, jint count) {
    call(env, [&] {
        auto records = reinterpret_cast<const Binding*>(pointer);
        for (int i = 0; i < count; ++i) gpu->passes->bind(records[i]);
    });
}

void ENTRY(constants)(JNIEnv* env, jclass, jlong data, jint bytes) {
    call(env, [&] { gpu->passes->address(15, gpu->bytes(reinterpret_cast<void*>(data), bytes)); });
}

void ENTRY(draw)(JNIEnv* env, jclass, jint topology, jboolean indexed, jint count, jint instances, jint first,
                 jint base, jint firstInstance) {
    call(env, [&] {
        auto& pass = *gpu->passes;
        if (indexed) pass.indexed(MTLPrimitiveType(topology), NSUInteger(first) * pass.indexBytes, count, instances, base, firstInstance);
        else [pass.encoder drawPrimitives:MTLPrimitiveType(topology) vertexStart:first vertexCount:count
                  instanceCount:instances baseInstance:firstInstance];
    });
}

void ENTRY(drawMany)(JNIEnv* env, jclass, jint topology, jboolean indexed, jint count, jint instances, jint firstInstance,
                     jlong commands, jlong counts, jlong bases) {
    call(env, [&] {
        auto& pass = *gpu->passes;
        auto data = reinterpret_cast<const int*>(commands);
        auto sizes = reinterpret_cast<const int*>(counts);
        auto vertices = reinterpret_cast<const int*>(bases);
        auto mode = MTLPrimitiveType(topology);
        for (int i = 0; instances > 0 && i < count; ++i) {
            auto item = sizes ? data + i : data + i * (indexed ? 3 : 2);
            int n = sizes ? sizes[i] : item[1];
            if (n <= 0) continue;
            if (indexed) {
                NSUInteger offset = sizes ? reinterpret_cast<const uint64_t*>(commands)[i] : NSUInteger(item[0]) * pass.indexBytes;
                pass.indexed(mode, offset, n, instances, sizes ? (vertices ? vertices[i] : 0) : item[2], firstInstance);
            } else {
                [pass.encoder drawPrimitives:mode vertexStart:item[0] vertexCount:n instanceCount:instances baseInstance:firstInstance];
            }
        }
    });
}

jint ENTRY(indirectStride)(JNIEnv*, jclass, jboolean indexed) {
    return indexed ? sizeof(MTLDrawIndexedPrimitivesIndirectArguments) : sizeof(MTLDrawPrimitivesIndirectArguments);
}

void ENTRY(indirect)(JNIEnv* env, jclass, jint topology, jboolean indexed, jlong buffer, jlong offset, jint count) {
    call(env, [&] {
        auto args = get<Buffer>(buffer);
        auto& pass = *gpu->passes;
        gpu->use(pass.encoder, args, shading, true, false);
        auto mode = MTLPrimitiveType(topology);
        for (int i = 0; i < count; ++i) {
            if (indexed) {
                [pass.encoder drawIndexedPrimitives:mode indexType:pass.indexBytes == 2 ? MTLIndexTypeUInt16 : MTLIndexTypeUInt32
                    indexBuffer:pass.indices.gpuAddress indexBufferLength:pass.indices.length
                    indirectBuffer:args.gpuAddress + offset + i * sizeof(MTLDrawIndexedPrimitivesIndirectArguments)];
            } else {
                [pass.encoder drawPrimitives:mode indirectBuffer:args.gpuAddress + offset + i * sizeof(MTLDrawPrimitivesIndirectArguments)];
            }
        }
    });
}

id<MTL4CommandBuffer> nacre_world(void* host, bool resumeMain) {
    require(host == gpu.get() && !gpu->passes->recording, "World drawing requires the active device outside a pass");
    // A cached distant image goes straight into the main pass. Let PassState
    // match its attachments before deciding whether the parked pass must end.
    if (!resumeMain) gpu->outside();
    return gpu->commands();
}

id<MTL4RenderCommandEncoder> nacre_main(void*, id<MTLTexture> color, id<MTLTexture> depth, bool load, bool loadDepth,
                                      id<MTLTexture> geometry, id<MTLTexture> albedo, id<MTLTexture> receiver,
                                      id<MTLTexture> record, id<MTLTexture> slope) {
    Targets targets;
    targets.colors[0] = Surface(color, load ? MTLLoadActionLoad : MTLLoadActionDontCare);
    auto guides = load ? MTLLoadActionLoad : MTLLoadActionClear;
    targets.colors[1] = record ? Surface(record, MTLLoadActionClear) : Surface(geometry, guides);
    targets.colors[2] = record ? Surface(slope, MTLLoadActionClear) : Surface(albedo, guides);
    targets.colors[3] = Surface(receiver, guides);
    targets.depth = Surface(depth, loadDepth ? MTLLoadActionLoad : MTLLoadActionClear);
    targets.depth.aspects = 2;
    return gpu->passes->start(targets, MTLScissorRect{0,0,color.width,color.height}, record ? @"Nacre water" : @"Nacre world", true);
}
void nacre_park(void*) { metal::gpu->passes->recording = false; }

void nacre_backdrop(id<MTLTexture> image, id<MTLTexture> beside, id<MTLTexture> color, id<MTLTexture> depth,
                    void (^draw)(id<MTL4RenderCommandEncoder>)) {
    gpu->passes->flush();
    gpu->passes->backdrop = PassState::Backdrop{image, beside, {color, depth}, draw};
}
