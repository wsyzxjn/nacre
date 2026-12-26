package dev.nacre.metal;

import dev.nacre.VisualScreen;
import dev.nacre.distant.DistantConfig;
import java.util.Locale;
import net.caffeinemc.mods.sodium.api.config.ConfigEntryPoint;
import net.caffeinemc.mods.sodium.api.config.ConfigState;
import net.caffeinemc.mods.sodium.api.config.option.OptionImpact;
import net.caffeinemc.mods.sodium.api.config.structure.*;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

import static dev.nacre.metal.DisplayOptions.*;
import static dev.nacre.metal.Labels.text;

public final class VideoPage implements ConfigEntryPoint {
    private static Identifier id(String key) { return Identifier.fromNamespaceAndPath("nacre",key); }
    private static Component label(String key, Object... args) { return text("nacre.display."+key, args); }

    @Override
    public void registerConfigLate(ConfigBuilder ui) {
        DistantConfig.init(FabricLoader.getInstance().getConfigDir());
        var visual = ui.createExternalButtonOption(id("visuals"))
                .setName(text("nacre.visual.title")).setTooltip(text("nacre.visual.tooltip"))
                .setScreenConsumer(VisualScreen::open);
        var page = ui.createOptionPage().setName(label("page"))
                .addOptionGroup(ui.createOptionGroup().setName(text("nacre.visual.heading")).addOption(visual))
                .addOptionGroup(resolution(ui))
                .addOptionGroup(ui.createOptionGroup().setName(label("performance"))
                        .addOption(toggle(ui,"generation_fps_cap", Toggle.GENERATION))
                        .addOption(toggle(ui,"battery_saver", Toggle.SAVER))
                        .addOption(toggle(ui,"hdr_highlights", Toggle.HDR))
                        .addOption(toggle(ui,"smooth_frame_pacing", Toggle.PACING)))
                .addOptionGroup(ui.createOptionGroup().setName(label("experimental"))
                        .addOption(toggle(ui,"high_refresh_boost",Toggle.BOOST)
                            .setEnabledProvider(s -> !Pacing.forced() && Pacing.boostCapable(), ConfigState.UPDATE_ON_REBUILD)))
                .addOptionGroup(terrain(ui));
        ui.registerOwnModOptions().setName("Nacre Metal").formatVersion(v -> v.split("\\+",2)[0]).addPage(page);
    }

    private static OptionGroupBuilder terrain(ConfigBuilder ui) {
        Identifier enabled = id("distant_enabled");
        var defaults = DistantConfig.Values.DEFAULT;
        var group = ui.createOptionGroup().setName(text("nacre.distant.heading"));
        group.addOption(ui.createBooleanOption(enabled).setName(text("nacre.distant.enabled"))
                .setTooltip(text("nacre.distant.enabled.tip")).setDefaultValue(defaults.enabled()).setImpact(OptionImpact.HIGH)
                .setStorageHandler(() -> {}).setBinding(DistantConfig::setEnabled,DistantConfig::enabled));
        group.addOption(ui.createIntegerOption(id("distant_range")).setName(text("nacre.distant.range"))
                .setTooltip(text("nacre.distant.range.tip")).setDefaultValue(defaults.renderDistance()).setImpact(OptionImpact.HIGH)
                .setRange(DistantConfig.MIN_DISTANCE,DistantConfig.MAX_DISTANCE,DistantConfig.STEP_DISTANCE)
                .setValueFormatter(n -> text("nacre.distant.range.value",n))
                .setEnabledProvider(s -> s.readBooleanOption(enabled),enabled)
                .setStorageHandler(() -> {}).setBinding(DistantConfig::setRenderDistance,DistantConfig::renderDistance));
        group.addOption(ui.createEnumOption(id("distant_detail"),DistantConfig.Detail.class)
                .setName(text("nacre.distant.detail")).setTooltip(text("nacre.distant.detail.tip"))
                .setElementNameProvider(v -> text("nacre.distant.detail."+v.name().toLowerCase(Locale.ROOT)))
                .setDefaultValue(defaults.detail()).setImpact(OptionImpact.MEDIUM)
                .setEnabledProvider(s -> s.readBooleanOption(enabled),enabled)
                .setStorageHandler(() -> {}).setBinding(DistantConfig::setDetail,DistantConfig::detail));
        group.addOption(ui.createBooleanOption(id("distant_half_res")).setName(text("nacre.distant.half_res"))
                .setTooltip(text("nacre.distant.half_res.tip")).setDefaultValue(defaults.halfResolution()).setImpact(OptionImpact.MEDIUM)
                .setEnabledProvider(s -> s.readBooleanOption(enabled),enabled)
                .setStorageHandler(() -> {}).setBinding(DistantConfig::setHalfResolution,DistantConfig::halfResolution));
        group.addOption(ui.createBooleanOption(id("distant_auto_import")).setName(text("nacre.distant.auto_import"))
                .setTooltip(text("nacre.distant.auto_import.tip")).setDefaultValue(defaults.autoImport()).setImpact(OptionImpact.LOW)
                .setEnabledProvider(s -> s.readBooleanOption(enabled),enabled)
                .setStorageHandler(() -> {}).setBinding(DistantConfig::setAutoImport,DistantConfig::autoImport));
        group.addOption(ui.createBooleanOption(id("distant_seed_gen")).setName(text("nacre.distant.seed_gen"))
                .setTooltip(text("nacre.distant.seed_gen.tip")).setDefaultValue(defaults.seedGen()).setImpact(OptionImpact.MEDIUM)
                .setEnabledProvider(s -> s.readBooleanOption(enabled),enabled)
                .setStorageHandler(() -> {}).setBinding(DistantConfig::setSeedGen,DistantConfig::seedGen));
        group.addOption(ui.createEnumOption(id("distant_curvature"),DistantConfig.Curvature.class)
                .setName(text("nacre.distant.curvature")).setTooltip(text("nacre.distant.curvature.tip"))
                .setElementNameProvider(v -> text("nacre.distant.curvature."+v.name().toLowerCase(Locale.ROOT)))
                .setDefaultValue(defaults.curvature()).setImpact(OptionImpact.LOW)
                .setEnabledProvider(s -> s.readBooleanOption(enabled),enabled)
                .setStorageHandler(() -> {}).setBinding(DistantConfig::setCurvature,DistantConfig::curvature));
        return group;
    }

