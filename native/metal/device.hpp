#pragma once
#include "jni.hpp"

namespace metal {
using Buffer = id<MTLBuffer>;
using Texture = id<MTLTexture>;
using Device = id<MTLDevice>;
using Render = id<MTL4RenderCommandEncoder>;
using Compute = id<MTL4ComputeCommandEncoder>;
using Command = id<MTL4CommandBuffer>;
using Table = id<MTL4ArgumentTable>;
using Queue = id<MTL4CommandQueue>;
using State = id<MTLRenderPipelineState>;
using ComputeState = id<MTLComputePipelineState>;
using Depth = id<MTLDepthStencilState>;

inline void require(bool ok, const char* why) {
    if (!ok) throw std::runtime_error(why);
}
template<class T>
T checked(T value, NSError* error, const char* label) {
    if (!value) {
        std::string msg(label);
        if (error) msg += std::string(" — ") + error.localizedDescription.UTF8String;
        throw std::runtime_error(msg);
    }
    return value;
}

inline NSString* string(JNIEnv* env, jstring source) {
    if (!source) return nil;
    auto chars = env->GetStringChars(source, nullptr);
    if (!chars) throw std::runtime_error("Cannot read Java string");
    NSString* text = [NSString stringWithCharacters:chars length:env->GetStringLength(source)];
    env->ReleaseStringChars(source, chars);
    return text;
}
inline jlong own(id value) {
    require(value != nil, "Metal returned an empty object");
    return reinterpret_cast<jlong>((__bridge_retained void*)value);
}
inline void* identity(id object) { return (__bridge void*)object; }
inline id<MTLResource> backing(Texture image) {
    while (image.parentTexture) image = image.parentTexture;
    return image.buffer ? (id<MTLResource>)image.buffer : image;
}

inline Queue makeQueue(Device device, NSString* name) {
    auto desc = [MTL4CommandQueueDescriptor new];
    desc.label = name;
    NSError* error = nil;
    auto queue = [device newMTL4CommandQueueWithDescriptor:desc error:&error];
    return checked(queue, error, "Metal command queue");
}

inline Table makeTable(Device device) {
    auto info = [MTL4ArgumentTableDescriptor new];
    info.maxBufferBindCount = 31;
    info.maxTextureBindCount = 31;
    info.maxSamplerStateBindCount = 16;
    info.initializeBindings = YES;
    NSError* error = nil;
    auto table = [device newArgumentTableWithDescriptor:info error:&error];
    return checked(table, error, "Metal argument table");
}

inline id<MTLResidencySet> residency(Device device, NSUInteger capacity) {
    auto info = [MTLResidencySetDescriptor new];
    info.initialCapacity = capacity;
    NSError* error = nil;
    auto result = [device newResidencySetWithDescriptor:info error:&error];
    return checked(result, error, "Residency set");
}

inline Texture target(Device device, MTLPixelFormat format, NSUInteger width, NSUInteger height, MTLTextureUsage usage) {
    auto desc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:format width:width height:height mipmapped:NO];
    desc.storageMode = MTLStorageModePrivate;
    desc.usage = usage | MTLTextureUsageShaderRead;
    return checked([device newTextureWithDescriptor:desc], nil, "Render texture");
}

struct Compiler {
    id<MTL4Compiler> compiler;
    id<MTLLibrary> builtins;

    Compiler(Device device, NSString* text) {
        NSError* error = nil;
        compiler = [device newCompilerWithDescriptor:[MTL4CompilerDescriptor new] error:&error];
        checked(compiler, error, "Metal 4 compiler");
        builtins = library(text, false);
    }

    id<MTLLibrary> library(NSString* text, bool precise) const {
        auto options = [MTLCompileOptions new];
        options.languageVersion = MTLLanguageVersion4_0;
        options.preserveInvariance = YES;
        options.mathMode = precise ? MTLMathModeSafe : MTLMathModeRelaxed;
        auto request = [MTL4LibraryDescriptor new];
        request.source = text;
        request.options = options;
        NSError* error = nil;
        auto lib = [compiler newLibraryWithDescriptor:request error:&error];
        return checked(lib, error, "Shader compilation");
    }

    MTL4LibraryFunctionDescriptor* function(NSString* name, id<MTLLibrary> library = nil) const {
        auto descriptor = [MTL4LibraryFunctionDescriptor new];
        descriptor.name = name;
        descriptor.library = library ?: builtins;
        return descriptor;
    }

    State graphics(MTL4RenderPipelineDescriptor* request) const {
        NSError* error = nil;
        auto pipeline = [compiler newRenderPipelineStateWithDescriptor:request compilerTaskOptions:nil error:&error];
        return checked(pipeline, error, request.label.UTF8String ?: "Render pipeline");
    }

    ComputeState compute(NSString* name) const {
        auto request = [MTL4ComputePipelineDescriptor new];
        request.computeFunctionDescriptor = function(name);
        request.label = name;
        NSError* error = nil;
        auto state = [compiler newComputePipelineStateWithDescriptor:request compilerTaskOptions:nil error:&error];
        return checked(state, error, name.UTF8String);
    }
};

// Every reference retained here belongs to exactly one GPU submission. RenderPearl and
// the world passes share the same slot, including shaders, heaps and temporary buffers.
struct Flight {
    NacreSlot refs{};
    id<MTL4CommandAllocator> allocator;
    Command commands;
    std::vector<Buffer> pages;
    size_t page = 0, cursor = 0;

    void init(Device device) {
        refs.objects = [NSMutableArray new];
        refs.residency = residency(device, 2048);
        allocator = checked([device newCommandAllocator], nil, "Command allocator");
        commands = checked([device newCommandBuffer], nil, "Command buffer");
    }

