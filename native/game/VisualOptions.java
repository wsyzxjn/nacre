package dev.nacre;

import com.mojang.logging.LogUtils;
import java.io.IOException;
import net.fabricmc.loader.api.FabricLoader;

public final class VisualOptions {
    static final VisualPresets presets = new VisualPresets(FabricLoader.getInstance().getConfigDir().resolve("nacre"));
    private static VisualProfile profile = load();

    private static VisualProfile load() {
        try {
            return presets.read();
        } catch (IOException | IllegalArgumentException failure) {
            LogUtils.getLogger().warn("Cannot read Nacre visuals", failure);
            return VisualProfile.DEFAULT;
        }
    }

    public static VisualProfile current() {
        return profile;
    }

    static void preview(VisualProfile selection) {
        profile = selection;
    }

    private VisualOptions() {}
}
