package dev.nacre.metal;

import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4d;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.joml.Vector4d;

/** Current-to-previous clip transforms shared by Temporal AA and frame interpolation. */
public final class CameraHistory {
    final float[] motion = new float[36];
    final float[] parameters = new float[5];
    private final Matrix4d last = new Matrix4d();
    private final Matrix4d now = new Matrix4d();
    private final Matrix4d inverse = new Matrix4d();
    private final Matrix4d work = new Matrix4d();
    private final Matrix4f packed = new Matrix4f();
    private final Vector4d origin = new Vector4d();
    private final Vector3f facing = new Vector3f();
    private final Vector3f previousDirection = new Vector3f();
    private long lastFrame;
    private Vec3 eye;

    public static float near(Matrix4fc projection) {
        float near = projection.m32() / (1f + projection.m22());
        return near > 0 && Float.isFinite(near) ? near : .05f;
    }
    public static float far(Matrix4fc projection, float near) {
        float far = projection.m32() / projection.m22();
        return Float.isFinite(far) && far > near ? Math.min(far,16384f) : 1024f;
    }
    public static float fov(Matrix4fc projection) {
        return (float)Math.toDegrees(2 * Math.atan2(1,Math.abs(projection.m11())));
    }
    public static boolean cut(double dx, double dy, double dz, float alignment, float seconds) {
        return seconds <= 0 || seconds > .25f || alignment < .5f || dx*dx + dy*dy + dz*dz > 64;
    }

    void invalidate() { eye = null; }

    boolean project(Matrix4fc projection, CameraRenderState camera, int width, int height, float jitterX, float jitterY) {
        var rotation = camera.viewRotationMatrix;
        var position = camera.pos;
        facing.set(-rotation.m02(), -rotation.m12(), -rotation.m22());
        long ns = System.nanoTime();
        float elapsed = (float)((ns - lastFrame) * 1e-9);
        boolean reset = eye == null || cut(position.x - eye.x, position.y - eye.y, position.z - eye.z,
                previousDirection.dot(facing), elapsed);
        now.set(projection).mul(rotation);
        if (reset) {
            last.set(now);
            eye = position;
        }
        now.invert(inverse);
        work.set(last).translate(position.x-eye.x, position.y-eye.y, position.z-eye.z).mul(inverse);
        packed.set(work).get(motion,0);

        // Project rays through the optical center for sky pixels. Translation and
        // view bob must have no parallax at infinity.
        inverse.getColumn(2,origin);
        if (Math.abs(origin.w) > 1e-12) {
            origin.div(origin.w);
            origin.w = 0;
            work.identity().setColumn(3, origin.negate());
            work.mul(inverse);
            last.mul(work,work);
        } else work.set(last).mul(inverse);
        packed.set(work).get(motion,16);
        motion[32] = jitterX;
        motion[33] = jitterY;
        parameters[0] = Math.clamp(elapsed, .002f, .25f);
        parameters[1] = near(projection);
        parameters[2] = far(projection, parameters[1]);
        parameters[3] = fov(projection);
        parameters[4] = (float)width / height;
        eye = position;
        previousDirection.set(facing);
        last.set(now);
        lastFrame = ns;
        return reset;
    }
}
