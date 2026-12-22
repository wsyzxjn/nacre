package dev.nacre;

import dev.nacre.metal.CameraHistory;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class FrameInterpolationTest {
    private static Matrix4f reversedZPerspective(float fovDeg, float aspect, float near, float far) {
        // Column-major reversed-Z projection (depth 1 at near, 0 at far):
        // m22 = near / (far - near), m32 = (far * near) / (far - near), m23 = -1.
        float f = (float)(1.0 / Math.tan(Math.toRadians(fovDeg) * 0.5));
        Matrix4f m = new Matrix4f().zero();
        m.m00(f / aspect);
        m.m11(f);
        m.m22(near / (far - near));
        m.m23(-1.0F);
        m.m32((far * near) / (far - near));
        return m;
    }

    @Test void extractsNearFarAndFovFromReversedZProjection() {
        Matrix4f standard = reversedZPerspective(70.0F, 16.0F / 9.0F, 0.05F, 512.0F);
        float near = CameraHistory.near(standard);
        float far = CameraHistory.far(standard, near);
        float fov = CameraHistory.fov(standard);
        assertEquals(0.05F, near, 1e-4F);
        assertEquals(512.0F, far, 0.5F);
        assertEquals(70.0F, fov, 1e-3F);

        Matrix4f spyglass = reversedZPerspective(7.0F, 16.0F / 9.0F, 0.05F, 1024.0F);
        assertEquals(7.0F, CameraHistory.fov(spyglass), 1e-3F);

        // Infinite reversed-Z (m22 = 0, m32 = near) falls back cleanly to finite far plane.
        Matrix4f infinite = new Matrix4f().zero();
        infinite.m00(1.0F);
        infinite.m11(1.0F);
        infinite.m23(-1.0F);
        infinite.m32(0.05F);
        float infNear = CameraHistory.near(infinite);
        assertEquals(0.05F, infNear, 1e-4F);
        assertTrue(CameraHistory.far(infinite, infNear) >= 1024.0F);
    }

    @Test void detectsTeleportsRotationSnapsAndLongPauses() {
        // Smooth walking + gentle panning: not a cut.
        assertFalse(CameraHistory.cut(0.2, 0, 0.1, .995f, 1f / 60));
        assertTrue(CameraHistory.cut(10, 0, 0, 1, 1f / 60));
        assertTrue(CameraHistory.cut(0, 0, 0, 0, 1f / 60));
        assertTrue(CameraHistory.cut(0, 0, 0, 1, .35f));
    }

    @Test void frameInterpolationTranslationsExistInEnglishAndChinese() throws IOException {
        var expectedKeys = Set.of(
            "nacre.display.frame_interpolation",
            "nacre.display.unavailable",
            "nacre.display.forced",
            "nacre.display.frame_interpolation.tip"
        );
        for (String lang : new String[]{"en_us.json", "zh_cn.json"}) {
            try (var in = FrameInterpolationTest.class.getResourceAsStream("/assets/nacre/lang/" + lang)) {
                assertNotNull(in, lang);
                String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                for (String key : expectedKeys) {
                    assertTrue(text.contains("\"" + key + "\""), lang + " missing " + key);
                }
            }
        }
    }
}
