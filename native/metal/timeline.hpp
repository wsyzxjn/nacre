#pragma once
namespace metal {
inline uint64_t nanos(uint64_t ticks, uint64_t frequency) {
    if (frequency) return (static_cast<__uint128_t>(ticks) * 1000000000u) / frequency;
    mach_timebase_info_data_t rate;
    mach_timebase_info(&rate);
    return (static_cast<__uint128_t>(ticks) * rate.numer) / rate.denom;
}

using Sample = std::shared_ptr<std::atomic<uint64_t>>;
struct QueryBatch {
    static constexpr size_t capacity = 1024;
    id<MTL4CounterHeap> counters;
    uint64_t frequency;
    std::vector<Sample> entries;

    QueryBatch(Device device, uint64_t frequency) : frequency(frequency) {
        auto info = [MTL4CounterHeapDescriptor new];
        info.type = MTL4CounterHeapTypeTimestamp;
        info.count = capacity;
        counters = [device newCounterHeapWithDescriptor:info error:nil];
    }

    Sample put(Command command, Render render) {
        auto value = std::make_shared<std::atomic<uint64_t>>(0);
        NSUInteger next = entries.size();
        entries.push_back(value);
        if (counters && next < capacity) {
            if (render) [render writeTimestampWithGranularity:MTL4TimestampGranularityPrecise
                       afterStage:MTLRenderStageFragment intoHeap:counters atIndex:next];
            else [command writeTimestampIntoHeap:counters atIndex:next];
        }
        return value;
    }

    void resolve(double start, double end) {
        NSUInteger count = std::min(capacity, entries.size());
        auto range = NSMakeRange(0, count);
        NSData* data = counters && count ? [counters resolveCounterRange:range] : nil;
        auto ticks = static_cast<const MTL4TimestampHeapEntry*>(data.bytes);
        if (!data || data.length < count * sizeof(*ticks)) ticks = nullptr;
        for (size_t i = 0; i < entries.size(); i++) {
            auto stamp = ticks && i < count ? ticks[i].timestamp : 0;
            entries[i]->store(stamp ? nanos(stamp, frequency) : uint64_t((i ? end : start) * 1e9));
        }
        if (count) [counters invalidateCounterRange:range];
        entries.clear();
    }
};

bool Engine::wait(uint64_t target, int64_t timeout) const {
    status->check();
    if (done() >= target) return true;
    if (timeout == 0) return false;
    uint64_t millis = timeout < 0 ? UINT64_MAX : (uint64_t(timeout) + 999999) / 1000000;
    bool ok = [timeline waitUntilSignaledValue:target timeoutMS:millis];
    status->check();
    return ok;
}

Flight& Engine::frame() {
    if (active) return *active;
    auto& next = slots[(serial - 1) % slots.size()];
    if (next.refs.sequence) {
        require(wait(next.refs.sequence, 5000000000LL), "GPU command allocator timed out");
        next.retire();
    }
    next.start(serial);
    deps.start(serial, done());
    active = &next;
    return next;
}

uint64_t Engine::submit() {
    outside();
    auto& flight = frame();
    flight.finish();
    auto report = status;
    auto stamps = std::move(queries);
    auto event = timeline;
    uint64_t submitted = serial++;
    auto options = [MTL4CommitOptions new];
    [options addFeedbackHandler:^(id<MTL4CommitFeedback> result) {
        @autoreleasepool {
            if (result.error) report->fail(result.error.localizedDescription);
            double begin = result.GPUStartTime, end = result.GPUEndTime;
            if (end > begin) report->ns.fetch_add(uint64_t((end - begin) * 1e9));
            report->finish(event, submitted);
            if (stamps) stamps->resolve(begin, end);
        }
    }];
    Command list[] = {flight.commands};
    [queue commit:list count:1 options:options];
    if (auto present = std::exchange(onCommit, {})) present();
    active = nullptr;
    if (submitted >= slots.size()) {
        require(wait(submitted - slots.size() + 1, 5000000000LL), "GPU missed the submission deadline");
    }
    auto complete = done();
    for (auto& slot : slots) {
        if (slot.refs.sequence && slot.refs.sequence <= complete) slot.retire();
    }
    status->check();
    return complete;
}

inline void Engine::use(id<MTL4CommandEncoder> encoder, id<MTLResource> object, MTLStages stages, bool reads, bool writes) {
    if (!object) return;
    active->use(object);
    deps.access(encoder, object, stages, reads, writes);
}

inline void Engine::image(id<MTL4CommandEncoder> encoder, Texture texture, MTLStages stages, bool reads, bool writes) {
    if (!texture) return;
    active->image(texture);
    deps.access(encoder, backing(texture), stages, reads, writes);
}

inline void Engine::read(Render encoder, Texture texture, MTLStages stages) {
    if (texture) deps.access(encoder, backing(texture), stages, true, false);
}

Render Engine::newPass(MTL4RenderPassDescriptor* descriptor) {
    deps.begin();
    Render result = checked([commands() renderCommandEncoderWithDescriptor:descriptor], nil, "Metal render pass");
    auto attach = [&](MTLRenderPassAttachmentDescriptor* attachment) {
        image(result, attachment.texture, MTLStageFragment, attachment.loadAction == MTLLoadActionLoad, true);
    };
    for (unsigned i = 0; i < 8; ++i) attach(descriptor.colorAttachments[i]);
    attach(descriptor.depthAttachment);
    attach(descriptor.stencilAttachment);
    return result;
}

void Engine::fence() {
    // MetalFX owns the encoders inside a scaling operation. Publish a queue-wide
    // dependency at this boundary, then start a new resource history.
    auto blit = [commands() computeCommandEncoder];
    [blit barrierAfterQueueStages:MTLStageAll beforeStages:MTLStageBlit visibilityOptions:MTL4VisibilityOptionDevice];
    [blit fillBuffer:fenceWord range:NSMakeRange(0, 4) value:0];
    [blit barrierAfterStages:MTLStageBlit beforeQueueStages:MTLStageAll visibilityOptions:MTL4VisibilityOptionDevice];
    [blit endEncoding];
    active->use(fenceWord);
    deps.reset();
}

Table Engine::worldTable(MTLRenderStages stage) {
    size_t index = stage == MTLRenderStageVertex ? 1 : stage == MTLRenderStageFragment ? 2 :
                   stage == MTLRenderStageObject ? 3 : stage == MTLRenderStageMesh ? 4 : 0;
    if (!world[index]) world[index] = makeTable(device);
    return world[index];
}
}

