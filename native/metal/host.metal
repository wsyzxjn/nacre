#include <metal_stdlib>
using namespace metal;

struct Pixel {
    float4 position [[position]];
    float2 uv;
};

vertex Pixel screenVertex(uint i [[vertex_id]]) {
    float2 p = float2((i & 1u) << 1u, i & 2u);
    return {float4(p * 2.f - 1.f, 0.f, 1.f), float2(p.x, 1.f - p.y)};
}

fragment half4 solidColor(constant float4& value [[buffer(0)]]) { return half4(value); }
struct DepthValue { float z [[depth(any)]]; };
fragment DepthValue solidDepth(constant float& value [[buffer(0)]]) { return {value}; }
fragment void onlyStencil() {}

struct Range { ulong start, target, length; };
kernel void copyRange(constant Range& span [[buffer(0)]], device const uchar* input [[buffer(1)]],
                      device uchar* output [[buffer(2)]], uint lane [[thread_position_in_grid]], uint step [[threads_per_grid]]) {
    for (ulong i = lane; i < span.length; i += step) output[span.target + i] = input[span.start + i];
}

kernel void moveRange(constant Range& span [[buffer(0)]], device uchar* data [[buffer(1)]],
                      uint lane [[thread_position_in_grid]], uint step [[threads_per_grid]]) {
    for (ulong offset = lane; offset < span.length; offset += step) {
        ulong i = span.start < span.target ? span.length - 1 - offset : offset;
        data[span.target + i] = data[span.start + i];
    }
}

struct CameraMotion {
    float4x4 previousClip;
    float4x4 previousSky;
    float4 options;
};

// RenderPearl uploads the camera in the game's Y convention. After SPIRV-Cross
// flips the vertex Y, texel (0,0) corresponds to clip (-1,-1).
kernel void cameraMotion(constant CameraMotion& camera [[buffer(0)]],
                         depth2d<float, access::read> scene [[texture(0)]],
                         texture2d<float, access::read> color [[texture(1)]],
                         texture2d<float, access::write> vectors [[texture(2)]],
                         texture2d<float, access::write> depth [[texture(3)]],
                         texture2d<float, access::write> reactive [[texture(4)]],
                         uint2 p [[thread_position_in_grid]]) {
    float z = scene.read(p);
    float2 extent = float2(scene.get_width(), scene.get_height());
    float2 pixel = float2(p) + 0.5f;
    float4 ndc = float4(pixel * (2.f / extent) - 1.f, z, 1.f);
    float4 prior = (z == 0.f ? camera.previousSky : camera.previousClip) * ndc;
    float2 velocity = 0;
    if (prior.w > 1.e-6f) velocity = (prior.xy / prior.w - ndc.xy) * (extent * 0.5f);
    vectors.write(float4(clamp(velocity, -extent, extent),0,0),p);
    depth.write(float4(z),p);
    float confidence = 0;
    if (camera.options.z > 0) confidence = saturate(camera.options.z * sqrt(saturate(color.read(p).a)));
    reactive.write(float4(confidence),p);
}

kernel void foregroundMotion(depth2d<float, access::read> hand [[texture(0)]],
                             texture2d<float, access::write> vectors [[texture(2)]],
                             texture2d<float, access::write> depth [[texture(3)]],
                             texture2d<float, access::write> reactive [[texture(4)]],
                             uint2 p [[thread_position_in_grid]]) {
    float z = hand.read(p);
    if (z <= 0.f) return;
    depth.write(float4(z), p);
    vectors.write(float4(0), p);
    reactive.write(float4(0), p);
}

inline float highlight(float3 color) {
    float light = dot(color, float3(0.2126f,0.7152f,0.0722f));
    float white = smoothstep(0.89f,1.f,light) * (1.f - smoothstep(0.12f,0.36f,max3(color.r,color.g,color.b) - min3(color.r,color.g,color.b)));
    float warmth = saturate((color.g - color.b) / max(0.01f, color.r - color.b));
    float fire = smoothstep(0.75f,0.97f,color.r) * smoothstep(0.13f,0.37f,warmth)
               * smoothstep(0.25f,0.48f,color.r - color.b) * smoothstep(-0.06f,0.025f,color.r - color.g);
    return max(white,fire);
}

fragment float4 highlightCoverage(float4 scene [[color(0)]]) { return float4(0,0,0,1.f - highlight(scene.rgb)); }
fragment float4 zeroCoverage() { return float4(0); }

fragment float4 resizeWorld(Pixel p [[stage_in]], texture2d<float> scene [[texture(0)]],
                            constant float& sharpen [[buffer(0)]]) {
    constexpr sampler linear(coord::normalized, address::clamp_to_edge, filter::linear);
    float4 center = scene.sample(linear, p.uv);
    if (sharpen > 0) {
        float3 left = scene.sample(linear, p.uv, int2(-1,0)).rgb;
        float3 right = scene.sample(linear, p.uv, int2(1,0)).rgb;
        float3 up = scene.sample(linear, p.uv, int2(0,-1)).rgb;
        float3 down = scene.sample(linear, p.uv, int2(0,1)).rgb;
        float3 low = min(min(left,right),min(up,down));
        float3 high = max(max(left,right),max(up,down));
        float3 gain = saturate(1.f - (high - low));
        float3 detail = center.rgb - (left + right + up + down) * 0.25f;
        center.rgb = saturate(center.rgb + detail * (sharpen * 0.8f) * gain);
    }
    return center;
}

fragment float4 displaySDR(Pixel p [[stage_in]], texture2d<float,access::read> scene [[texture(0)]]) {
    uint2 coord = uint2(p.position.xy);
    coord.y = scene.get_height() - 1 - coord.y;
    return float4(scene.read(coord).rgb,1);
}

fragment float4 displayEDR(Pixel p [[stage_in]], texture2d<float,access::read> scene [[texture(0)]],
                           constant float4& settings [[buffer(0)]]) {
    uint2 coord = uint2(p.position.xy);
    coord.y = scene.get_height() - 1 - coord.y;
    float4 sample = scene.read(coord);
    float3 linear = select(powr((sample.rgb + 0.055f) / 1.055f, float3(2.4f)),
                           sample.rgb / 12.92f, sample.rgb <= 0.04045f);
    float peak = max3(linear.r, linear.g, linear.b);
    float strength = 1.f - saturate(sample.a);
    float headroom = min(settings.x, max(1.2f,settings.y));
    float extra = saturate(strength) * max(0.f, headroom - 1.f);
    return float4(linear * (1.f + extra / max(0.6f,peak)),1.f);
}

fragment float4 interpolatedCoverage(Pixel p [[stage_in]], float4 current [[color(0)]],
                                     texture2d<float,access::read> world [[texture(0)]],
                                     texture2d<float,access::read> composite [[texture(1)]]) {
    uint2 q = uint2(p.position.xy);
    float3 delta = abs(composite.read(q).rgb - world.read(q).rgb);
    float visible = 1.f - smoothstep(0.01f,0.08f,max3(delta.r,delta.g,delta.b));
    return float4(0,0,0,1.f - visible * highlight(current.rgb));
}
