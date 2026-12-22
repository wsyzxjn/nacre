package dev.nacre.metal;

import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import java.util.OptionalDouble;

final class Sampler implements GpuSampler {
    record State(AddressMode u, AddressMode v, FilterMode min, FilterMode mag, int anisotropy, OptionalDouble lod) {
        long make() {
            return Bridge.sampler(u == AddressMode.REPEAT, v == AddressMode.REPEAT,
                    min == FilterMode.LINEAR, mag == FilterMode.LINEAR, anisotropy, (float)lod.orElse(1000));
        }
    }

    private final Driver owner;
    private final State state;
    private long id;

    Sampler(Driver owner, State state) {
        this.owner = owner;
        this.state = state;
        id = owner.samplers.retain(state);
    }

    @Override public AddressMode getAddressModeU() { return state.u; }
    @Override public AddressMode getAddressModeV() { return state.v; }
    @Override public FilterMode getMinFilter() { return state.min; }
    @Override public FilterMode getMagFilter() { return state.mag; }
    @Override public int getMaxAnisotropy() { return state.anisotropy; }
    @Override public OptionalDouble getMaxLod() { return state.lod; }
    @Override public boolean isClosed() { return id == 0; }
    long handle() {
        if (isClosed()) throw new IllegalStateException("Sampler closed");
        return id;
    }
    @Override public void close() {
        if (id != 0) owner.samplers.drop(state);
        id = 0;
    }
}
