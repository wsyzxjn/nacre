package dev.nacre.metal;

import net.minecraft.client.core.registries.ClientRegistries;
import net.minecraft.client.gui.components.debug.DebugGroup;
import net.minecraft.client.gui.components.debug.DebugScreenDisplayer;
import net.minecraft.client.gui.components.debug.DebugScreenEntry;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;

public final class DeviceLine implements DebugScreenEntry {
    public static final ResourceKey<DebugScreenEntry> KEY = ResourceKey.create(
            ClientRegistries.DEBUG_SCREEN_ENTRY, Identifier.fromNamespaceAndPath("nacre","metal"));
    private final DebugGroup group = DebugGroup.Builder.titleless().build();

    @Override
    public void display(DebugScreenDisplayer screen, Level level, LevelChunk client, LevelChunk server) {
        if (Driver.active != null) screen.addToGroup(group,WorldFrame.status());
    }
}
