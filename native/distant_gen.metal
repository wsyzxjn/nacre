struct SeedGenProgramHeader {
    uint mode;
    int minY;
    int maxY;
    int seaLevel;
    uint hasSky;
    uint surfaceReg;
    uint densityReg;
    uint biomeMode;
    uint climateRegs[6];
    uint defaultSolidStyle;
    uint defaultFluidStyle;
    uint clayNoiseStack;
    uint densityStartInstr;
    uint climateInstrCount;
    uint clayBandCount;
    uint paramCount;
    uint intervalCount;
    uint stackCount;
    uint realOctaveCount;
    uint permBytes;
    uint splineNodeCount;
    uint splinePointCount;
    uint rtreeCount;
    uint rtreeRoot;
    uint biomeStyleCount;
    uint instrSlotCount;
    uint octaveSlotCount;
    uint cornerStartInstr;
    uint cornerInstrCount;
    uint blockStartInstr;
    uint blockInstrCount;
    int cellWidth;
    int cellHeight;
    uint lerpCount;
    uint treeStyleCount;
    uint lerpRegs[8];
};

struct SeedGenInstr {
    uint opDst;
    uint arg0;
    uint arg1;
    uint arg2;
};

struct SeedGenInterval {
    float threshold;
    uint reg;
};

struct SeedGenNoiseStack {
    uint firstOctave;
    uint octaveCount;
};

struct SeedGenOctave {
    uint permOffset;
    float freqXZ;
    float freqY;
    float amplitude;
    float fudgeYScale;
    float offset;       // on the axis that does not change within a tile's plane
    uint flags;
    uint pad;
};

struct SeedGenSplineNode {
    uint coordReg;
    uint firstPoint;
    uint pointCount;
    float constantValue;
};

struct SeedGenSplinePoint {
    float location;
    float derivative;
    uint childNode;
    uint pad;
};

struct SeedGenRTreeNode {
    float minP[6];
    float maxP[6];
    float offsetSq;
    uint childStart;
    uint childCount;
    uint pad;
};

struct SeedGenBiomeStyle {
    uint biomeId;
    uint topStyle;
    uint subStyle;
    uint underwaterStyle;
    uint cliffStyle;
    uint snowStyle;
    uint fluidStyle;
    uint firstTree;
    uint treeCount;
    uint flags;
    float snowMinY;
    uint pad;
};

struct SeedGenTree {
    uint leafStyle;
    uint logStyle;
    float chance;
    uint shape;         // bits 0..7 = height of the crown above the ground, bit 8 = conifer
};

struct SeedGenTileJob {
    ulong key;
    int originX;
    int originZ;
    int stride;
    uint lod;
    uint octaveBaseOffset;
    uint pad;
};

struct SeedGenTileOctave {
    float baseX;
    float baseZ;
};

struct SeedGenCell {
    short4 yMin;
    short4 yMax;
    uint biome;
};

struct SeedGenColumn {
    short4 yMin;        // Ground and crown, or up to four layers like DistantTile.MAX_SPANS.
    short4 yMax;
    short fluidTopY;
    short trunkTopY;
    uint styles0;       // low16 = top, high16 = side
    uint styles1;       // low16 = top, high16 = side
    uint cliffFluid;    // low16 = side of high walls, high16 = fluid
    uint trunkFlags;    // low16 = trunk, bit 16 = the upper span is leaves, bit 17 = the lower one goes down to the bottom, bit 18 = snow on it
    uint biomeLights;   // bits 0..7=biomeId, 8..11=blkLight, 12..15=skyLight, 16..19=fluidBlk, 20..21=fluidDepth, 22..25=skyLight of the upper span
};

static_assert(sizeof(SeedGenCell) == 24 && sizeof(SeedGenColumn) == 40, "See SeedGenGpu in distant_gen.hpp");

struct SeedGenResult {
    ulong key;
    uint opaqueCount;
    uint waterCount;
    uint totalBytes;
    uint pad;
};

struct SeedGenProbeInput {
    int wx;
    int wy;
    int wz;
    uint octaveBaseOffset;
};

struct SeedGenProbeOutput {
    float surface;
    float density;
    float climate[6];
    uint biomeIdx;
    uint topStyle;
    uint clayStyle;
    uint pad1;
};

struct SeedGenProgramView {
    device const SeedGenProgramHeader *hdr;
    device const SeedGenInstr *instrs;
    device const float4 *params;
    device const SeedGenInterval *intervals;
    device const SeedGenNoiseStack *stacks;
    device const SeedGenOctave *octaves;
    device const uchar *perms;
    device const SeedGenSplineNode *splineNodes;
    device const SeedGenSplinePoint *splinePoints;
    device const SeedGenRTreeNode *rtree;
    device const SeedGenBiomeStyle *biomes;
    device const SeedGenTree *trees;
    device const uint *clayBands;
};

inline SeedGenProgramView seedgenView(device const uchar *raw) {
    SeedGenProgramView v;
    v.hdr = reinterpret_cast<device const SeedGenProgramHeader *>(raw);
    ulong off = sizeof(SeedGenProgramHeader);
    v.instrs = reinterpret_cast<device const SeedGenInstr *>(raw + off);
    off += ulong(v.hdr->instrSlotCount) * sizeof(SeedGenInstr);
    v.params = reinterpret_cast<device const float4 *>(raw + off);
    off += ulong(v.hdr->paramCount) * sizeof(float4);
    v.intervals = reinterpret_cast<device const SeedGenInterval *>(raw + off);
    off += ulong(v.hdr->intervalCount) * sizeof(SeedGenInterval);
    v.stacks = reinterpret_cast<device const SeedGenNoiseStack *>(raw + off);
    off += ulong(v.hdr->stackCount) * sizeof(SeedGenNoiseStack);
    v.octaves = reinterpret_cast<device const SeedGenOctave *>(raw + off);
    off += ulong(v.hdr->octaveSlotCount) * sizeof(SeedGenOctave);
    v.perms = raw + off;
    off += ulong(v.hdr->permBytes);
    v.splineNodes = reinterpret_cast<device const SeedGenSplineNode *>(raw + off);
    off += ulong(v.hdr->splineNodeCount) * sizeof(SeedGenSplineNode);
    v.splinePoints = reinterpret_cast<device const SeedGenSplinePoint *>(raw + off);
    off += ulong(v.hdr->splinePointCount) * sizeof(SeedGenSplinePoint);
    v.rtree = reinterpret_cast<device const SeedGenRTreeNode *>(raw + off);
    off += ulong(v.hdr->rtreeCount) * sizeof(SeedGenRTreeNode);
    v.biomes = reinterpret_cast<device const SeedGenBiomeStyle *>(raw + off);
    off += ulong(v.hdr->biomeStyleCount) * sizeof(SeedGenBiomeStyle);
    v.trees = reinterpret_cast<device const SeedGenTree *>(raw + off);
    off += ulong(v.hdr->treeStyleCount) * sizeof(SeedGenTree);
    v.clayBands = reinterpret_cast<device const uint *>(raw + off);
    return v;
}

inline float seedgenFade(float t) {
    return t * t * t * (t * (t * 6.f - 15.f) + 10.f);
}

inline float seedgenGradDot(uint hash, float x, float y, float z) {
    switch (hash & 15u) {
        case 0u:  return  x + y;
        case 1u:  return -x + y;
        case 2u:  return  x - y;
        case 3u:  return -x - y;
        case 4u:  return  x + z;
        case 5u:  return -x + z;
        case 6u:  return  x - z;
        case 7u:  return -x - z;
        case 8u:  return  y + z;
        case 9u:  return -y + z;
        case 10u: return  y - z;
        case 11u: return -y - z;
        case 12u: return  x + y;
        case 13u: return -y + z;
        case 14u: return -x + y;
        default:  return -y - z;
    }
}