    private static OptionGroupBuilder resolution(ConfigBuilder ui) {
        var auto = id("auto_render_scale");
        var method = id("upscaler");
        var group = ui.createOptionGroup().setName(label("resolution"));
        group.addOption(ui.createIntegerOption(id("render_scale")).setName(label("scale"))
                .setTooltip(VideoPage::scaleTip).setValueFormatter(VideoPage::scaleLabel)
                .setDefaultValue(100).setRange(50,100,1).setImpact(OptionImpact.HIGH)
                .setEnabledProvider(s -> !s.readBooleanOption(auto),auto)
                .setStorageHandler(() -> {}).setBinding(DisplayOptions::setScale,DisplayOptions::scale));
        group.addOption(toggle(ui,"auto_render_scale", Toggle.AUTOMATIC));
        group.addOption(ui.createEnumOption(method,Filter.class).setName(label("filter"))
                .setElementNameProvider(v -> label(v.name().toLowerCase(Locale.ROOT)))
                .setTooltip(v -> label(v.name().toLowerCase(Locale.ROOT)+".tip"))
                .setDefaultValue(Filter.BILINEAR).setImpact(OptionImpact.MEDIUM)
                .setStorageHandler(() -> {}).setBinding(DisplayOptions::setFilter, DisplayOptions::filter));
        group.addOption(ui.createEnumOption(id("output_size"),Output.class).setName(label("output"))
                .setElementNameProvider(v -> label(v.name().toLowerCase(Locale.ROOT)))
                .setTooltip(v -> label(chooseOutput() ? "output.tip" : "output.auto"))
                .setEnabledProvider(s -> chooseOutput() && s.readEnumOption(method,Filter.class)==Filter.TEMPORAL,
                        method,ConfigState.UPDATE_ON_REBUILD)
                .setDefaultValue(Output.HALF).setImpact(OptionImpact.MEDIUM)
                .setStorageHandler(() -> {}).setBinding(DisplayOptions::setOutput,DisplayOptions::output));
        group.addOption(toggle(ui,"frame_interpolation", Toggle.INTERPOLATION)
                .setEnabledProvider(s -> Toggle.INTERPOLATION.configurable() && (capabilities & 8) != 0,
                        ConfigState.UPDATE_ON_REBUILD));
        return group;
    }

    private static BooleanOptionBuilder toggle(ConfigBuilder ui, String key, Toggle option) {
        var high = option == Toggle.AUTOMATIC || option == Toggle.INTERPOLATION;
        var control = ui.createBooleanOption(id(key)).setName(label(key))
                .setTooltip(v -> toggleTip(key, option)).setDefaultValue(false)
                .setImpact(high ? OptionImpact.HIGH : OptionImpact.LOW)
                .setStorageHandler(() -> {}).setBinding(option::set,option::get);
        if (option == Toggle.HDR) control.setEnabled(option.configurable());
        return control;
    }

    private static Component toggleTip(String key, Toggle option) {
        Component description = label(key+".tip");
        var client = Minecraft.getInstance();
        boolean vsync = client.options.enableVsync().get();
        String note = null;
        if (!option.configurable() || option == Toggle.BOOST && Pacing.forced()) note = "forced";
        else if (option == Toggle.INTERPOLATION && (capabilities & 8) == 0) note = "unavailable";
        else if (option == Toggle.HDR && Driver.active != null && Driver.active.display != null
                && Driver.active.display.potential <= 1) note = "sdr";
        else if (option == Toggle.PACING && !vsync) note = "need_sync";
        else if (option == Toggle.BOOST && vsync) note = "need_unsynced";
        else if (option == Toggle.BOOST && !Pacing.boostCapable()) note = "refresh";
        return note == null ? description : description.copy().append("\n\n").append(label(note));
    }

    private static Component scaleLabel(int n) {
        if (Toggle.AUTOMATIC.get()) return label("auto",effectiveScale());
        if (n < 100) return Component.literal(n + "%");
        var win = Minecraft.getInstance().getWindow();
        return label(available() == Filter.TEMPORAL && (capabilities & 4) != 0 && factor(win.getWidth(),win.getHeight()) == 1
                ? "native_aa" : "native");
    }

    private static Component scaleTip(int value) {
        var win = Minecraft.getInstance().getWindow();
        int w = win.getWidth(), h = win.getHeight();
        int percent = Toggle.AUTOMATIC.get() ? effectiveScale() : value;
        float out = available() == Filter.TEMPORAL && percent < 100 ? factor(w,h) : 1;
        int sw = Math.round(w*out*percent/100), sh = Math.round(h*out*percent/100);
        var result = label("scale.tip",sw,sh,w,h).copy();
        if (out < 1) result.append("\n").append(label("reconstruction",Math.round(w*out),Math.round(h*out)));
        return result;
    }
}
