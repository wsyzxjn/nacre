#pragma once
namespace metal {
struct Transfers {
    Compute encoder;
    ComputeState bytes, move;
    // A single Metal 4 blit encoder can reorder independent copies.
    std::unordered_map<void*, bool> touched;

    void finish() {
        if (!encoder) return;
        gpu->deps.publish(encoder, MTLStageBlit, MTLStageVertex | MTLStageObject | MTLStageMesh);
        [encoder endEncoding];
        encoder = nil;
        touched.clear();
    }

    Compute copy(id<MTLResource> src, id<MTLResource> dst) {
        auto& passes = *gpu->passes;
        // Copies between other resources may overtake it.
        if (passes.backdrop && (passes.backdrop->touches(src) || passes.backdrop->touches(dst))) {
            finish();
            passes.flush();
        }
        if (!encoder) {
            passes.settle();
            gpu->closeRender();
            gpu->deps.begin();
            encoder = checked([gpu->commands() computeCommandEncoder], nil, "Copy encoder");
            encoder.label = @"Copies";
        }
        auto previous = touched.find(identity(src));
        if ((previous != touched.end() && previous->second) || touched.contains(identity(dst))) {
            [encoder barrierAfterEncoderStages:MTLStageBlit beforeEncoderStages:MTLStageBlit
                          visibilityOptions:MTL4VisibilityOptionDevice];
            touched.clear();
        }
        touched.emplace(identity(src), false);
        touched[identity(dst)] = true;
        gpu->use(encoder, src, MTLStageBlit, true, false);
        gpu->use(encoder, dst, MTLStageBlit, false, true);
        return encoder;
    }

    void buffer(Buffer source, size_t from, Buffer target, size_t to, size_t length) {
        require(from <= source.length && length <= source.length - from &&
                to <= target.length && length <= target.length - to, "Buffer copy outside allocation");
        if (!length || (source == target && from == to)) return;
        if (source != target && ((from | to | length) & 3) == 0) {
            auto blit = copy(source, target);
            [blit copyFromBuffer:source sourceOffset:from toBuffer:target destinationOffset:to size:length];
            return;
        }
        // Keep unaligned updates GPU ordered without reading neighboring bytes back to the CPU.
        gpu->outside();
        gpu->deps.begin();
        auto compute = [gpu->commands() computeCommandEncoder];
        auto table = gpu->auxiliary;
        bool same = source == target;
        bool overlap = same && from < to + length && to < from + length;
        auto& kernel = same ? move : bytes;
        if (!kernel) kernel = gpu->shaders.compute(same ? @"moveRange" : @"copyRange");
        uint64_t args[] = {from, to, length};
        [table setAddress:gpu->bytes(args, sizeof(args)) atIndex:0];
        [table setAddress:source.gpuAddress atIndex:1];
        gpu->use(compute, source, MTLStageDispatch, true, same);
        if (!same) {
            [table setAddress:target.gpuAddress atIndex:2];
            gpu->use(compute, target, MTLStageDispatch, false, true);
        }
        [compute setArgumentTable:table];
        [compute setComputePipelineState:kernel];
        size_t count = overlap ? 1 : std::min<size_t>(length, 65536);
        [compute dispatchThreads:MTLSizeMake(count,1,1) threadsPerThreadgroup:MTLSizeMake(std::min<size_t>(count,128),1,1)];
        [compute endEncoding];
    }

    void texture(Texture src, Texture dst, int mip, MTLOrigin first, MTLOrigin second, MTLSize size) {
        auto blit = copy(backing(src), backing(dst));
        if (src.parentTexture) gpu->active->keep(src);
        if (dst.parentTexture) gpu->active->keep(dst);
        [blit copyFromTexture:src sourceSlice:0 sourceLevel:mip sourceOrigin:first sourceSize:size
                    toTexture:dst destinationSlice:0 destinationLevel:mip destinationOrigin:second];
    }

    void full(Texture src, Texture dst) {
        require(src.width == dst.width && src.height == dst.height, "Mismatched texture dimensions");
        texture(src, dst, 0, {}, {}, MTLSizeMake(src.width, src.height, 1));
    }

    void transfer(Texture texture, int level, int slice, MTLOrigin origin, MTLSize size, Buffer buffer,
                  NSUInteger offset, NSUInteger pitch, bool upload) {
        auto root = backing(texture);
        auto options = texture.pixelFormat == MTLPixelFormatDepth32Float_Stencil8 ?
                MTLBlitOptionDepthFromDepthStencil : MTLBlitOptionNone;
        auto blit = upload ? copy(buffer, root) : copy(root, buffer);
        if (texture.parentTexture) gpu->active->keep(texture);
        if (upload) {
            [blit copyFromBuffer:buffer sourceOffset:offset sourceBytesPerRow:pitch sourceBytesPerImage:pitch * size.height
                      sourceSize:size toTexture:texture destinationSlice:slice destinationLevel:level
                      destinationOrigin:origin options:options];
        } else {
            [blit copyFromTexture:texture sourceSlice:slice sourceLevel:level sourceOrigin:origin sourceSize:size
                     toBuffer:buffer destinationOffset:offset destinationBytesPerRow:pitch
                     destinationBytesPerImage:pitch * size.height options:options];
        }
    }
};

void Engine::closeTransfers() { transfers->finish(); }
}

