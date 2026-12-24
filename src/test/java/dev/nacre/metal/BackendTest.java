package dev.nacre.metal;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.device.GpuDebugOptions;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.renderpearl.api.textures.GpuTexture;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Objects;
import java.util.Random;
import org.joml.Vector4f;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;

class BackendTest {
    private static Driver gpu;
    private static final int BUFFER = GpuBuffer.USAGE_MAP_READ | GpuBuffer.USAGE_COPY_SRC | GpuBuffer.USAGE_COPY_DST;
    private static final int TARGET = GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_COPY_SRC
            | GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING;

    @BeforeAll static void open() throws IOException {
        String library = System.getProperty("nacre.driver");
        Assumptions.assumeTrue(library != null, "Run with Gradle to provide the native library");
        System.load(library);
        String name;
        try {
            name = Bridge.probe();
        } catch (IllegalStateException unavailable) {
            Assumptions.abort(unavailable.getMessage());
            return;
        }
        try (var shader = Objects.requireNonNull(BackendTest.class.getResourceAsStream("/assets/nacre/host.metal"))) {
            gpu = new Driver(name, new GpuDebugOptions(0,false,true,false,false,true), shader.readAllBytes());
        }
    }

    @AfterAll static void close() { if (gpu != null) gpu.close(); }

    private static void submit() {
        try (var signal = gpu.commands.createFence()) {
            assertFalse(signal.awaitCompletion(0));
            gpu.commands.submit();
            assertTrue(signal.awaitCompletion(5_000_000_000L));
        }
    }

    private static byte[] read(Storage out) {
        byte[] bytes = new byte[Math.toIntExact(out.size())];
        try (var mapping = out.map(true,false)) { mapping.data().get(bytes); }
        return bytes;
    }

    @Test void bytesRemainOrderedAcrossBlitsAndOverlappingMoves() {
        byte[] input = new byte[2048], expected = new byte[input.length];
        new Random(17).nextBytes(input);
        try (var src = gpu.createBuffer(null,BUFFER,ByteBuffer.wrap(input));
             var dst = gpu.createBuffer(null,BUFFER,input.length)) {
            gpu.commands.copyToBuffer(src.slice(),dst.slice());
            System.arraycopy(input,0,expected,0,input.length);
            gpu.commands.copyToBuffer(src.slice(117,113),dst.slice(5,113));
            System.arraycopy(input,117,expected,5,113);
            gpu.commands.copyToBuffer(dst.slice(3,1327),dst.slice(22,1327));
            System.arraycopy(expected,3,expected,22,1327);
            gpu.commands.copyToBuffer(dst.slice(20,135),dst.slice(4,135));
            System.arraycopy(expected,20,expected,4,135);
            submit();
            assertArrayEquals(expected,read(dst));
        }
    }

    @Test void viewOutlivesParentAndSubsetClearPreservesOtherPixels() {
        var layout = RenderPassLayout.builder("partial");
        layout.withSubpass("color").withColorAttachment(layout.withAttachment(GpuFormat.RGBA8_UNORM));
        try (var texture = gpu.createTexture("target",TARGET,GpuFormat.RGBA8_UNORM,32,32,1,1);
             var view = gpu.createTextureView(texture,0,1);
             var readback = gpu.createBuffer(null,BUFFER,32*32*4)) {
            gpu.commands.clearColorTexture(texture,new Vector4f(0,0,1,1));
            long handle = ((Image.View)view).handle();
            texture.close();
            assertEquals(handle, ((Image.View)view).handle());
            var request = RenderPassDescriptor.builder(layout.build());
            request.withAttachment(view,new Vector4f(1,0,0,1));
            gpu.commands.createRenderPass(request.build(new RenderPass.RenderArea(3,8,12,20)));
            gpu.commands.submitRenderPass();
            Bridge.transfer(handle,0,0,0,0,32,32,readback.handle(),0,128,false);
            submit();
            byte[] pixels = read(readback);
            for (int y=0; y<32; ++y) for (int x=0; x<32; ++x) {
                int p = 4 * (32*y+x);
                boolean cleared = x >= 3 && x < 15 && y >= 8 && y < 28;
                assertEquals(cleared ? 255 : 0, pixels[p] & 255);
                assertEquals(cleared ? 0 : 255, pixels[p+2] & 255);
            }
        }
    }

    @Test void uploadRoundTripRespectsRowPitchAndMipLevel() {
        byte[] source = new byte[32*32*4];
        new Random(23).nextBytes(source);
        try (var tex = gpu.createTexture("mips",TARGET,GpuFormat.RGBA8_UNORM,32,32,1,2);
             var src = gpu.createBuffer(null,BUFFER,ByteBuffer.wrap(source));
             var dst = gpu.createBuffer(null,BUFFER,16*16*4)) {
            gpu.commands.copyBufferToTexture(src.slice(),3,5,32,32,tex,0,0,16,16,1,0);
            gpu.commands.copyTextureToBuffer(tex,dst,0,1,0,0,16,16);
            submit();
            byte[] expected = new byte[16*16*4];
            for (int y=0; y<16; ++y) System.arraycopy(source,4*((y+5)*32+3),expected,64*y,64);
            assertArrayEquals(expected, read(dst));
        }
    }

