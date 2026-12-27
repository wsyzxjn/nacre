package dev.nacre;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ResourceTest {
    private static byte[] asset(String path) throws IOException {
        try (var stream = ResourceTest.class.getResourceAsStream("/assets/nacre/" + path)) {
            assertNotNull(stream, path);
            return stream.readAllBytes();
        }
    }

    @Test void materialIdsPreserveSodiumFlagsAndFitTheCompactVertex() {
        var encoded = new HashSet<Integer>();
        for (int kind : new int[]{0, TerrainMaterial.WATER, TerrainMaterial.LEAVES, TerrainMaterial.PLANT,
                TerrainMaterial.GRASS, TerrainMaterial.GRASS_TOP, TerrainMaterial.EMISSIVE, TerrainMaterial.WOOD,
                TerrainMaterial.METAL, TerrainMaterial.GLASS, TerrainMaterial.ICE, TerrainMaterial.CRYSTAL,
                TerrainMaterial.SNOW, TerrainMaterial.POROUS, TerrainMaterial.OBSIDIAN, TerrainMaterial.WATER_INNER,
                TerrainMaterial.RAIL, TerrainMaterial.GRAVEL}) {
            for (int flags = 0; flags < 8; flags++) {
                int packed = Byte.toUnsignedInt((byte) (kind | flags));
                assertEquals(kind, packed & TerrainMaterial.MASK);
                assertEquals(flags, packed & 7);
                assertTrue(encoded.add(packed));
            }
        }
    }

    @Test void worldSourceIncludesTerrainPostAtmosphereAndDistantStages() throws IOException {
        var source = new String(asset("terrain.metal"), StandardCharsets.UTF_8);
        for (var entry : new String[]{"dispatchTerrain", "emitTerrain", "lake", "resolve", "compositeDistant",
                "skyTransmittance", "skyMultipleScattering", "skyRadiance", "integrateFog", "lightingGuides",
                "spreadLight", "probeLight", "traceLight"})
            assertTrue(source.contains(entry + "("), entry);
        assertNotNull(ResourceTest.class.getResource("/natives/libnacre.dylib"));
    }

    @Test void noiseTexturesArePackaged() throws IOException {
        assertEquals(64 * 64 * 64 * 2, asset("textures/worley_perlin.bin").length);
        assertEquals(128 * 128 * 4, asset("textures/blue_noise.bin").length);
        for (String name : new String[]{"water", "clouds"}) {
            var png = ImageIO.read(new java.io.ByteArrayInputStream(asset("textures/" + name + ".png")));
            assertEquals(512, png.getWidth());
            assertEquals(512, png.getHeight());
        }
        var icon = ImageIO.read(new java.io.ByteArrayInputStream(asset("icon.png")));
        assertEquals(256, icon.getWidth());
        assertEquals(256, icon.getHeight());
    }
}