inline float seedgenPerlin(device const uchar *perm, float x, float y, float z, float fudgeYScale, float height) {
    int ix = int(floor(x));
    int iy = int(floor(y));
    int iz = int(floor(z));
    float fx = x - float(ix);
    float fy = y - float(iy);
    float fz = z - float(iz);
    float fyGrad = fy;
    if (fudgeYScale > 0.f) {
        float limit = height >= 0.f && height < fy ? height : fy;
        fyGrad -= floor(limit / fudgeYScale + 1e-4f) * fudgeYScale;
    }
    uint p0 = perm[uint(ix) & 255u];
    uint p1 = perm[uint(ix + 1) & 255u];
    uint p00 = perm[(p0 + uint(iy)) & 255u];
    uint p01 = perm[(p0 + uint(iy + 1)) & 255u];
    uint p10 = perm[(p1 + uint(iy)) & 255u];
    uint p11 = perm[(p1 + uint(iy + 1)) & 255u];

    float d000 = seedgenGradDot(perm[(p00 + uint(iz)) & 255u], fx, fyGrad, fz);
    float d100 = seedgenGradDot(perm[(p10 + uint(iz)) & 255u], fx - 1.f, fyGrad, fz);
    float d010 = seedgenGradDot(perm[(p01 + uint(iz)) & 255u], fx, fyGrad - 1.f, fz);
    float d110 = seedgenGradDot(perm[(p11 + uint(iz)) & 255u], fx - 1.f, fyGrad - 1.f, fz);
    float d001 = seedgenGradDot(perm[(p00 + uint(iz + 1)) & 255u], fx, fyGrad, fz - 1.f);
    float d101 = seedgenGradDot(perm[(p10 + uint(iz + 1)) & 255u], fx - 1.f, fyGrad, fz - 1.f);
    float d011 = seedgenGradDot(perm[(p01 + uint(iz + 1)) & 255u], fx, fyGrad - 1.f, fz - 1.f);
    float d111 = seedgenGradDot(perm[(p11 + uint(iz + 1)) & 255u], fx - 1.f, fyGrad - 1.f, fz - 1.f);

    float u = seedgenFade(fx);
    float v = seedgenFade(fy);
    float w = seedgenFade(fz);
    float x00 = mix(d000, d100, u);
    float x10 = mix(d010, d110, u);
    float x01 = mix(d001, d101, u);
    float x11 = mix(d011, d111, u);
    return mix(mix(x00, x10, v), mix(x01, x11, v), w);
}

// Vanilla's simplex noise, which it evaluates with doubles, for whole coordinates. Both are equally far from the corner of
// their cell then, by the fraction of (x + y) * (sqrt(3) - 1) / 2 over sqrt(3), and the middle corner never counts.
inline float seedgenSimplex2D(device const uchar *perm, int x, int y) {
    long skewed = long(x + y) * 402449187522L; // 40 bits of fraction
    int cell = int(skewed >> 40);
    float low = float(uint(skewed >> 8)) * (0.57735027f / 4294967296.f), high = low - 0.57735027f;
    uint i = uint(x + cell), j = uint(y + cell);
    float2 near = max(0.5f - 2.f * float2(low * low, high * high), 0.f);
    near *= near;
    near *= near;
    return 70.f * (near.x * seedgenGradDot(perm[(i + perm[j & 255u]) & 255u] % 12u, low, low, 0.f)
            + near.y * seedgenGradDot(perm[(i + 1u + perm[(j + 1u) & 255u]) & 255u] % 12u, high, high, 0.f));
}

inline float seedgenEndIsland(device const uchar *perm, int wx, int wz) {
    int qx = wx / 8;
    int qz = wz / 8;
    int hx = qx / 2;
    int hz = qz / 2;
    int rx = qx % 2;
    int rz = qz % 2;
    float best = -100.f;
    for (int dx = -12; dx <= 12; ++dx) {
        for (int dz = -12; dz <= 12; ++dz) {
            int cx = hx + dx;
            int cz = hz + dz;
            long distSq = long(cx) * long(cx) + long(cz) * long(cz);
            if (distSq > 4096L && seedgenSimplex2D(perm, cx, cz) < -0.9f) {
                // Far away vanilla's products and their sum are rounded to floats, but the remainder is exact.
                float sum = float(long(abs(cx)) * 3439L) + float(long(abs(cz)) * 147L);
                float slope = float(ulong(sum) % 13ul) + 9.f;
                float ox = float(rx - dx * 2);
                float oz = float(rz - dz * 2);
                float h = 100.f - sqrt(ox * ox + oz * oz) * slope;
                best = max(best, clamp(h, -100.f, 80.f));
            }
        }
    }
    return (best - 8.f) / 128.f;
}

inline float seedgenEvalStack(SeedGenProgramView v, uint stackIdx,
                              device const SeedGenTileOctave *tileOctaves, uint octBaseOffset,
                              float localX, float worldY, float localZ,
                              float shiftX, float shiftY, float shiftZ, bool isShiftB) {
    SeedGenNoiseStack st = v.stacks[stackIdx];
    float sum = 0.f;
    for (uint i = 0u; i < st.octaveCount; ++i) {
        uint oi = st.firstOctave + i;
        SeedGenOctave oct = v.octaves[oi];
        SeedGenTileOctave bo = tileOctaves[octBaseOffset + oi];
        device const uchar *perm = v.perms + oct.permOffset;
        float px, py, pz;
        float height = (worldY + shiftY) * oct.freqY;
        if (isShiftB) {
            px = bo.baseX + (localZ + shiftZ) * oct.freqXZ;
            py = bo.baseZ + (localX + shiftX) * oct.freqXZ;
            pz = oct.offset;
        } else {
            px = bo.baseX + (localX + shiftX) * oct.freqXZ;
            py = oct.offset + height;
            pz = bo.baseZ + (localZ + shiftZ) * oct.freqXZ;
        }
        float val = seedgenPerlin(perm, px, py, pz, oct.fudgeYScale, height);
        sum += val * oct.amplitude;
    }
    return sum;
}

// MaterialSystem.getBand offsets the world's full vertical palette with a 2D noise sample.
inline int seedgenClayOffset(SeedGenProgramView v, device const SeedGenTileOctave *octaves, uint base, float2 local) {
    float shift = seedgenEvalStack(v, v.hdr->clayNoiseStack, octaves, base, local.x, 0.f, local.y, 0.f, 0.f, 0.f, false);
    return int(floor(4.f * shift + 0.5f));
}

inline uint seedgenClayBand(SeedGenProgramView v, int y, int shift) {
    int count = int(v.hdr->clayBandCount);
    return v.clayBands[(y + shift + count) % count];
}

inline float seedgenEvalSpline(SeedGenProgramView v, uint rootIdx, thread const float *regs) {
    struct Frame {
        uint node;
        uint state;
        uint ptIdx;
        float x;
        float v0;
    };
    Frame stack[10];
    int sp = 0;
    stack[0] = {rootIdx, 0u, 0u, 0.f, 0.f};
    float retVal = 0.f;

    while (sp >= 0) {
        Frame f = stack[sp];
        SeedGenSplineNode nd = v.splineNodes[f.node];
        if (nd.coordReg == 0xFFFFu || nd.pointCount == 0u) {
            retVal = nd.constantValue;
            --sp;
            continue;
        }
        if (f.state == 0u) {
            float x = regs[nd.coordReg];
            uint first = nd.firstPoint;
            uint count = nd.pointCount;
            if (x < v.splinePoints[first].location) {
                stack[sp].state = 3u;
                stack[sp].ptIdx = first;
                stack[sp].x = x;
                stack[++sp] = {v.splinePoints[first].childNode, 0u, 0u, 0.f, 0.f};
                continue;
            }
            if (x >= v.splinePoints[first + count - 1u].location) {
                uint last = first + count - 1u;
                stack[sp].state = 3u;
                stack[sp].ptIdx = last;
                stack[sp].x = x;
                stack[++sp] = {v.splinePoints[last].childNode, 0u, 0u, 0.f, 0.f};
                continue;
            }
            uint lo = 0u, hi = count - 1u;
            while (lo + 1u < hi) {
                uint mid = (lo + hi) >> 1u;
                if (v.splinePoints[first + mid].location <= x) lo = mid;
                else hi = mid;
            }
            stack[sp].state = 1u;
            stack[sp].ptIdx = first + lo;
            stack[sp].x = x;
            stack[++sp] = {v.splinePoints[first + lo].childNode, 0u, 0u, 0.f, 0.f};
        } else if (f.state == 1u) {
            stack[sp].v0 = retVal;
            stack[sp].state = 2u;
            stack[++sp] = {v.splinePoints[f.ptIdx + 1u].childNode, 0u, 0u, 0.f, 0.f};
        } else if (f.state == 2u) {
            SeedGenSplinePoint p0 = v.splinePoints[f.ptIdx];
            SeedGenSplinePoint p1 = v.splinePoints[f.ptIdx + 1u];
            float dx = p1.location - p0.location;
            float t = (f.x - p0.location) / max(dx, 1e-6f);
            float v0 = f.v0;
            float v1 = retVal;
            float a = p0.derivative * dx - (v1 - v0);
            float b = -p1.derivative * dx + (v1 - v0);
            retVal = mix(v0, v1, t) + t * (1.f - t) * mix(a, b, t);
            --sp;
        } else {
            SeedGenSplinePoint p = v.splinePoints[f.ptIdx];
            retVal = retVal + p.derivative * (f.x - p.location);
            --sp;
        }
    }
    return retVal;
}

