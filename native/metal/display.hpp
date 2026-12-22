#pragma once
namespace metal {
struct DisplaySettings {
    int width{}, height{};
    bool sync{}, tearing{}, extended{};
    uint64_t refresh{}, cadence{};
    bool operator==(const DisplaySettings&) const = default;
};

// A submitted image has two independent consumers: the frame queue writes it, and
// the layer queue samples it. Return the slot after the last presentation completes.
struct SurfaceSlot {
    std::atomic<bool> taken{};
    std::atomic<void*> reading{};
    Texture stage, middle;
    Flight display, extra;
};

struct LayerState {
    std::atomic<float> current{1.f}, potential{1.f};

    void measure(CAMetalLayer* layer) {
        NSView* view = [layer.delegate isKindOfClass:NSView.class] ? (NSView*)layer.delegate : nil;
        NSScreen* screen = view.window.screen ?: NSScreen.mainScreen;
        if (!screen) return;
        current = std::max(1.,screen.maximumExtendedDynamicRangeColorComponentValue);
        potential = std::max(1.,screen.maximumPotentialExtendedDynamicRangeColorComponentValue);
    }
};

struct DisplayCounters {
    std::atomic<uint64_t> sent{}, shown{}, dropped{}, inserted{}, missed{}, latencyMicros{};
    std::atomic<double> lastTime{};
};

struct Presenter : std::enable_shared_from_this<Presenter> {
    static constexpr size_t count = 5;
    Device device;
    Queue queue;
    Table args;
    CAMetalLayer* layer;
    State sdr, edr;
    dispatch_queue_t worker, listenerQueue;
    MTLSharedEventListener* listener;
    std::shared_ptr<GPUStatus> status;
    std::shared_ptr<LayerState> light = std::make_shared<LayerState>();
    std::shared_ptr<DisplayCounters> stats = std::make_shared<DisplayCounters>();
    std::array<SurfaceSlot,count> slots;
    dispatch_semaphore_t available = dispatch_semaphore_create(count);
    dispatch_semaphore_t synced = dispatch_semaphore_create(2);
    dispatch_group_t pending = dispatch_group_create();
    std::atomic<bool> stopping{false};
    std::atomic<uint64_t> newest{};
    DisplaySettings requested, applied;
    double lastLightTime{};
    float adapted = 1.f;
    int nextSlot = 0;

    struct Ticket {
        std::shared_ptr<Presenter> owner;
        SurfaceSlot& slot;
        Texture source;
        DisplaySettings settings;
        float boost = 1;
        uint64_t serial = 0;
        bool pair = false;

        Ticket(std::shared_ptr<Presenter> host, SurfaceSlot& item) : owner(host), slot(item), settings(host->requested) {
            dispatch_group_enter(host->pending);
        }
        ~Ticket() {
            slot.reading.store(nullptr);
            slot.taken.store(false);
            dispatch_semaphore_signal(owner->available);
            if (settings.sync) dispatch_semaphore_signal(owner->synced);
            dispatch_group_leave(owner->pending);
        }
    };

    explicit Presenter(CAMetalLayer* window) : device(gpu->device), queue(makeQueue(device,@"Nacre display")),
        args(makeTable(device)), layer(window), status(gpu->status) {
        sdr = fullscreen(@"displaySDR", MTLPixelFormatBGRA8Unorm);
        auto attr = dispatch_queue_attr_make_with_qos_class(DISPATCH_QUEUE_SERIAL, QOS_CLASS_USER_INITIATED, 0);
        worker = dispatch_queue_create("dev.nacre.display", attr);
        listenerQueue = dispatch_queue_create("dev.nacre.ready", attr);
        listener = [[MTLSharedEventListener alloc] initWithDispatchQueue:listenerQueue];
        layer.device = device;
        layer.pixelFormat = MTLPixelFormatBGRA8Unorm;
        layer.opaque = YES;
        layer.framebufferOnly = YES;
        layer.maximumDrawableCount = 3;
        layer.backgroundColor = CGColorGetConstantColor(kCGColorBlack);
        [queue addResidencySet:layer.residencySet];
        for (auto& slot : slots) slot.display.init(device);
        measure();
    }

    void measure() const {
        if (NSThread.isMainThread) light->measure(layer);
        else {
            auto snapshot = light;
            CAMetalLayer* displayLayer = layer;
            dispatch_async(dispatch_get_main_queue(), ^{ snapshot->measure(displayLayer); });
        }
    }