    void retire() {
        [refs.residency removeAllAllocations];
        [refs.residency commit];
        [refs.objects removeAllObjects];
        if (pages.size() > page + 1) pages.resize(page + 1);
        refs.sequence = 0;
    }

    void start(uint64_t serial) {
        require(!refs.sequence, "Reusing an active command allocator");
        refs.sequence = serial;
        [allocator reset];
        [commands beginCommandBufferWithAllocator:allocator];
        cursor = page = 0;
    }

    void keep(id object) {
        if (object) [refs.objects addObject:object];
    }

    void use(id<MTLResource> object) {
        if (!object) return;
        [refs.residency addAllocation:object];
    }

    void image(Texture texture) {
        if (!texture) return;
        auto root = backing(texture);
        use(root);
        if (identity(root) != identity(texture)) keep(texture);
    }

    MTLGPUAddress bytes(Device device, const void* src, size_t length) {
        constexpr size_t pageSize = 1 << 20;
        size_t size = (std::max<size_t>(length, 1) + 255) & ~size_t(255);
        if (cursor && cursor + size > pages[page].length) {
            cursor = 0;
            ++page;
        }
        if (page == pages.size()) pages.emplace_back(nil);
        auto& buffer = pages[page];
        if (!buffer || size > buffer.length) {
            buffer = [device newBufferWithLength:std::max(pageSize, size) options:MTLResourceStorageModeShared];
            require(buffer, "Uniform storage exhausted");
        }
        if (!cursor) use(buffer);
        MTLGPUAddress result = buffer.gpuAddress + cursor;
        if (length) memcpy((uint8_t*)buffer.contents + cursor, src, length);
        cursor += size;
        return result;
    }

    void finish() {
        [refs.residency commit];
        [commands useResidencySet:refs.residency];
        [commands endCommandBuffer];
    }
};

// Track dependencies by the allocation behind the view. Each encoder accumulates waits
// independently for vertex, mesh, dispatch, blit and fragment work.
class Dependencies {
    struct Access {
        uint64_t lastFrame{}, encoder{};
        MTLStages readers{}, writers{}, reading{}, writing{};
    };
    std::unordered_map<void*, Access> uses;
    std::array<MTLStages, 64> waited{};
    uint64_t frame{}, encoderId{};

public:
    void start(uint64_t serial, uint64_t done) {
        frame = serial;
        std::erase_if(uses, [done](const auto& item) { return item.second.lastFrame <= done; });
    }

    void reset() { uses.clear(); }

    void begin() {
        ++encoderId;
        waited.fill(MTLStages(0));
    }

    void access(id<MTL4CommandEncoder> encoder, id<MTLResource> object, MTLStages stages, bool read, bool write) {
        if (!object) return;
        auto& h = uses[identity(object)];
        if (h.encoder != encoderId) {
            h.readers |= std::exchange(h.reading, MTLStages(0));
            h.writers |= std::exchange(h.writing, MTLStages(0));
            h.encoder = encoderId;
        }
        h.lastFrame = frame;
        MTLStages after = write ? (h.readers | h.writers) : h.writers;
        MTLStages missing = MTLStages(0);
        for (uint64_t mask = stages; after && mask; mask &= mask - 1) {
            auto& seen = waited[std::countr_zero(mask)];
            missing |= after & ~seen;
            seen |= after;
        }
        if (missing) [encoder barrierAfterQueueStages:missing beforeStages:stages visibilityOptions:MTL4VisibilityOptionDevice];
        if (read) h.reading |= stages;
        if (write) h.writing |= stages;
    }
};

struct GPUStatus {
    std::atomic<uint64_t> ns{};
    std::mutex lock;
    NSString* failure;

    void fail(NSString* message) {
        std::lock_guard guard(lock);
        failure = message;
    }
    void check() {
        std::lock_guard guard(lock);
        if (failure) throw std::runtime_error(failure.UTF8String);
    }
};

struct QueryBatch;
struct PassState;
struct Transfers;
struct ScreenEffects;
struct Presenter;

struct Engine {
    Device device;
    Compiler shaders;
    Queue queue;
    id<MTLSharedEvent> timeline;
    Table draws, auxiliary;
    Buffer fenceWord;
    std::array<Table, 5> world{};
    std::vector<Flight> slots;
    Flight* active = nullptr;
    uint64_t serial = 1;
    bool labels;
    uint64_t frequency;
    Dependencies deps;
    std::shared_ptr<GPUStatus> status = std::make_shared<GPUStatus>();
    std::shared_ptr<QueryBatch> queries;
    std::unique_ptr<PassState> passes;
    std::unique_ptr<Transfers> transfers;
    std::unique_ptr<ScreenEffects> effects;
    std::shared_ptr<Presenter> screen;
    std::function<void()> onCommit;
    Engine(Device, NSString*, int flights, bool labels);
    ~Engine();

    uint64_t done() const { return timeline.signaledValue; }
    bool wait(uint64_t target, int64_t timeout) const;
    Flight& frame();
    Command commands() { return frame().commands; }
    uint64_t submit();
    void outside();
    void closeTransfers();
    void closeRender();
    void flushClears();
    void fence();
    void shutdown();
    Table worldTable(MTLRenderStages);
    Render newPass(MTL4RenderPassDescriptor* descriptor);
    void read(Render encoder, Texture texture, MTLStages stages);
    void use(id<MTL4CommandEncoder> encoder, id<MTLResource> resource, MTLStages stages, bool read, bool write);
    void image(id<MTL4CommandEncoder> encoder, Texture texture, MTLStages stages, bool read, bool write);
    MTLGPUAddress bytes(const void* source, size_t length) { return frame().bytes(device, source, length); }
};

static std::unique_ptr<Engine> gpu;
}