// Returns the instruction to go on with, which is past the end if that lies in a branch to skip.
[[gnu::noinline]] uint seedgenExecFlat(SeedGenProgramView v,
                            device const SeedGenTileOctave *tileOctaves, uint octBaseOffset,
                            uint startInstr, uint endInstr,
                            int originX, int originZ,
                            float localX, float worldY, float localZ,
                            thread float *regs) {
    struct CoordState {
        float lx, wy, lz;
        int ox, oz;
    };
    CoordState coordStack[4];
    int csp = 0;
    float curLX = localX;
    float curWY = worldY;
    float curLZ = localZ;
    int curOX = originX;
    int curOZ = originZ;

    uint pc = startInstr;
    for (; pc < endInstr; ++pc) {
        SeedGenInstr ins = v.instrs[pc];
        uint op = ins.opDst & 0xFFFFu;
        uint dst = ins.opDst >> 16u;

        switch (op) {
            case 0u: { // OP_CONST
                regs[dst] = as_type<float>(ins.arg0);
                break;
            }
            case 1u: { // OP_GRADIENT
                uint axis = ins.arg0 & 3u;
                uint tiling = (ins.arg0 >> 2u) & 3u;
                float4 p = v.params[ins.arg1];
                float coord = axis == 0u ? (float(curOX) + curLX) : (axis == 1u ? curWY : (float(curOZ) + curLZ));
                float span = p.y - p.x;
                if (abs(span) < 1e-6f) {
                    regs[dst] = p.z;
                } else if (tiling == 0u) {
                    float lo = min(p.x, p.y);
                    float hi = max(p.x, p.y);
                    float clamped = clamp(coord, lo, hi);
                    regs[dst] = p.z + (clamped - p.x) * ((p.w - p.z) / span);
                } else if (tiling == 1u) {
                    float t = fract((coord - p.x) / span);
                    regs[dst] = mix(p.z, p.w, t);
                } else {
                    float m = fract(((coord - p.x) / span) * 0.5f) * 2.f;
                    float t = m > 1.f ? 2.f - m : m;
                    regs[dst] = mix(p.z, p.w, t);
                }
                break;
            }
            case 2u: { // OP_DISTANCE
                float4 p = v.params[ins.arg1];
                float dx = abs((float(curOX) + curLX) - p.x);
                float dy = abs(curWY - p.y);
                float dz = abs((float(curOZ) + curLZ) - p.z);
                uint metric = ins.arg0;
                float res = 0.f;
                if (metric == 0u) res = sqrt(dx * dx + dy * dy + dz * dz);
                else if (metric == 1u) res = dx * dx + dy * dy + dz * dz;
                else if (metric == 2u) res = dx + dy + dz;
                else res = max(dx, max(dy, dz));
                regs[dst] = res;
                break;
            }
            case 3u: { // OP_END_ISLAND
                SeedGenOctave oct = v.octaves[ins.arg0];
                regs[dst] = seedgenEndIsland(v.perms + oct.permOffset, curOX + int(curLX), curOZ + int(curLZ));
                break;
            }
            case 4u: { // OP_NOISE
                uint stackIdx = ins.arg0 & 0xFFFFu;
                uint flags = ins.arg0 >> 16u;
                float4 p = v.params[ins.arg1];
                float sx = 0.f, sy = 0.f, sz = 0.f;
                if (flags & 1u) {
                    uint rx = ins.arg2 & 0xFFu;
                    uint ry = (ins.arg2 >> 8u) & 0xFFu;
                    uint rz = (ins.arg2 >> 16u) & 0xFFu;
                    if (rx != 0xFFu) sx = regs[rx] * p.x;
                    if (ry != 0xFFu) sy = regs[ry] * p.y;
                    if (rz != 0xFFu) sz = regs[rz] * p.x;
                }
                bool shiftB = (flags & 2u) != 0u;
                regs[dst] = seedgenEvalStack(v, stackIdx, tileOctaves, octBaseOffset,
                                             curLX, curWY, curLZ, sx, sy, sz, shiftB) * p.z;
                break;
            }
            case 5u: { // OP_UNARY
                float x = regs[ins.arg1];
                float r = x;
                switch (ins.arg0) {
                    case 0u: r = abs(x); break;
                    case 1u: r = x * x; break;
                    case 2u: r = x * x * x; break;
                    case 3u: r = x > 0.f ? sqrt(x) : 0.f; break;
                    case 4u: r = x > 0.f ? x : x * 0.5f; break;
                    case 5u: r = x > 0.f ? x : x * 0.25f; break;
                    case 6u: r = abs(x) > 1e-7f ? (1.f / x) : 0.f; break;
                    case 7u: r = -x; break;
                    case 8u: {
                        float c = clamp(x, -1.f, 1.f);
                        r = c * 0.5f - (c * c * c) / 24.f;
                        break;
                    }
                    case 9u: r = x > 0.f ? log(x) : -1000.f; break;
                    case 10u: r = x > 0.f ? 1.f : (x < 0.f ? -1.f : 0.f); break;
                }
                regs[dst] = r;
                break;
            }
            case 6u: { // OP_BINARY
                float l = regs[ins.arg1 & 0xFFFFu];
                float r = regs[ins.arg1 >> 16u];
                float out = l;
                switch (ins.arg0) {
                    case 0u: out = l + r; break;
                    case 1u: out = l - r; break;
                    case 2u: out = l * r; break;
                    case 3u: out = abs(r) > 1e-7f ? (l / r) : 0.f; break;
                    case 4u: out = min(l, r); break;
                    case 5u: out = max(l, r); break;
                }
                regs[dst] = out;
                break;
            }
            case 7u: { // OP_CLAMP
                float4 p = v.params[ins.arg1];
                regs[dst] = clamp(regs[ins.arg0], p.x, p.y);
                break;
            }
            case 8u: { // OP_LERP
                float a = regs[ins.arg0];
                float f = regs[ins.arg1 & 0xFFFFu];
                float s = regs[ins.arg1 >> 16u];
                regs[dst] = mix(f, s, a);
                break;
            }
            case 9u: { // OP_POW
                float b = regs[ins.arg0];
                float e = regs[ins.arg1];
                regs[dst] = b > 0.f ? pow(b, e) : (b == 0.f && e == 0.f ? 1.f : 0.f);
                break;
            }
            case 10u: { // OP_ROUND
                float x = regs[ins.arg1 & 0xFFFFu];
                float m = regs[ins.arg1 >> 16u];
                float q = abs(m) > 1e-7f ? (x / m) : x;
                if (ins.arg0 == 0u) q = floor(q);
                else if (ins.arg0 == 1u) q = round(q);
                else if (ins.arg0 == 2u) q = ceil(q);
                else q = trunc(q);
                regs[dst] = q * m;
                break;
            }
            case 11u: { // OP_RANGE_CHOICE
                float x = regs[ins.arg0 & 0xFFu];
                float inV = regs[(ins.arg0 >> 8u) & 0xFFu];
                float outV = regs[(ins.arg0 >> 16u) & 0xFFu];
                float4 p = v.params[ins.arg1];
                regs[dst] = (x >= p.x && x < p.y) ? inV : outV;
                break;
            }
            case 12u: { // OP_INTERVAL_SELECT
                float x = regs[ins.arg0];
                uint offset = ins.arg1 & 0xFFFFu;
                uint count = ins.arg1 >> 16u;
                uint chosen = v.intervals[offset + count - 1u].reg;
                for (uint i = 0u; i < count; ++i) {
                    if (x < v.intervals[offset + i].threshold) {
                        chosen = v.intervals[offset + i].reg;
                        break;
                    }
                }
                regs[dst] = regs[chosen];
                break;
            }
            case 13u: { // OP_SPLINE
                regs[dst] = seedgenEvalSpline(v, ins.arg0, regs);
                break;
            }
            case 14u: { // OP_FIND_TOP_SURFACE (not nested inside another find-top-surface)
                uint subStart = (ins.arg0 >> 8u) & 0xFFFu;
                uint subLen = (ins.arg0 >> 20u) & 0xFFFu;
                regs[dst] = float(int(ins.arg1));
                pc = subStart + subLen - 1u;
                break;
            }
            case 15u: { // OP_BLENDED_NOISE
                uint s0 = ins.arg0;
                float mainVal = seedgenEvalStack(v, s0 + 2u, tileOctaves, octBaseOffset,
                                                 curLX, curWY, curLZ, 0.f, 0.f, 0.f, false);
                float alpha = saturate(mainVal + 0.5f);
                float res;
                if (alpha <= 0.f) {
                    res = seedgenEvalStack(v, s0, tileOctaves, octBaseOffset, curLX, curWY, curLZ, 0.f, 0.f, 0.f, false);
                } else if (alpha >= 1.f) {
                    res = seedgenEvalStack(v, s0 + 1u, tileOctaves, octBaseOffset, curLX, curWY, curLZ, 0.f, 0.f, 0.f, false);
                } else {
                    float lo = seedgenEvalStack(v, s0, tileOctaves, octBaseOffset, curLX, curWY, curLZ, 0.f, 0.f, 0.f, false);
                    float hi = seedgenEvalStack(v, s0 + 1u, tileOctaves, octBaseOffset, curLX, curWY, curLZ, 0.f, 0.f, 0.f, false);
                    res = mix(lo, hi, alpha);
                }
                regs[dst] = res;
                break;
            }
            case 16u: { // OP_PUSH_WARP
                if (csp < 4) coordStack[csp++] = {curLX, curWY, curLZ, curOX, curOZ};
                curLX += regs[ins.arg0 & 0xFFu];
                curWY += regs[(ins.arg0 >> 8u) & 0xFFu];
                curLZ += regs[(ins.arg0 >> 16u) & 0xFFu];
                break;
            }
            case 17u: { // OP_PUSH_SLICE
                if (csp < 4) coordStack[csp++] = {curLX, curWY, curLZ, curOX, curOZ};
                int fixedCoord = int(ins.arg1);
                if (ins.arg0 == 0u) curLX = float(fixedCoord - curOX);
                else if (ins.arg0 == 1u) curWY = float(fixedCoord);
                else curLZ = float(fixedCoord - curOZ);
                break;
            }
            case 18u: { // OP_POP_COORD
                if (csp > 0) {
                    CoordState prev = coordStack[--csp];
                    curLX = prev.lx;
                    curWY = prev.wy;
                    curLZ = prev.lz;
                    curOX = prev.ox;
                    curOZ = prev.oz;
                }
                break;
            }
            case 19u: { // OP_COPY
                regs[dst] = regs[ins.arg0];
                break;
            }
            case 20u: { // OP_SKIP
                float x = regs[ins.arg0];
                float4 p = v.params[ins.arg1];
                bool inside = x >= p.x && x < p.y;
                if (inside != ((ins.arg2 >> 16u) != 0u)) pc += ins.arg2 & 0xFFFFu;
                break;
            }
        }
    }
    return pc;
}

