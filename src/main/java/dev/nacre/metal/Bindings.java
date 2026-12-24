package dev.nacre.metal;

import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline.CreateInfo.Uniform;
import java.util.List;

/** RenderPearl's declaration order is independent of both SPIR-V binding IDs and Metal table indices. */
final class Bindings {
    static final int PUSH = 15;
    static final int VERTICES = PUSH + 1;
    static final int VERTEX_COUNT = 8;
    static final int TEXTURES = 31;
    static final int SAMPLERS = 16;
    static final int MAX_UNIFORMS = PUSH + TEXTURES;

    record Slot(Uniform uniform, int buffer, int texture, int sampler) {}

    final Slot[] slots;
    final long mask;
    final int records;
    /** Slots read by the vertex stage. */
    long vertex;

    Bindings(List<Uniform> uniforms) {
        slots = new Slot[uniforms.size()];
        int buffers = 0, textures = 0, samplers = 0;
        for (int i = 0; i < slots.length; ++i) {
            var u = uniforms.get(i);
            slots[i] = switch (u.type()) {
                case UNIFORM_BUFFER -> new Slot(u, buffers++, 0, 0);
                case COMBINED_IMAGE_SAMPLER -> new Slot(u, 0, textures++, samplers++);
                case INPUT_ATTACHMENT, TEXEL_BUFFER -> new Slot(u, 0, textures++, 0);
            };
        }
        if (buffers > PUSH || textures > TEXTURES || samplers > SAMPLERS)
            throw new IllegalStateException("Metal binding limits exceeded: " + buffers + "/" + textures + "/" + samplers);
        mask = (1L << slots.length) - 1;
        records = buffers + textures + samplers;
    }
}
