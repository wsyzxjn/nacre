package dev.nacre;

import com.google.gson.JsonParser;
import dev.nacre.VisualProfile.Control;
import dev.nacre.VisualProfile.Feature;
import dev.nacre.VisualProfile.Group;
import dev.nacre.VisualProfile.Quality;
import dev.nacre.VisualProfile.Style;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class VisualProfileTest {
    @Test void tiersAndStylesRemainIndependent() {
        var combinations = new HashSet<VisualProfile>();
        for (var quality : Quality.values()) {
            for (var style : Style.values()) {
                var profile = VisualProfile.DEFAULT.withStyle(style).withQuality(quality);
                assertEquals(profile, VisualProfile.DEFAULT.withQuality(quality).withStyle(style));
                assertEquals(profile, VisualPresets.decode(VisualPresets.encode(profile)));
                assertTrue(combinations.add(profile));
                var edit = profile.adjust(Control.WAVES, 11);
                assertEquals(11, edit.withQuality(Quality.ULTRA).value(Control.WAVES));
                assertEquals(profile, edit.withStyle(style));
                assertEquals(profile, edit.adjust(Control.WAVES, profile.value(Control.WAVES)));
            }
        }
        assertEquals(30, combinations.size());
    }

    @Test void showcaseSelectionsChooseOneLightingModeAndKeepPersonalStyle() {
        var original = VisualProfile.DEFAULT.withStyle(Style.NATURAL).adjust(Control.BLOOM, 57);
        var extreme = original.selectPreset(Quality.EXTREME);
        assertTrue(extreme.advanced().contains(Feature.MULTI_BOUNCE));
        assertTrue(extreme.advanced().contains(Feature.BLOCK_SHADOWS));
        assertTrue(extreme.advanced().contains(Feature.SOFT_WATER));
        assertFalse(extreme.advanced().contains(Feature.PLAYER_SHADOWS));
        assertFalse(extreme.advanced().contains(Feature.RAY_DENOISE));
        var path = extreme.toggle(Feature.PLAYER_SHADOWS).selectPreset(Quality.PATH_TRACED);
        assertTrue(path.advanced().containsAll(List.of(Feature.PATH_LIGHT, Feature.PLAYER_SHADOWS)));
        assertFalse(path.advanced().contains(Feature.MULTI_BOUNCE));
        assertFalse(path.advanced().contains(Feature.PHOTO_ACCUMULATION));
        assertEquals(57, path.value(Control.BLOOM));
        assertEquals(Style.NATURAL, path.style());
        assertEquals(3, path.quality().samplingTier());
        assertEquals(path, VisualPresets.decode(VisualPresets.encode(path)));
        assertFalse(path.selectPreset(Quality.ULTRA).advanced().contains(Feature.PATH_LIGHT));
    }

    @Test void indirectLightDependenciesAreVisibleWithoutDiscardingTheSelection() {
        assertFalse(VisualProfile.DEFAULT.usesWeather());
        assertTrue(VisualProfile.DEFAULT.toggle(Feature.WATER_WAKES).usesWeather());
        var local = VisualProfile.DEFAULT.toggle(Feature.LOCAL_SHADOWS);
        assertTrue(local.suspended(Feature.LOCAL_SHADOWS));
        assertFalse(local.toggle(Feature.DYNAMIC_LIGHTS).suspended(Feature.LOCAL_SHADOWS));
        var blocks = VisualProfile.DEFAULT.toggle(Feature.BLOCK_SHADOWS);
        assertTrue(blocks.suspended(Feature.BLOCK_SHADOWS));
        assertFalse(blocks.toggle(Feature.BLOCK_LIGHTS).suspended(Feature.BLOCK_SHADOWS));
        var profile = VisualProfile.DEFAULT.toggle(Feature.RAY_DENOISE);
        assertTrue(profile.suspended(Feature.RAY_DENOISE));
        profile = profile.toggle(Feature.INDIRECT_LIGHT);
        assertFalse(profile.suspended(Feature.RAY_DENOISE));
        profile = profile.toggle(Feature.MULTI_BOUNCE);
        assertTrue(profile.suspended(Feature.INDIRECT_LIGHT));
        assertFalse(profile.suspended(Feature.MULTI_BOUNCE));
        profile = profile.toggle(Feature.PATH_LIGHT);
        assertTrue(profile.suspended(Feature.MULTI_BOUNCE));
        assertFalse(profile.suspended(Feature.RAY_DENOISE));
        var photo = profile.toggle(Feature.PHOTO_ACCUMULATION);
        assertTrue(photo.suspended(Feature.RAY_DENOISE));
        assertEquals(profile, photo.toggle(Feature.PHOTO_ACCUMULATION));
    }

    @Test void metalLayoutKeepsEveryControlAndTheVisibilityMaskSeparate() {
        assertEquals(96, VisualProfile.BYTES);
        for (var group : Group.values()) {
            if (group == Group.ADVANCED) continue;
            assertEquals(4, Arrays.stream(Control.values()).filter(control -> control.group == group).count());
        }
        var buffer = ByteBuffer.allocateDirect(372).order(ByteOrder.nativeOrder());
        buffer.putInt(368, 0x5a5a5a5a);
        var profile = VisualProfile.DEFAULT.withQuality(Quality.ULTRA);
        for (var control : Control.values()) profile = profile.adjust(control, 10 + control.ordinal());
        profile.write(buffer, 256);
        assertEquals(3, buffer.getInt(352));
        assertEquals(0x5a5a5a5a, buffer.getInt(368));
        for (int index = 0; index < 24; index++) assertEquals((10 + index) / 100f, buffer.getFloat(256 + index * 4));
    }

    @Test void advancedFeaturesRoundTripWithoutChangingOtherSettings() {
        var base = VisualProfile.DEFAULT.adjust(Control.BLOOM, 54);
        assertTrue(base.advanced().isEmpty());
        var buffer = ByteBuffer.allocateDirect(368).order(ByteOrder.nativeOrder());
        buffer.putInt(356, 7).putFloat(364, 2048f);
        var masks = new HashSet<Integer>();
        int all = (1 << Feature.values().length) - 1;
        for (int low = 0; low < 256; low++) {
            masks.add(low);
            masks.add(all ^ low);
        }
        for (var first : Feature.values()) {
            for (var second : Feature.values()) {
                int pair = (1 << first.ordinal()) | (1 << second.ordinal());
                masks.add(pair);
                masks.add(all ^ pair);
            }
        }
        for (int mask : masks) {
            var profile = base;
            for (var feature : Feature.values()) {
                if ((mask & (1 << feature.ordinal())) != 0) profile = profile.toggle(feature);
            }
            profile.write(buffer, 256);
            assertEquals(mask, buffer.getInt(360));
            assertEquals(7, buffer.getInt(356));
            assertEquals(2048f, buffer.getFloat(364));
            assertEquals(profile, VisualPresets.decode(VisualPresets.encode(profile)));
            assertEquals(profile.advanced(), profile.withQuality(Quality.ULTRA).withStyle(Style.DREAMY).advanced());
            assertEquals(base, profile.resetAdvanced());
        }
        var active = base.toggle(Feature.RAY_SHADOWS);
        assertEquals(base, active.toggle(Feature.RAY_SHADOWS));
        assertThrows(IllegalArgumentException.class, () -> VisualPresets.decode(
                VisualPresets.encode(active).replace("RAY_SHADOWS", "UNKNOWN")));
    }

    @Test void bundledExamplesEnableAllEffectsWithoutChangingTheOriginalLook() throws IOException {
        for (var quality : List.of(Quality.BALANCED, Quality.PERFORMANCE)) {
            var name = quality.name().toLowerCase(java.util.Locale.ROOT) + "-all.json";
            var profile = VisualPresets.decode(Files.readString(Path.of("examples", name)));
            assertEquals(VisualProfile.DEFAULT.withQuality(quality), profile.resetAdvanced());
            assertEquals(java.util.EnumSet.allOf(Feature.class), profile.advanced());
        }
    }

    @Test void firstPersonShadowUsesItsOwnMetalBit() {
        var buffer = ByteBuffer.allocateDirect(368).order(ByteOrder.nativeOrder());
        var player = VisualProfile.DEFAULT.toggle(Feature.PLAYER_SHADOWS);
        player.write(buffer, 256);
        assertEquals(128, buffer.getInt(360));
        var actors = player.toggle(Feature.ENTITY_SHADOWS).toggle(Feature.ENTITY_REFLECTIONS);
        actors.write(buffer, 256);
        assertEquals(145, buffer.getInt(360));
        actors.toggle(Feature.PLAYER_SHADOWS).write(buffer, 256);
        assertEquals(17, buffer.getInt(360));
    }

    @Test void sharedShaderBitsFollowTheJavaDeclarations() throws IOException {
        String shader;
        try (var source = getClass().getResourceAsStream("/assets/nacre/terrain.metal")) {
            assertNotNull(source);
            shader = new String(source.readAllBytes(), StandardCharsets.UTF_8);
        }
        var constants = List.of("entityReflections", "dynamicLights", "rayShadows", "indirectLight", "entityShadows",
                "cloudShadows", "cloudReflections", "playerShadows",
                "detailMaterials", "softLighting", "coloredBlocks", "bounceVolume", "metalDenoise",
                "interactiveWater", "wetGround", "glossySurfaces", "waterOptics", "terrainShadows", "scatteringSky",
                "fogLighting", "weatherClouds", "pathMode", "accumulation", "localShadows", "blockShadows",
                "softWater");
        var names = List.of(Feature.ENTITY_REFLECTIONS, Feature.DYNAMIC_LIGHTS, Feature.RAY_SHADOWS,
                Feature.INDIRECT_LIGHT, Feature.ENTITY_SHADOWS, Feature.CLOUD_SHADOWS, Feature.CLOUD_REFLECTIONS,
                Feature.PLAYER_SHADOWS, Feature.SURFACE_DETAIL, Feature.SOFT_SHADOWS, Feature.BLOCK_LIGHTS,
                Feature.MULTI_BOUNCE, Feature.RAY_DENOISE, Feature.WATER_WAKES, Feature.WET_SURFACES,
                Feature.GLOSSY_REFLECTIONS, Feature.WATER_OPTICS, Feature.MOUNTAIN_SHADOWS, Feature.ATMOSPHERE,
                Feature.VOLUME_LIGHT, Feature.STORM_CLOUDS, Feature.PATH_LIGHT, Feature.PHOTO_ACCUMULATION,
                Feature.LOCAL_SHADOWS, Feature.BLOCK_SHADOWS, Feature.SOFT_WATER);
        assertEquals(List.of(Feature.values()), names);
        var expected = new LinkedHashMap<String, Integer>();
        for (var name : constants) expected.put(name, 1 << expected.size());
        expected.put("otherWorld", 1 << Feature.values().length);
        expected.put("surfaceMaps", 1 << Feature.values().length + 1);
        expected.put("submergedView", 1 << Feature.values().length + 2);
        assertEquals(expected, bits(shader, "Feature"));
        assertEquals(Map.of("emission", LightVolume.EMISSION, "glass", LightVolume.GLASS, "water", LightVolume.WATER),
                bits(shader, "Field"));
        assertFalse(Pattern.compile("(effects|worldEffects|surface\\.[yz]) & ~?\\(*\\d").matcher(shader).find());
    }

    private static Map<String, Integer> bits(String shader, String space) {
        int start = shader.indexOf("namespace " + space + " {");
        assertTrue(start >= 0, space);
        var entries = Pattern.compile("(\\w+) = 1u << (\\d+)").matcher(shader.substring(start, shader.indexOf("};", start)));
        var result = new LinkedHashMap<String, Integer>();
        while (entries.find()) result.put(entries.group(1), 1 << Integer.parseInt(entries.group(2)));
        return result;
    }

    @Test void savesImportsAndExportsWithoutOverwritingNamedFiles(@TempDir Path directory) throws IOException {
        var presets = new VisualPresets(directory);
        assertEquals(VisualProfile.DEFAULT, presets.read());
        var selection = VisualProfile.DEFAULT.withStyle(Style.NATURAL).adjust(Control.WARMTH, 128);
        presets.export("雨后", selection);
        assertEquals(List.of("雨后"), presets.names());
        assertThrows(FileAlreadyExistsException.class, () -> presets.export("雨后", VisualProfile.DEFAULT));
        assertEquals(selection, presets.load("雨后"));
        assertEquals(VisualProfile.DEFAULT, presets.read());
        presets.save(selection);
        assertEquals(selection, presets.read());
        presets.save(VisualProfile.DEFAULT);
        assertEquals(VisualProfile.DEFAULT, presets.read());
        assertThrows(IllegalArgumentException.class, () -> presets.export("../test", selection));
    }

    @Test void invalidInputCannotBecomeAProfile() {
        String valid = VisualPresets.encode(VisualProfile.DEFAULT.adjust(Control.WAVES, 123));
        for (String input : List.of("null", "{}", "[", valid.replace("BALANCED", "UNKNOWN"),
                valid.replace("ORIGINAL", "UNKNOWN"), valid.replace("WAVES", "UNKNOWN"),
                valid.replace("123", "-1"), valid.replace("123", "201"))) {
            assertThrows(IllegalArgumentException.class, () -> VisualPresets.decode(input));
        }
    }

    @Test void imagesTravelWithThePresetAndRespectTheirLayout(@TempDir Path directory) throws IOException {
        var noise = directory.resolve("noise.png");
        try (var source = getClass().getResourceAsStream("/assets/nacre/textures/clouds.png")) {
            assertNotNull(source);
            Files.copy(source, noise);
        }
        var profile = VisualPresets.drop(VisualProfile.DEFAULT, noise);
        var preset = directory.resolve("clouds.json");
        Files.writeString(preset, VisualPresets.encode(profile));
        var sky = Files.move(noise, directory.resolve("sky.png"));
        assertThrows(IllegalArgumentException.class, () -> VisualPresets.drop(profile, sky));
        var lut = Files.copy(sky, directory.resolve("lut.png"));
        assertTrue(VisualPresets.drop(profile, lut).images().containsKey(VisualProfile.Layer.LUT));
        var badLut = directory.resolve("bad-lut/lut.png");
        Files.createDirectories(badLut.getParent());
        try (var icon = getClass().getResourceAsStream("/assets/nacre/icon.png")) {
            assertNotNull(icon);
            Files.copy(icon, badLut);
        }
        assertThrows(IllegalArgumentException.class, () -> VisualPresets.drop(profile, badLut));
        assertEquals(profile, VisualPresets.drop(VisualProfile.DEFAULT, preset));
        assertEquals(profile.images(), profile.adjust(Control.BLOOM, 78).withQuality(Quality.ULTRA).images());
        assertTrue(profile.withStyle(Style.DREAMY).images().isEmpty());
    }

    @Test void bothLanguagesCoverAllStylesTiersTabsAndSliders() throws IOException {
        var english = translations("en_us");
        assertEquals(english, translations("zh_cn"));
        for (var options : List.of(Quality.values(), Style.values(), Group.values(), Control.values(), Feature.values())) {
            for (var option : options) assertTrue(english.contains("nacre.visual." + option.name().toLowerCase(java.util.Locale.ROOT)));
        }
    }

    private static List<String> translations(String language) throws IOException {
        try (var input = VisualProfileTest.class.getResourceAsStream("/assets/nacre/lang/" + language + ".json")) {
            assertNotNull(input);
            return JsonParser.parseString(new String(input.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject()
                    .keySet().stream().filter(key -> key.startsWith("nacre.visual.")).sorted().toList();
        }
    }
}
