package dev.nacre;

import java.nio.ByteBuffer;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public record VisualProfile(Quality quality, Style style, Map<Control, Integer> adjustments, Map<Layer, String> images,
                            Set<Feature> advanced) {
    public enum Quality {
        PERFORMANCE, BALANCED, QUALITY, ULTRA, EXTREME, PATH_TRACED;

        public int samplingTier() {
            return Math.min(ordinal(), ULTRA.ordinal());
        }
    }

    public enum Layer { SKY, NOISE, LUT }

    public enum Group { SKY, LIGHT, WATER, COLOR, MATERIAL, EFFECTS, ADVANCED }

    public enum Feature {
        ENTITY_REFLECTIONS, DYNAMIC_LIGHTS, RAY_SHADOWS, INDIRECT_LIGHT,
        ENTITY_SHADOWS, CLOUD_SHADOWS, CLOUD_REFLECTIONS, PLAYER_SHADOWS,
        SURFACE_DETAIL, SOFT_SHADOWS,
        BLOCK_LIGHTS, MULTI_BOUNCE,
        RAY_DENOISE, WATER_WAKES,
        WET_SURFACES, GLOSSY_REFLECTIONS, WATER_OPTICS,
        MOUNTAIN_SHADOWS, ATMOSPHERE, VOLUME_LIGHT, STORM_CLOUDS,
        PATH_LIGHT, PHOTO_ACCUMULATION, LOCAL_SHADOWS, BLOCK_SHADOWS,
        SOFT_WATER
    }

    public enum Control {
        SKY_TINT(Group.SKY), SCATTERING(Group.SKY), SUN_SIZE(Group.SKY), CLOUD_DENSITY(Group.SKY),
        WARMTH(Group.LIGHT), AMBIENT(Group.LIGHT), SHADOW_SOFTNESS(Group.LIGHT), CAVE_LIGHT(Group.LIGHT),
        CLARITY(Group.WATER), WATER_TINT(Group.WATER), WAVES(Group.WATER), REFLECTIONS(Group.WATER),
        EXPOSURE(Group.COLOR), CONTRAST(Group.COLOR), SATURATION(Group.COLOR), BLOOM(Group.COLOR),
        ROUGHNESS(Group.MATERIAL), NORMAL_STRENGTH(Group.MATERIAL), SPECULAR(Group.MATERIAL), EMISSION(Group.MATERIAL),
        TONE_MAPPING(Group.EFFECTS), SHAFTS(Group.EFFECTS), SHARPNESS(Group.EFFECTS), OCCLUSION(Group.EFFECTS);

        public final Group group;

        Control(Group group) {
            this.group = group;
        }
    }

    public enum Style {
        ORIGINAL(Map.of()),
        VANILLA_PLUS(Map.ofEntries(
            Map.entry(Control.SCATTERING, 68), Map.entry(Control.CLOUD_DENSITY, 78),
            Map.entry(Control.WARMTH, 78), Map.entry(Control.AMBIENT, 112), Map.entry(Control.CAVE_LIGHT, 116),
            Map.entry(Control.CLARITY, 85), Map.entry(Control.WATER_TINT, 58), Map.entry(Control.WAVES, 50),
            Map.entry(Control.REFLECTIONS, 52), Map.entry(Control.CONTRAST, 75), Map.entry(Control.BLOOM, 25),
            Map.entry(Control.SPECULAR, 25), Map.entry(Control.SHAFTS, 25), Map.entry(Control.OCCLUSION, 60))),
        NATURAL(Map.ofEntries(
            Map.entry(Control.SKY_TINT, 90), Map.entry(Control.SCATTERING, 117), Map.entry(Control.SUN_SIZE, 78),
            Map.entry(Control.WARMTH, 88), Map.entry(Control.SHADOW_SOFTNESS, 119), Map.entry(Control.CLARITY, 118),
            Map.entry(Control.WATER_TINT, 118), Map.entry(Control.SATURATION, 88), Map.entry(Control.BLOOM, 55),
            Map.entry(Control.TONE_MAPPING, 132), Map.entry(Control.SHAFTS, 68))),
        CINEMATIC(Map.ofEntries(
            Map.entry(Control.SKY_TINT, 117), Map.entry(Control.SCATTERING, 135), Map.entry(Control.SUN_SIZE, 120),
            Map.entry(Control.CLOUD_DENSITY, 119), Map.entry(Control.WARMTH, 135), Map.entry(Control.AMBIENT, 91),
            Map.entry(Control.WATER_TINT, 134), Map.entry(Control.REFLECTIONS, 120), Map.entry(Control.BLOOM, 125),
            Map.entry(Control.CONTRAST, 134), Map.entry(Control.SATURATION, 91), Map.entry(Control.SPECULAR, 135),
            Map.entry(Control.TONE_MAPPING, 145), Map.entry(Control.SHAFTS, 164), Map.entry(Control.OCCLUSION, 123))),
        DREAMY(Map.ofEntries(
            Map.entry(Control.SKY_TINT, 70), Map.entry(Control.SCATTERING, 142), Map.entry(Control.SUN_SIZE, 138),
            Map.entry(Control.WARMTH, 122), Map.entry(Control.AMBIENT, 119), Map.entry(Control.SHADOW_SOFTNESS, 155),
            Map.entry(Control.CAVE_LIGHT, 130), Map.entry(Control.CLARITY, 128), Map.entry(Control.WAVES, 70),
            Map.entry(Control.EXPOSURE, 112), Map.entry(Control.CONTRAST, 75), Map.entry(Control.SATURATION, 93),
            Map.entry(Control.BLOOM, 186), Map.entry(Control.SHAFTS, 136), Map.entry(Control.SHARPNESS, 38),
            Map.entry(Control.OCCLUSION, 64)));

        private final Map<Control, Integer> defaults;

        Style(Map<Control, Integer> defaults) {
            this.defaults = defaults;
        }

        public int value(Control control) {
            return defaults.getOrDefault(control, 100);
        }
    }

    public static final VisualProfile DEFAULT = new VisualProfile(Quality.BALANCED, Style.ORIGINAL, Map.of(), Map.of(), Set.of());
    private static final Control[] CONTROLS = Control.values();
    public static final int BYTES = CONTROLS.length * Float.BYTES;

    public VisualProfile {
        Objects.requireNonNull(quality);
        Objects.requireNonNull(style);
        adjustments = Map.copyOf(adjustments);
        images = Map.copyOf(images);
        advanced = Set.copyOf(advanced);
        for (int value : adjustments.values()) {
            if (value < 0 || value > 200) throw new IllegalArgumentException("Expected a percentage from 0 to 200");
        }
    }

    public int value(Control control) {
        return adjustments.getOrDefault(control, style.value(control));
    }

    public VisualProfile withQuality(Quality selection) {
        return new VisualProfile(selection, style, adjustments, images, advanced);
    }

    public VisualProfile selectPreset(Quality selection) {
        if (selection.ordinal() < Quality.EXTREME.ordinal()) {
            if (quality.ordinal() < Quality.EXTREME.ordinal()) return withQuality(selection);
            var basic = EnumSet.range(Feature.ENTITY_REFLECTIONS, Feature.PLAYER_SHADOWS);
            basic.retainAll(advanced);
            return new VisualProfile(selection, style, adjustments, images, basic);
        }
        var extras = EnumSet.range(Feature.ENTITY_REFLECTIONS, Feature.STORM_CLOUDS);
        if (!advanced.contains(Feature.PLAYER_SHADOWS)) extras.remove(Feature.PLAYER_SHADOWS);
        extras.remove(Feature.RAY_DENOISE);
        extras.remove(Feature.INDIRECT_LIGHT);
        extras.add(Feature.BLOCK_SHADOWS);
        extras.add(Feature.SOFT_WATER);
        if (selection == Quality.PATH_TRACED) {
            extras.add(Feature.PATH_LIGHT);
            extras.remove(Feature.MULTI_BOUNCE);
        }
        return new VisualProfile(selection, style, adjustments, images, extras);
    }

    public VisualProfile withStyle(Style selection) {
        return new VisualProfile(quality, selection, Map.of(), Map.of(), advanced);
    }

    public VisualProfile adjust(Control control, int value) {
        var changes = new EnumMap<Control, Integer>(Control.class);
        changes.putAll(adjustments);
        if (style.value(control) == value) changes.remove(control);
        else changes.put(control, value);
        return new VisualProfile(quality, style, changes, images, advanced);
    }

    public VisualProfile withImage(Layer layer, String image) {
        var changes = new EnumMap<Layer, String>(Layer.class);
        changes.putAll(images);
        changes.put(layer, image);
        return new VisualProfile(quality, style, adjustments, changes, advanced);
    }

    public VisualProfile toggle(Feature feature) {
        var selection = EnumSet.noneOf(Feature.class);
        selection.addAll(advanced);
        if (!selection.add(feature)) selection.remove(feature);
        return new VisualProfile(quality, style, adjustments, images, selection);
    }

    public boolean suspended(Feature feature) {
        if (!advanced.contains(feature)) return false;
        boolean photo = advanced.contains(Feature.PHOTO_ACCUMULATION);
        boolean paths = advanced.contains(Feature.PATH_LIGHT) || photo;
        boolean multiple = advanced.contains(Feature.MULTI_BOUNCE) || paths;
        return switch (feature) {
            case PATH_LIGHT -> photo;
            case MULTI_BOUNCE -> paths;
            case INDIRECT_LIGHT -> multiple;
            case RAY_DENOISE -> photo || !(multiple || advanced.contains(Feature.INDIRECT_LIGHT));
            case LOCAL_SHADOWS -> !advanced.contains(Feature.DYNAMIC_LIGHTS);
            case BLOCK_SHADOWS -> !advanced.contains(Feature.BLOCK_LIGHTS);
            default -> false;
        };
    }

    public boolean uses(Feature... any) {
        for (var feature : any) if (advanced.contains(feature)) return true;
        return false;
    }

    public boolean usesWeather() {
        return uses(Feature.WET_SURFACES, Feature.WATER_WAKES, Feature.ATMOSPHERE, Feature.VOLUME_LIGHT,
                Feature.STORM_CLOUDS, Feature.PATH_LIGHT, Feature.PHOTO_ACCUMULATION);
    }

    public VisualProfile resetAdvanced() {
        return new VisualProfile(quality, style, adjustments, images, DEFAULT.advanced);
    }

    public void write(ByteBuffer target, int offset) {
        for (var control : CONTROLS) {
            target.putFloat(offset + control.ordinal() * Float.BYTES, value(control) / 100f);
        }
        target.putInt(offset + BYTES, quality.samplingTier());
        int flags = 0;
        for (var feature : advanced) flags |= 1 << feature.ordinal();
        target.putInt(offset + BYTES + 2 * Integer.BYTES, flags);
    }
}
