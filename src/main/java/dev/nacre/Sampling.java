package dev.nacre;

import java.nio.ByteBuffer;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector3fc;

public final class Sampling {
    public static final float SHADOW_RADIUS = 64f;
    private static final Vector3fc SOLAR_AXIS = new Vector3f(0, 0.5f, 0.8660254f);

    public static float sampleOffset(int frame, int base) {
        int number = frame + 1;
        float weight = 1f, sum = 0f;
        while (number > 0) {
            weight /= base;
            sum += weight * (number % base);
            number /= base;
        }
        return sum - 0.5f;
    }

    public static Matrix4f jitter(Matrix4f projection, float horizontal, float vertical, int width, int height) {
        return projection.translateLocal(2f * horizontal / width, 2f * vertical / height, 0f);
    }

    static Vector3f sunDirection(float angle) {
        float cosine = (float) Math.cos(angle);
        return new Vector3f((float) -Math.sin(angle), cosine * SOLAR_AXIS.z(), -cosine * SOLAR_AXIS.y());
    }

    static boolean castsDirectionalShadow(float angle) {
        return Math.abs((float) Math.cos(angle) * SOLAR_AXIS.z()) > 0.015f;
    }

    static Vector3f directionalLight(float angle) {
        var sun = sunDirection(angle);
        return sun.y < 0f ? sun.negate() : sun;
    }

    static Matrix4f solarProjection(Vector3fc light) {
        return new Matrix4f().setOrtho(-SHADOW_RADIUS, SHADOW_RADIUS, -SHADOW_RADIUS, SHADOW_RADIUS,
                320f, 0f, true).lookAt(new Vector3f(light).mul(160f), new Vector3f(), SOLAR_AXIS);
    }

    static void vector(ByteBuffer target, int offset, float x, float y, float z, float w) {
        target.putFloat(offset, x).putFloat(offset + 4, y).putFloat(offset + 8, z).putFloat(offset + 12, w);
    }

    private Sampling() {}
}
