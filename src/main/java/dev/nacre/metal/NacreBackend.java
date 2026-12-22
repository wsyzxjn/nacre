package dev.nacre.metal;

import com.mojang.renderpearl.api.device.BackendCreationException;
import com.mojang.renderpearl.api.device.GpuBackend;
import com.mojang.renderpearl.api.device.GpuDebugOptions;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.frontend.FrontendGpuDevice;
import java.io.IOException;
import java.util.Objects;
import org.lwjgl.sdl.SDLVideo;

public final class NacreBackend implements GpuBackend {
    private String gpuName;

    @Override public String getName() { return "Metal"; }

    @Override
    public void loadLibrary() throws BackendCreationException {
        try {
            if (!System.getProperty("os.name").startsWith("Mac") || !"aarch64".equals(System.getProperty("os.arch")))
                throw new IllegalStateException("Apple Silicon and ARM64 Java are required");
            Bridge.load();
            gpuName = Bridge.probe();
        } catch (LinkageError | IOException | RuntimeException ex) {
            throw new BackendCreationException("Nacre requires Metal 4 on macOS 26 or newer. " + ex.getMessage(),
                    BackendCreationException.Reason.PLATFORM_ERROR);
        }
    }

    @Override public void unloadLibrary() {}

    @Override
    public long createWindow(String title, int width, int height, long flags) {
        return SDLVideo.SDL_CreateWindow(title, width, height, flags | SDLVideo.SDL_WINDOW_METAL);
    }

    @Override
    public GpuDevice createDevice(String preferred, int index, GpuDebugOptions debug) throws BackendCreationException {
        try (var input = Objects.requireNonNull(getClass().getResourceAsStream("/assets/nacre/host.metal"))) {
            var driver = new Driver(gpuName, debug, input.readAllBytes());
            try {
                return new FrontendGpuDevice(driver, debug);
            } catch (RuntimeException | LinkageError ex) {
                driver.close();
                throw ex;
            }
        } catch (RuntimeException | IOException | LinkageError ex) {
            throw new BackendCreationException("Nacre initialization failed. " + ex.getMessage(),
                    BackendCreationException.Reason.OTHER);
        }
    }
}
