package dev.nacre.metal;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.resource.CrossFrameResourcePool;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import dev.nacre.MetalWorld;
import dev.nacre.Sampling;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector4fc;

import static dev.nacre.metal.DisplayOptions.Filter.*;

/** Render the level and the 3D hand at input size, then restore the window before GUI extraction. */
public final class WorldFrame {
    private static final CameraHistory history = new CameraHistory();
    private static final Matrix4f stable = new Matrix4f(), shifted = new Matrix4f();
    private static RenderTarget smaller;
    private static Object level;
    private static int outputW, outputH, inputW, inputH, phase;
    private static float dx, dy;
    private static boolean swapped, temporal, generating, sawCamera, reset, marked, prepared, drawing;
    private static DisplayOptions.Filter filter;
    private static int lastEffects;
    private static boolean temporalFailed, frameGeneration, warm;

    private WorldFrame() {}

    public static void swapColor(RenderTarget a, RenderTarget b) {
        var texture = a.colorTexture;
        var view = a.colorTextureView;
        a.colorTexture = b.colorTexture;
        a.colorTextureView = b.colorTextureView;
        b.colorTexture = texture;
        b.colorTextureView = view;
    }

    private static void exchange(RenderTarget main) {
        int w = main.width, h = main.height;
        var texture = main.depthTexture;
        var view = main.depthTextureView;
        main.width = smaller.width;
        main.height = smaller.height;
        main.depthTexture = smaller.depthTexture;
        main.depthTextureView = smaller.depthTextureView;
        smaller.width = w;
        smaller.height = h;
        smaller.depthTexture = texture;
        smaller.depthTextureView = view;
        swapColor(main, smaller);
        swapped = !swapped;
    }

    public static void restore(RenderTarget main) {
        if (swapped) exchange(main);
        temporalFailed = false;
        history.invalidate();
    }

    public static void prepare(Minecraft client, RenderTarget main, RenderTarget hand,
                               CrossFrameResourcePool pool, boolean render) {
        if (swapped) restore(main);
        DisplayOptions.update(render);
        var next = DisplayOptions.available();
        boolean releaseFrames = frameGeneration && !DisplayOptions.interpolation();
        frameGeneration = DisplayOptions.interpolation();
        boolean auto = DisplayOptions.Toggle.AUTOMATIC.get();
        if (level != client.level || next != filter || releaseFrames || (warm && !auto)) {
            warm = false;
            history.invalidate();
            temporalFailed = false;
            if (level != null || filter != null) Bridge.resetEffects();
            level = client.level;
            filter = next;
        }
        int percent = render ? DisplayOptions.effectiveScale() : 100;
        boolean wasTemporal = temporal;
        var z = main.getDepthTexture();
        var format = z == null ? null : z.getFormat();
        boolean depth = format == GpuFormat.D32_FLOAT || format == GpuFormat.D32_FLOAT_S8_UINT;
        float factor = DisplayOptions.factor(main.width, main.height);
        temporal = render && !temporalFailed && depth && filter == TEMPORAL &&
                (percent < 100 || (factor == 1f && (DisplayOptions.capabilities & 4) != 0));
        generating = render && depth && frameGeneration && client.gui.screen() == null;
        int w = temporal ? Math.round(main.width * factor) : main.width;
        int h = temporal ? Math.round(main.height * factor) : main.height;
        if (render && auto && !temporal && !temporalFailed && depth && filter == TEMPORAL && !warm) {
            Bridge.prewarm(NacreFrame.read(main.getColorTexture()), Math.round(main.width * factor),
                    Math.round(main.height * factor), DisplayOptions.reactive > 0);
            warm = true;
        }
        if (outputW != w || outputH != h || wasTemporal != temporal) {
            history.invalidate();
            outputW = w;
            outputH = h;
        }
        inputW = Math.max(1, Math.round(w * (percent / 100f)));
        inputH = Math.max(1, Math.round(h * (percent / 100f)));
        if (hand.width != inputW || hand.height != inputH) {
            pool.clear();
            hand.resize(inputW,inputH);
        }
        if (client.levelRenderer != null) {
            var outline = client.levelRenderer.entityOutlineTarget;
            if (outline != null && (outline.width != inputW || outline.height != inputH))
                outline.resize(inputW,inputH);
        }

        boolean offscreen = render && (percent != 100 || temporal);
        if (smaller != null && (!offscreen || smaller.getColorTexture().getFormat() != main.getColorTexture().getFormat()
                || smaller.getDepthTexture().getFormat() != format)) {
            smaller.destroyBuffers();
            smaller = null;
        }
        if (offscreen) {
            if (smaller == null) {
                smaller = new TextureTarget("Nacre world",inputW,inputH,main.getColorTexture().getFormat(),format);
            } else if (smaller.width != inputW || smaller.height != inputH) {
                smaller.resize(inputW,inputH);
            }
        }
        if (!render && drawing) {
            Driver.active.buffers.trim();
            warm = false;
            history.invalidate();
            Bridge.resetEffects();
        }
        dx = dy = 0;
        sawCamera = prepared = marked = drawing = false;
    }