inline void seedgenExecRange(SeedGenProgramView v,
                             device const SeedGenTileOctave *tileOctaves, uint octBaseOffset,
                             uint startInstr, uint endInstr,
                             int originX, int originZ,
                             float localX, float worldY, float localZ,
                             thread float *regs) {
    uint pc = startInstr;
    while (pc < endInstr) {
        SeedGenInstr ins = v.instrs[pc];
        uint op = ins.opDst & 0xFFFFu;
        if (op == 14u) {
            uint dst = ins.opDst >> 16u;
            uint upperReg = ins.arg0 & 0xFFu;
            uint subStart = (ins.arg0 >> 8u) & 0xFFFu;
            uint subLen = (ins.arg0 >> 20u) & 0xFFFu;
            int lowerBound = int(ins.arg1);
            int cellH = max(1, int(ins.arg2 & 0xFFFFu));
            uint densOut = ins.arg2 >> 16u;
            int topY = int(floor(clamp(regs[upperReg], float(lowerBound - cellH), float(v.hdr->maxY)) / float(cellH))) * cellH;
            int found = lowerBound;
            if (topY >= lowerBound) {
                for (int y = topY; y >= lowerBound; y -= cellH) {
                    seedgenExecFlat(v, tileOctaves, octBaseOffset, subStart, subStart + subLen,
                                    originX, originZ, localX, float(y), localZ, regs);
                    if (regs[densOut] > 0.f) {
                        found = y;
                        break;
                    }
                }
            }
            regs[dst] = float(found);
            pc = subStart + subLen;
        } else {
            uint segEnd = pc + 1u;
            while (segEnd < endInstr && (v.instrs[segEnd].opDst & 0xFFFFu) != 14u) ++segEnd;
            pc = seedgenExecFlat(v, tileOctaves, octBaseOffset, pc, segEnd,
                                 originX, originZ, localX, worldY, localZ, regs);
        }
    }
}

inline float seedgenBoxDistSq(device const SeedGenRTreeNode &node, thread const float *target) {
    float distSq = node.offsetSq;
    for (uint c = 0u; c < 6u; ++c) {
        float v = target[c];
        float d = max(max(node.minP[c] - v, v - node.maxP[c]), 0.f);
        distSq += d * d;
    }
    return distSq;
}

inline uint seedgenLookupBiome(SeedGenProgramView v, int wx, int wz, thread const float *climate) {
    if (v.hdr->biomeMode == 0u || v.hdr->biomeStyleCount <= 1u) return 0u;
    if (v.hdr->biomeMode == 2u) {
        // TheEndBiomeSource classification (indices: 0=end, 1=highlands, 2=midlands, 3=islands, 4=barrens).
        long qx = long(wx >> 4);
        long qz = long(wz >> 4);
        if (qx * qx + qz * qz <= 4096L) return 0u;
        float erosion = climate[3];
        if (erosion > 0.25f) return min(1u, v.hdr->biomeStyleCount - 1u);
        if (erosion >= -0.0625f) return min(2u, v.hdr->biomeStyleCount - 1u);
        if (erosion < -0.21875f) return min(3u, v.hdr->biomeStyleCount - 1u);
        return min(4u, v.hdr->biomeStyleCount - 1u);
    }
    // Iterative 6D R-Tree branch-and-bound nearest-neighbor search (prune before push, visit nearest first).
    uint stack[64];
    int sp = 0;
    stack[0] = v.hdr->rtreeRoot;
    float bestDist = 1e30f;
    uint bestBiome = 0u;
    while (sp >= 0) {
        uint idx = stack[sp--];
        device const SeedGenRTreeNode &nd = v.rtree[idx];
        float d = seedgenBoxDistSq(nd, climate);
        if (d >= bestDist) continue;
        if (nd.childCount == 0u) {
            bestDist = d;
            bestBiome = nd.childStart;
        } else {
            uint start = nd.childStart;
            uint cnt = min(nd.childCount, 8u);
            uint childIdx[8];
            float childDist[8];
            uint keepCnt = 0u;
            for (uint i = 0u; i < cnt; ++i) {
                float cd = seedgenBoxDistSq(v.rtree[start + i], climate);
                if (cd < bestDist) {
                    childIdx[keepCnt] = start + i;
                    childDist[keepCnt] = cd;
                    ++keepCnt;
                }
            }
            for (uint a = 0u; a < keepCnt; ++a) {
                for (uint b = a + 1u; b < keepCnt; ++b) {
                    if (childDist[b] > childDist[a]) {
                        float td = childDist[a]; childDist[a] = childDist[b]; childDist[b] = td;
                        uint ti = childIdx[a]; childIdx[a] = childIdx[b]; childIdx[b] = ti;
                    }
                }
            }
            for (uint i = 0u; i < keepCnt && sp < 63; ++i) {
                stack[++sp] = childIdx[i];
            }
        }
    }
    return min(bestBiome, v.hdr->biomeStyleCount - 1u);
}

struct SeedGenPlace {
    SeedGenProgramView program;
    device const SeedGenTileOctave *octaves;
    uint octaveBase;
    int originX;
    int originZ;
    float localX;
    float localZ;
};

inline void seedgenRun(thread const SeedGenPlace &place, uint start, uint count, int y, thread float *regs) {
    seedgenExecRange(place.program, place.octaves, place.octaveBase, start, start + count,
                     place.originX, place.originZ, place.localX, float(y), place.localZ, regs);
}

// What vanilla interpolates between the corners of its density cells.
struct SeedGenCorner {
    float value[8];
};

inline SeedGenCorner seedgenCorner(thread const SeedGenPlace &place, int y, thread float *regs) {
    device const SeedGenProgramHeader &hdr = *place.program.hdr;
    seedgenRun(place, hdr.cornerStartInstr, hdr.cornerInstrCount, y, regs);
    SeedGenCorner corner;
    for (uint i = 0u; i < 8u; ++i) corner.value[i] = i < hdr.lerpCount ? regs[hdr.lerpRegs[i]] : 0.f;
    return corner;
}

inline bool seedgenSolid(thread const SeedGenPlace &place, thread const SeedGenCorner &low, thread const SeedGenCorner &high,
                         float t, int y, thread float *regs) {
    device const SeedGenProgramHeader &hdr = *place.program.hdr;
    for (uint i = 0u; i < hdr.lerpCount; ++i) regs[hdr.lerpRegs[i]] = mix(low.value[i], high.value[i], t);
    seedgenRun(place, hdr.blockStartInstr, hdr.blockInstrCount, y, regs);
    return regs[hdr.densityReg] > 0.f;
}

