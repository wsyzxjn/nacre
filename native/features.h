// Shared by terrain.mm and the packaged Metal source, so it must stay valid in both languages.

// Bits 0-25 follow the declaration order of VisualProfile.Feature.
namespace Feature {
enum Bits : unsigned {
    entityReflections = 1u << 0,
    dynamicLights = 1u << 1,
    rayShadows = 1u << 2,
    indirectLight = 1u << 3,
    entityShadows = 1u << 4,
    cloudShadows = 1u << 5,
    cloudReflections = 1u << 6,
    playerShadows = 1u << 7,
    detailMaterials = 1u << 8,
    softLighting = 1u << 9,
    coloredBlocks = 1u << 10,
    bounceVolume = 1u << 11,
    metalDenoise = 1u << 12,
    interactiveWater = 1u << 13,
    wetGround = 1u << 14,
    glossySurfaces = 1u << 15,
    waterOptics = 1u << 16,
    terrainShadows = 1u << 17,
    scatteringSky = 1u << 18,
    fogLighting = 1u << 19,
    weatherClouds = 1u << 20,
    pathMode = 1u << 21,
    accumulation = 1u << 22,
    localShadows = 1u << 23,
    blockShadows = 1u << 24,
    softWater = 1u << 25,
    // Set at runtime rather than by a profile.
    otherWorld = 1u << 26,
    surfaceMaps = 1u << 27,
    submergedView = 1u << 28
};
}

// Contents of the block volume around the camera, published by LightVolume.
namespace Field {
enum Bits : unsigned {
    emission = 1u << 0,
    glass = 1u << 1,
    water = 1u << 2
};
}

// How far from the eye placed lamps color the light and throw shadows, also up and down. Both fade out from near on.
namespace Lamps {
enum : unsigned { near = 40, reach = 64, nearHeight = 24, height = 36 };
}

namespace Landscape {
enum : unsigned { windRange = 64 };
// Which batches a draw selects. Those outside wind range neither move nor receive any light from nearby.
enum Part : unsigned { still = 1u << 0, moving = 1u << 1, remote = 1u << 2, nearby = still | moving, all = nearby | remote };
}
