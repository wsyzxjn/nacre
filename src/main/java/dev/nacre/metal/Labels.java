package dev.nacre.metal;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import net.minecraft.network.chat.Component;

public final class Labels {
    // A Loader-only instance may not register mod resource packs with the language manager.
    private static final JsonObject defaults = load();

    private static JsonObject load() {
        try (var in = Labels.class.getResourceAsStream("/assets/nacre/lang/en_us.json");
             var reader = new InputStreamReader(Objects.requireNonNull(in), StandardCharsets.UTF_8)) {
            return JsonParser.parseReader(reader).getAsJsonObject();
        } catch (IOException ex) {
            throw new ExceptionInInitializerError(ex);
        }
    }

    public static Component text(String key, Object... values) {
        var fallback = defaults.get(key);
        return Component.translatableWithFallback(key, fallback != null ? fallback.getAsString() : key, values);
    }

    private Labels() {}
}
