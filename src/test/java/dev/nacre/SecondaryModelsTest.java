package dev.nacre;

import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SecondaryModelsTest {
    private final Frustum frustum = new Frustum(new Matrix4f(),
            new Matrix4f().setOrtho(-1, 1, -1, 1, 0.1f, 100f));

    @Test void keepsReflectionsAndShadowsWhenBothEndsAreOutsideTheView() {
        var above = new AABB(-0.5, 6, -8, 0.5, 8, -7);
        assertFalse(frustum.isVisible(above));
        assertFalse(frustum.isVisible(above.move(0, -192, 0)));
        assertTrue(SecondaryModels.reachesView(frustum, above, 0, -192, 0));
        var beside = above.move(-7, 0, 0);
        assertTrue(SecondaryModels.reachesView(frustum, beside, 14, -14, 0));
    }

    @Test void rejectsAProjectedBoxWhoseDiagonalMissesTheView() {
        var model = new AABB(-17, 5, -8, -16, 6, -7);
        assertTrue(frustum.isVisible(model.expandTowards(22, -22, 0)));
        assertFalse(SecondaryModels.reachesView(frustum, model, 22, -22, 0));
        assertFalse(SecondaryModels.reachesView(frustum, model, 0, -192, 0));
    }
}
