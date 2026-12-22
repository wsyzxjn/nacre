package dev.nacre;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

final class ShaderCompileTest {
    @Test
    void compilesAndSpecializesAllMetal4Shaders() throws IOException, InterruptedException {
        String checkerProp = System.getProperty("nacre.shader.checker");
        String sourceProp = System.getProperty("nacre.shader.source");
        Assumptions.assumeTrue(checkerProp != null && sourceProp != null, "Shader checker properties not configured");
        Path checker = Path.of(checkerProp);
        Path source = Path.of(sourceProp);
        assertTrue(Files.isExecutable(checker), "Missing compiled shader checker: " + checker);
        assertTrue(Files.isRegularFile(source), "Missing combined Metal shader source: " + source);

        Process process = new ProcessBuilder(checker.toString(), source.toString(), System.getProperty("nacre.shader.host"))
                .redirectErrorStream(true)
                .start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        int exit = process.waitFor();
        Assumptions.assumeTrue(exit != 77, () -> "Metal GPU unavailable for shader verification: " + output);
        assertEquals(0, exit, () -> "MTL4Compiler shader verification failed (exit " + exit + "):\n" + output);
    }
}
