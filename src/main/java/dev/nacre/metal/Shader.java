package dev.nacre.metal;

import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.pipeline.SpvModule;
import java.io.IOException;
import java.nio.file.Files;
import net.fabricmc.loader.api.FabricLoader;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.spvc.SpvcMslResourceBinding;

import static org.lwjgl.util.spvc.Spvc.*;

final class Shader {
    private static final boolean PRECISE = Boolean.parseBoolean(System.getProperty("nacre.safeMath", "true"));
    private static final boolean EXPORT = Boolean.getBoolean("nacre.dumpShaders");

    record Source(String text, String entry) {
        long compile() { return Bridge.shader(text, entry, PRECISE); }
    }

    private static void check(long context, int status) {
        if (status != SPVC_SUCCESS) {
            String message = context == 0 ? "could not allocate context" : spvc_context_get_last_error_string(context);
            throw new IllegalArgumentException("SPIRV-Cross (" + status + "): " + message);
        }
    }

    private static void configure(long ctx, long compiler, long options, boolean vertex, boolean points) {
        check(ctx, spvc_compiler_options_set_uint(options, SPVC_COMPILER_OPTION_MSL_PLATFORM, SPVC_MSL_PLATFORM_MACOS));
        check(ctx, spvc_compiler_options_set_uint(options, SPVC_COMPILER_OPTION_MSL_VERSION, 40000));
        check(ctx, spvc_compiler_options_set_bool(options, SPVC_COMPILER_OPTION_MSL_TEXTURE_BUFFER_NATIVE, true));
        check(ctx, spvc_compiler_options_set_bool(options, SPVC_COMPILER_OPTION_MSL_ENABLE_POINT_SIZE_BUILTIN, points));
        check(ctx, spvc_compiler_options_set_bool(options, SPVC_COMPILER_OPTION_MSL_ENABLE_POINT_SIZE_DEFAULT, points));
        if (vertex) check(ctx, spvc_compiler_options_set_bool(options, SPVC_COMPILER_OPTION_FLIP_VERTEX_Y, true));
        check(ctx, spvc_compiler_install_compiler_options(compiler, options));
    }

    static Source translate(SpvModule module, Bindings bindings, boolean pointList) {
        boolean vertex = module.type() == ShaderType.VERTEX;
        int stage = vertex ? 0 : 4; // SPIR-V ExecutionModel Vertex / Fragment.
        try (var stack = MemoryStack.stackPush()) {
            var out = stack.callocPointer(1);
            check(0, spvc_context_create(out));
            long ctx = out.get(0);
            try {
                var words = module.spv().asIntBuffer();
                check(ctx, spvc_context_parse_spirv(ctx, words, words.remaining(), out));
                check(ctx, spvc_context_create_compiler(ctx, SPVC_BACKEND_MSL, out.get(0),
                        SPVC_CAPTURE_MODE_TAKE_OWNERSHIP, out));
                long compiler = out.get(0);
                check(ctx, spvc_compiler_create_compiler_options(compiler, out));
                configure(ctx, compiler, out.get(0), vertex, vertex && pointList);
                var mapping = SpvcMslResourceBinding.calloc(stack);
                spvc_msl_resource_binding_init(mapping);
                mapping.stage(stage).desc_set(0);
                for (var slot : bindings.slots) {
                    mapping.binding(slot.uniform().binding()).msl_texture(slot.texture())
                            .msl_buffer(slot.buffer()).msl_sampler(slot.sampler());
                    check(ctx, spvc_compiler_msl_add_resource_binding(compiler, mapping));
                }
                mapping.desc_set(SPVC_MSL_PUSH_CONSTANT_DESC_SET).binding(SPVC_MSL_PUSH_CONSTANT_BINDING)
                        .msl_buffer(Bindings.PUSH).msl_texture(0).msl_sampler(0);
                check(ctx, spvc_compiler_msl_add_resource_binding(compiler, mapping));
                check(ctx, spvc_compiler_set_entry_point(compiler, module.entryPoint(), stage));
                check(ctx, spvc_compiler_compile(compiler, out));
                for (int i = 0; vertex && i < bindings.slots.length; ++i)
                    if (spvc_compiler_msl_is_resource_used(compiler, stage, 0, bindings.slots[i].uniform().binding()))
                        bindings.vertex |= 1L << i;
                String name = spvc_compiler_get_cleansed_entry_point_name(compiler, module.entryPoint(), stage);
                String text = MemoryUtil.memUTF8(out.get(0));
                if (EXPORT) {
                    var folder = FabricLoader.getInstance().getGameDir().resolve("nacre-shaders");
                    try {
                        String file = module.name().replaceAll("[^a-zA-Z0-9_.-]", "_") + "-" + module.type() + ".metal";
                        Files.writeString(Files.createDirectories(folder).resolve(file), text);
                    } catch (IOException error) {
                        Driver.LOG.warn("Cannot write MSL for {}", module.name(), error);
                    }
                }
                return new Source(text, name);
            } finally {
                spvc_context_destroy(ctx);
            }
        }
    }
}
