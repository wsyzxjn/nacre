package dev.nacre;

import java.util.HashSet;
import org.joml.Matrix4f;
import org.joml.Vector2f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SamplingTest {
    private static void sample(Matrix4f projection, int frame, int width, int height) {
        Sampling.jitter(projection, Sampling.sampleOffset(frame, 2), Sampling.sampleOffset(frame, 3), width, height);
    }

    @Test void entityShadowsFollowTheDirectionalLightAtTheHorizon() {
        for (int step = 0; step < 3600; ++step) {
            float angle = (float) Math.toRadians(step * 0.1);
            assertEquals(Math.abs(Sampling.sunDirection(angle).y) > 0.015f, Sampling.castsDirectionalShadow(angle));
            assertTrue(Sampling.directionalLight(angle).y >= 0f);
        }
    }

    @Test void sunMotionKeepsTheSameShadowAxisAndReverseDepth() {
        var receiver = new Vector3f(-7, 13, 21);
        float reference = Sampling.solarProjection(Sampling.sunDirection(0)).transformPosition(new Vector3f(receiver)).y;
        for (int degrees = 0; degrees < 360; ++degrees) {
            var sun = Sampling.sunDirection((float) Math.toRadians(degrees));
            if (sun.y < 0) sun.negate();
            var projection = Sampling.solarProjection(sun);
            var point = projection.transformPosition(new Vector3f(receiver));
            var caster = projection.transformPosition(new Vector3f(receiver).fma(12, sun));
            assertEquals(reference, point.y, 1.e-6f);
            assertEquals(point.x, caster.x, 1.e-6f);
            assertEquals(point.y, caster.y, 1.e-6f);
            assertEquals(12f / 320f, caster.z - point.z, 1.e-6f);
        }
    }

    @Test void waterThicknessEndsAtTheVisibleSurface() {
        for (int frame = 0; frame < 8; ++frame) {
            var clip = new Matrix4f().setPerspective(1.2f, 1.6f, 2048, 0.05f, true);
            sample(clip, frame, 2560, 1440);
            clip.rotateX(0.4f).rotateY(0.3f);
            var inverse = new Matrix4f(clip).invert();
            var surface = new Vector3f(1, -2, -6);
            var projected = clip.transform(new Vector4f(surface, 1));
            float inverseW = 1f / projected.w;
            for (float scale : new float[]{1f, 1.05f, 2f, 5f}) {
                var behind = new Vector3f(surface).mul(scale);
                float depth = clip.transformProject(new Vector3f(behind)).z;
                float inverseBehind = inverseW + inverse.m23() * (depth - projected.z * inverseW);
                float thickness = surface.length() * Math.max(0f, inverseW / inverseBehind - 1f);
                assertEquals(surface.distance(behind), thickness, 1.e-4f);
            }
        }
    }

    @Test void stationaryDistantGridMatchesExternalSamplingThroughAllPhases() {
        var projection = new Matrix4f().setPerspective(1.2f, 1.6f, 48000, 16f, true);
        var rotation = new Matrix4f().rotateX(0.4f).rotateY(0.3f);
        var stable = new Matrix4f().scaling(1f, -1f, 1f).mul(projection).mul(rotation);
        float scaleX = 640f / 688f;
        float scaleY = 360f / 392f;
        var cached = new Matrix4f().scaling(scaleX, scaleY, 1f).mul(stable);
        var point = new Vector3f(0.35f, -0.45f, 0.1f);
        for (int frame = 0; frame < 32; ++frame) {
            var sampled = new Matrix4f(projection);
            sample(sampled, frame, 1279, 719);
            var current = new Matrix4f().scaling(1f, -1f, 1f).mul(sampled).mul(rotation);
            float offsetX = 2f * Sampling.sampleOffset(frame, 2) / 1279f;
            float offsetY = -2f * Sampling.sampleOffset(frame, 3) / 719f;
            var grid = new Matrix4f().scaling(scaleX, scaleY, 1f).translate(-offsetX, -offsetY, 0).mul(current);
            assertTrue(cached.equals(grid, 1.e-6f));
            var reprojected = new Matrix4f(cached).mul(current.invert()).transformProject(new Vector3f(point));
            assertEquals((point.x - offsetX) * scaleX, reprojected.x, 1.e-6f);
            assertEquals((point.y - offsetY) * scaleY, reprojected.y, 1.e-6f);
            assertEquals(point.z, reprojected.z, 1.e-6f);
        }
    }

    @Test void reconstructsTerrainFromWindowCoordinatesAndReverseDepth() {
        int[] widths = {1279, 2560};
        for (int width : widths) {
            int height = width * 9 / 16;
            for (int frame = 0; frame < 8; frame++) {
                var projection = new Matrix4f().setPerspective(1.2f, (float) width / height, 2048, 0.05f, true);
                sample(projection, frame, width, height);
                var rotation = new Matrix4f().rotateX(0.45f).rotateY(frame * 0.73f);
                var transform = projection.mul(rotation);
                var inverse = new Matrix4f(transform).invert();
                var inverseRotation = rotation.transpose();
                for (float distance : new float[]{0.1f, 16f, 128f, 512f}) {
                    var original = new Vector3f(0.36f, -0.23f, -1f).mul(distance);
                    inverseRotation.transformDirection(original);
                    var clip = transform.transformProject(new Vector3f(original));
                    float pixelX = (clip.x * 0.5f + 0.5f) * width;
                    float pixelY = (clip.y * 0.5f + 0.5f) * height;
                    var point = inverse.transform(new Vector4f(pixelX * (1f / width) * 2 - 1,
                            pixelY * (1f / height) * 2 - 1, clip.z, 1));
                    var reconstructed = new Vector3f(point.x, point.y, point.z).div(Math.max(point.w, 0.00001f));
                    assertTrue(original.distance(reconstructed) < distance * 0.000002f);
                }
            }
        }
    }

    @Test void metalFxOffsetsStayWithinOnePixelAtOddAndEvenSizes() {
        for (int width : new int[]{1023, 2560}) {
            int height = width * 9 / 16;
            var samples = new HashSet<Vector2f>();
            for (int frame = 0; frame < 32; frame++) {
                var projection = new Matrix4f().setPerspective(1.4f, (float) width / height, 2048, 0.05f, true);
                var center = projection.transformProject(new Vector3f(0, 0, -5));
                sample(projection, frame, width, height);
                var sample = projection.transformProject(new Vector3f(0, 0, -5));
                assertEquals(center.z, sample.z);
                assertTrue(Math.abs(sample.x * width) < 1 && Math.abs(sample.y * height) < 1);
                assertTrue(samples.add(new Vector2f(sample.x, sample.y)));
                assertEquals(Sampling.sampleOffset(frame, 2), sample.x * width / 2f, 1.e-6f);
                assertEquals(Sampling.sampleOffset(frame, 3), sample.y * height / 2f, 1.e-6f);
            }
            assertEquals(32, samples.size());
        }
    }

    @Test void reprojectsMovingCameraAndReverseDepthThroughPreviousView() {
        var oldView = new Matrix4f().setPerspective(1.2f, 1.7f, 2048, 0.05f, true);
        var current = new Matrix4f(oldView).rotateY(0.1f);
        sample(oldView, 3, 2560, 1440);
        sample(current, 4, 2560, 1440);
        var delta = new Vector3f(-2, 0.25f, 3);
        var relative = new Vector3f(2, 1, -25);
        var projected = current.transformProject(new Vector3f(relative));
        var homogeneous = current.invert().transform(new Vector4f(projected, 1));
        var expected = oldView.transformProject(new Vector3f(relative).add(delta));
        var actual = oldView.translate(delta).transform(homogeneous);
        assertTrue(expected.equals(new Vector3f(actual.x, actual.y, actual.z).div(actual.w), 1e-5f));
    }

    @Test void lightDepthIncreasesTowardsSun() {
        var sun = Sampling.sunDirection(0.2f);
        var projection = Sampling.solarProjection(sun);
        var center = projection.transformPosition(new Vector3f());
        var closer = projection.transformPosition(new Vector3f(sun).mul(40));
        assertEquals(0.5f, center.z, 1e-5f);
        assertTrue(closer.z > center.z && closer.z < 1.0f);
        assertEquals(center.x, closer.x, 1e-5f);
        assertEquals(center.y, closer.y, 1e-5f);
    }
}