// Each write replaces its ticket. A late completion never modifies a newer sample of the same query.
@interface NacreClocks : NSObject {
@public
    std::vector<metal::Sample> values;
}
@end
@implementation NacreClocks
@end

jlong ENTRY(makeQueries)(JNIEnv* env, jclass, jint capacity) {
    return metal::call(env, [&] {
        auto pool = [NacreClocks new];
        pool->values.resize(capacity);
        return metal::own(pool);
    });
}

void ENTRY(samples)(JNIEnv* env, jclass, jlong pool, jint first, jlongArray output) {
    auto clocks = metal::get<NacreClocks*>(pool);
    auto size = env->GetArrayLength(output);
    auto values = env->GetLongArrayElements(output, nullptr);
    if (!values) return;
    for (int i = 0; i < size; i++) {
        auto& value = clocks->values[first + i];
        values[i] = value ? value->load() : 0;
    }
    env->ReleaseLongArrayElements(output, values, 0);
}

jlong ENTRY(calibration)(JNIEnv*, jclass) {
    MTLTimestamp cpu, stamp;
    [metal::gpu->device sampleTimestamps:&cpu gpuTimestamp:&stamp];
    uint64_t now = mach_absolute_time(), ns = metal::nanos(now, 0);
    auto distance = [cpu](uint64_t x) { return cpu < x ? x - cpu : cpu - x; };
    return distance(ns) <= distance(now) ? stamp : metal::nanos(stamp, metal::gpu->frequency);
}

jlong ENTRY(submit)(JNIEnv* env, jclass) {
    return metal::call(env, [] { return metal::gpu->submit(); });
}

jlong ENTRY(completed)(JNIEnv*, jclass) { return metal::gpu->done(); }

jboolean ENTRY(waitFor)(JNIEnv* env, jclass, jlong serial, jlong timeout) {
    return metal::call(env, [&] { return metal::gpu->wait(serial, timeout); });
}

jlong ENTRY(gpuTime)(JNIEnv*, jclass) { return metal::gpu->status->ns.exchange(0); }

id<MTL4Compiler> nacre_compiler() { return metal::gpu->shaders.compiler; }
MTLGPUAddress nacre_constants(const void* data, NSUInteger size) { return metal::gpu->bytes(data, size); }
NacreSlot* nacre_slot() { return &metal::gpu->frame().refs; }
id<MTL4ArgumentTable> nacre_table(MTLRenderStages stage) { return metal::gpu->worldTable(stage); }
void nacre_fence(id<MTL4CommandBuffer>) { metal::gpu->fence(); }
void nacre_read(id<MTL4RenderCommandEncoder> enc, id<MTLTexture> tex, MTLStages stages) { metal::gpu->read(enc, tex, stages); }
id<MTL4RenderCommandEncoder> nacre_render(id<MTL4CommandBuffer>, MTL4RenderPassDescriptor* pass) {
    auto result = metal::gpu->newPass(pass);
    [result setArgumentTable:nacre_table(MTLRenderStageFragment) atStages:MTLRenderStageFragment];
    return result;
}