inline int seedgenFloorTo(int value, int step) {
    int rest = value % step;
    return value - (rest < 0 ? rest + step : rest);
}

// A gap below an overhang can be slightly negative. Climb two cells at a time until
// the density is clearly air, then search every block on the way down.
inline int seedgenSurface(thread const SeedGenPlace &place, int estimate, thread float *regs) {
    device const SeedGenProgramHeader &hdr = *place.program.hdr;
    int step = hdr.cellHeight;
    int y = clamp(seedgenFloorTo(estimate + 2 * step, step), hdr.minY, hdr.maxY);
    SeedGenCorner low = seedgenCorner(place, y, regs);
    while (y < hdr.maxY) {
        seedgenSolid(place, low, low, 0.f, y, regs);
        if (regs[hdr.densityReg] < -0.1f) break;
        y = min(y + 2 * step, hdr.maxY);
        low = seedgenCorner(place, y, regs);
    }
    while (y > hdr.minY) {
        SeedGenCorner high = low;
        y -= step;
        low = seedgenCorner(place, y, regs);
        for (int i = step - 1; i >= 0; --i) {
            if (y + i < hdr.maxY && seedgenSolid(place, low, high, float(i) / float(step), y + i, regs)) return max(y + i, hdr.minY);
        }
    }
    return hdr.minY;
}

// The 8x8 group shares the density samples at the corners around its columns. Alternate between
// two planes so writing the next one never overwrites values still being read by another SIMD group.
inline SeedGenCorner seedgenAcross(threadgroup const SeedGenCorner *grid, uint index, float2 f, uint count) {
    SeedGenCorner result;
    for (uint i = 0; i < count; ++i) {
        float a = mix(grid[index].value[i], grid[index + 1].value[i], f.x);
        float b = mix(grid[index + 8].value[i], grid[index + 9].value[i], f.x);
        result.value[i] = mix(a, b, f.y);
    }
    return result;
}

// Like DistantTile.addSpan, merge into the last span once all four are taken.
inline void seedgenFloors(thread const SeedGenPlace &place, thread float *regs, thread SeedGenCell &cell,
                          int stride, uint2 lane, threadgroup SeedGenCorner *grid) {
    device const SeedGenProgramHeader &hdr = *place.program.hdr;
    int step = hdr.cellHeight;
    int start = seedgenFloorTo(hdr.minY, step);
    int width = hdr.cellWidth;
    bool fine = stride < width;
    SeedGenPlace corner = place;
    float cornerRegs[128];
    uint sample = 0;
    float2 fraction = 0.f;
    bool writer = false;
    if (fine) {
        int2 local = int2(place.localX, place.localZ);
        int2 first = local - int2(lane) * stride;
        int2 base = int2(seedgenFloorTo(first.x, width), seedgenFloorTo(first.y, width));
        int2 at = (local - base) / width;
        fraction = float2(local - base - at * width) / float(width);
        sample = uint(at.y * 8 + at.x);
        writer = all(int2(lane) <= (first + 7 * stride - base) / width + 1);
        if (writer) {
            int2 position = base + int2(lane) * width;
            corner.localX = float(position.x);
            corner.localZ = float(position.y);
            seedgenRun(corner, 0u, hdr.densityStartInstr, hdr.seaLevel, cornerRegs);
        }
    }
    SeedGenCorner low;
    bool inside = false;
    int floors = 0;
    for (int y = start - step; y < hdr.maxY; y += step) {
        SeedGenCorner high;
        if (fine) {
            threadgroup SeedGenCorner *plane = grid + (((y - start + step) / step) & 1) * 64;
            if (writer) plane[lane.y * 8 + lane.x] = seedgenCorner(corner, y + step, cornerRegs);
            threadgroup_barrier(mem_flags::mem_threadgroup);
            high = seedgenAcross(plane, sample, fraction, hdr.lerpCount);
        } else {
            high = seedgenCorner(place, y + step, regs);
        }
        for (int i = 0; i < step; ++i) {
            int at = y + i;
            if (at < hdr.minY || at >= hdr.maxY) continue;
            bool solid = seedgenSolid(place, low, high, float(i) / float(step), at, regs);
            if (solid && !inside && floors < 4) cell.yMin[floors++] = short(at);
            if (solid) cell.yMax[floors - 1] = short(at);
            inside = solid;
        }
        low = high;
    }
}

// Terrain is only evaluated where vanilla does so too, at the corners of its density cells. Tiles whose columns are
// closer together than that get a grid of corners instead.
kernel void seedgenCells(device const uchar *programRaw [[buffer(0)]],
                         device const SeedGenTileJob *jobs [[buffer(1)]],
                         device const SeedGenTileOctave *tileOctaves [[buffer(2)]],
                         device SeedGenCell *cells [[buffer(3)]],
                         uint3 gid [[thread_position_in_grid]],
                         uint3 lane [[thread_position_in_threadgroup]]) {
    threadgroup SeedGenCorner grid[2 * 64];
    SeedGenProgramView v = seedgenView(programRaw);
    device const SeedGenProgramHeader &hdr = *v.hdr;
    SeedGenTileJob job = jobs[gid.z];
    bool fine = hdr.mode == 0u && job.stride < hdr.cellWidth;
    int step = fine ? hdr.cellWidth : job.stride;
    uint side = fine ? uint(32 * job.stride / step + 3) : 34u;
    bool outside = gid.x >= side || gid.y >= side;
    // The last group still needs all its lanes at the barriers.
    if (outside && (hdr.mode == 0u || job.stride >= hdr.cellWidth)) return;

    SeedGenPlace place;
    place.program = v;
    place.octaves = tileOctaves;
    place.octaveBase = job.octaveBaseOffset;
    place.originX = job.originX;
    place.originZ = job.originZ;
    int2 local = (int2(gid.xy) - 1) * step;
    place.localX = float(local.x);
    place.localZ = float(local.y);

    float regs[128];
    seedgenRun(place, 0u, hdr.densityStartInstr, hdr.seaLevel, regs);

    SeedGenCell cell;
    cell.yMin = short4(1);
    cell.yMax = short4(0);
    if (hdr.mode == 0u) {
        int estimate = hdr.surfaceReg != 0xFFFFu ? int(floor(regs[hdr.surfaceReg])) : hdr.seaLevel;
        cell.yMin.x = short(hdr.minY);
        cell.yMax.x = short(seedgenSurface(place, estimate, regs));
    } else {
        seedgenFloors(place, regs, cell, job.stride, lane.xy, grid);
        if (outside) return;
    }

    int surface = cell.yMin.x <= cell.yMax.x ? int(cell.yMax.x) : hdr.seaLevel;
    seedgenRun(place, hdr.densityStartInstr, hdr.climateInstrCount, surface, regs);
    float climate[6];
    for (uint c = 0u; c < 6u; ++c) {
        uint reg = hdr.climateRegs[c];
        climate[c] = reg != 0xFFFFu ? regs[reg] : 0.f;
    }
    cell.biome = seedgenLookupBiome(v, job.originX + local.x, job.originZ + local.y, climate);
    cells[gid.z * 1156u + gid.y * 34u + gid.x] = cell;
}

inline int seedgenGround(device const SeedGenCell *cells, int width, int2 local) {
    int2 p = local + width;
    int2 corner = p / width;
    float2 f = float2(p - corner * width) / float(width);
    device const SeedGenCell *at = cells + corner.y * 34 + corner.x;
    float2 west = float2(at[0].yMax.x, at[34].yMax.x);
    float2 east = float2(at[1].yMax.x, at[35].yMax.x);
    float2 across = mix(west, east, f.x);
    return int(floor(mix(across.x, across.y, f.y) + 0.5f));
}

