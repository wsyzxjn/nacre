package dev.nacre.metal;

import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline.CreateInfo.Uniform;
import com.mojang.renderpearl.api.pipeline.UniformType;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MetalBindingsTest {
    @Test void emptyPipelineHasNothingToFlush() {
        assertEquals(0L, new Bindings(List.of()).mask);
    }

    @Test void fullPipelineIncludesHighSlotsAndFitsCombinedSamplerRecords() {
        var uniforms = new ArrayList<Uniform>();
        for (int i = 0; i < Bindings.PUSH; i++)
            uniforms.add(new Uniform("buffer" + i, -1, uniforms.size(), UniformType.UNIFORM_BUFFER, null));
        for (int i = 0; i < Bindings.TEXTURES; i++) {
            var type = i < Bindings.SAMPLERS ? UniformType.COMBINED_IMAGE_SAMPLER : UniformType.INPUT_ATTACHMENT;
            uniforms.add(new Uniform("texture" + i, i, uniforms.size(), type, null));
        }
        var bindings = new Bindings(uniforms);
        assertTrue(bindings.slots.length > Integer.SIZE && bindings.slots.length < Long.SIZE);
        long pending = bindings.mask;
        int records = 0;
        for (int i = 0; i < uniforms.size(); i++) {
            assertEquals(i, Long.numberOfTrailingZeros(pending));
            pending &= pending - 1;
            records += bindings.slots[i].uniform().type() == UniformType.COMBINED_IMAGE_SAMPLER ? 2 : 1;
        }
        assertEquals(0L, pending);
        assertEquals(bindings.records, records);
        assertEquals(Pass.BATCH_BYTES, (records + Bindings.VERTEX_COUNT + 1) * 24);
        uniforms.add(new Uniform("overflow", 0, uniforms.size(), UniformType.INPUT_ATTACHMENT, null));
        assertThrows(IllegalStateException.class, () -> new Bindings(uniforms));
    }
}
