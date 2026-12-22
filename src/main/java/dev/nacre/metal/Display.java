package dev.nacre.metal;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.device.GpuSurface;
import com.mojang.renderpearl.api.device.GpuSurface.PresentMode;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import com.mojang.renderpearl.backend.api.GpuSurfaceBackend;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import org.lwjgl.sdl.SDLError;
import org.lwjgl.sdl.SDLMetal;
import org.lwjgl.stb.STBImageWrite;
import org.lwjgl.system.MemoryUtil;

import static dev.nacre.metal.DisplayOptions.Toggle.*;

final class Display implements GpuSurfaceBackend {
    private final Driver driver;
    private final long view;
    private final boolean captureGenerated = Boolean.getBoolean("nacre.captureInterp");
    private final int captureFrame = Integer.getInteger("nacre.capture", -1);
    private boolean direct = Boolean.parseBoolean(System.getProperty("nacre.directPresent","true"));
    private boolean closed, vsync, hdr, world;
    private int width, height, copies, number;
    private long firstCopy, nextDisplayPoll, lastReport;
    private int reportFrames;
    float current = 1, potential = 1;

    Display(Driver driver, long window) {
        this.driver = driver;
        view = SDLMetal.SDL_Metal_CreateView(window);
        if (view == 0) throw new IllegalStateException(SDLError.SDL_GetError());
        try {
            Bridge.connect(SDLMetal.SDL_Metal_GetLayer(view));
            DisplayOptions.capabilities = Bridge.capabilities();
        } catch (RuntimeException ex) {
            SDLMetal.SDL_Metal_DestroyView(view);
            throw ex;
        }
    }

    @Override public boolean isDXGI() { return false; }
    @Override public boolean isSuboptimal() { return false; }
    @Override public List<PresentMode> supportedPresentModes() { return List.of(PresentMode.FIFO, PresentMode.IMMEDIATE); }

    @Override
    public void configure(GpuSurface.Configuration request) {
        width = request.width();
        height = request.height();
        vsync = request.presentMode() == PresentMode.FIFO || request.presentMode() == PresentMode.FIFO_RELAXED;
        update();
    }

    private void update() {
        long refresh = Pacing.refreshPeriod();
        long cadence = 0;
        if (vsync && PACING.get()) {
            var client = Minecraft.getInstance();
            var tracker = client == null ? null : client.getFramerateLimitTracker();
            if (tracker != null) cadence = Pacing.cadence(refresh, tracker.getFramerateLimit());
        }
        Bridge.configure(width, height, vsync, Pacing.tearing(), refresh, cadence, hdr);
    }

    @Override
    public void acquireNextTexture() {
        world = false;
        var client = Minecraft.getInstance();
        if (client != null && client.getWindow() != null) Pacing.poll(client);
        long now = System.nanoTime();
        if (now >= nextDisplayPoll) {
            nextDisplayPoll = now + 500_000_000L;
            potential = Bridge.headroom(true);
            current = Bridge.headroom(false);
        }
        hdr = HDR.get() && potential > 1 && !SAVER.get();
        update();
        if (Driver.DEBUG || Diagnostics.PROFILE) {
            if (lastReport == 0) lastReport = now;
            ++reportFrames;
            if (now - lastReport >= 1_000_000_000L) {
                long[] s = Bridge.statistics();
                Driver.LOG.info("NACRE_DISPLAY rendered={} presented={} shown={} dropped={} late={} latencyUs={} " +
                                "generated={} interpolated={} resets={} hdr={} vsync={}",
                        reportFrames, s[0], s[1], s[2], s[4], s[5] / Math.max(1,s[1]), s[6], s[3], s[7], hdr, vsync);
                reportFrames = 0;
                lastReport = now;
            }
        }
    }

    boolean worldRendered() {
        world = true;
        return hdr;
    }

    void copied() {
        long now = System.nanoTime();
        if (now - firstCopy > 10_000_000_000L) {
            firstCopy = now;
            copies = 0;
        }
        if (++copies >= 3) direct = false;
    }

    @Override
    public void blitFromTexture(CommandEncoderBackend encoder, GpuTextureView source) {
        var image = (Image.View)source;
        boolean directFrame = direct && image.image().getDepthOrLayers() == 1 && image.image().getMipLevels() == 1;
        boolean borrowed = Bridge.present(image.handle(), directFrame, hdr && world ? Math.min(2f,potential) : 1f);
        if (borrowed) image.image().presented();
        if (++number == captureFrame) capture((Commands)encoder, image, false);
        if (captureGenerated && "1".equals(System.getProperty("nacre.captureInterpNow")))
            capture((Commands)encoder, image, true);
    }

    // GPU readback is ordered with the image it records; the CPU sees it only after the shared event.
    private void capture(Commands commands, Image.View source, boolean pair) {
        int w = source.getWidth(0), h = source.getHeight(0);
        if (source.texture().getFormat().blockSize() != 4) return;
        var frames = new Storage[pair ? 4 : 1];
        for (int i = 0; i < frames.length; i++)
            frames[i] = new Storage(driver, 4L*w*h, GpuBuffer.USAGE_MAP_READ | GpuBuffer.USAGE_COPY_DST, "Frame readback");
        if (pair) {
            if (!Bridge.captureFrames(frames[0].handle(),frames[1].handle(),frames[2].handle(),frames[3].handle(),w,h)) {
                for (var frame : frames) frame.close();
                return;
            }
            System.setProperty("nacre.captureInterpNow","captured");
        } else {
            commands.copyTextureToBuffer(source.texture(), frames[0], 0, source.baseMipLevel(),0,0,w,h);
        }
        commands.afterSubmit(() -> {
            var dir = FabricLoader.getInstance().getGameDir();
            var custom = System.getProperty("nacre.captureInterpDir");
            try {
                if (pair && custom != null && !custom.isBlank()) dir = Files.createDirectories(Path.of(custom));
                String[] names = {"prev","mid","curr","curr-world"};
                for (int i = 0; i < frames.length; i++) {
                    String file = pair ? "nacre-interp-" + names[i] + ".png" : "nacre-capture.png";
                    var rgba = MemoryUtil.memByteBuffer(frames[i].address,4*w*h);
                    for (int a = 3; a < rgba.limit(); a += 4) rgba.put(a,(byte)255);
                    STBImageWrite.stbi_flip_vertically_on_write(true);
                    if (!STBImageWrite.stbi_write_png(dir.resolve(file).toString(), w, h, 4, rgba, w*4))
                        throw new IOException("Screenshot encoding failed");
                }
            } catch (IOException error) {
                Driver.LOG.warn("Unable to record Metal frame", error);
            } finally {
                STBImageWrite.stbi_flip_vertically_on_write(false);
                for (var frame : frames) frame.close();
            }
        });
    }

    @Override public void present() {
        // The queue publishes the image when the frame's signal arrives.
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        Bridge.disconnect();
        SDLMetal.SDL_Metal_DestroyView(view);
        driver.display = null;
    }
}