// Turns the evaluated terrain into columns of blocks with the looks of their biome, and plants trees.
kernel void seedgenColumns(device const uchar *programRaw [[buffer(0)]],
                           device const SeedGenTileJob *jobs [[buffer(1)]],
                           device const SeedGenCell *cells [[buffer(2)]],
                           device SeedGenColumn *columns [[buffer(3)]],
                           device const SeedGenTileOctave *octaves [[buffer(4)]],
                           uint3 gid [[thread_position_in_grid]]) {
    if (gid.x >= 34u || gid.y >= 34u) return;
    SeedGenProgramView v = seedgenView(programRaw);
    device const SeedGenProgramHeader &hdr = *v.hdr;
    SeedGenTileJob job = jobs[gid.z];
    device const SeedGenCell *grid = cells + gid.z * 1156u;
    bool fine = hdr.mode == 0u && job.stride < hdr.cellWidth;
    int2 local = (int2(gid.xy) - 1) * job.stride;
    int2 world = int2(job.originX, job.originZ) + local;
    uint2 at = fine ? uint2((local + hdr.cellWidth) / hdr.cellWidth) : gid.xy;
    SeedGenCell cell = grid[at.y * 34u + at.x];
    SeedGenBiomeStyle bs = v.biomes[cell.biome];
    uint topStyle = bs.topStyle ? bs.topStyle : hdr.defaultSolidStyle;
    uint sideStyle = bs.subStyle ? bs.subStyle : hdr.defaultSolidStyle;
    uint sky = hdr.hasSky ? 15u : 0u;

    SeedGenColumn col;
    col.yMin = cell.yMin;
    col.yMax = cell.yMax;
    col.fluidTopY = -32768;
    col.trunkTopY = -32768;
    col.styles1 = 0u;
    col.cliffFluid = 0u;
    col.trunkFlags = cell.yMin.x <= hdr.minY ? 1u << 17u : 0u;

    if (hdr.mode == 0u) {
        int ground = fine ? seedgenGround(grid, hdr.cellWidth, local) : int(cell.yMax.x);
        int sea = hdr.seaLevel - 1;
        uint cliffStyle = bs.cliffStyle ? bs.cliffStyle : hdr.defaultSolidStyle;
        uint groundSky = sky;
        uint hash = distantTreeHash(world.x >> 2, world.y >> 2);
        float snowLine = bs.snowStyle ? bs.snowMinY + float(int(hash & 15u) - 8) : 1e9f;
        int crownMin = 1, crownMax = 0;
        uint leaves = 0u;
        if (ground < sea) {
            // Soil and sand give way to gravel or bare rock in deeper water.
            topStyle = sea - ground <= 8 || bs.underwaterStyle == 0u ? sideStyle : bs.underwaterStyle;
            col.fluidTopY = short(sea);
            col.cliffFluid = (bs.fluidStyle ? bs.fluidStyle : hdr.defaultFluidStyle) << 16u;
            groundSky = uint(max(0, int(sky) - (sea - ground)));
        } else {
            if ((bs.flags & 1u) != 0u && hdr.clayBandCount != 0u) {
                int shift = seedgenClayOffset(v, octaves, job.octaveBaseOffset, float2(local));
                // Sample the same soil and rock depths as SeedGenCompiler.registerBiome.
                sideStyle = seedgenClayBand(v, ground - 2, shift);
                cliffStyle = seedgenClayBand(v, ground - 11, shift);
            }
            if (bs.treeCount != 0u && job.stride >= 4) {
                // Woods close up with distance, just like where explored terrain is downsampled.
                float total = 0.f;
                for (uint i = 0u; i < bs.treeCount; ++i) total += v.trees[bs.firstTree + i].chance;
                float cover = 1.5f * total / (1.f + 0.6f * total);
                cover = min(1.f, cover * (1.f + 0.45f * float(job.lod) * cover));
                float pick = float(hash >> 16u) / 65536.f;
                if (pick < cover) {
                    pick *= total / cover;
                    uint kind = 0u;
                    while (kind + 1u < bs.treeCount && pick >= v.trees[bs.firstTree + kind].chance) pick -= v.trees[bs.firstTree + kind++].chance;
                    SeedGenTree tree = v.trees[bs.firstTree + kind];
                    int rise = max(1, int(tree.shape & 255u) + int((hash >> 5u) % 3u) - 1);
                    crownMin = ground + min(rise, (tree.shape & 256u) != 0u ? 2 : max(1, rise - 3));
                    crownMax = ground + rise;
                    leaves = tree.leafStyle & 0xFFFFu;
                    col.trunkFlags |= tree.logStyle & 0xFFFFu;
                }
            } else if (bs.treeCount != 0u) {
                // One tree at most in each square of 4x4 blocks, with a crown that is 5 blocks wide. A wider column is below
                // it if most of its blocks are.
                int reach = job.stride - 1;
                int2 first = (world - 2) >> 2, last = (world + reach + 2) >> 2;
                for (int z = first.y; z <= last.y; ++z) {
                    for (int x = first.x; x <= last.x; ++x) {
                        uint hash = distantTreeHash(x, z);
                        float pick = float(hash & 0xFFFFu) / 65536.f;
                        uint kind = 0u;
                        while (kind < bs.treeCount && pick >= v.trees[bs.firstTree + kind].chance) pick -= v.trees[bs.firstTree + kind++].chance;
                        if (kind == bs.treeCount) continue;
                        SeedGenTree tree = v.trees[bs.firstTree + kind];
                        int2 root = int2(x, z) * 4 + distantTreeOffset(hash);
                        int2 away = max(max(world - root, root - world - reach), 0);
                        int ring = max(away.x, away.y);
                        if (ring > 2 || (away.x + away.y == 4 && (reach != 0 || (hash & (1u << 20u)) != 0u))) continue;
                        int base = fine ? seedgenGround(grid, hdr.cellWidth, root - int2(job.originX, job.originZ)) : ground;
                        int rise = base + int(tree.shape & 255u) + int((hash >> 21u) % 3u) - 1;
                        bool conifer = (tree.shape & 256u) != 0u;
                        int top = rise - (conifer ? 2 * ring : away.x + away.y > 1 ? ring : 0);
                        int bottom = max(ground + 1, conifer ? base + 3 - ring : rise - 3);
                        if (base < sea || top < bottom) continue;
                        // A taller overlapping crown may belong to another tree. Keep the log rooted here.
                        if (ring == 0) col.trunkFlags |= tree.logStyle & 0xFFFFu;
                        if (top <= crownMax) continue;
                        crownMin = bottom;
                        crownMax = top;
                        leaves = tree.leafStyle & 0xFFFFu;
                    }
                }
            }
        }
        if (crownMin > crownMax) {
            if (ground >= sea && float(ground) >= snowLine) {
                topStyle = bs.snowStyle;
                col.trunkFlags |= 1u << 18u;
                ++ground;
            }
        } else {
            uint crownStyle = leaves;
            if (float(crownMax) >= snowLine) {
                crownStyle = bs.snowStyle;
                ++crownMax;
            }
            if (job.stride >= 8) {
                // From this far away a crown and the ground below it are one.
                if (crownStyle != leaves) col.trunkFlags |= 1u << 18u;
                ground = crownMax;
                topStyle = crownStyle;
                sideStyle = cliffStyle = leaves;
            } else {
                if ((col.trunkFlags & 0xFFFFu) != 0u) col.trunkTopY = short(crownMin - 1);
                col.yMin.y = short(crownMin);
                col.yMax.y = short(crownMax);
                col.styles1 = (crownStyle & 0xFFFFu) | (leaves << 16u);
                col.trunkFlags |= 1u << 16u;
                groundSky = sky > 3u ? sky - 3u : 0u;
            }
        }
        col.yMax.x = short(min(ground, hdr.maxY - 1));
        col.cliffFluid |= cliffStyle & 0xFFFFu;
        col.biomeLights = (bs.biomeId & 0xFFu) | (groundSky << 12u) | (3u << 20u) | (sky << 22u);
    } else {
        uint light = hdr.mode == 1u ? 4u : 0u;
        col.styles1 = (sideStyle & 0xFFFFu) | (sideStyle << 16u);
        col.cliffFluid = sideStyle & 0xFFFFu;
        int lava = hdr.seaLevel - 1;
        bool blocked = any((short(lava) >= col.yMin) & (short(lava) <= col.yMax));
        if (hdr.mode == 1u && hdr.defaultFluidStyle != 0u && !blocked) {
            col.fluidTopY = short(lava);
            col.cliffFluid |= hdr.defaultFluidStyle << 16u;
        }
        col.biomeLights = (bs.biomeId & 0xFFu) | (light << 8u) | (sky << 12u) | (15u << 16u) | (3u << 20u) | (sky << 22u);
    }
    col.styles0 = (topStyle & 0xFFFFu) | (sideStyle << 16u);
    columns[gid.z * 1156u + gid.y * 34u + gid.x] = col;
}

inline uint2 seedgenPackTileQuad(uint lx, uint lz, int worldY, uint face, uint w, uint h,
                                 uint styleId, uint blockLight, uint skyLight, uint ao, uint fluidDepth) {
    uint encY = uint(clamp(worldY + 1024, 0, 4095));
    uint lo = (lx & 31u)
            | ((lz & 31u) << 5u)
            | ((encY & 0xFFFu) << 10u)
            | ((face & 7u) << 22u)
            | (((w - 1u) & 31u) << 25u)
            | ((fluidDepth & 3u) << 30u);
    uint hi = ((h - 1u) & 31u)
            | ((styleId & 0x3FFFu) << 5u)
            | ((blockLight & 0xFu) << 19u)
            | ((skyLight & 0xFu) << 23u)
            | ((ao & 0xFu) << 27u);
    return uint2(lo, hi);
}

