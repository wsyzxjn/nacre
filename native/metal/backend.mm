#import <AppKit/AppKit.h>
#import <Metal/Metal.h>
#import <MetalFX/MetalFX.h>
#import <QuartzCore/QuartzCore.h>
#include "dev_nacre_metal_Bridge.h"
#include "world.h"
#include <algorithm>
#include <array>
#include <atomic>
#include <bit>
#include <chrono>
#include <cmath>
#include <functional>
#include <limits>
#include <memory>
#include <mutex>
#include <optional>
#include <set>
#include <stdexcept>
#include <string>
#include <unordered_map>
#include <utility>
#include <vector>
#include <mach/mach_time.h>
#include <pthread/qos.h>

#define ENTRY(name) Java_dev_nacre_metal_Bridge_##name

#include "device.hpp"
using namespace metal;
#include "timeline.hpp"
#include "pipelines.hpp"
#include "passes.hpp"
#include "transfer.hpp"
#include "effects.hpp"
#include "display.hpp"
#include "driver.hpp"