void ENTRY(copy)(JNIEnv* env, jclass, jlong src, jlong from, jlong dst, jlong to, jlong n) {
    call(env, [&] { gpu->transfers->buffer(get<Buffer>(src), from, get<Buffer>(dst), to, n); });
}

void ENTRY(blit)(JNIEnv* env, jclass, jlong src, jlong dst, jint level, jint x, jint y, jint dx, jint dy, jint w, jint h) {
    call(env, [&] {
        gpu->transfers->texture(get<Texture>(src), get<Texture>(dst), level, MTLOriginMake(x,y,0), MTLOriginMake(dx,dy,0),
                                MTLSizeMake(w,h,1));
    });
}

void ENTRY(transfer)(JNIEnv* env, jclass, jlong image, jint level, jint layer, jint x, jint y, jint w, jint h,
                     jlong buffer, jlong offset, jint pitch, jboolean upload) {
    call(env, [&] {
        gpu->transfers->transfer(get<Texture>(image), level, layer, MTLOriginMake(x,y,0), MTLSizeMake(w,h,1),
                                 get<Buffer>(buffer), offset, pitch, upload);
    });
}

jlong ENTRY(buffer)(JNIEnv* env, jclass, jlong length) {
    return call(env, [&] {
        auto buffer = [gpu->device newBufferWithLength:length options:MTLResourceStorageModeShared];
        return own(checked(buffer, nil, "Shared buffer allocation failed"));
    });
}
jlong ENTRY(address)(JNIEnv*, jclass, jlong handle) {
    // The compiler autoreleases a buffer whose contents it hands out, and the render thread never empties its own pool.
    @autoreleasepool { return reinterpret_cast<jlong>(metal::get<metal::Buffer>(handle).contents); }
}

jlong ENTRY(texture)(JNIEnv* env, jclass, jint format, jint w, jint h, jint layers, jint mips, jboolean render, jboolean cube) {
    return call(env, [&] {
        auto info = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormat(format)
                                                                      width:w height:h mipmapped:NO];
        info.storageMode = MTLStorageModePrivate;
        info.usage = render ? MTLTextureUsageShaderRead | MTLTextureUsageRenderTarget : MTLTextureUsageShaderRead;
        info.mipmapLevelCount = mips;
        if (cube) {
            require(layers % 6 == 0, "Expected six faces per cube");
            info.textureType = layers == 6 ? MTLTextureTypeCube : MTLTextureTypeCubeArray;
            info.arrayLength = layers / 6;
        } else if (layers > 1) {
            info.textureType = MTLTextureType2DArray;
            info.arrayLength = layers;
        }
        return own(checked([gpu->device newTextureWithDescriptor:info], nil, "Texture allocation failed"));
    });
}

jlong ENTRY(view)(JNIEnv* env, jclass, jlong raw, jint first, jint count) {
    return call(env, [&] {
        Texture image = get<Texture>(raw);
        bool cube = image.textureType == MTLTextureTypeCube || image.textureType == MTLTextureTypeCubeArray;
        MTLTextureType kind = cube ? MTLTextureTypeCube : MTLTextureType2D;
        if (first == 0 && NSUInteger(count) == image.mipmapLevelCount && image.textureType == kind) return own(image);
        return own([image newTextureViewWithPixelFormat:image.pixelFormat textureType:kind levels:NSMakeRange(first, count)
                                                  slices:NSMakeRange(0, cube ? 6 : 1)]);
    });
}

jlong ENTRY(texels)(JNIEnv* env, jclass, jlong raw, jlong offset, jlong bytes, jint format, jint stride) {
    return call(env, [&] {
        Buffer buffer = get<Buffer>(raw);
        require(stride > 0 && bytes >= stride && offset >= 0 && NSUInteger(offset + bytes) <= buffer.length,
                "Invalid texel buffer range");
        auto info = [MTLTextureDescriptor textureBufferDescriptorWithPixelFormat:MTLPixelFormat(format)
                    width:bytes / stride resourceOptions:buffer.resourceOptions usage:MTLTextureUsageShaderRead];
        return own([buffer newTextureWithDescriptor:info offset:offset bytesPerRow:info.width * stride]);
    });
}

jlong ENTRY(sampler)(JNIEnv* env, jclass, jboolean repeatX, jboolean repeatY, jboolean minLinear,
                     jboolean magLinear, jint anisotropy, jfloat lod) {
    return call(env, [&] {
        auto info = [MTLSamplerDescriptor new];
        info.supportArgumentBuffers = YES;
        info.sAddressMode = repeatX ? MTLSamplerAddressModeRepeat : MTLSamplerAddressModeClampToEdge;
        info.tAddressMode = info.rAddressMode = repeatY ? MTLSamplerAddressModeRepeat : MTLSamplerAddressModeClampToEdge;
        info.magFilter = magLinear ? MTLSamplerMinMagFilterLinear : MTLSamplerMinMagFilterNearest;
        info.minFilter = minLinear ? MTLSamplerMinMagFilterLinear : MTLSamplerMinMagFilterNearest;
        info.mipFilter = lod <= 0.25f ? MTLSamplerMipFilterNearest : MTLSamplerMipFilterLinear;
        info.lodMaxClamp = std::max(0.25f, lod);
        info.maxAnisotropy = std::clamp(int(anisotropy), 1, 16);
        return own([gpu->device newSamplerStateWithDescriptor:info]);
    });
}