// Writes the quads of a tile. Keep this in step with DistantTileMesher.
struct SeedGenMesher {
    device uint2 *quads;
    uint cap;
    uint count;
    int minY;
    int maxY;
    // Each row has a fixed face and transverse coordinate. Only Y and the packed second word
    // distinguish neighboring walls. Keep the output index with them so the first pass only counts.
    uint3 sides[12];
    uint3 lastSides[12];
    uint sideCount;
    uint lastSideCount;

    void push(uint x, uint z, int y, uint face, uint w, uint h, uint style, uint block, uint sky, uint ao, uint depth,
              bool trunk = false) {
        if (count >= cap) return;
        uint index = count++;
        if (!quads) return;
        uint2 quad = seedgenPackTileQuad(x, z, y, face, w, h, style, block, sky, ao, depth);
        if (trunk) quad.y |= DISTANT_TRUNK;
        quads[index] = quad;
        minY = min(minY, y);
        maxY = max(maxY, y + int(face <= 1u ? 1u : h));
    }

    // Adds a piece of wall, or widens the one next to it if both are alike.
    void pushSide(uint x, uint z, int y, uint face, uint h, uint style, uint block, uint sky) {
        uint2 quad = seedgenPackTileQuad(x, z, y, face, 1u, h, style, block, sky, 0u, 0u);
        uint2 look = uint2(uint(y), quad.y);
        uint index = 0xFFFFFFFFu;
        for (uint i = 0u; i < lastSideCount; ++i) {
            if (all(lastSides[i].xy == look)) {
                index = lastSides[i].z;
                break;
            }
        }
        if (index != 0xFFFFFFFFu) {
            if (quads) quads[index].x += 1u << 25u;
        } else {
            if (count >= cap) return;
            index = count;
            push(x, z, y, face, 1u, h, style, block, sky, 0u, 0u);
        }
        if (sideCount < 12u) sides[sideCount++] = uint3(look, index);
    }

    void nextColumn() {
        for (uint i = 0u; i < sideCount; ++i) lastSides[i] = sides[i];
        lastSideCount = sideCount;
        sideCount = 0u;
    }

    void nextRow() {
        lastSideCount = sideCount = 0u;
    }

    // Runs starting on the same row cover disjoint columns. Grow them independently and
    // assign output positions from left to right, exactly as in the row-major greedy walk.
    void mergeLayer(threadgroup uint2 *layer, uint face, uint x) {
        for (uint z = 0u; z < 32u; ++z) {
            uint at = z * 32u + x;
            uint2 look = layer[at];
            bool start = look.y != 0u && (x == 0u || any(layer[at - 1u] != look));
            uint base = count;
            uint offset = simd_prefix_exclusive_sum(uint(start));
            uint added = simd_sum(uint(start));
            if (start) {
                uint w = 1u;
                while (x + w < 32u && all(layer[at + w] == look)) ++w;
                uint h = 1u;
                for (; z + h < 32u; ++h) {
                    uint same = 0u;
                    while (same < w && all(layer[at + 32u * h + same] == look)) ++same;
                    if (same < w) break;
                }
                // Only clear later rows. The current row still supplies the run boundaries.
                for (uint dz = 1u; dz < h; ++dz) {
                    for (uint dx = 0u; dx < w; ++dx) layer[at + 32u * dz + dx].y = 0u;
                }
                count = base + offset;
                push(x, z, int(look.x) - 32768, face, w, h, look.y & 0x3FFFu, (look.y >> 14u) & 15u, (look.y >> 18u) & 15u,
                     (look.y >> 22u) & 15u, (look.y >> 26u) & 3u);
            }
            count = min(cap, base + added);
            simdgroup_barrier(mem_flags::mem_threadgroup);
        }
    }

    // Draws a wall down to the bottom. What it is made of depends on how far down it can be seen, which may be less at the
    // border of a tile. There are about three blocks of soil between the topmost block and the rock.
    void wall(uint x, uint z, uint face, int bottom, int shown, int top, int cap, uint capStyle, uint style, uint rock, uint block, uint sky,
              int stride, bool cubes) {
        int height = cap - shown + 1;
        if (top == cap && cubes && height < 2 * stride) {
            // Most of a slope between wide columns is made of low steps, of which only the topmost blocks show.
            style = rock = capStyle;
        } else if (top == cap && stride < 8) {
            pushSide(x, z, top, face, 1u, capStyle, block, sky);
            --top;
        }
        if (rock != style && (stride == 1 || height > 4 + 2 * stride)) {
            int from = max(bottom, cap - 3);
            if (stride < 8 && from <= top) {
                pushSide(x, z, from, face, uint(top - from + 1), style, block, sky);
                top = from - 1;
            }
            style = rock;
        }
        while (top >= bottom) {
            int from = max(bottom, top - 31);
            pushSide(x, z, from, face, uint(top - from + 1), style, block, sky);
            top = from - 1;
        }
    }

    // Draws the side of a span wherever the column beside it does not cover it.
    void side(SeedGenColumn c, SeedGenColumn beside, uint span, uint spans, uint x, uint z, uint face, int margin, int stride) {
        int bottom = c.yMin[span];
        int cap = c.yMax[span];
        if (bottom > cap) return;
        uint styles = span == 0u ? c.styles0 : c.styles1;
        uint capStyle = styles & 0xFFFFu, sideStyle = styles >> 16u;
        uint block = (c.biomeLights >> 8u) & 15u;
        uint sky = (c.biomeLights >> (span == 0u ? 12u : 22u)) & 15u;
        bool leaves = span == 1u && (c.trunkFlags & (1u << 16u)) != 0u;
        uint rock = leaves || (c.cliffFluid & 0xFFFFu) == 0u ? sideStyle : c.cliffFluid & 0xFFFFu;
        bool cubes = !leaves && (span != 0u || (c.trunkFlags & (1u << 18u)) == 0u);
        int top = cap, shown = bottom;
        for (int i = int(spans) - 1; i >= 0 && top >= bottom; --i) {
            int rockMin = beside.yMin[i];
            int rockMax = beside.yMax[i];
            if (rockMin > rockMax) continue;
            uint rockSky = (beside.biomeLights >> (i ? 22u : 12u)) & 15u;
            int open = rockMax + 1;
            if (i == 0 && beside.fluidTopY > rockMax) rockSky = 15u;
            if (i == 1 && !leaves && (beside.trunkFlags & (1u << 16u)) != 0u) {
                rockMin = rockMax + 1; // Leaves cover nothing, but it is darker below them.
            } else {
                rockMax -= margin;
                if (rockMin > bottom) rockMin += margin;
                if (rockMin > rockMax) continue;
            }
            if (rockMax < bottom) {
                shown = max(bottom, open);
                sky = rockSky;
                break;
            }
            if (rockMin > top) continue;
            if (top > rockMax) wall(x, z, face, rockMax + 1, open, top, cap, capStyle, sideStyle, rock, block, rockSky, stride, cubes);
            top = rockMin - 1;
        }
        if (top >= bottom) wall(x, z, face, bottom, shown, top, cap, capStyle, sideStyle, rock, block, sky, stride, cubes);
    }

    void wallRow(device const SeedGenColumn *grid, uint face, uint spans, uint row, int margin, int stride) {
        bool alongX = face <= 3u;
        int step = (face & 1u) == 0u ? -1 : 1;
        bool border = row == ((face & 1u) == 0u ? 0u : 31u);
        nextRow();
        for (uint i = 0u; i < 32u; ++i) {
            uint x = alongX ? i : row, z = alongX ? row : i;
            int at = int((z + 1u) * 34u + x + 1u);
            SeedGenColumn c = grid[at];
            SeedGenColumn beside = grid[at + (alongX ? 34 * step : step)];
            for (uint s = 0; s < spans && c.yMin[s] <= c.yMax[s]; ++s)
                side(c, beside, s, spans, x, z, face, border ? margin : 0, stride);
            if (c.trunkTopY > c.yMax.x) {
                push(x, z, int(c.yMax.x) + 1, face, 1u, uint(min(32, int(c.trunkTopY) - int(c.yMax.x))),
                     c.trunkFlags & 0xFFFFu, (c.biomeLights >> 8u) & 15u, (c.biomeLights >> 12u) & 15u, 0u, 0u, true);
            }
            nextColumn();
        }
    }
};

inline bool seedgenRises(SeedGenColumn c, int y, int thresh) {
    return any((c.yMin <= c.yMax) & (c.yMax >= short(y + thresh)) & (c.yMin <= short(y + 8)));
}

