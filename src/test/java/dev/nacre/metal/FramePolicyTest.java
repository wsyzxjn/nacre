package dev.nacre.metal;

import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class FramePolicyTest {
    @Test void cameraTranslationAffectsGeometryButNotTheSky() {
        var state = new CameraRenderState();
        state.pos = new Vec3(12,90,400);
        state.viewRotationMatrix = new Matrix4f();
        var projection = new Matrix4f().setPerspective((float)Math.toRadians(70),16f/9,512f,.05f,true);
        var history = new CameraHistory();
        assertTrue(history.project(projection,state,1280,720,.25f,-.25f));
        state.pos = new Vec3(13,90,400);
        assertFalse(history.project(projection,state,1280,720,-.25f,.25f));
        var clip = new Matrix4f().set(history.motion,0);
        var sky = new Matrix4f().set(history.motion,16);
        var point = new Vector4f(0,0,-10,1).mul(projection);
        var moved = new Vector4f(point).mul(clip);
        var distant = new Vector4f(0,0,0,1).mul(sky);
        assertEquals(projection.m00()/10,moved.x/moved.w,1e-4);
        assertEquals(0f,distant.x/distant.w,1e-4);
        assertEquals(-.25f,history.motion[32]);
        assertEquals(.25f,history.motion[33]);
        state.pos = new Vec3(22,90,400);
        assertTrue(history.project(projection,state,1280,720,0,0));
    }

    @Test void automaticScaleRollsBackIneffectiveReduction() {
        var adaptive = new DynamicResolution();
        adaptive.reset();
        long time = 1_000_000_000L;
        for (int i=0; i<120; ++i) {
            adaptive.submit(19_000_000);
            adaptive.advance(time,60);
            time += 20_000_000;
        }
        assertEquals(85,adaptive.percent());
        for (int i=0; i<400; ++i) {
            adaptive.submit(19_000_000);
            adaptive.advance(time,60);
            time += 20_000_000;
        }
        assertEquals(100,adaptive.percent());
    }

    @Test void cleanRefreshDivisorsDoNotRoundThePlayersFrameCap() {
        long tick = 8_333_333;
        assertEquals(2*tick,Pacing.cadence(tick,60));
        assertEquals(4*tick,Pacing.cadence(tick,30));
        assertEquals(tick,Pacing.cadence(tick,90));
        assertEquals(tick,Pacing.cadence(tick,260));
    }

    @Test void paletteReuseIsConfinedToASingleConversion() {
        PaletteBuffer.enter();
        try {
            int[] blocks = PaletteBuffer.acquire(4096);
            int[] biomes = PaletteBuffer.acquire(64);
            PaletteBuffer.enter();
            try {
                assertNotSame(blocks,PaletteBuffer.acquire(4096));
                assertNotSame(biomes,PaletteBuffer.acquire(64));
            } finally {
                PaletteBuffer.leave();
            }
            assertSame(blocks,PaletteBuffer.acquire(4096));
            assertSame(biomes,PaletteBuffer.acquire(64));
        } finally {
            PaletteBuffer.leave();
        }
        assertNotSame(PaletteBuffer.acquire(4096),PaletteBuffer.acquire(4096));
    }
}