    public static boolean scaled() { return smaller != null; }
    public static boolean temporal() { return temporal && swapped; }
    public static int width() { return inputW; }
    public static int height() { return inputH; }
    public static float jitterX() { return temporal() ? dx * 2 / inputW : 0; }
    public static float jitterY() { return temporal() ? dy * 2 / inputH : 0; }
    public static Matrix4fc projection(Matrix4fc original) { return temporal() && sawCamera ? stable : original; }

    public static void begin(RenderTarget main, Vector4fc color) {
        drawing = true;
        if (smaller == null) return;
        exchange(main);
        if (temporal) {
            int phases = Math.clamp((int)Math.ceil(8.0 * outputW * outputH / inputW / inputH),8,32);
            phase = (phase + 1) % phases;
            dx = Sampling.sampleOffset(phase,2);
            dy = Sampling.sampleOffset(phase,3);
        }
        RenderSystem.getDevice().createCommandEncoder().clearColorAndDepthTextures(
                main.getColorTexture(),color,main.getDepthTexture(),0);
    }

    public static Matrix4f camera(Matrix4f projection, CameraRenderState state) {
        if (!temporal && !generating) return projection;
        stable.set(projection);
        reset = history.project(projection,state,inputW,inputH,dx,dy);
        sawCamera = true;
        return temporal ? Sampling.jitter(shifted.set(stable),dx,dy,inputW,inputH) : projection;
    }

    public static Matrix4f hand(Matrix4f projection) {
        return Sampling.jitter(projection,dx,dy,inputW,inputH);
    }

    public static void translucentBoundary(RenderTarget target) {
        if (!temporal() || DisplayOptions.reactive == 0f) return;
        NacreFrame.interrupt(() -> Bridge.opaqueBoundary(NacreFrame.read(target.getColorTexture())));
        marked = true;
    }

    public static void beforeHand(RenderTarget main) {
        MetalWorld.finishWorld(main);
        if (!sawCamera) return;
        history.motion[34] = marked ? DisplayOptions.reactive : 0;
        int flags = (temporal ? 1 : 0) | (generating ? 2 : 0) | (marked ? 4 : 0)
                | (DisplayOptions.Toggle.AUTOMATIC.get() ? 8 : 0);
        Bridge.motion(NacreFrame.read(main.getDepthTexture()),NacreFrame.read(main.getColorTexture()),
                outputW,outputH,history.motion,flags);
        prepared = true;
    }

    public static void end(RenderTarget main, RenderTarget hand) {
        if (!drawing) {
            lastEffects = 0;
            return;
        }
        long foreground = prepared && hand.getDepthTexture() != null
                && hand.width == inputW && hand.height == inputH ? NacreFrame.read(hand.getDepthTexture()) : 0;
        if (swapped) {
            exchange(main);
            int mode = temporal && prepared ? 2 : filter == METALFX ? 1 : 0;
            Bridge.scale(NacreFrame.read(smaller.getColorTexture()), foreground, NacreFrame.overwrite(main.getColorTexture()),
                    mode, inputW == main.width ? 0 : DisplayOptions.sharpen.weight, reset);
            if (temporal && (!prepared || (Bridge.effectStatus() & 1) == 0)) {
                Driver.LOG.warn("Temporal reconstruction unavailable, switching to spatial sampling");
                temporalFailed = true;
            }
        }
        var display = Driver.active.display;
        boolean hdr = display != null && display.worldRendered();
        boolean fi = generating && prepared;
        if (fi || hdr || (lastEffects & 2) != 0) {
            Bridge.finishScene(NacreFrame.read(main.getColorTexture()), foreground, fi ? history.parameters : null, reset, hdr);
        }
        if (!prepared) {
            history.invalidate();
            if (lastEffects != 0) Bridge.resetHistory();
        }
        lastEffects = (prepared || smaller != null) ? Bridge.effectStatus() : 0;
    }

    public static String status() {
        if (Driver.active == null) return "Nacre Metal 4";
        var owner = Driver.active;
        var text = new StringBuilder("Nacre Metal 4 | ").append(owner.getDeviceInfo().name());
        if (drawing) {
            text.append(" | ").append(DisplayOptions.effectiveScale()).append('%');
            if (DisplayOptions.Toggle.AUTOMATIC.get()) text.append(" auto");
            if ((lastEffects & 1) != 0) text.append(inputW == outputW ? " Temporal AA" : " MetalFX Temporal");
            else if ((lastEffects & 16) != 0) text.append(" MetalFX Spatial");
            else if (smaller != null) text.append(" bilinear");
            if (DisplayOptions.Toggle.INTERPOLATION.get()) text.append((lastEffects & 2) != 0 ? " | FI" : " | FI idle");
        }
        if (Pacing.battery() > 0) text.append(" | battery ").append(Pacing.battery()).append(" fps");
        if (DisplayOptions.Toggle.HDR.get() && owner.display != null)
            text.append(" | EDR ").append(owner.display.current).append('/').append(owner.display.potential);
        return text.toString();
    }
}
