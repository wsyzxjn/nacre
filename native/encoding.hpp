#pragma once
#include "metal/world.h"

static NacreSlot *flight;

struct Recording {
    void *host;
    Command command;
    bool resumeMain;
    explicit Recording(jlong context, bool resume = false)
        : host(reinterpret_cast<void *>(context)), command(nacre_world(host, resume)), resumeMain(resume) {
        if (!command) throw std::runtime_error("Nacre needs a Metal 4 command buffer outside a pass");
        flight = nacre_slot();
    }
    Encoder main(Texture color, Texture depth, bool load, bool loadDepth,
                 Texture geometry = nil, Texture albedo = nil, Texture receiver = nil, Texture record = nil, Texture slope = nil) const;
    void park() const { nacre_park(host); }
};

static void hold(id object) {
    if (object && flight) [flight->objects addObject:object];
}

static void resident(id<MTLAllocation> allocation) {
    if (allocation) [flight->residency addAllocation:allocation];
}

static MTL4RenderPassDescriptor *renderPass() {
    return [MTL4RenderPassDescriptor new];
}

static id<MTL4ArgumentTable> arguments(MTLRenderStages stage) {
    auto result = nacre_table(stage);
    if (!result) throw std::runtime_error("Metal 4 argument table unavailable");
    return result;
}

static Encoder worldTables(id<MTL4RenderCommandEncoder> encoder, bool mesh) {
    [encoder setArgumentTable:arguments(MTLRenderStageVertex) atStages:MTLRenderStageVertex];
    if (mesh) {
        [encoder setArgumentTable:arguments(MTLRenderStageObject) atStages:MTLRenderStageObject];
        [encoder setArgumentTable:arguments(MTLRenderStageMesh) atStages:MTLRenderStageMesh];
    }
    return encoder;
}

Encoder Recording::main(Texture color, Texture depth, bool load, bool loadDepth,
                        Texture geometry, Texture albedo, Texture receiver, Texture record, Texture slope) const {
    resident(geometry);
    resident(albedo);
    resident(receiver);
    for (Texture texture : {record, slope}) if (texture.storageMode != MTLStorageModeMemoryless) resident(texture);
    auto encoder = nacre_main(host, color, depth, load, loadDepth, geometry, albedo, receiver, record, slope);
    if (!encoder) throw std::runtime_error("Nacre world encoder unavailable");
    return worldTables(encoder, true);
}

static Encoder renderEncoder(Command command, MTL4RenderPassDescriptor *pass, bool mesh) {
    for (NSUInteger index = 0; index < 5; ++index) resident(pass.colorAttachments[index].texture);
    Texture depth = pass.depthAttachment.texture;
    if (depth.storageMode != MTLStorageModeMemoryless) resident(depth);
    auto encoder = nacre_render(command, pass);
    return worldTables(encoder, mesh);
}

static void pipeline(Encoder encoder, Pipeline state) {
    hold(state);
    [encoder setRenderPipelineState:state];
}

template<MTLRenderStages stage, class Value>
static void constants(const Value &value, NSUInteger index = 0) {
    auto address = nacre_constants(&value, sizeof(value));
    if (!address) throw std::runtime_error("Metal 4 inline uniform allocation failed");
    [arguments(stage) setAddress:address atIndex:index];
}

template<MTLRenderStages stage>
static void bindBuffer(Buffer buffer, NSUInteger index, NSUInteger offset = 0) {
    resident(buffer);
    [arguments(stage) setAddress:buffer.gpuAddress + offset atIndex:index];
}

template<MTLRenderStages stage = MTLRenderStageFragment>
static void bindTexture(Encoder encoder, Texture texture, NSUInteger index) {
    resident(texture);
    nacre_read(encoder, texture, stage == MTLRenderStageMesh ? MTLStageMesh | MTLStageFragment : MTLStageFragment);
    [arguments(stage) setTexture:texture.gpuResourceID atIndex:index];
}

// Missing targets are skipped; the others are stored.
static MTL4RenderPassDescriptor *colorPass(std::initializer_list<Texture> targets, MTLLoadAction load = MTLLoadActionDontCare) {
    auto pass = renderPass();
    NSUInteger index = 0;
    for (Texture texture : targets) {
        auto attachment = pass.colorAttachments[index++];
        if (!texture) continue;
        attachment.texture = texture;
        attachment.loadAction = load;
        attachment.storeAction = MTLStoreActionStore;
    }
    return pass;
}