inline uint seedgenHeightAo(device const SeedGenColumn *grid, uint x, uint z, int y, int stride) {
    int higher = 0;
    int thresh = max(1, min(4, stride));
    for (int dz = -1; dz <= 1; ++dz) {
        for (int dx = -1; dx <= 1; ++dx) {
            if (dx == 0 && dz == 0) continue;
            if (seedgenRises(grid[(int(z) + 1 + dz) * 34 + (int(x) + 1 + dx)], y, thresh)) higher += (dx == 0 || dz == 0) ? 2 : 1;
        }
    }
    return min(15u, uint(higher));
}

inline uint2 seedgenLook(int y, uint style, uint block, uint sky, uint ao, uint depth) {
    return uint2(uint(y + 32768), (style & 0x3FFFu) | (block << 14u) | (sky << 18u) | (ao << 22u) | (depth << 26u) | (1u << 28u));
}

kernel void seedgenMesh(device const SeedGenTileJob *jobs [[buffer(0)]],
                        device const SeedGenColumn *columns [[buffer(1)]],
                        device uchar *stagingMeshes [[buffer(2)]],
                        device SeedGenResult *results [[buffer(3)]],
                        constant uint &stagingStride [[buffer(4)]],
                        constant uint &maxQuads [[buffer(5)]],
                        uint tileIndex [[threadgroup_position_in_grid]],
                        uint lane [[thread_index_in_threadgroup]]) {
    threadgroup uint2 layer[1024];
    SeedGenTileJob job = jobs[tileIndex];
    device const SeedGenColumn *grid = columns + tileIndex * 1156u;
    device uchar *base = stagingMeshes + ulong(tileIndex) * ulong(stagingStride);
    device DistantHeader *hdr = reinterpret_cast<device DistantHeader *>(base);
    device uchar *biomeGrid = base + sizeof(DistantHeader);
    uint spans = 2u;
    for (uint i = lane; i < DISTANT_BIOME_SIDE * DISTANT_BIOME_SIDE; i += 32u) {
        biomeGrid[i] = uchar(grid[i].biomeLights & 0xFFu);
        if (grid[i].yMin.z <= grid[i].yMax.z) spans = 4u;
    }

    spans = simd_max(spans);
    SeedGenMesher out;
    device uint2 *quads = reinterpret_cast<device uint2 *>(base + DISTANT_PREFIX_BYTES);
    out.quads = quads;
    out.cap = maxQuads > 1024u ? maxQuads - 1024u : maxQuads;
    out.count = 0u;
    out.minY = 32767;
    out.maxY = -32768;
    out.nextRow();
    uint opaqueStart[6];

    // Undersides and tops of each span, then the fluid.
    for (uint pass = 0u; pass < spans * 2u; ++pass) {
        bool up = pass >= spans;
        uint span = up ? pass - spans : pass;
        if (span == 0u) opaqueStart[up ? 1 : 0] = out.count;
        bool any = false;
        uint x = lane;
        for (uint z = 0u; z < 32u; ++z) {
            SeedGenColumn c = grid[(z + 1u) * 34u + x + 1u];
            int bottom = c.yMin[span];
            int top = c.yMax[span];
            uint styles = span == 0u ? c.styles0 : c.styles1;
            uint style = up ? styles & 0xFFFFu : styles >> 16u;
            uint block = (c.biomeLights >> 8u) & 15u;
            uint2 look = 0u;
            if (bottom <= top && style != 0u && (up || span != 0u || (c.trunkFlags & (1u << 17u)) == 0u)) {
                look = up ? seedgenLook(top, style, block, (c.biomeLights >> (span == 0u ? 12u : 22u)) & 15u,
                                        seedgenHeightAo(grid, x, z, top, job.stride), 0u)
                          : seedgenLook(bottom, style, block, (c.biomeLights >> 12u) & 15u, 0u, 0u);
                any = true;
            }
            layer[z * 32u + x] = look;
        }
        threadgroup_barrier(mem_flags::mem_threadgroup);
        if (simd_any(any)) out.mergeLayer(layer, up ? 1u : 0u, lane);
        threadgroup_barrier(mem_flags::mem_threadgroup);
    }

    // Count each row independently. Its prefix gives the same address as a single row-major walk.
    // The tile beside this one may use another level of detail, so keep a margin below the border.
    int margin = min(32, max(4, 2 * job.stride));
    for (uint face = 2u; face < 6u; ++face) {
        opaqueStart[face] = out.count;
        uint start = out.count;
        out.quads = nullptr;
        out.count = 0u;
        out.wallRow(grid, face, spans, lane, margin, job.stride);
        uint length = out.count;
        out.quads = quads;
        out.count = start + simd_prefix_exclusive_sum(length);
        out.wallRow(grid, face, spans, lane, margin, job.stride);
        out.count = min(out.cap, start + simd_sum(length));
    }
    uint opaqueEnd = out.count;

    out.cap = maxQuads;
    uint x = lane;
    for (uint z = 0u; z < 32u; ++z) {
        SeedGenColumn c = grid[(z + 1u) * 34u + x + 1u];
        uint style = c.cliffFluid >> 16u;
        layer[z * 32u + x] = c.fluidTopY > -30000 && style != 0u
                ? seedgenLook(c.fluidTopY, style, (c.biomeLights >> 16u) & 15u, (c.biomeLights >> 22u) & 15u, 0u, (c.biomeLights >> 20u) & 3u)
                : uint2(0u);
    }
    threadgroup_barrier(mem_flags::mem_threadgroup);
    out.mergeLayer(layer, 1u, lane);
    out.minY = simd_min(out.minY);
    out.maxY = simd_max(out.maxY);
    if (lane != 0u) return;

    uint count = out.count;
    uint waterCount = count - opaqueEnd;
    hdr->originX = job.originX;
    hdr->originZ = job.originZ;
    hdr->stride = float(job.stride);
    hdr->minY = count ? out.minY : 0;
    hdr->maxY = count ? out.maxY : 0;
    for (uint f = 0u; f < 6u; ++f) hdr->opaqueStart[f] = opaqueStart[f];
    hdr->opaqueEnd = opaqueEnd;
    hdr->totalQuads = count;
    hdr->twoSidedMask = 0u;
    hdr->pad0 = 0u;
    hdr->pad1 = 0u;

    results[tileIndex] = {
        job.key,
        opaqueEnd,
        waterCount,
        count ? (DISTANT_PREFIX_BYTES + count * uint(sizeof(uint2))) : 0u,
        0u
    };
}

kernel void seedgenProbe(device const uchar *programRaw [[buffer(0)]],
                         device const SeedGenProbeInput *inputs [[buffer(1)]],
                         device const SeedGenTileOctave *tileOctaves [[buffer(2)]],
                         device SeedGenProbeOutput *outputs [[buffer(3)]],
                         uint idx [[thread_position_in_grid]]) {
    SeedGenProgramView v = seedgenView(programRaw);
    SeedGenProbeInput in = inputs[idx];
    float regs[128];
    SeedGenPlace place = {v, tileOctaves, in.octaveBaseOffset, in.wx, in.wz, 0.f, 0.f};
    seedgenRun(place, 0u, v.hdr->densityStartInstr, in.wy, regs);
    seedgenRun(place, v.hdr->densityStartInstr, v.hdr->climateInstrCount, in.wy, regs);
    int low = seedgenFloorTo(in.wy, v.hdr->cellHeight);
    SeedGenCorner below = seedgenCorner(place, low, regs);
    SeedGenCorner above = seedgenCorner(place, low + v.hdr->cellHeight, regs);
    seedgenSolid(place, below, above, float(in.wy - low) / float(v.hdr->cellHeight), in.wy, regs);

    SeedGenProbeOutput out;
    out.surface = (v.hdr->surfaceReg != 0xFFFFu) ? regs[v.hdr->surfaceReg] : 0.f;
    out.density = (v.hdr->densityReg != 0xFFFFu) ? regs[v.hdr->densityReg] : 0.f;
    for (uint c = 0u; c < 6u; ++c) {
        uint cr = v.hdr->climateRegs[c];
        out.climate[c] = (cr != 0xFFFFu) ? regs[cr] : 0.f;
    }
    out.biomeIdx = seedgenLookupBiome(v, in.wx, in.wz, out.climate);
    out.topStyle = v.biomes[out.biomeIdx].topStyle;
    out.clayStyle = v.hdr->clayBandCount
        ? seedgenClayBand(v, in.wy, seedgenClayOffset(v, tileOctaves, in.octaveBaseOffset, float2(0.f))) : 0u;
    out.pad1 = 0u;
    outputs[idx] = out;
}
