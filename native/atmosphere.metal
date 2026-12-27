constant float groundRadius = 6360.f;
constant float airHeight = 100.f;
constant float outerRadius = groundRadius + airHeight;

struct AirSample {
    float3 extinction;
    float3 gas;
    float3 aerosol;
};

inline AirSample airAt(float altitude, float2 weather, float4 biome) {
    float height = max(altitude, 0.f);
    float humidity = biome.x, aridity = biome.y, coldness = biome.z;
    float3 rayleighTint = float3(1.f - 0.06f * coldness, 1.f, 1.f + 0.08f * coldness);
    float3 gas = float3(0.005802f, 0.013558f, 0.0331f) * rayleighTint * exp(-height / 8.f) * weather.x;
    float aerosolScale = 0.80f + 0.30f * humidity + 0.38f * aridity - 0.18f * coldness;
    float aerosolDensity = (0.00444f * aerosolScale + 0.035f * weather.y) * exp(-height / (1.2f + 0.35f * aridity)) * weather.x;
    float3 mieTint = float3(1.f + 0.16f * aridity, 1.f + 0.04f * aridity, 1.f - 0.14f * aridity);
    float3 ozone = float3(0.00065f, 0.001881f, 0.000085f) * saturate(1.f - abs(height - 25.f) / 15.f);
    return {gas + aerosolDensity + ozone * weather.x, gas, 0.9f * aerosolDensity * mieTint};
}

inline float groundCosine(float radius) {
    return -sqrt(max(0.f, (radius - groundRadius) * (radius + groundRadius))) / radius;
}

inline float airDistance(float radius, float cosine, bool ground) {
    float axis = radius * cosine;
    float boundary = ground ? groundRadius : outerRadius;
    float delta = sqrt(max(0.f, axis * axis + (boundary - radius) * (boundary + radius)));
    return max(0.f, (ground ? -delta : delta) - axis);
}

inline float radiusAt(float radius, float cosine, float distance) {
    return sqrt(radius * radius + distance * (distance + 2.f * radius * cosine));
}

inline float3 beamAt(float radius, float cosine, texture2d<half> transmission) {
    float limit = groundCosine(radius);
    if (cosine < limit) return 0.f;
    return tableColor(transmission, sqrt(saturate(float2((cosine - limit) / (1.f - limit), (radius - groundRadius) / airHeight))));
}

// Rayleigh and Mie phase functions.
inline float2 airPhase(float alignment, float asymmetry) {
    float mie = (1.f - asymmetry * asymmetry) /
                powr(1.f + asymmetry * asymmetry - 2.f * asymmetry * alignment, 1.5f);
    return float2(0.75f * (1.f + alignment * alignment), mie);
}

inline float3 airLight(AirSample air, float2 phase, float current, float solar, texture2d<half> transmission, texture2d<half> multiple) {
    float3 direct = (phase.x * air.gas + phase.y * air.aerosol) * beamAt(current, solar, transmission);
    float2 position = float2(solar * 0.5f + 0.5f, sqrt(saturate((current - groundRadius) / airHeight)));
    return direct + tableColor(multiple, position) * (air.gas + air.aerosol);
}

kernel void skyTransmittance(constant float4 &parameters [[buffer(0)]], constant float4 &biome [[buffer(1)]],
                             texture2d<half, access::write> transmission [[texture(0)]],
                             uint2 pixel [[thread_position_in_grid]], uint2 size [[threads_per_grid]]) {
    float2 coords = float2(pixel) / float2(size - 1u);
    float radius = groundRadius + airHeight * coords.y * coords.y;
    float cosine = mix(groundCosine(radius), 1.f, coords.x * coords.x);
    float reach = airDistance(radius, cosine, false);
    float3 optical = 0.f;
    float start = 0.f;
    for (uint index = 1; index <= 32; ++index) {
        float fraction = float(index) / 32.f;
        float end = reach * fraction * fraction;
        float height = radiusAt(radius, cosine, 0.5f * (start + end)) - groundRadius;
        optical += airAt(height, parameters.xy, biome).extinction * (end - start);
        start = end;
    }
    transmission.write(half4(half3(exp(-optical)), 1.h), pixel);
}

kernel void skyMultipleScattering(constant float4 &parameters [[buffer(0)]], constant float4 &biome [[buffer(1)]],
                                 texture2d<half> transmission [[texture(0)]],
                                 texture2d<half, access::write> multiple [[texture(1)]],
                                 uint2 pixel [[threadgroup_position_in_grid]], uint lane [[thread_index_in_simdgroup]],
                                 uint lanes [[threads_per_simdgroup]]) {
    float2 coords = float2(pixel) / float2(multiple.get_width() - 1, multiple.get_height() - 1);
    float radius = groundRadius + max(0.001f, airHeight * coords.y * coords.y);
    float sun = 2.f * coords.x - 1.f;
    float cosine = 2.f * (float(lane) + 0.5f) / float(lanes) - 1.f;
    float alignment = cosine * sun + cos(float(lane) * 2.399963f) *
                      sqrt(max(0.f, (1.f - cosine * cosine) * (1.f - sun * sun)));
    bool ground = cosine < groundCosine(radius);
    float reach = airDistance(radius, cosine, ground);
    float3 passing = 1.f, radiance = 0.f, fraction = 0.f;
    float start = 0.f;
    for (uint index = 1; index <= 16; ++index) {
        float portion = float(index) / 16.f;
        float end = reach * portion * portion;
        float distance = 0.5f * (start + end);
        float current = radiusAt(radius, cosine, distance);
        float solar = (radius * sun + distance * alignment) / current;
        AirSample air = airAt(current - groundRadius, parameters.xy, biome);
        float3 span = exp(-air.extinction * (end - start));
        float3 scattering = (air.gas + air.aerosol) / max(air.extinction, 1.e-8f);
        float3 weight = passing * (1.f - span) * scattering;
        radiance += weight * beamAt(current, solar, transmission);
        fraction += weight;
        passing *= span;
        start = end;
    }
    if (ground) {
        float solar = (radius * sun + reach * alignment) / groundRadius;
        radiance += passing * 0.6f * saturate(solar) * beamAt(groundRadius, solar, transmission);
    }
    float3 flux = simd_sum(radiance) / max(float(lanes) - simd_sum(fraction), 0.01f);
    if (!lane) multiple.write(half4(half3(flux), 1.h), pixel);
}

