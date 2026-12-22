#pragma once
namespace metal {
Engine::Engine(Device metal, NSString* source, int flights, bool trace)
    : device(metal), shaders(device,source), queue(makeQueue(device,@"Nacre frame")),
      timeline([device newSharedEvent]), draws(makeTable(device)), auxiliary(makeTable(device)),
      slots(flights), labels(trace), frequency([device respondsToSelector:@selector(queryTimestampFrequency)]
              ? device.queryTimestampFrequency : 0),
      passes(std::make_unique<PassState>()), transfers(std::make_unique<Transfers>()), effects(std::make_unique<ScreenEffects>()) {
    require(timeline && flights > 0, "Metal submission timeline unavailable");
    fenceWord = checked([device newBufferWithLength:16 options:MTLResourceStorageModePrivate],nil,"MetalFX barrier buffer");
    for (auto& slot : slots) slot.init(device);
}

Engine::~Engine() = default;

void Engine::shutdown() {
    if (active || onCommit || passes->backdrop || !passes->clears.empty()) submit();
    if (screen) screen->close();
    require(wait(serial - 1, 5000000000LL), "Could not drain the render queue");
    for (auto& slot : slots) if (slot.refs.sequence) slot.retire();
}

static Device selectDevice() {
    auto device = MTLCreateSystemDefaultDevice();
    require(device && [device supportsFamily:MTLGPUFamilyMetal4], "Metal 4 device required");
    require(device.supportsRaytracingFromRender && device.argumentBuffersSupport == MTLArgumentBuffersTier2,
            "Render-stage ray tracing and tier 2 argument buffers required");
    return device;
}
}

jstring ENTRY(probe)(JNIEnv* env, jclass) {
    return metal::call(env, [&] {
        return env->NewStringUTF(metal::selectDevice().name.UTF8String);
    });
}

jlong ENTRY(open)(JNIEnv* env, jclass, jbyteArray shaders, jint flights, jboolean labels) {
    return call(env, [&] {
        require(!gpu, "Metal device already open");
        NSString* source = [[NSString alloc] initWithData:contents(env, shaders) encoding:NSUTF8StringEncoding];
        require(source, "Invalid host shader library");
        gpu = std::make_unique<Engine>(selectDevice(),source,flights,labels);
        return reinterpret_cast<jlong>(gpu.get());
    });
}

jlong ENTRY(maxBuffer)(JNIEnv*, jclass) { return metal::gpu->device.maxBufferLength; }
jlong ENTRY(allocated)(JNIEnv*, jclass) { return metal::gpu->device.currentAllocatedSize; }

void ENTRY(shutdown)(JNIEnv* env, jclass) {
    call(env, [] {
        if (!gpu) return;
        gpu->shutdown();
        gpu.reset();
    });
}

void ENTRY(release)(JNIEnv*, jclass, jlong handle) {
    if (handle) CFRelease(reinterpret_cast<CFTypeRef>(handle));
}

void ENTRY(name)(JNIEnv* env, jclass, jlong handle, jstring title) {
    metal::call(env, [&] { [metal::get<id<MTLResource>>(handle) setLabel:metal::string(env, title)]; });
}

jint ENTRY(thermalState)(JNIEnv*, jclass) {
    @autoreleasepool { return jint(NSProcessInfo.processInfo.thermalState); }
}

jboolean ENTRY(prioritizeAudio)(JNIEnv*, jclass) {
    return pthread_set_qos_class_self_np(QOS_CLASS_USER_INITIATED,0) == 0;
}
