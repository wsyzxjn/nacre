#pragma once
namespace metal {

// Register buffer and image formats together. Three-component vertex inputs do not
// imply that the device can allocate a corresponding three-channel color attachment.
constexpr int formatPair(MTLPixelFormat pixel, MTLVertexFormat vertex) {
    return int(pixel) | (int(vertex) << 16);
}

static int lookupFormat(NSString* name) {
#define CHANNELS(tag, pixel, vertex, suffix) \
    if ([name isEqualToString:@"R" tag]) return formatPair(MTLPixelFormatR##pixel, MTLVertexFormat##vertex##suffix); \
    if ([name isEqualToString:@"RG" tag]) return formatPair(MTLPixelFormatRG##pixel, MTLVertexFormat##vertex##2##suffix); \
    if ([name isEqualToString:@"RGB" tag]) return formatPair(MTLPixelFormatInvalid, MTLVertexFormat##vertex##3##suffix); \
    if ([name isEqualToString:@"RGBA" tag]) return formatPair(MTLPixelFormatRGBA##pixel, MTLVertexFormat##vertex##4##suffix)
    CHANNELS("8_UNORM", 8Unorm, UChar, Normalized);
    CHANNELS("8_SNORM", 8Snorm, Char, Normalized);
    CHANNELS("16_UNORM", 16Unorm, UShort, Normalized);
    CHANNELS("16_SNORM", 16Snorm, Short, Normalized);
    CHANNELS("8_UINT", 8Uint, UChar, );
    CHANNELS("8_SINT", 8Sint, Char, );
    CHANNELS("16_UINT", 16Uint, UShort, );
    CHANNELS("16_SINT", 16Sint, Short, );
    CHANNELS("32_UINT", 32Uint, UInt, );
    CHANNELS("32_SINT", 32Sint, Int, );
    CHANNELS("16_FLOAT", 16Float, Half, );
    CHANNELS("32_FLOAT", 32Float, Float, );
#undef CHANNELS
    if ([name isEqualToString:@"RGB10A2_UNORM"]) return formatPair(MTLPixelFormatRGB10A2Unorm, MTLVertexFormatUInt1010102Normalized);
    if ([name isEqualToString:@"RGB10A2_UINT"]) return MTLPixelFormatRGB10A2Uint;
    if ([name isEqualToString:@"RG11B10_FLOAT"]) return formatPair(MTLPixelFormatRG11B10Float, MTLVertexFormatFloatRG11B10);
    if ([name isEqualToString:@"D16_UNORM"]) return MTLPixelFormatDepth16Unorm;
    if ([name isEqualToString:@"D32_FLOAT"]) return MTLPixelFormatDepth32Float;
    if ([name isEqualToString:@"D32_FLOAT_S8_UINT"] || [name isEqualToString:@"D24_UNORM_S8_UINT"])
        return MTLPixelFormatDepth32Float_Stencil8;
    if ([name isEqualToString:@"S8_UINT"]) return MTLPixelFormatStencil8;
    throw std::runtime_error(std::string("Unknown GPU format ") + name.UTF8String);
}

static MTLBlendFactor factor(int index) {
    // RenderPearl BlendFactor declaration order in 26.4.
    constexpr MTLBlendFactor factors[] = {
        MTLBlendFactorBlendAlpha, MTLBlendFactorBlendColor, MTLBlendFactorDestinationAlpha,
        MTLBlendFactorDestinationColor, MTLBlendFactorOne, MTLBlendFactorOneMinusBlendAlpha,
        MTLBlendFactorOneMinusBlendColor, MTLBlendFactorOneMinusDestinationAlpha,
        MTLBlendFactorOneMinusDestinationColor, MTLBlendFactorOneMinusSourceAlpha,
        MTLBlendFactorOneMinusSourceColor, MTLBlendFactorSourceAlpha,
        MTLBlendFactorSourceAlphaSaturated, MTLBlendFactorSourceColor, MTLBlendFactorZero
    };
    require(size_t(index) < std::size(factors), "Invalid blend factor");
    return factors[index];
}

static void configureTargets(MTL4RenderPipelineDescriptor* desc, const std::vector<jint>& recipe) {
    size_t pos = 0;
    auto next = [&] { return recipe.at(pos++); };
    int mode = next(), buffers = next(), inputs = next(), targets = next();
    desc.inputPrimitiveTopology = mode == MTLPrimitiveTypePoint ? MTLPrimitiveTopologyClassPoint :
        mode < int(MTLPrimitiveTypeTriangle) ? MTLPrimitiveTopologyClassLine : MTLPrimitiveTopologyClassTriangle;
    auto layout = [MTLVertexDescriptor vertexDescriptor];
    for (int i = 0; i < buffers; i++) {
        int slot = next(), stride = next(), step = next();
        require(slot >= 16 && slot < 24 && stride >= 0, "Invalid vertex layout");
        auto stream = layout.layouts[slot];
        stream.stride = stride;
        stream.stepFunction = step ? MTLVertexStepFunctionPerInstance : MTLVertexStepFunctionPerVertex;
        stream.stepRate = std::max(step, 1);
    }
    for (int i = 0; i < inputs; i++) {
        int index = next(), slot = next(), format = next(), offset = next();
        require(index >= 0 && index < 31 && slot >= 16 && slot < 24 && offset >= 0, "Invalid attribute layout");
        auto attrib = layout.attributes[index];
        attrib.bufferIndex = slot;
        attrib.format = MTLVertexFormat(format);
        attrib.offset = offset;
    }
    if (buffers) desc.vertexDescriptor = layout;
    require(targets <= 8, "Too many render targets");
    for (int i = 0; i < targets; i++) {
        auto format = MTLPixelFormat(next());
        if (format == MTLPixelFormatInvalid) continue;
        auto color = desc.colorAttachments[i];
        color.pixelFormat = format;
        int mask = next();
        color.writeMask = MTLColorWriteMask(((mask & 1) << 3) | ((mask & 2) << 1) | ((mask & 4) >> 1) | ((mask & 8) >> 3));
        if (next()) {
            color.blendingState = MTL4BlendStateEnabled;
            color.rgbBlendOperation = MTLBlendOperation(next());
            color.sourceRGBBlendFactor = factor(next());
            color.destinationRGBBlendFactor = factor(next());
            color.alphaBlendOperation = MTLBlendOperation(next());
            color.sourceAlphaBlendFactor = factor(next());
            color.destinationAlphaBlendFactor = factor(next());
        }
    }
    require(pos == recipe.size(), "Unexpected pipeline data");
}

static MTLStencilDescriptor* stencil(const jint* fields) {
    auto desc = [MTLStencilDescriptor new];
    desc.stencilCompareFunction = MTLCompareFunction(fields[0]);
    desc.stencilFailureOperation = MTLStencilOperation(fields[1]);
    desc.depthFailureOperation = MTLStencilOperation(fields[2]);
    desc.depthStencilPassOperation = MTLStencilOperation(fields[3]);
    desc.readMask = fields[4];
    desc.writeMask = fields[5];
    return desc;
}

static State fullscreen(NSString* fragment, MTLPixelFormat format, MTLColorWriteMask mask = MTLColorWriteMaskAll) {
    auto pipeline = [MTL4RenderPipelineDescriptor new];
    pipeline.label = fragment;
    pipeline.vertexFunctionDescriptor = gpu->shaders.function(@"screenVertex");
    pipeline.fragmentFunctionDescriptor = gpu->shaders.function(fragment);
    pipeline.colorAttachments[0].pixelFormat = format;
    pipeline.colorAttachments[0].writeMask = mask;
    pipeline.colorAttachmentMappingState = MTL4LogicalToPhysicalColorAttachmentMappingStateInherited;
    return gpu->shaders.graphics(pipeline);
}
}

jintArray ENTRY(formats)(JNIEnv* env, jclass, jobjectArray names) {
    return metal::call(env, [&] {
        int n = env->GetArrayLength(names);
        auto out = env->NewIntArray(n);
        std::vector<jint> data(n);
        for (int i = 0; i < n; i++) {
            auto name = static_cast<jstring>(env->GetObjectArrayElement(names, i));
            data[i] = metal::lookupFormat(metal::string(env, name));
            env->DeleteLocalRef(name);
        }
        if (out) env->SetIntArrayRegion(out, 0, n, data.data());
        return out;
    });
}

jlong ENTRY(shader)(JNIEnv* env, jclass, jstring source, jstring entry, jboolean safe) {
    return call(env, [&] {
        auto library = gpu->shaders.library(string(env, source), safe);
        auto name = string(env, entry);
        auto function = checked([library newFunctionWithName:name], nil, "Missing MSL entry point");
        auto desc = gpu->shaders.function(name, library);
        if (!function.functionConstantsDictionary.count) return own(desc);
        auto specialization = [MTL4SpecializedFunctionDescriptor new];
        specialization.functionDescriptor = desc;
        specialization.constantValues = [MTLFunctionConstantValues new];
        return own(specialization);
    });
}

jlong ENTRY(graphics)(JNIEnv* env, jclass, jstring label, jlong vertex, jlong fragment, jintArray recipe) {
    return call(env, [&] {
        std::vector<jint> fields(env->GetArrayLength(recipe));
        env->GetIntArrayRegion(recipe, 0, jsize(fields.size()), fields.data());
        auto desc = [MTL4RenderPipelineDescriptor new];
        desc.label = string(env, label);
        desc.vertexFunctionDescriptor = get<MTL4FunctionDescriptor*>(vertex);
        desc.fragmentFunctionDescriptor = get<MTL4FunctionDescriptor*>(fragment);
        configureTargets(desc, fields);
        // Lets it draw in a pass that a backdrop has given another attachment.
        desc.colorAttachmentMappingState = MTL4LogicalToPhysicalColorAttachmentMappingStateInherited;
        return own(gpu->shaders.graphics(desc));
    });
}

jlong ENTRY(depth)(JNIEnv* env, jclass, jint test, jboolean write, jintArray faces) {
    return call(env, [&] {
        auto desc = [MTLDepthStencilDescriptor new];
        desc.depthCompareFunction = MTLCompareFunction(test);
        desc.depthWriteEnabled = write;
        if (faces) {
            jint fields[12];
            require(env->GetArrayLength(faces) == 12, "Invalid stencil layout");
            env->GetIntArrayRegion(faces, 0, 12, fields);
            desc.frontFaceStencil = stencil(fields);
            desc.backFaceStencil = stencil(fields + 6);
        }
        return own([gpu->device newDepthStencilStateWithDescriptor:desc]);
    });
}