kernel void skyRadiance(constant float4 &parameters [[buffer(0)]], constant float4 &biome [[buffer(1)]],
                        texture2d<half> transmission [[texture(0)]],
                        texture2d<half> multiple [[texture(1)]], texture2d<half, access::write> sky [[texture(2)]],
                        uint2 pixel [[thread_position_in_grid]], uint2 size [[threads_per_grid]]) {
    float2 coords = float2(pixel) / float2(size - 1u);
    float radius = groundRadius + parameters.z;
    float cosine = coords.y * coords.y;
    float alignment = 1.f - 2.f * coords.x * coords.x;
    float2 phase = airPhase(alignment, 0.76f);
    float reach = airDistance(radius, cosine, false);
    float3 passing = 1.f, radiance = 0.f;
    float start = 0.f;
    for (uint index = 1; index <= 24; ++index) {
        float portion = float(index) / 24.f;
        float end = reach * portion * portion;
        float distance = 0.5f * (start + end);
        float current = radiusAt(radius, cosine, distance);
        float solar = (radius * parameters.w + distance * alignment) / current;
        AirSample air = airAt(current - groundRadius, parameters.xy, biome);
        float3 span = exp(-air.extinction * (end - start));
        radiance += passing * (1.f - span) * airLight(air, phase, current, solar, transmission, multiple) / max(air.extinction, 1.e-8f);
        passing *= span;
        start = end;
    }
    float3 color = radiance * float3(1.32f, 1.43f, 1.61f);
    color /= 1.f + 0.89f * max(0.f, color - 0.26f);
    sky.write(half4(half3(color), 1.h), pixel);
}

kernel void skyAerial(constant float4 &parameters [[buffer(0)]], constant float4 &biome [[buffer(1)]],
                      texture2d<half> transmission [[texture(0)]], texture2d<half> multiple [[texture(1)]],
                      texture3d<half, access::write> aerial [[texture(3)]],
                      uint3 voxel [[thread_position_in_grid]], uint3 size [[threads_per_grid]]) {
    if (voxel.z == 0u) {
        aerial.write(half4(0.h, 0.h, 0.h, 1.h), voxel);
        return;
    }
    float3 coords = float3(voxel) / float3(size - 1u);
    float alignment = 1.f - 2.f * coords.x * coords.x;
    float sv = coords.y * 2.f - 1.f;
    float cosine = copysign(sv * sv, sv);
    float reachKm = coords.z * coords.z * 2.048f;
    float radius = groundRadius + parameters.z;
    float2 phase = airPhase(alignment, 0.74f);
    // Keep the shorter sight lines out of the forward-scattering veil.
    float sunlight = smoothstep(-0.08f, 0.16f, parameters.w) * (1.f - parameters.y);
    float forward = smoothstep(0.40f, 1.f, alignment);
    phase.y *= mix(0.45f, 1.f, smoothstep(-0.6f, 0.08f, cosine))
             * mix(1.f, 0.74f + 0.45f * forward, sunlight);
    float3 passing = 1.f, radiance = 0.f;
    float start = 0.f;
    float baseAltBlocks = max(0.f, parameters.z * 1000.f);
    for (uint index = 1; index <= 8; ++index) {
        float portion = float(index) / 8.f;
        float end = reachKm * portion * portion;
        float distance = 0.5f * (start + end);
        float current = max(groundRadius + 0.001f, radiusAt(radius, cosine, distance));
        float rayAltBlocks = max(0.f, baseAltBlocks + distance * cosine * 1000.f);
        // Aerosols settle near the ground. Let clear foreground colors
        // give way to a cooler, denser layer over multiple ridgelines.
        float basin = exp(-rayAltBlocks / 82.f);
        float scenicDensity = 6.f + 12.f * exp(-rayAltBlocks / 260.f) + basin * (6.f + 7.f * biome.x);
        scenicDensity *= mix(0.62f, 1.32f, smoothstep(0.f, 0.43f, distance));
        float solar = (radius * parameters.w + distance * alignment) / current;
        AirSample air = airAt(current - groundRadius, parameters.xy, biome);
        float3 span = exp(-air.extinction * ((end - start) * scenicDensity));
        radiance += passing * (1.f - span) * airLight(air, phase, current, solar, transmission, multiple) / max(air.extinction, 1.e-8f);
        passing *= span;
        start = end;
    }
    float3 color = radiance * float3(1.02f, 1.12f, 1.28f);
    color *= mix(float3(1.f), float3(0.88f, 0.98f, 1.08f), sunlight * (1.f - forward));
    color /= 1.f + 1.12f * max(0.f, color - 0.22f);
    float transmittance = clamp(dot(passing, float3(0.2126f, 0.7152f, 0.0722f)), 0.12f, 1.f);
    aerial.write(half4(half3(color), half(transmittance)), voxel);
}