    void update(const DisplaySettings& next) {
        if (next == applied) return;
        [CATransaction begin];
        [CATransaction setDisableActions:YES];
        if (next.width && next.height) layer.drawableSize = CGSizeMake(next.width,next.height);
        layer.displaySyncEnabled = next.sync || !next.tearing;
        if (applied.extended != next.extended) {
            layer.pixelFormat = next.extended ? MTLPixelFormatRGBA16Float : MTLPixelFormatBGRA8Unorm;
            CGColorSpaceRef space = next.extended ? CGColorSpaceCreateWithName(kCGColorSpaceExtendedLinearSRGB) : nullptr;
            layer.colorspace = space;
            if (space) CGColorSpaceRelease(space);
            layer.wantsExtendedDynamicRangeContent = next.extended;
            layer.preferredDynamicRange = next.extended ? CADynamicRangeHigh : CADynamicRangeStandard;
            layer.contentsHeadroom = next.extended ? 2.f : 0.f;
            lastLightTime = 0;
        }
        [CATransaction commit];
        applied = next;
    }

    // Only the serial display worker ever calls nextDrawable. The game thread can
    // continue encoding another frame while WindowServer waits for a refresh.
    void show(const std::shared_ptr<Ticket>& ticket, bool interpolated) {
        @autoreleasepool {
            if (stopping) return;
            update(ticket->settings);
            auto drawable = [layer nextDrawable];
            if (!drawable) { ++stats->dropped; return; }
            Texture source = interpolated ? ticket->slot.middle : ticket->source;
            auto& frame = interpolated ? ticket->slot.extra : ticket->slot.display;
            if (!frame.allocator) frame.init(device);
            if (frame.refs.sequence) frame.retire();
            frame.start(ticket->serial);
            frame.image(source);
            Texture dst = drawable.texture;
            NSUInteger width = std::min(dst.width,source.width);
            NSUInteger height = std::min(dst.height,source.height);
            auto desc = [MTL4RenderPassDescriptor new];
            auto target = desc.colorAttachments[0];
            target.texture = dst;
            target.loadAction = dst.width == width && dst.height == height ? MTLLoadActionDontCare : MTLLoadActionClear;
            target.clearColor = MTLClearColorMake(0,0,0,1);
            target.storeAction = MTLStoreActionStore;
            auto pass = [frame.commands renderCommandEncoderWithDescriptor:desc];
            require(pass, "Cannot encode drawable");
            bool extended = dst.pixelFormat == MTLPixelFormatRGBA16Float && edr;
            [args setTexture:source.gpuResourceID atIndex:0];
            double now = CACurrentMediaTime();
            if (extended) {
                float gain = lastLightTime == 0 ? 1.f : float(1 - exp(-5 * (now - lastLightTime)));
                adapted += (light->current.load() - adapted) * gain;
                lastLightTime = now;
                simd_float4 headroom = {ticket->boost,adapted,0,0};
                [args setAddress:frame.bytes(device,&headroom,sizeof(headroom)) atIndex:0];
            }
            [pass setArgumentTable:args atStages:stages];
            [pass setRenderPipelineState:extended ? edr : sdr];
            [pass setViewport:MTLViewport{0,0,double(width),double(height),0,1}];
            [pass setScissorRect:MTLScissorRect{0,0,width,height}];
            [pass drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
            [pass endEncoding];
            frame.finish();

            auto counters = stats;
            auto refresh = ticket->settings.refresh;
            uint64_t interval = ticket->settings.cadence;
            if (ticket->pair) interval /= 2;
            auto expected = std::max(interval,refresh);
            [drawable addPresentedHandler:^(id<MTLDrawable> complete) {
                if (complete.presentedTime <= 0) return;
                ++counters->shown;
                auto last = counters->lastTime.exchange(complete.presentedTime);
                if (last && refresh && (complete.presentedTime - last) * 1e9 > expected + refresh / 2) ++counters->missed;
                counters->latencyMicros += uint64_t(std::max(0.,complete.presentedTime - now) * 1e6);
            }];
            // Retain a value copy until GPU completion even when show() was called
            // with a reference to the only outstanding shared pointer.
            auto lease = ticket;
            auto opts = [MTL4CommitOptions new];
            [opts addFeedbackHandler:^(id<MTL4CommitFeedback> result) {
                (void)drawable;
                if (result.error) lease->owner->status->fail(result.error.localizedDescription);
            }];
            Command list[] = {frame.commands};
            [queue waitForDrawable:drawable];
            [queue commit:list count:1 options:opts];
            [queue signalDrawable:drawable];
            ++stats->sent;
            if (interpolated) ++stats->inserted;
            if (ticket->settings.sync && interval >= refresh && refresh)
                [drawable presentAfterMinimumDuration:double(interval - refresh / 2) * 1e-9];
            else [drawable present];
        }
    }

    static void ready(std::shared_ptr<Ticket> item) {
        auto host = item->owner;
        host->newest = item->serial;
        dispatch_async(host->worker, ^{
            if (!item->settings.sync && !item->pair && item->serial < host->newest) {
                ++host->stats->dropped;
                return;
            }
            try {
                if (item->pair) host->show(item, true);
                host->show(item, false);
            } catch (const std::exception& ex) {
                host->status->fail([NSString stringWithUTF8String:ex.what()]);
            }
        });
    }

    std::shared_ptr<Ticket> reserve() {
        auto until = requested.sync ? dispatch_time(DISPATCH_TIME_NOW, NSEC_PER_SEC) : DISPATCH_TIME_NOW;
        if (requested.sync && dispatch_semaphore_wait(synced, until)) return {};
        if (dispatch_semaphore_wait(available, until)) {
            if (requested.sync) dispatch_semaphore_signal(synced);
            return {};
        }
        for (;;) {
            auto& slot = slots[nextSlot];
            nextSlot = (nextSlot + 1) % count;
            if (!slot.taken.exchange(true)) return std::make_shared<Ticket>(shared_from_this(), slot);
        }
    }

    bool enqueue(Texture source, bool direct, float boost) {
        auto& effects = *gpu->effects;
        auto ticket = reserve();
        if (!ticket) {
            ++stats->dropped;
            effects.generation.invalidate();
            return false;
        }
        auto& slot = ticket->slot;
        ticket->serial = gpu->serial;
        ticket->boost = boost;
        gpu->outside();
        // A slot is exclusive again only after both presentation commands complete.
        // Keep the extra allocator and output only while generating frames.
        if (!effects.generation.queued && slot.middle) {
            if (slot.extra.refs.sequence) slot.extra.retire();
            slot.extra = {};
            slot.middle = nil;
        }
        ticket->pair = effects.generation.interpolate(effects.motion, source, slot.middle);
        effects.composite = ticket->pair ? source : nil;
        if (direct) {
            slot.stage = nil;
            ticket->source = source;
            slot.reading.store(identity(source));
        } else {
            ensure(slot.stage, Size::of(source), source.pixelFormat, MTLTextureUsageShaderRead);
            gpu->transfers->full(source,slot.stage);
            ticket->source = slot.stage;
        }
        auto done = gpu->timeline;
        gpu->onCommit = [done,ticket] {
            auto pendingImage = ticket;
            [done notifyListener:ticket->owner->listener atValue:ticket->serial
                         block:^(id<MTLSharedEvent>, uint64_t) { Presenter::ready(pendingImage); }];
        };
        return direct;
    }

    void close() {
        stopping = true;
        require(!dispatch_group_wait(pending, dispatch_time(DISPATCH_TIME_NOW, 5 * NSEC_PER_SEC)), "Display did not drain");
        [queue removeResidencySet:layer.residencySet];
    }
};
}

void ENTRY(connect)(JNIEnv* env, jclass, jlong handle) {
    call(env, [&] { gpu->screen = std::make_shared<Presenter>(get<CAMetalLayer*>(handle)); });
}

void ENTRY(configure)(JNIEnv* env, jclass, jint w, jint h, jboolean vsync, jboolean tearing, jlong refresh,
                      jlong pacing, jboolean hdr) {
    call(env, [&] {
        auto& display = *gpu->screen;
        if (hdr && !display.edr) display.edr = fullscreen(@"displayEDR", MTLPixelFormatRGBA16Float);
        display.requested = DisplaySettings{w,h,bool(vsync),bool(tearing),bool(hdr),uint64_t(refresh),uint64_t(pacing)};
    });
}

void ENTRY(disconnect)(JNIEnv* env, jclass) {
    call(env, [] {
        if (gpu->onCommit) gpu->submit();
        if (gpu->screen) gpu->screen->close();
        gpu->screen.reset();
    });
}

jboolean ENTRY(presenting)(JNIEnv*, jclass, jlong image) {
    auto& display = metal::gpu->screen;
    if (display) for (auto& slot : display->slots)
        if (slot.reading.load() == reinterpret_cast<void*>(image)) return true;
    return false;
}

jboolean ENTRY(present)(JNIEnv* env, jclass, jlong texture, jboolean direct, jfloat boost) {
    return call(env, [&] { return gpu->screen->enqueue(get<Texture>(texture), direct, boost); });
}

jfloat ENTRY(headroom)(JNIEnv*, jclass, jboolean potential) {
    auto& display = metal::gpu->screen;
    if (!display) return 1;
    if (potential) display->measure();
    return potential ? display->light->potential.load() : display->light->current.load();
}

jlongArray ENTRY(statistics)(JNIEnv* env, jclass) {
    auto& stats = *metal::gpu->screen->stats;
    auto& fx = metal::gpu->effects->generation;
    jlong values[] = {jlong(stats.sent.exchange(0)),jlong(stats.shown.exchange(0)),jlong(stats.dropped.exchange(0)),
                     jlong(stats.inserted.exchange(0)),jlong(stats.missed.exchange(0)),jlong(stats.latencyMicros.exchange(0)),
                     jlong(std::exchange(fx.generated,0)),jlong(std::exchange(fx.resets,0))};
    auto array = env->NewLongArray(std::size(values));
    if (array) env->SetLongArrayRegion(array,0,std::size(values),values);
    return array;
}
