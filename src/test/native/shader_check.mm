#import <Foundation/Foundation.h>
#import <Metal/Metal.h>
#include <cstdio>
#include "features.h"

static bool specialize(id<MTLLibrary> library, NSString *name, MTLFunctionConstantValues *values, const char *label) {
    NSError *error = nil;
    id<MTLFunction> fn = [library newFunctionWithName:name constantValues:values error:&error];
    if (!fn) {
        fprintf(stderr, "MTL4 specialization failed for %s (%s): %s\n",
                name.UTF8String, label, error ? error.localizedDescription.UTF8String : "unknown");
        return false;
    }
    return true;
}

int main(int argc, char **argv) {
    @autoreleasepool {
        if (argc < 2) {
            fprintf(stderr, "Usage: shader-check <terrain.metal>\n");
            return 2;
        }
        id<MTLDevice> device = MTLCreateSystemDefaultDevice();
        if (!device) {
            fprintf(stderr, "SKIP: Metal GPU unavailable in current environment\n");
            return 77;
        }
        if (![device supportsFamily:MTLGPUFamilyMetal4]) {
            fprintf(stderr, "SKIP: Metal 4 unavailable on %s\n", device.name.UTF8String);
            return 77;
        }
        NSError *error = nil;
        NSString *path = [NSString stringWithUTF8String:argv[1]];
        NSString *source = [NSString stringWithContentsOfFile:path encoding:NSUTF8StringEncoding error:&error];
        if (!source) {
            fprintf(stderr, "Cannot read shader source %s: %s\n", argv[1], error.localizedDescription.UTF8String);
            return 3;
        }
        id<MTL4Compiler> compiler = [device newCompilerWithDescriptor:[MTL4CompilerDescriptor new] error:&error];
        if (!compiler) {
            fprintf(stderr, "MTL4Compiler unavailable: %s\n", error ? error.localizedDescription.UTF8String : "unknown");
            return 4;
        }
        auto compileOptions = [MTLCompileOptions new];
        compileOptions.languageVersion = MTLLanguageVersion4_0;
        compileOptions.preserveInvariance = YES;
        auto libraryDesc = [MTL4LibraryDescriptor new];
        libraryDesc.source = source;
        libraryDesc.options = compileOptions;
        id<MTLLibrary> library = [compiler newLibraryWithDescriptor:libraryDesc error:&error];
        if (!library) {
            fprintf(stderr, "MSL 4.0 compile failed:\n%s\n", error ? error.localizedDescription.UTF8String : "unknown");
            return 5;
        }
        if (error) {
            fprintf(stderr, "MSL 4.0 warnings:\n%s\n", error.localizedDescription.UTF8String);
        }

        struct Profile {
            const char *name;
            uint quality;
            uint rate;
            uint effects;
            bool customTexture;
            bool useModels;
            bool waterOnly;
            bool shadowMesh;
        };
        constexpr uint extremeEffects =
            Feature::dynamicLights | Feature::rayShadows | Feature::indirectLight | Feature::entityShadows |
            Feature::cloudShadows | Feature::cloudReflections | Feature::playerShadows | Feature::detailMaterials |
            Feature::softLighting | Feature::coloredBlocks | Feature::bounceVolume | Feature::interactiveWater |
            Feature::wetGround | Feature::glossySurfaces | Feature::waterOptics | Feature::terrainShadows |
            Feature::scatteringSky | Feature::fogLighting | Feature::weatherClouds | Feature::blockShadows | Feature::softWater;
        constexpr uint pathTracedEffects =
            extremeEffects | Feature::pathMode | Feature::accumulation | Feature::otherWorld;
        constexpr Profile profiles[] = {
            {"balanced", 1u, 3u, 0u, false, false, false, false},
            {"balanced-dynamic", 1u, 3u, Feature::dynamicLights | Feature::cloudShadows | Feature::cloudReflections | Feature::terrainShadows, true, true, true, true},
            {"ultra", 3u, 0u, Feature::dynamicLights | Feature::rayShadows | Feature::indirectLight | Feature::entityShadows |
                Feature::coloredBlocks | Feature::terrainShadows, false, true, false, false},
            {"extreme", 3u, 0u, extremeEffects, false, true, false, false},
            {"path-traced-otherworld", 3u, 0u, pathTracedEffects, true, true, true, false},
        };
        if (argc > 2) {
            NSString *hostPath = [NSString stringWithUTF8String:argv[2]];
            libraryDesc.source = [NSString stringWithContentsOfFile:hostPath encoding:NSUTF8StringEncoding error:&error];
            if (!libraryDesc.source) {
                fprintf(stderr, "Cannot read backend shaders: %s\n", error.localizedDescription.UTF8String);
                return 7;
            }
            id<MTLLibrary> host = [compiler newLibraryWithDescriptor:libraryDesc error:&error];
            if (!host) {
                fprintf(stderr, "Backend MSL compile failed: %s\n", error.localizedDescription.UTF8String);
                return 8;
            }
            if (error) fprintf(stderr, "Backend MSL warnings: %s\n", error.localizedDescription.UTF8String);
            printf("MTL4Compiler verified %lu backend functions\n", (unsigned long)host.functionNames.count);
        }
        NSArray<NSString *> *functions = @[
            @"dispatchTerrain", @"emitTerrain", @"opaque", @"shadowCutout",
            @"lake", @"repeatLake", @"tintedLake", @"atmosphere", @"dimensionSky",
            @"traceLight", @"traceMirror", @"softenMirror", @"traceCast", @"markCast", @"markScreen", @"traceBlockShadow", @"smoothBlockShadow", @"clearBlockShadow", @"copyScene", @"applyLight", @"probeLight", @"probeLamp",
            @"svgfStep1", @"svgfStep3", @"integrateFog", @"cloudAtlas",
            @"volumetricClouds", @"bloomPrefilter", @"bloomDown", @"bloomUp", @"bloomMerge", @"occlusion",
            @"tabulateTone", @"resolveScreen", @"resolve", @"restoreTerrain",
            @"dispatchDistant", @"emitDistant", @"emitMountain", @"shadeDistant", @"compositeDistant",
            @"skyTransmittance", @"skyMultipleScattering", @"skyRadiance", @"skyAerial", @"mapEndVeils",
            @"coverage", @"spreadLight", @"modelBounds", @"castModel", @"cutModel"
        ];
        uint checked = 0;
        for (const auto &profile : profiles) {
            auto values = [MTLFunctionConstantValues new];
            bool useRays = true, mainTerrain = !profile.shadowMesh, solidCaster = profile.shadowMesh;
            bool customTexture = profile.customTexture, useModels = profile.useModels;
            bool waterOnly = profile.waterOnly, shadowMesh = profile.shadowMesh;
            uint rate = profile.rate, quality = profile.quality, effects = profile.effects;
            [values setConstantValue:&useRays type:MTLDataTypeBool atIndex:0];
            [values setConstantValue:&rate type:MTLDataTypeUInt atIndex:2];
            [values setConstantValue:&shadowMesh type:MTLDataTypeBool atIndex:3];
            [values setConstantValue:&mainTerrain type:MTLDataTypeBool atIndex:4];
            [values setConstantValue:&quality type:MTLDataTypeUInt atIndex:5];
            [values setConstantValue:&customTexture type:MTLDataTypeBool atIndex:6];
            [values setConstantValue:&effects type:MTLDataTypeUInt atIndex:7];
            [values setConstantValue:&useModels type:MTLDataTypeBool atIndex:8];
            [values setConstantValue:&solidCaster type:MTLDataTypeBool atIndex:9];
            [values setConstantValue:&waterOnly type:MTLDataTypeBool atIndex:10];
            bool off = false, on = true;
            [values setConstantValue:&off type:MTLDataTypeBool atIndex:1];
            [values setConstantValue:&on type:MTLDataTypeBool atIndex:11];
            for (NSString *name in functions) {
                if (!specialize(library, name, values, profile.name)) return 6;
                ++checked;
            }
            // Alpha-tested terrain lit at its corners, and the resolve that hands its frame to MetalFX.
            [values setConstantValue:&on type:MTLDataTypeBool atIndex:1];
            [values setConstantValue:&off type:MTLDataTypeBool atIndex:11];
            bool land = !profile.shadowMesh;
            [values setConstantValue:&land type:MTLDataTypeBool atIndex:12];
            [values setConstantValue:&land type:MTLDataTypeBool atIndex:13];
            auto split = land ? @[@"emitFar", @"farLand"] : @[];
            for (NSString *name in [@[@"emitTerrain", @"opaque", @"resolveScreen", @"resolve"] arrayByAddingObjectsFromArray:split]) {
                if (!specialize(library, name, values, profile.name)) return 6;
                ++checked;
            }
            [values setConstantValue:&off type:MTLDataTypeBool atIndex:12];
            [values setConstantValue:&off type:MTLDataTypeBool atIndex:13];
            uint submerged = effects | Feature::submergedView;
            [values setConstantValue:&submerged type:MTLDataTypeUInt atIndex:7];
            for (NSString *name in @[@"lake", @"repeatLake", @"tintedLake"]) {
                if (!specialize(library, name, values, profile.name)) return 6;
                ++checked;
            }
            // Water that gets its bottom back, among entities and without them.
            [values setConstantValue:&effects type:MTLDataTypeUInt atIndex:7];
            [values setConstantValue:&on type:MTLDataTypeBool atIndex:14];
            for (uint among = 0; among < 2; ++among) {
                [values setConstantValue:among ? &on : &off type:MTLDataTypeBool atIndex:8];
                if (!specialize(library, @"repeatLake", values, profile.name)) return 6;
                ++checked;
            }
            [values setConstantValue:&submerged type:MTLDataTypeUInt atIndex:7];
            // Before the first ray scene is published, water and glass share a raster-only pass.
            uint fullRate = 0;
            [values setConstantValue:&off type:MTLDataTypeBool atIndex:0];
            [values setConstantValue:&fullRate type:MTLDataTypeUInt atIndex:2];
            [values setConstantValue:&off type:MTLDataTypeBool atIndex:8];
            [values setConstantValue:&off type:MTLDataTypeBool atIndex:10];
            if (!specialize(library, @"lake", values, profile.name)) return 6;
            ++checked;
            [values setConstantValue:&effects type:MTLDataTypeUInt atIndex:7];
            if (!specialize(library, @"lake", values, profile.name)) return 6;
            ++checked;
        }
        printf("MTL4Compiler verified %u shader specializations on %s\n", checked, device.name.UTF8String);
        return 0;
    }
}