    @Test void opaqueAndHdrCoverageAffectOnlyTheAlphaChannel() {
        try (var image = gpu.createTexture("coverage",TARGET,GpuFormat.RGBA8_UNORM,32,32,1,1);
             var out = gpu.createBuffer(null,BUFFER,32*32*4)) {
            for (int channel : new int[]{32, 255}) {
                float component = channel / 255f;
                gpu.commands.clearColorTexture(image,new Vector4f(component,component,component,1));
                Bridge.opaqueBoundary(NacreFrame.read(image));
                gpu.commands.copyTextureToBuffer(image,out,0,0,0,0,32,32);
                submit();
                byte[] coverage = read(out);
                Bridge.finishScene(NacreFrame.read(image),0,null,false,true);
                gpu.commands.copyTextureToBuffer(image,out,0,0,0,0,32,32);
                submit();
                byte[] highlights = read(out);
                for (int offset = 0; offset < coverage.length; offset+=4) {
                    for (int rgb=0; rgb<3; ++rgb) {
                        assertEquals(channel, coverage[offset+rgb]&255);
                        assertEquals(channel, highlights[offset+rgb]&255);
                    }
                    assertEquals(0, coverage[offset+3]&255);
                    assertEquals(channel == 255 ? 0 : 255, highlights[offset+3]&255);
                }
            }
        }
    }

    @Test void pendingClearDoesNotEraseAPrecedingTextureCopy() {
        try (var source = gpu.createTexture("from",TARGET,GpuFormat.RGBA8_UNORM,16,16,1,1);
             var target = gpu.createTexture("to",TARGET,GpuFormat.RGBA8_UNORM,16,16,1,1);
             var out = gpu.createBuffer(null,BUFFER,2*16*16*4)) {
            gpu.commands.clearColorTexture(source,new Vector4f(1,0,0,1));
            gpu.commands.copyTextureToTexture(source,target,0,0,0,0,0,16,16);
            gpu.commands.clearColorTexture(source,new Vector4f(0,1,0,1));
            gpu.commands.copyTextureToBuffer(source,out,0,0,0,0,16,16);
            gpu.commands.copyTextureToBuffer(target,out,1024,0,0,0,16,16);
            submit();
            byte[] rgba = read(out);
            for (int i=0; i<1024; i+=4) {
                assertEquals(0, rgba[i]&255);
                assertEquals(255, rgba[i+1]&255);
                assertEquals(255, rgba[i+1024]&255);
                assertEquals(0, rgba[i+1025]&255);
            }
        }
    }

    @Test void aClearWaitsForTheFirstReaderAndSurvivesItsTexture() {
        try (var texture = gpu.createTexture("late",TARGET,GpuFormat.RGBA8_UNORM,16,16,1,1);
             var view = gpu.createTextureView(texture,0,1);
             var out = gpu.createBuffer(null,BUFFER,16*16*4)) {
            var image = (Image)texture;
            gpu.commands.clearColorTexture(texture,new Vector4f(1,0,0,1));
            submit();
            assertTrue(image.cleared());
            NacreFrame.overwrite(texture);
            assertFalse(image.cleared());
            gpu.commands.clearColorTexture(texture,new Vector4f(0,0,1,1));
            gpu.commands.clearColorTexture(texture,new Vector4f(0,1,0,1));
            texture.close();
            Bridge.transfer(((Image.View)view).handle(),0,0,0,0,16,16,out.handle(),0,64,false);
            submit();
            byte[] rgba = read(out);
            for (int i=0; i<rgba.length; i+=4) {
                assertEquals(0, rgba[i]&255);
                assertEquals(255, rgba[i+1]&255);
                assertEquals(0, rgba[i+2]&255);
            }
        }
    }

    @Test void closedBuffersReturnTheirMemory() {
        int size = 32 << 20;
        submit();
        gpu.buffers.trim();
        long before = Bridge.allocated();
        for (int i = 0; i < 8; i++) gpu.createBuffer(null,BUFFER,size).close();
        submit();
        submit();
        gpu.buffers.trim();
        assertTrue(Bridge.allocated()-before < size);
    }

    @Test void timestampsAreResolvedAfterSubmission() throws InterruptedException {
        try (var pool = gpu.createTimestampQueryPool(2);
             var image = gpu.createTexture("query",TARGET,GpuFormat.RGBA8_UNORM,64,64,1,1)) {
            for (int i = 0; i < 3; i++) {
                gpu.commands.writeTimestamp(pool,0);
                assertTrue(pool.getValue(0).isEmpty());
                gpu.commands.clearColorTexture(image,new Vector4f(1,1,1,1));
                gpu.commands.writeTimestamp(pool,1);
                submit();
            }
            long until = System.nanoTime()+2_000_000_000L;
            while (pool.getValue(1).isEmpty() && System.nanoTime()<until) Thread.sleep(1);
            var times = pool.getValues(0,2);
            assertTrue(Arrays.stream(times).allMatch(t -> t.isPresent() && t.getAsLong()>0));
            assertTrue(times[1].getAsLong() >= times[0].getAsLong());
        }
    }
}
