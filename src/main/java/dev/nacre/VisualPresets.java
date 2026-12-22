package dev.nacre;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import dev.nacre.VisualProfile.Layer;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;

public final class VisualPresets {
    private static final Gson JSON = new GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create();
    private final Path active;
    private final Path presets;

    public VisualPresets(Path directory) {
        active = directory.resolve("visuals.json");
        presets = directory.resolve("presets");
    }

    public static String encode(VisualProfile profile) {
        return JSON.toJson(profile);
    }

    public static VisualProfile decode(String text) {
        try {
            var profile = JSON.fromJson(text, VisualProfile.class);
            if (profile == null) throw new JsonParseException("Empty Nacre preset");
            for (var entry : profile.images().entrySet()) {
                validate(entry.getKey(), Base64.getDecoder().decode(entry.getValue()));
            }
            return profile;
        } catch (RuntimeException | IOException failure) {
            throw new IllegalArgumentException("Invalid Nacre preset", failure);
        }
    }

    private static void validate(Layer layer, byte[] png) throws IOException {
        try (var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(png))) {
            var reader = ImageIO.getImageReadersByFormatName("png").next();
            try {
                reader.setInput(stream);
                int width = reader.getWidth(0), height = reader.getHeight(0);
                boolean valid = switch (layer) {
                    case SKY -> width == height * 2 && width <= 4096;
                    case NOISE -> width == height && width <= 2048;
                    case LUT -> width == 512 && height == 512;
                };
                if (!valid) throw new IllegalArgumentException("Invalid " + layer + " dimensions");
                reader.read(0);
            } finally {
                reader.dispose();
            }
        }
    }

    public static VisualProfile drop(VisualProfile profile, Path path) throws IOException {
        var name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.endsWith(".json")) return decode(Files.readString(path));
        var layer = switch (name) {
            case "sky.png" -> Layer.SKY;
            case "noise.png" -> Layer.NOISE;
            case "lut.png" -> Layer.LUT;
            default -> throw new IllegalArgumentException("Unknown image");
        };
        byte[] png = Files.readAllBytes(path);
        validate(layer, png);
        return profile.withImage(layer, Base64.getEncoder().encodeToString(png));
    }

    public VisualProfile read() throws IOException {
        return Files.exists(active) ? decode(Files.readString(active)) : VisualProfile.DEFAULT;
    }

    public void save(VisualProfile profile) throws IOException {
        replace(active, encode(profile));
    }

    public static void replace(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        var temporary = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(temporary, text);
        Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    public List<String> names() throws IOException {
        if (!Files.isDirectory(presets)) return List.of();
        try (var files = Files.list(presets)) {
            return files.filter(Files::isRegularFile).map(file -> file.getFileName().toString())
                    .filter(name -> name.endsWith(".json") && name.length() > 5)
                    .map(name -> name.substring(0, name.length() - 5)).sorted().toList();
        }
    }

    private Path file(String name) {
        if (name.isBlank() || name.contains("/") || name.contains("\\") || name.startsWith("."))
            throw new IllegalArgumentException("Invalid preset name");
        return presets.resolve(name + ".json");
    }

    public void export(String name, VisualProfile profile) throws IOException {
        var path = file(name);
        Files.createDirectories(presets);
        Files.writeString(path, encode(profile), StandardOpenOption.CREATE_NEW);
    }

    public VisualProfile load(String name) throws IOException {
        return decode(Files.readString(file(name)));
    }
}