static void depthTarget(MTL4RenderPassDescriptor *pass, Texture texture, MTLLoadAction load) {
    pass.depthAttachment.texture = texture;
    pass.depthAttachment.loadAction = load;
    pass.depthAttachment.clearDepth = 0;
    pass.depthAttachment.storeAction = MTLStoreActionStore;
}

static Encoder screenPass(Command command, NSString *label, Pipeline state, std::initializer_list<Texture> targets,
                          MTLLoadAction load = MTLLoadActionDontCare) {
    auto encoder = renderEncoder(command, colorPass(targets, load), false);
    encoder.label = label;
    pipeline(encoder, state);
    return encoder;
}

static void drawScreen(Encoder encoder) {
    [encoder drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
}

static void finishScreen(Encoder encoder) {
    drawScreen(encoder);
    [encoder endEncoding];
}

static void drawMeshes(Encoder encoder, NSUInteger batches) {
    [encoder drawMeshThreadgroups:MTLSizeMake(batches, 1, 1)
        threadsPerObjectThreadgroup:MTLSizeMake(1, 1, 1) threadsPerMeshThreadgroup:MTLSizeMake(32, 1, 1)];
}

using ComputeEncoder = id<MTL4ComputeCommandEncoder>;
using ComputePipeline = id<MTLComputePipelineState>;
static constexpr auto computeStage = MTLRenderStages(0);

// The pass waits for all earlier work, unless nothing that is still on its way uses what it reads or writes.
static ComputeEncoder computePass(Command command, NSString *label = nil, MTLStages stages = MTLStageDispatch, bool independent = false) {
    auto encoder = [command computeCommandEncoder];
    if (!independent) [encoder barrierAfterQueueStages:MTLStageAll beforeStages:stages visibilityOptions:MTL4VisibilityOptionDevice];
    encoder.label = label;
    [encoder setArgumentTable:arguments(computeStage)];
    return encoder;
}

static void pipeline(ComputeEncoder encoder, ComputePipeline state) {
    hold(state);
    [encoder setComputePipelineState:state];
}

static void bindCompute(Texture texture, NSUInteger index) {
    resident(texture);
    [arguments(computeStage) setTexture:texture.gpuResourceID atIndex:index];
}

static void bindCompute(std::initializer_list<Texture> textures) {
    NSUInteger index = 0;
    for (Texture texture : textures) bindCompute(texture, index++);
}

static void betweenDispatches(ComputeEncoder encoder, MTLStages producers = MTLStageDispatch) {
    [encoder barrierAfterEncoderStages:producers beforeEncoderStages:MTLStageDispatch visibilityOptions:MTL4VisibilityOptionDevice];
}

static void finishCompute(ComputeEncoder encoder, MTLStages consumers = MTLStageFragment) {
    [encoder barrierAfterStages:MTLStageDispatch beforeQueueStages:consumers visibilityOptions:MTL4VisibilityOptionDevice];
    [encoder endEncoding];
}

static MTLIntersectionFunctionTableDescriptor *singleFunction() {
    auto desc = [MTLIntersectionFunctionTableDescriptor intersectionFunctionTableDescriptor];
    desc.functionCount = 1;
    return desc;
}

static id<MTLIntersectionFunctionTable> intersectionTable(id<MTLIntersectionFunctionTable> table, id<MTLFunctionHandle> handle,
                                                          Buffer data, Buffer mask) {
    if (!table || !handle) throw std::runtime_error("Cannot create ray intersection table");
    [table setFunction:handle atIndex:0];
    [table setBuffer:data offset:0 atIndex:0];
    if (mask) [table setBuffer:mask offset:0 atIndex:1];
    return table;
}

static id<MTLIntersectionFunctionTable> fragmentIntersections(Pipeline state, NSString *function, Buffer data, Buffer mask = nil) {
    return intersectionTable([state newIntersectionFunctionTableWithDescriptor:singleFunction() stage:MTLRenderStageFragment],
                             [state functionHandleWithName:function stage:MTLRenderStageFragment], data, mask);
}

static void bindTracing(MTLRenderStages stage, Structure world, Buffer mask, id<MTLIntersectionFunctionTable> table) {
    resident(world);
    resident(mask);
    resident(table);
    [arguments(stage) setResource:world.gpuResourceID atBufferIndex:1];
    [arguments(stage) setResource:table.gpuResourceID atBufferIndex:4];
}
