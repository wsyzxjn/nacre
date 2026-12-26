package dev.nacre.metal;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Assumptions;
import static org.junit.jupiter.api.Assertions.assertTrue;

public final class MetalTestSupport {
    private MetalTestSupport() {}

    static String requireDevice() {
        String library = System.getProperty("nacre.driver");
        Assumptions.assumeTrue(library != null, "Run with Gradle to provide the native library");
        System.load(library);
        try {
            return Bridge.probe();
        } catch (IllegalStateException unavailable) {
            return Assumptions.abort(unavailable.getMessage());
        }
    }

    public static String requireWorldShader() {
        requireDevice();
        String source = System.getProperty("nacre.shader.source");
        assertTrue(source != null && Files.isRegularFile(Path.of(source)), "Missing combined Metal shader source");
        return source;
    }
}
